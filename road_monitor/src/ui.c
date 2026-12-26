/*
 * Dashboard (spec section 3) on the 240 px round display. Three views:
 *  ride: thin outer ring = road class (mint smooth, amber rough, tan gravel, grey
 *        stopped, dark track = no class yet; red while a pothole is flashed); top = class
 *        name in its colour; centre = heading pointer (a filled chevron, clockwise from
 *        the start or last reset) and degrees, or "hold still" until the bias locks;
 *        bottom = alerts only: Bluetooth when no phone is connected, potholes when any.
 *  nav:  while the phone sends directions (spec section 10): Maps' turn arrow, the
 *        distance (number large, unit small) and the instruction image. The ring counts
 *        down to the turn: its class colour shrinks towards the top over a dark track.
 *  A known pothole ahead (from the app) puts an amber warning with its distance over the
 *  instruction or the degrees, in any view.
 *  ride time: for a minute after the app ends a route, the route's moving time.
 * Big shapes, few words: TFTs are hard to read in sun. Widgets are touched only when
 * their value changes, so LVGL redraws small areas. Preview on the PC:
 * tools/ui_preview/render.py.
 */
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <zephyr/device.h>
#include <zephyr/drivers/display.h>
#include <lvgl.h>

#include "ui.h"

#define RING_W 8
#define POINTER_BOX 100 /* px, the heading pointer's square */
/* A heading change this big is drawn at once; smaller ones (riding wobble) at most
 * every SMALL_WAIT calls (~1 s at 5 Hz). Each redraw sends the pointer's box.
 */
#define HEADING_STEP 3
#define SMALL_WAIT 5

/* Palette: muted colours on black */
#define C_TEXT 0xF2F2F2
#define C_DIM 0x9AA0A6
#define C_FAINT 0x5F6368
#define C_TRACK 0x2A2D33
#define C_POTHOLE 0xFF4D4D
#define C_STOPPED 0x8A8F98
#define C_SMOOTH 0x3CCB7F
#define C_ROUGH 0xF2B33D
#define C_GRAVEL 0xB98B5E
static const struct look {
	const char *text;
	uint32_t colour;
} road_look[] = {{"SMOOTH", C_SMOOTH}, {"ROUGH", C_ROUGH}, {"GRAVEL", C_GRAVEL}},
  /* src/gesture.h order; each stands in for one of the four road states */
  desk_look[] = {{"CIRCLE", C_ROUGH}, {"HANDHELD", C_SMOOTH}, {"SHAKE", C_GRAVEL},
		 {"STILL", C_STOPPED}};

/* Nav view, centre y offsets: arrow 30-110 px, distance, text 166-198 px */
#define NAV_ARROW_Y (-50)
#define NAV_DIST_Y 12
#define NAV_TEXT_Y 62
/* The ring's countdown empties over the last APPROACH_M before a turn (or over the whole
 * leg when it's shorter), in 1/1000s.
 */
#define APPROACH_M 500

static lv_obj_t *ring, *pointer, *degrees, *hint, *class_name;
static lv_obj_t *row, *ble_icon, *holes;
static lv_obj_t *sum_title, *sum_time;
static lv_obj_t *warn, *warn_text;
static lv_obj_t *nav_img[NAV_SLOTS], *nav_dist, *nav_num, *nav_unit;
static uint8_t arrow_px[NAV_ARROW_MAX * NAV_ARROW_MAX];
static uint8_t text_px[NAV_TEXT_MAX_W * NAV_TEXT_MAX_H];
static lv_image_dsc_t nav_dsc[NAV_SLOTS] = {
	{.header = {.magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_A8}, .data = arrow_px},
	{.header = {.magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_A8}, .data = text_px},
};
static struct ui_state shown;
static bool ready, first = true;
static bool have_text; /* this route's instruction image has arrived */
static int shown_deg, pointer_deg;
static int small_waits;
static int32_t leg_m, last_m = -1; /* distance at the start of this leg, and last shown */
static int shown_left = -2;          /* ring countdown, 0..1000; -1 none */

static void show(lv_obj_t *o, bool on)
{
	if (on) {
		lv_obj_remove_flag(o, LV_OBJ_FLAG_HIDDEN);
	} else {
		lv_obj_add_flag(o, LV_OBJ_FLAG_HIDDEN);
	}
}

static lv_obj_t *label(lv_obj_t *parent, const lv_font_t *font, uint32_t colour)
{
	lv_obj_t *l = lv_label_create(parent);

	lv_obj_set_style_text_font(l, font, 0);
	lv_obj_set_style_text_color(l, lv_color_hex(colour), 0);
	lv_label_set_text(l, "");
	return l;
}

