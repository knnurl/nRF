/*
 * Wheelie check: was a hit a wheel landing rather than a pothole? A lifted front wheel
 * tilts the bike first, and as it falls the bike is still rotating fast at the moment of
 * impact (80 deg/s or more from 15 deg up). A pothole hits with little tilt before it;
 * leaning out of a corner undoes tilt too, but slowly; rocking out of the saddle peaks
 * near 65 deg/s. Uses the "up" direction from the heading filter, so the board can be
 * mounted any way round. A landing is tagged, never thrown away. Tested on simulated
 * rides (ml/test_lift.py); the limits still need real wheelies.
 */
#ifndef LIFT_H
#define LIFT_H

#include <stdbool.h>

#include "mekf.h"

#define LIFT_TILT_DEG 10.0f  /* tilt undone in the last second: wheel ~18 cm up */
#define LIFT_RATE_DPS 70.0f  /* rotating this fast at the hit, ... */
#define LIFT_RATE_AGO 20     /* ... or up to 96 ms before: the 2 g detector lags the impact */
#define LIFT_STEP 8          /* samples between history entries (38 ms) */
#define LIFT_N 26            /* entries: the last 1.0 s */

struct lift {
	float up[LIFT_N][3];
	float rate[3]; /* rad/s about horizontal axes (tilting, not turning), smoothed */
	int slow;      /* samples since the rate was last LIFT_RATE_DPS */
	int head, n, skip;
};

/* Every sample, after nav_sample() and after the check. Nothing until the heading locks. */
void lift_push(struct lift *l, const struct nav *nav, const float gyr[3]);
/* At a hit: true if it looks like a wheel landing. */
bool lift_landing(const struct lift *l, const struct nav *nav);

#endif