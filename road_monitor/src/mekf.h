/*
 * MEKF attitude + gyro bias, and the heading / turn logic around it.
 * C port of ml/mekf.py: same constants, same float32 operation order
 * (checked by ml/test_parity.py). Units: g, rad/s, s.
 */
#ifndef MEKF_H
#define MEKF_H

#include <stdbool.h>
#include <stdint.h>

#define MEKF_FS 208.0f /* nominal rate: blocks and turn windows are in samples */
#define MEKF_FS_HZ 208 /* the same, for integer block counts */
#define MEKF_BLOCK 64  /* samples per accel update: 0.31 s */

/* Noise model */
#define MEKF_GYRO_NOISE 0.002f   /* rad/s/sqrt(Hz), attitude process noise */
#define MEKF_BIAS_WALK 5e-5f     /* rad/s/sqrt(s), bias random walk */
#define MEKF_BIAS_VAR_MAX 1e-4f  /* cap on each bias variance (0.01 rad/s)^2 */
#define MEKF_ACC_SIGMA 0.05f     /* noise on the unit "up" measurement per block */
#define MEKF_P0_ATT 0.02f        /* rad, attitude std at lock */
#define MEKF_P0_BIAS 0.002f      /* rad/s, bias std at lock */

/* Accel gate (spec 1.2; README exercise 3) */
#define MEKF_ACC_GATE 0.04f      /* g: | |mean a| - g_ref | */
#define MEKF_GYRO_GATE 0.035f    /* rad/s: |yaw rate over the block| */

/* Zero-rate update */
#define MEKF_ZARU_SIGMA0 0.0005f /* rad/s noise floor */
#define MEKF_ZARU_NEFF 16.0f     /* effective independent samples per window */
#define MEKF_ZARU_GATE 0.02f     /* rad/s: bigger innovations are motion */

/* Turn events: >= TURN_ANGLE_DEG within TURN_WINDOW_MS, then TURN_REFRACTORY_MS
 * of silence, after which the window restarts (one corner = one event).
 * Same values as TURN_*_S in ml/mekf.py.
 */
#define TURN_ANGLE_DEG 45.0f
#define TURN_WINDOW_MS 4000
#define TURN_REFRACTORY_MS 5000
#define TURN_ANGLE (TURN_ANGLE_DEG * (float)(3.14159265358979323846 / 180.0))
/* in blocks, rounded: 13 and 16 */
#define TURN_WINDOW ((TURN_WINDOW_MS * MEKF_FS_HZ / MEKF_BLOCK + 500) / 1000)
#define TURN_REFRACTORY ((TURN_REFRACTORY_MS * MEKF_FS_HZ / MEKF_BLOCK + 500) / 1000)

struct mekf {
	float q[4];    /* body -> world, w x y z; world z up */
	float b[3];    /* gyro bias, rad/s */
	float P[6][6]; /* covariance of [attitude error (body), bias error] */
};

void mekf_init(struct mekf *f, const float up[3], const float bias[3]);
void mekf_up(const struct mekf *f, float up[3]);
void mekf_predict(struct mekf *f, const float gyro[3], float dt);
void mekf_update_accel(struct mekf *f, const float up_meas[3]);
bool mekf_zaru(struct mekf *f, const float gyro_mean[3], float gyro_std);

bool accel_gate(float acc_norm, float g_ref, float yaw_rate);

struct nav {
	struct mekf kf;
	bool locked;
	bool gate, zaru;   /* switches for tests; both on in the firmware */
	float dt;
	float g_ref;       /* |a| at lock, g */
	float psi;         /* heading, rad, counter-clockwise from above */
	float blk_a[3];
	float blk_psi;
	int blk_n;
	int stop_run;
	bool have_prev;
	float prev_mean[3], prev_std;
	float hist[TURN_WINDOW];
	int hist_n, hist_head;
	int refractory;
	uint32_t n_updates, n_gated, n_zaru, n_zaru_rejected;
};

void nav_init(struct nav *n, float dt);
void nav_reset_heading(struct nav *n);
/* One IMU sample. Returns a turn event: +1 left, -1 right, 0 none. */
int nav_sample(struct nav *n, const float acc[3], const float gyr[3]);
/* A feature window has ended at this sample (src/features.c). */
void nav_hop(struct nav *n, bool stopped, const float gyro_mean[3], float gyro_std,
	     const float acc_mean[3]);

#endif
