/*
 * Dashboard on the GC9A01 round display (spec section 3, UI). LVGL: call
 * only from main()'s thread.
 */
#ifndef UI_H
#define UI_H

#include <stdbool.h>
#include <stdint.h>

#include "nav.h"

struct ui_state {
	bool locked;         /* false: "hold still" (no bias lock yet) */
	float heading_deg;   /* clockwise from the start / last reset, 0..360 */
	int cls;             /* shown road class, -1 none */
	bool have_model;
	bool stopped;
	bool pothole_flash;  /* ring red */
	const char *ble;     /* "live", "conn", "adv" */
	const char *label;   /* recording label: off, smooth, rough, gravel */
	uint32_t potholes;   /* detected */
	bool nav;            /* directions from the phone: nav view instead of the heading */
	char nav_dist[NAV_DIST_MAX + 1];
};

int ui_init(void);       /* 0, or <0 if there is no display */
void ui_update(const struct ui_state *s); /* also runs LVGL's redraw */

#endif
