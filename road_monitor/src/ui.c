/*
 * Dashboard (spec section 3): outer ring = road class (green smooth, amber
 * rough, brown gravel, grey stopped, dark = no class yet), red while a
 * pothole is flashed; centre = heading arrow and degrees, or "hold still"
 * until the bias locks; top = class name; bottom = BLE, label, potholes.
 * While the phone sends directions (spec section 10) the centre shows the nav
 * view instead: Maps' turn arrow, the distance, and the instruction text image.
 * Big shapes and colours rather than small text: TFTs are hard to read in sun.
 * Widgets are only touched when their value changes, so LVGL redraws small
 * areas.
 */
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <zephyr/device.h>
#include <zephyr/drivers/display.h>
#include <lvgl.h>

#include "ui.h"

#define ARROW_BOX 110 /* px, the arrow's square */
/* A heading change this big is drawn at once; smaller ones (riding wobble) at most
 * every SMALL_WAIT calls (~1 s at 5 Hz). Each redraw sends the 110 px arrow box.
 */
#define HEADING_STEP 3
#define SMALL_WAIT 5

static lv_obj_t *ring, *arrow, *degrees, *class_name, *status;
static lv_point_precise_t pts[5];
static struct ui_state shown;
static bool ready, first = true;
static int shown_deg;
static int small_waits;

/* Nav view, centre y offsets: arrow 48-128 px, distance, text 162-194 px (inside the
 * ring, above the status line). 8-bit alpha images, drawn in the recolour colour.
 */
#define NAV_ARROW_Y (-32)
#define NAV_DIST_Y 25
#define NAV_TEXT_Y 58
static lv_obj_t *nav_img[NAV_SLOTS], *nav_dist;
static uint8_t arrow_px[NAV_ARROW_MAX * NAV_ARROW_MAX];
static uint8_t text_px[NAV_TEXT_MAX_W * NAV_TEXT_MAX_H];
static lv_image_dsc_t nav_dsc[NAV_SLOTS] = {
	{.header = {.magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_A8}, .data = arrow_px},
	{.header = {.magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_A8}, .data = text_px},
};

static const char *const class_text[] = {"SMOOTH", "ROUGH", "GRAVEL"};
static const uint32_t class_colour[] = {0x00C853, 0xFFAB00, 0x8D6E63};

static lv_obj_t *label(const lv_font_t *font, lv_align_t align, int32_t dy)
{
	lv_obj_t *l = lv_label_create(lv_screen_active());

	lv_obj_set_style_text_font(l, font, 0);
	lv_obj_set_style_text_color(l, lv_color_white(), 0);
	lv_obj_align(l, align, 0, dy);
	return l;
}

static void show(lv_obj_t *o, bool on)
{
	if (on) {
		lv_obj_remove_flag(o, LV_OBJ_FLAG_HIDDEN);
	} else {
		lv_obj_add_flag(o, LV_OBJ_FLAG_HIDDEN);
	}
}

int ui_init(void)
{
	const struct device *display = DEVICE_DT_GET(DT_CHOSEN(zephyr_display));

	if (!device_is_ready(display)) {
		return -ENODEV;
	}
	display_blanking_off(display);
	lv_obj_set_style_bg_color(lv_screen_active(), lv_color_black(), 0);

	ring = lv_arc_create(lv_screen_active());
	lv_obj_set_size(ring, 240, 240);
	lv_obj_center(ring);
	lv_obj_set_style_pad_all(ring, 0, LV_PART_MAIN);
	lv_arc_set_bg_angles(ring, 0, 360);
	lv_obj_set_style_arc_width(ring, 16, LV_PART_MAIN);
	lv_obj_set_style_arc_opa(ring, LV_OPA_TRANSP, LV_PART_INDICATOR);
	lv_obj_remove_style(ring, NULL, LV_PART_KNOB);
	lv_obj_remove_flag(ring, LV_OBJ_FLAG_CLICKABLE);

	arrow = lv_line_create(lv_screen_active());
	lv_obj_set_size(arrow, ARROW_BOX, ARROW_BOX);
	lv_obj_align(arrow, LV_ALIGN_CENTER, 0, -8);
	lv_obj_set_style_line_width(arrow, 8, 0);
	lv_obj_set_style_line_color(arrow, lv_color_white(), 0);
	lv_obj_set_style_line_rounded(arrow, true, 0);

	class_name = label(&lv_font_montserrat_14, LV_ALIGN_TOP_MID, 30);
	degrees = label(&lv_font_montserrat_28, LV_ALIGN_CENTER, 62);
	status = label(&lv_font_montserrat_14, LV_ALIGN_BOTTOM_MID, -28);

	static const int32_t nav_y[NAV_SLOTS] = {NAV_ARROW_Y, NAV_TEXT_Y};

	for (int i = 0; i < NAV_SLOTS; i++) {
		nav_img[i] = lv_image_create(lv_screen_active());
		lv_obj_align(nav_img[i], LV_ALIGN_CENTER, 0, nav_y[i]);
		lv_obj_set_style_image_recolor(nav_img[i], lv_color_white(), 0);
		lv_obj_set_style_image_recolor_opa(nav_img[i], LV_OPA_COVER, 0);
	}
	nav_dist = label(&lv_font_montserrat_28, LV_ALIGN_CENTER, NAV_DIST_Y);

	ready = true;
	return 0;
}