/* What to call and colour the current class; NULL before the first one */
static const struct look *look(const struct ui_state *s)
{
	return s->cls < 0 ? NULL : s->have_model ? &road_look[s->cls] : &desk_look[s->cls];
}

/* A bare container: no theme background, border or padding */
static lv_obj_t *box(lv_obj_t *parent)
{
	lv_obj_t *o = lv_obj_create(parent);

	lv_obj_remove_style_all(o);
	lv_obj_remove_flag(o, LV_OBJ_FLAG_CLICKABLE | LV_OBJ_FLAG_SCROLLABLE);
	return o;
}

static lv_obj_t *flex_row(lv_obj_t *parent, lv_flex_align_t cross, int32_t gap)
{
	lv_obj_t *o = box(parent);

	lv_obj_set_size(o, LV_SIZE_CONTENT, LV_SIZE_CONTENT);
	lv_obj_set_flex_flow(o, LV_FLEX_FLOW_ROW);
	lv_obj_set_flex_align(o, LV_FLEX_ALIGN_CENTER, cross, cross);
	lv_obj_set_style_pad_column(o, gap, 0);
	return o;
}

/* A full-circle arc, centred, 0..1000 drawn clockwise from the top */
static lv_obj_t *circle_arc(int32_t diameter, int32_t width)
{
	lv_obj_t *a = lv_arc_create(lv_screen_active());

	lv_obj_set_size(a, diameter, diameter);
	lv_obj_center(a);
	lv_obj_set_style_pad_all(a, 0, LV_PART_MAIN);
	lv_arc_set_rotation(a, 270);
	lv_arc_set_bg_angles(a, 0, 360);
	lv_arc_set_range(a, 0, 1000);
	lv_obj_set_style_arc_width(a, width, LV_PART_MAIN);
	lv_obj_set_style_arc_width(a, width, LV_PART_INDICATOR);
	lv_obj_set_style_arc_rounded(a, false, LV_PART_MAIN);
	lv_obj_remove_style(a, NULL, LV_PART_KNOB);
	lv_obj_remove_flag(a, LV_OBJ_FLAG_CLICKABLE);
	return a;
}

/* Heading pointer: a navigation chevron, tip up at 0 deg, turned clockwise. Drawn as a
 * filled triangle with the notch cut out in black (one shape, so no seam between halves).
 * The cut reaches past the base (points 4, 5: along notch -> base), so it also covers the
 * white triangle's anti-aliased base edge.
 */
static void draw_pointer(lv_event_t *e)
{
	static const float shape[6][2] = {
		{0, -42}, {30, 34}, {0, 16}, {-30, 34}, {36, 38}, {-36, 38},
	};
	lv_obj_t *obj = lv_event_get_target_obj(e);
	lv_layer_t *layer = lv_event_get_layer(e);
	lv_area_t a;
	lv_point_precise_t p[6];
	float r = (float)pointer_deg * 0.0174532925f, c = cosf(r), s = sinf(r);

	lv_obj_get_coords(obj, &a);
	for (int i = 0; i < 6; i++) {
		p[i].x = (lv_value_precise_t)lroundf((a.x1 + a.x2) / 2.0f + shape[i][0] * c -
						     shape[i][1] * s);
		p[i].y = (lv_value_precise_t)lroundf((a.y1 + a.y2) / 2.0f + shape[i][0] * s +
						     shape[i][1] * c);
	}
	lv_draw_triangle_dsc_t d;

	lv_draw_triangle_dsc_init(&d);
	d.color = lv_color_hex(C_TEXT);
	d.p[0] = p[0];
	d.p[1] = p[1];
	d.p[2] = p[3];
	lv_draw_triangle(layer, &d);
	d.color = lv_color_black();
	d.p[0] = p[2];
	d.p[1] = p[4];
	d.p[2] = p[5];
	lv_draw_triangle(layer, &d);
}

