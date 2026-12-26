/*
 * Road features, stopped and pothole detectors, road classifier: C port of
 * ml/features.py, same float32 order (ml/test_parity.py checks them).
 *
 * Every FEAT_HOP samples, over the last FEAT_N: r = |a| - 1, mean removed,
 * Hann window, arm_rfft_fast_f32, band mean-squares 5-10/10-20/20-50/50-100 Hz,
 * rms = sqrt(sum), crest of the 5 Hz high-passed r, gyro/accel means, gyro std.
 * Every sample: pothole if |hp| > MODEL_POTHOLE_G, then 1 s refractory.
 */
#include <math.h>
#include <string.h>

#include "features.h"

/* src/model.h from ml/train.py; until then the placeholder's defaults */
#if __has_include("model.h")
#include "model.h"
#else
#include "model_placeholder.h"
#endif

/* Inclusive FFT bins at 208 Hz / 256 = 0.8125 Hz per bin (ml/features.py BANDS) */
static const uint8_t band_lo[4] = {7, 13, 25, 62};
static const uint8_t band_hi[4] = {12, 24, 61, 123};

/* butter(2, 5, 'highpass', fs=208), direct form II transposed */
#define HP_B0 0.898691833f
#define HP_B1 -1.79738367f
#define HP_B2 0.898691833f
#define HP_A1 -1.78709388f
#define HP_A2 0.807673514f

#define SCALE (2.0f / (FEAT_N * 96.0f)) /* 96 = sum(hann^2): power -> mean square */
#define EPS 1e-10f

static float hann[FEAT_N];
static float buf[FEAT_N], spec[FEAT_N];

int features_init(struct features *f)
{
	memset(f, 0, sizeof(*f));
	f->since_pothole = FEAT_REFRACTORY - 1;
	for (int n = 0; n < FEAT_N; n++) {
		hann[n] = (float)(0.5 - 0.5 * cos(2.0 * 3.14159265358979323846 * n / FEAT_N));
	}
	return arm_rfft_fast_init_256_f32(&f->fft) == ARM_MATH_SUCCESS ? 0 : -1;
}

/* buf holds a window in time order; adds its band mean-squares to E */
static void band_energy(struct features *f, float E[4])
{
	float sum = 0.0f;

	for (int n = 0; n < FEAT_N; n++) {
		sum += buf[n];
	}
	float mean = sum / (float)FEAT_N;

	for (int n = 0; n < FEAT_N; n++) {
		buf[n] = (buf[n] - mean) * hann[n];
	}
	arm_rfft_fast_f32(&f->fft, buf, spec, 0); /* spec[2k], spec[2k+1] = re, im of bin k */
	for (int b = 0; b < 4; b++) {
		float s = 0.0f;

		for (int k = band_lo[b]; k <= band_hi[b]; k++) {
			s += spec[2 * k] * spec[2 * k] + spec[2 * k + 1] * spec[2 * k + 1];
		}
		E[b] += s * SCALE;
	}
}

static int classify(const float x[FEAT_COUNT])
{
#if HAVE_MODEL
	int best = 0;
	float best_s = 0.0f;

	for (int k = 0; k < MODEL_N_CLASSES; k++) {
		float s = 0.0f;

		for (int j = 0; j < FEAT_COUNT; j++) {
			s += (x[j] - model_mu[j]) / model_sigma[j] * model_W[k][j];
		}
		s += model_b[k];
		if (k == 0 || s > best_s) {
			best = k;
			best_s = s;
		}
	}
	return best;
#else
	(void)x;
	return -1;
#endif
}

static void window(struct features *f, struct feat_window *w)
{
	int h = f->head; /* oldest sample once the buffer is full */
	float E[4] = {0};

#if MODEL_SIGNAL_AXES
	for (int j = 0; j < 3; j++) {
		for (int n = 0; n < FEAT_N; n++) {
			buf[n] = f->acc[(h + n) % FEAT_N][j];
		}
		band_energy(f, E);
	}
#else
	for (int n = 0; n < FEAT_N; n++) {
		buf[n] = f->r[(h + n) % FEAT_N];
	}
	band_energy(f, E);
#endif
	memcpy(w->E, E, sizeof(E));
	w->rms = sqrtf(E[0] + E[1] + E[2] + E[3]);

	float sq = 0.0f, peak = 0.0f, gs[3] = {0}, as[3] = {0}, var[3] = {0};

	for (int n = 0; n < FEAT_N; n++) {
		float v = f->hp[(h + n) % FEAT_N];

		sq += v * v;
		peak = fmaxf(peak, fabsf(v));
		for (int j = 0; j < 3; j++) {
			gs[j] += f->gyr[(h + n) % FEAT_N][j];
			as[j] += f->acc[(h + n) % FEAT_N][j];
		}
	}
	float hp_rms = sqrtf(sq / (float)FEAT_N);

	w->crest = peak / fmaxf(hp_rms, 1e-9f);
	for (int j = 0; j < 3; j++) {
		w->gyro_mean[j] = gs[j] / (float)FEAT_N;
		w->acc_mean[j] = as[j] / (float)FEAT_N;
	}
	for (int n = 0; n < FEAT_N; n++) {
		for (int j = 0; j < 3; j++) {
			float d = f->gyr[(h + n) % FEAT_N][j] - w->gyro_mean[j];

			var[j] += d * d;
		}
	}
	for (int j = 0; j < 3; j++) {
		var[j] = var[j] / (float)FEAT_N;
	}
	w->gyro_std = sqrtf(var[0] + var[1] + var[2]);
	for (int b = 0; b < 4; b++) {
		w->x[b] = logf(E[b] + EPS);
	}
	w->x[4] = logf(w->rms + EPS);
	w->x[5] = logf(w->crest);
	w->stopped = w->gyro_std < MODEL_STOP_GYRO_STD && w->rms < MODEL_STOP_RMS;
	w->cls = classify(w->x);
}

int features_push(struct features *f, const float acc[3], const float gyr[3],
		  struct feat_window *w)
{
	int flags = 0;
	float r = sqrtf(acc[0] * acc[0] + acc[1] * acc[1] + acc[2] * acc[2]) - 1.0f;

	if (f->count == 0) { /* start the high-pass in steady state */
		f->z1 = -HP_B0 * r;
		f->z2 = HP_B2 * r;
	}
	float y = f->z1 + HP_B0 * r;

	f->z1 = f->z2 + r * HP_B1 - y * HP_A1;
	f->z2 = r * HP_B2 - y * HP_A2;

	f->r[f->head] = r;
	f->hp[f->head] = y;
	memcpy(f->acc[f->head], acc, sizeof(f->acc[0]));
	memcpy(f->gyr[f->head], gyr, sizeof(f->gyr[0]));
	f->head = (f->head + 1) % FEAT_N;
	f->count++;

	if (f->since_pothole < UINT32_MAX) {
		f->since_pothole++;
	}
	if (fabsf(y) > MODEL_POTHOLE_G && f->since_pothole >= FEAT_REFRACTORY) {
		f->since_pothole = 0;
		flags |= FEAT_POTHOLE;
	}
	if (f->count >= FEAT_N && (f->count - FEAT_N) % FEAT_HOP == 0) {
		window(f, w);
		flags |= FEAT_WINDOW;
	}
	return flags;
}

const char *features_class_name(int cls)
{
	return cls >= 0 && cls < MODEL_N_CLASSES ? model_classes[cls] : "no model";
}
