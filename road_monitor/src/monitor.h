/*
 * The processing step for one IMU sample: features, MEKF / heading, road
 * class. C twin of ml/monitor.py; the firmware and the host parity test
 * (tests/parity_main.c) both call it.
 */
#ifndef MONITOR_H
#define MONITOR_H

#include <stdint.h>

#include "features.h"
#include "mekf.h"

#define MONITOR_CLASS_CONFIRM 2 /* windows in a row before the shown class changes */

struct monitor {
	struct features ft;
	struct nav nav;
	int shown;  /* class on the display: -1 none yet */
	int cand, cand_n;
};

struct monitor_out {
	int flags;  /* FEAT_WINDOW, FEAT_POTHOLE from features_push */
	struct feat_window w;
	int turn;   /* +1 left, -1 right, 0 */
};

/* Stream integers (mg, mdps) -> g and rad/s; same operations as ml/features.to_units */
static inline void monitor_units(const int32_t v[6], float acc[3], float gyr[3])
{
	for (int i = 0; i < 3; i++) {
		acc[i] = (float)v[i] / 1000.0f;
		gyr[i] = (float)v[3 + i] / 1000.0f * 0.0174532925f;
	}
}

int monitor_init(struct monitor *m, float dt);
void monitor_step(struct monitor *m, const float acc[3], const float gyr[3],
		  struct monitor_out *out);

#endif