int ui_init(void)
{
	const struct device *display = DEVICE_DT_GET(DT_CHOSEN(zephyr_display));
	lv_obj_t *scr = lv_screen_active();

	if (!device_is_ready(display)) {
		return -ENODEV;
	}
	display_blanking_off(display);
	lv_obj_set_style_bg_color(scr, lv_color_black(), 0);

	/* main part: the track (class colour outside nav); indicator: the countdown */
	ring = circle_arc(240, RING_W);
	lv_arc_set_value(ring, 1000);

	class_name = label(scr, &lv_font_montserrat_14, C_FAINT);
	lv_obj_set_style_text_letter_space(class_name, 3, 0);
	lv_obj_align(class_name, LV_ALIGN_TOP_MID, 0, 30);

	pointer = box(scr);
	lv_obj_set_size(pointer, POINTER_BOX, POINTER_BOX);
	lv_obj_align(pointer, LV_ALIGN_CENTER, 0, -10);
	lv_obj_add_event_cb(pointer, draw_pointer, LV_EVENT_DRAW_MAIN, NULL);

	degrees = label(scr, &lv_font_montserrat_20, C_DIM);
	lv_obj_align(degrees, LV_ALIGN_CENTER, 0, 56);
	hint = label(scr, &lv_font_montserrat_20, C_DIM);
	lv_label_set_text(hint, "hold still");
	lv_obj_align(hint, LV_ALIGN_CENTER, 0, 0);

	sum_title = label(scr, &lv_font_montserrat_14, C_DIM);
	lv_obj_set_style_text_letter_space(sum_title, 3, 0);
	lv_label_set_text(sum_title, "RIDE TIME");
	lv_obj_align(sum_title, LV_ALIGN_CENTER, 0, -38);
	sum_time = label(scr, &lv_font_montserrat_48, C_TEXT);
	lv_obj_align(sum_time, LV_ALIGN_CENTER, 0, 4);

	row = flex_row(scr, LV_FLEX_ALIGN_CENTER, 10);
	lv_obj_align(row, LV_ALIGN_BOTTOM_MID, 0, -30);
	ble_icon = label(row, &lv_font_montserrat_14, C_FAINT);
	lv_label_set_text(ble_icon, LV_SYMBOL_BLUETOOTH);
	holes = label(row, &lv_font_montserrat_14, C_DIM);

	static const int32_t nav_y[NAV_SLOTS] = {NAV_ARROW_Y, NAV_TEXT_Y};

	for (int i = 0; i < NAV_SLOTS; i++) {
		nav_img[i] = lv_image_create(scr);
		lv_obj_align(nav_img[i], LV_ALIGN_CENTER, 0, nav_y[i]);
		lv_obj_set_style_image_recolor(nav_img[i], lv_color_hex(C_TEXT), 0);
		lv_obj_set_style_image_recolor_opa(nav_img[i], LV_OPA_COVER, 0);
	}
	nav_dist = flex_row(scr, LV_FLEX_ALIGN_END, 6);
	lv_obj_align(nav_dist, LV_ALIGN_CENTER, 0, NAV_DIST_Y);
	nav_num = label(nav_dist, &lv_font_montserrat_48, C_TEXT);
	nav_unit = label(nav_dist, &lv_font_montserrat_20, C_DIM);
	/* bottoms are aligned: lift the unit onto the number's baseline */
	lv_obj_set_style_translate_y(nav_unit, lv_font_montserrat_20.base_line -
						       lv_font_montserrat_48.base_line, 0);

	/* on top of everything: the warning pill */
	warn = flex_row(scr, LV_FLEX_ALIGN_CENTER, 0);
	lv_obj_align(warn, LV_ALIGN_CENTER, 0, NAV_TEXT_Y);
	lv_obj_set_style_bg_color(warn, lv_color_hex(C_ROUGH), 0);
	lv_obj_set_style_bg_opa(warn, LV_OPA_COVER, 0);
	lv_obj_set_style_radius(warn, LV_RADIUS_CIRCLE, 0);
	lv_obj_set_style_pad_hor(warn, 16, 0);
	lv_obj_set_style_pad_ver(warn, 6, 0);
	warn_text = label(warn, &lv_font_montserrat_20, 0x000000);

	ready = true;
	return 0;
}

/* "120 m" -> number "120", unit "m"; no space: all of it as the number */
static void set_distance(const char *d)
{
	char num[NAV_DIST_MAX + 1];
	const char *sp = strchr(d, ' ');
	size_t n = sp ? (size_t)(sp - d) : strlen(d);

	memcpy(num, d, n);
	num[n] = '\0';
	lv_label_set_text(nav_num, num);
	lv_label_set_text(nav_unit, sp ? sp + 1 : "");
}

/* Share of the approach left, 0..1000 (1000 = APPROACH_M or more to go, 0 = at the
 * turn), or -1 when the distance isn't readable. A new leg starts with a new arrow, or
 * when the distance jumps up (the next turn, or a reroute).
 */
static int approach_left(const char *text, bool new_leg)
{
	int32_t m = nav_distance_m(text);

	if (m < 0) {
		return -1;
	}
	if (new_leg || last_m < 0 || m > last_m + 25) {
		leg_m = m;
	}
	last_m = m;
	int32_t scale = LV_MIN(leg_m, APPROACH_M);

	return scale > 0 ? (int)(LV_MIN(m, scale) * 1000 / scale) : 0;
}

