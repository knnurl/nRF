/*
 * Dashboard (spec section 3): outer ring = road class (green smooth, amber
 * rough, brown gravel, grey stopped, dark = no class yet), red while a
 * pothole is flashed; centre = heading arrow and degrees, or "hold still"
 * until the bias locks; top = class name; bottom = BLE, label, potholes.
 * Big shapes and colours rather than small text: TFTs are hard to read in sun.
 * Widgets are only touched when their value changes, so LVGL redraws small
 * areas.
 */
#include <math.h>
#include <zephyr/device.h>
#include <zephyr/drivers/display.h>
#include <lvgl.h>

#include "ui.h"

#define ARROW_BOX 110 /* px, the arrow's square */

static lv_obj_t *ring, *arrow, *degrees, *class_name, *status;
static lv_point_precise_t pts[5];
static struct ui_state shown;
static bool ready, first = true;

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
	if (all || s->locked != shown.locked) {
		if (s->locked) {
			lv_obj_remove_flag(arrow, LV_OBJ_FLAG_HIDDEN);
		} else {
			lv_obj_add_flag(arrow, LV_OBJ_FLAG_HIDDEN);
			lv_label_set_text(degrees, "hold still");
		}
	}
	int deg = (int)(s->heading_deg + 0.5f) % 360;

	if (s->locked && (all || !shown.locked || deg != (int)(shown.heading_deg + 0.5f) % 360)) {
		draw_arrow((float)deg);
		lv_label_set_text_fmt(degrees, "%d\xC2\xB0", deg); /* degree sign */
	}
	if (all || s->ble != shown.ble || s->label != shown.label || s->potholes != shown.potholes) {
		lv_label_set_text_fmt(status, "BLE %s | %s | P %u", s->ble, s->label,
				      (unsigned int)s->potholes);
	}
	shown = *s;
	lv_timer_handler(); /* redraw what changed */
}