/* Arrow pointing at heading_deg, clockwise from up: tail, tip, left wing, tip, right wing */
static void draw_arrow(float deg)
{
	static const float shape[5][2] = {{0, 40}, {0, -48}, {-20, -24}, {0, -48}, {20, -24}};
	float a = deg * 0.0174532925f, c = cosf(a), s = sinf(a);

	for (int i = 0; i < 5; i++) {
		pts[i].x = ARROW_BOX / 2 + shape[i][0] * c - shape[i][1] * s;
		pts[i].y = ARROW_BOX / 2 + shape[i][0] * s + shape[i][1] * c;
	}
	lv_line_set_points(arrow, pts, 5);
}

void ui_update(const struct ui_state *s)
{
	if (!ready) {
		return;
	}
	bool all = first; /* the first call sets every widget */
	bool class_changed = all || s->cls != shown.cls || s->stopped != shown.stopped ||
			     s->have_model != shown.have_model;

	first = false;
	if (class_changed || s->pothole_flash != shown.pothole_flash) {
		uint32_t c = s->pothole_flash ? 0xFF1744
			     : s->stopped     ? 0x757575
			     : s->cls >= 0    ? class_colour[s->cls]
					      : 0x303030;

		lv_obj_set_style_arc_color(ring, lv_color_hex(c), LV_PART_MAIN);
	}
	if (class_changed) {
		lv_label_set_text(class_name, !s->have_model ? "NO MODEL"
					      : s->stopped   ? "STOPPED"
					      : s->cls >= 0  ? class_text[s->cls]
							     : "...");
	}
	bool view_changed = all || s->nav != shown.nav;

	if (view_changed || s->locked != shown.locked) {
		show(arrow, s->locked && !s->nav);
		show(degrees, !s->nav);
		show(nav_dist, s->nav);
		if (!s->locked) {
			lv_label_set_text(degrees, "hold still");
		}
		if (!s->nav) { /* the next route starts without this route's images */
			show(nav_img[NAV_ARROW], false);
			show(nav_img[NAV_TEXT], false);
		}
	}
	int deg = (int)(s->heading_deg + 0.5f) % 360;
	int diff = abs(deg - shown_deg);

	if (diff > 180) {
		diff = 360 - diff;
	}
	if (s->locked && !s->nav && (view_changed || !shown.locked || diff >= HEADING_STEP ||
				     (diff > 0 && ++small_waits >= SMALL_WAIT))) {
		draw_arrow((float)deg);
		lv_label_set_text_fmt(degrees, "%d\xC2\xB0", deg); /* degree sign */
		shown_deg = deg;
		small_waits = 0;
	}
	if (s->nav && (view_changed || strcmp(s->nav_dist, shown.nav_dist) != 0)) {
		lv_label_set_text(nav_dist, s->nav_dist);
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
			show(nav_img[i], true);
		}
	}
	if (all || s->ble != shown.ble || s->label != shown.label || s->potholes != shown.potholes) {
		lv_label_set_text_fmt(status, "BLE %s | %s | P %u", s->ble, s->label,
				      (unsigned int)s->potholes);
	}
	shown = *s;
	lv_timer_handler(); /* redraw what changed */
}