static void set_ring(const struct ui_state *s)
{
	uint32_t c = s->pothole_flash ? C_POTHOLE
		     : s->stopped     ? C_STOPPED
		     : look(s)        ? look(s)->colour
				      : C_TRACK;

	/* in nav the class colour shrinks over a dark track; a pothole flashes all of it */
	lv_obj_set_style_arc_color(ring, lv_color_hex(s->nav && !s->pothole_flash ? C_TRACK : c),
				   LV_PART_MAIN);
	lv_obj_set_style_arc_color(ring, lv_color_hex(c), LV_PART_INDICATOR);
}

void ui_update(const struct ui_state *s)
{
	if (!ready) {
		return;
	}
	bool all = first; /* the first call sets every widget */
	bool view_changed = all || s->nav != shown.nav || s->arrived != shown.arrived;
	bool heading = !s->nav && !s->arrived;
	bool hazard = s->hazard_m >= 0;
	bool hazard_changed = all || hazard != (shown.hazard_m >= 0);
	bool class_changed = all || s->cls != shown.cls || s->stopped != shown.stopped ||
			     s->have_model != shown.have_model;

	first = false;
	if (class_changed || s->pothole_flash != shown.pothole_flash || s->nav != shown.nav) {
		set_ring(s);
	}
	if (class_changed) {
		const struct look *l = look(s);

		lv_label_set_text(class_name, s->stopped ? "STOPPED" : l ? l->text : "...");
		lv_obj_set_style_text_color(class_name, lv_color_hex(l && !s->stopped ? l->colour
									       : C_FAINT),
					    0);
	}
	if (view_changed || hazard_changed || s->locked != shown.locked) {
		show(pointer, s->locked && heading);
		show(degrees, s->locked && heading && !hazard);
		show(warn, hazard);
		show(hint, !s->locked && heading);
		show(sum_title, s->arrived && !s->nav);
		show(sum_time, s->arrived && !s->nav);
		show(class_name, !s->nav);
		show(row, !s->nav && !hazard);
		show(nav_dist, s->nav);
		if (!s->nav) { /* the next route starts without this route's images */
			show(nav_img[NAV_ARROW], false);
			have_text = false;
			last_m = -1;
		}
		show(nav_img[NAV_TEXT], have_text && !hazard);
	}
	if (hazard && (hazard_changed || s->hazard_m != shown.hazard_m)) {
		lv_label_set_text_fmt(warn_text, LV_SYMBOL_WARNING "  %d m", (int)s->hazard_m);
	}
	int deg = (int)(s->heading_deg + 0.5f) % 360;
	int diff = abs(deg - shown_deg);

	if (diff > 180) {
		diff = 360 - diff;
	}
	if (s->locked && heading && (view_changed || !shown.locked || diff >= HEADING_STEP ||
				     (diff > 0 && ++small_waits >= SMALL_WAIT))) {
		pointer_deg = deg;
		lv_obj_invalidate(pointer);
		lv_label_set_text_fmt(degrees, "%d\xC2\xB0", deg); /* degree sign */
		shown_deg = deg;
		small_waits = 0;
	}
	if (s->arrived && (view_changed || s->ride_s / 60 != shown.ride_s / 60)) {
		lv_label_set_text_fmt(sum_time, "%u:%02u", (unsigned int)(s->ride_s / 3600),
				      (unsigned int)(s->ride_s / 60 % 60));
	}

	/* Alerts only: Bluetooth when no phone is connected, potholes when there are any */
	if (all || s->ble != shown.ble) {
		show(ble_icon, strcmp(s->ble, "adv") == 0);
	}
	if (all || s->potholes != shown.potholes) {
		show(holes, s->potholes > 0);
		lv_label_set_text_fmt(holes, LV_SYMBOL_WARNING " %u", (unsigned int)s->potholes);
	}

	bool new_leg = false;

	if (s->nav && (view_changed || strcmp(s->nav_dist, shown.nav_dist) != 0)) {
		set_distance(s->nav_dist);
	}
	for (int i = 0; s->nav && i < NAV_SLOTS; i++) {
		static uint8_t *const px[NAV_SLOTS] = {arrow_px, text_px};
		uint8_t w, h;

		if (nav_take(i, px[i], &w, &h)) {
			nav_dsc[i].header.w = w;
			nav_dsc[i].header.h = h;
			nav_dsc[i].header.stride = w;
			nav_dsc[i].data_size = (uint32_t)w * h;
			lv_image_set_src(nav_img[i], &nav_dsc[i]); /* re-reads the size, redraws */
			have_text |= i == NAV_TEXT;
			show(nav_img[i], i == NAV_ARROW || !hazard);
			new_leg |= i == NAV_ARROW;
		}
	}
	int left = s->nav ? approach_left(s->nav_dist, new_leg) : -1;

	if (left != shown_left || view_changed) {
		lv_arc_set_value(ring, left >= 0 ? left : 1000); /* full outside nav */
		shown_left = left;
	}
	shown = *s;
	lv_timer_handler(); /* redraw what changed */
}
