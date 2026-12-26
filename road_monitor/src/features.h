/*
 * Road features, stopped detector, pothole detector and road classifier:
 * C port of ml/features.py (see its docstring). Units: g, rad/s.
 */
#ifndef FEATURES_H
#define FEATURES_H

#include <stdbool.h>
#include <stdint.h>
#include <arm_math.h>

#define FEAT_N 256
#define FEAT_HOP 128
#define FEAT_COUNT 6               /* ln E x4 bands, ln rms, ln crest */
#define FEAT_REFRACTORY 208        /* pothole refractory, samples (1 s) */

struct feat_window {
	float x[FEAT_COUNT];       /* classifier input */
	float E[4];                /* band mean-squares, g^2 */
	float rms, crest;
	float gyro_mean[3], gyro_std;
	float acc_mean[3];
	bool stopped;
	int cls;                   /* argmax class, -1 without a model */
};

struct features {
	float r[FEAT_N];           /* ring buffers, newest at head - 1 */
	float hp[FEAT_N];
	float acc[FEAT_N][3];
	float gyr[FEAT_N][3];
	int head;
	uint32_t count;            /* samples pushed */
	float z1, z2;              /* high-pass state */
	uint32_t since_pothole;
	arm_rfft_fast_instance_f32 fft;
};

enum { FEAT_WINDOW = 1, FEAT_POTHOLE = 2 };

int features_init(struct features *f);
/* One sample. Returns FEAT_WINDOW (w filled) and/or FEAT_POTHOLE flags. */
int features_push(struct features *f, const float acc[3], const float gyr[3],
		  struct feat_window *w);
const char *features_class_name(int cls);
bool features_have_model(void); /* false until src/model.h exists */

#endif
