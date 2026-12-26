/*
 * PC preview of the dashboard: the firmware's src/ui.c on real LVGL, rendered to files.
 * Built and run by tools/ui_preview/render.py.
 *
 *   preview <scenes.txt> <out dir>
 * Each scene line updates the same UI in order, as main() does at 5 Hz:
 *   name locked heading cls have_model stopped pothole ble potholes hazard arrived ride_s nav dist
 *   arrow text
 * dist: '_' stands for a space, '-' for empty. arrow, text: an .a8 file (u8 w, u8 h, then
 * w*h alpha bytes) handed to ui.c through nav_take(), or '-'.
 * Writes <out dir>/<name>.rgb565: 240*240 pixels, little-endian RGB565.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <lvgl.h>
#include <zephyr/device.h>

#include "ui.h"

#define W 240
#define H 240

const struct device preview_display_dev;

static _Alignas(64) uint8_t draw_buf[W * H * 2];
static uint16_t frame[W * H];
static uint32_t now_ms;

/* Images waiting for ui.c's nav_take() */
static uint8_t pending_px[NAV_SLOTS][NAV_ARROW_MAX * NAV_ARROW_MAX * 2];
static uint8_t pending_w[NAV_SLOTS], pending_h[NAV_SLOTS];
static bool pending[NAV_SLOTS];

bool nav_take(int slot, uint8_t *px, uint8_t *w, uint8_t *h)
{
	if (!pending[slot]) {
		return false;
	}
	memcpy(px, pending_px[slot], (size_t)pending_w[slot] * pending_h[slot]);
	*w = pending_w[slot];
	*h = pending_h[slot];
	pending[slot] = false;
	return true;
}

static void load_a8(int slot, const char *path)
{
	FILE *f = fopen(path, "rb");
	uint8_t wh[2];

	if (!f || fread(wh, 1, 2, f) != 2 ||
	    fread(pending_px[slot], 1, (size_t)wh[0] * wh[1], f) != (size_t)wh[0] * wh[1]) {
		fprintf(stderr, "can't read %s\n", path);
		exit(1);
	}
	fclose(f);
	pending_w[slot] = wh[0];
	pending_h[slot] = wh[1];
	pending[slot] = true;
}

static void flush(lv_display_t *d, const lv_area_t *a, uint8_t *px)
{
	int32_t w = lv_area_get_width(a);
	uint32_t stride = lv_draw_buf_width_to_stride(w, LV_COLOR_FORMAT_RGB565);

	for (int32_t y = a->y1; y <= a->y2; y++) {
		memcpy(&frame[y * W + a->x1], px + (size_t)(y - a->y1) * stride, (size_t)w * 2);
	}
	lv_display_flush_ready(d);
}

static uint32_t tick(void)
{
	return now_ms;
}

/* ui.c compares these strings by pointer, as main() passes constants */
static const char *pick(const char *s, const char *const *set, int n)
{
	for (int i = 0; i < n; i++) {
		if (strcmp(s, set[i]) == 0) {
			return set[i];
		}
	}
	fprintf(stderr, "unknown value %s\n", s);
	exit(1);
}

int main(int argc, char **argv)
{
	static const char *const ble[] = {"live", "conn", "adv"};

	if (argc != 3) {
		fprintf(stderr, "usage: preview <scenes.txt> <out dir>\n");
		return 2;
	}
	FILE *in = fopen(argv[1], "r");

	if (!in) {
		fprintf(stderr, "can't open %s\n", argv[1]);
		return 1;
	}
	lv_init();
	lv_tick_set_cb(tick);
	lv_display_t *disp = lv_display_create(W, H);

	lv_display_set_color_format(disp, LV_COLOR_FORMAT_RGB565);
	lv_display_set_buffers(disp, draw_buf, NULL, sizeof(draw_buf),
			       LV_DISPLAY_RENDER_MODE_PARTIAL);
	lv_display_set_flush_cb(disp, flush);
	if (ui_init() != 0) {
		fprintf(stderr, "ui_init failed\n");
		return 1;
	}

	char name[64], b[16], dist[64], arrow[512], text[512];
	int locked, cls, model, stopped, pothole, potholes, hazard, arrived, ride_s, nav;
	float heading;

	while (fscanf(in, "%63s %d %f %d %d %d %d %15s %d %d %d %d %d %63s %511s %511s", name,
		      &locked, &heading, &cls, &model, &stopped, &pothole, b, &potholes, &hazard, &arrived,
		      &ride_s, &nav, dist, arrow, text) == 16) {
		struct ui_state s = {
			.locked = locked,
			.heading_deg = heading,
			.cls = cls,
			.have_model = model,
			.stopped = stopped,
			.pothole_flash = pothole,
			.ble = pick(b, ble, 3),
			.potholes = (uint32_t)potholes,
			.hazard_m = hazard,
			.arrived = arrived,
			.ride_s = (uint32_t)ride_s,
			.nav = nav,
		};

		if (strcmp(dist, "-") != 0) {
			for (char *c = dist; *c; c++) {
				*c = *c == '_' ? ' ' : *c;
			}
			snprintf(s.nav_dist, sizeof(s.nav_dist), "%s", dist);
		}
		if (strcmp(arrow, "-") != 0) {
			load_a8(NAV_ARROW, arrow);
		}
		if (strcmp(text, "-") != 0) {
			load_a8(NAV_TEXT, text);
		}
		now_ms += 200;
		ui_update(&s);
		lv_refr_now(disp);

		char path[600];

		snprintf(path, sizeof(path), "%s/%s.rgb565", argv[2], name);
		FILE *out = fopen(path, "wb");

		if (!out || fwrite(frame, 2, W * H, out) != W * H) {
			fprintf(stderr, "can't write %s\n", path);
			return 1;
		}
		fclose(out);
		printf("%s\n", name);
	}
	fclose(in);
	return 0;
}
