/*
 * Stage 2 of road_monitor (spec section 7): bring up the GC9A01 round TFT in
 * one image.
 *
 * Phase 1, raw driver (no LVGL), 1.5 s each: red, green, blue, white, black.
 *   Checks the wiring, the colour order (red/blue swapped = byte order or BGR)
 *   and inversion (white shows black = display-inversion wrong). Times one
 *   full-frame write (spec estimate: ~115 ms at 8 MHz).
 * Phase 2, LVGL: four quarter arcs at the edge (red top, green right, blue
 *   bottom, white left), each with its colour's name in white next to it, and
 *   a seconds counter in the centre. Checks fonts, partial redraws and that
 *   the image is centred on the round glass (a clipped arc = offset).
 * The USB console repeats the results every second (a monitor opened late
 * would miss a message printed once).
 */
#include <zephyr/kernel.h>
#include <zephyr/device.h>
#include <zephyr/drivers/display.h>
#include <zephyr/sys/printk.h>
#include <lvgl.h>

#define W 240
#define H 240
#define STRIP 24 /* rows per write: 240 x 24 x 2 B = 11.5 KB */

static const struct device *const display = DEVICE_DT_GET(DT_CHOSEN(zephyr_display));
static uint8_t strip[W * STRIP * 2];
static uint32_t write_errors;

/* Fill the screen with one RGB565 colour, high byte first (what the panel
 * expects over SPI; LVGL does the same with LV_COLOR_16_SWAP). Returns the
 * time taken in ms.
 */
static uint32_t fill(uint16_t rgb565)
{
	const struct display_buffer_descriptor desc = {
		.buf_size = sizeof(strip),
		.width = W,
		.height = STRIP,
		.pitch = W,
	};
	uint32_t t0 = k_cycle_get_32();

	for (size_t i = 0; i < sizeof(strip); i += 2) {
		strip[i] = rgb565 >> 8;
		strip[i + 1] = rgb565 & 0xFF;
	}
	for (int y = 0; y < H; y += STRIP) {
		if (display_write(display, 0, y, &desc, strip) != 0) {
			write_errors++;
		}
	}
	return k_cyc_to_ms_floor32(k_cycle_get_32() - t0);
}

/* A quarter arc at the edge of the glass, centred on rotation + 45 degrees
 * (LVGL: 0 = right, clockwise).
 */
static void quarter(int32_t rotation, lv_color_t colour)
{
	lv_obj_t *a = lv_arc_create(lv_screen_active());

	lv_obj_set_size(a, W, H);
	lv_obj_center(a);
	lv_obj_set_style_pad_all(a, 0, LV_PART_MAIN);
	lv_arc_set_rotation(a, rotation);
	lv_arc_set_bg_angles(a, 5, 85);
	lv_obj_set_style_arc_width(a, 16, LV_PART_MAIN);
	lv_obj_set_style_arc_color(a, colour, LV_PART_MAIN);
	lv_obj_set_style_arc_rounded(a, false, LV_PART_MAIN);
	lv_obj_set_style_arc_opa(a, LV_OPA_TRANSP, LV_PART_INDICATOR);
	lv_obj_remove_style(a, NULL, LV_PART_KNOB);
	lv_obj_remove_flag(a, LV_OBJ_FLAG_CLICKABLE);
}

static void name(const char *text, lv_align_t align, int32_t dx, int32_t dy)
{
	lv_obj_t *l = lv_label_create(lv_screen_active());

	lv_label_set_text(l, text);
	lv_obj_set_style_text_color(l, lv_color_white(), 0);
	lv_obj_align(l, align, dx, dy);
}

int main(void)
{
	static const struct {
		const char *name;
		uint16_t rgb565;
	} colours[] = {
		{"red", 0xF800}, {"green", 0x07E0}, {"blue", 0x001F},
		{"white", 0xFFFF}, {"black", 0x0000},
	};
	struct display_capabilities cap;
	uint32_t frame_ms = 0, first_lvgl_ms, redraw_ms = 0, secs = 0;

	if (!device_is_ready(display)) {
		while (1) {
			printk("# ERROR: display not ready (check DC, RST, CS wiring and logs)\n");
			k_msleep(1000);
		}
	}
	display_get_capabilities(display, &cap);
	display_blanking_off(display);

	/* Phase 1: raw driver */
	for (int i = 0; i < ARRAY_SIZE(colours); i++) {
		uint32_t ms = fill(colours[i].rgb565);

		frame_ms = MAX(frame_ms, ms);
		printk("# raw: full screen %s (%u ms)\n", colours[i].name, ms);
		k_msleep(1500);
	}

	/* Phase 2: LVGL */
	lv_obj_set_style_bg_color(lv_screen_active(), lv_color_black(), 0);
	quarter(225, lv_color_hex(0xFF0000)); /* top */
	quarter(315, lv_color_hex(0x00FF00)); /* right */
	quarter(45, lv_color_hex(0x0000FF));  /* bottom */
	quarter(135, lv_color_white());       /* left */
	name("red", LV_ALIGN_TOP_MID, 0, 24);
	name("green", LV_ALIGN_RIGHT_MID, -24, 0);
	name("blue", LV_ALIGN_BOTTOM_MID, 0, -24);
	name("white", LV_ALIGN_LEFT_MID, 24, 0);

	lv_obj_t *counter = lv_label_create(lv_screen_active());

	lv_obj_set_style_text_font(counter, &lv_font_montserrat_28, 0);
	lv_obj_set_style_text_color(counter, lv_color_white(), 0);
	lv_label_set_text(counter, "0 s");
	lv_obj_center(counter);

	uint32_t t0 = k_cycle_get_32();

	lv_timer_handler(); /* first frame: the whole screen */
	first_lvgl_ms = k_cyc_to_ms_floor32(k_cycle_get_32() - t0);

	int64_t next = k_uptime_get() + 1000;

	while (1) {
		t0 = k_cycle_get_32();
		uint32_t wait = lv_timer_handler();
		uint32_t ms = k_cyc_to_ms_floor32(k_cycle_get_32() - t0);

		redraw_ms = MAX(redraw_ms, ms);
		if (k_uptime_get() >= next) {
			next += 1000;
			lv_label_set_text_fmt(counter, "%u s", ++secs);
			printk("# display %ux%u, pixel format 0x%x | raw full frame %u ms, "
			       "write errors %u | lvgl first frame %u ms, counter redraw %u ms\n"
			       "# expect: black screen, arcs red top, green right, blue bottom, "
			       "white left, each name next to its arc, counter at %u s\n",
			       cap.x_resolution, cap.y_resolution, cap.current_pixel_format,
			       frame_ms, write_errors, first_lvgl_ms, redraw_ms, secs);
			redraw_ms = 0;
		}
		k_msleep(MIN(wait, 10));
	}
}
