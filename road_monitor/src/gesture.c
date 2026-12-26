/*
 * imu_ml's gesture classifier (gesture.h): the same features and weights as
 * imu_ml/src/main.c, on every 4th sample. It was trained at 50 Hz; 208 / 4 = 52 Hz is
 * close enough for magnitude statistics over a 2 s window.
 */
#include <math.h>
#include <string.h>

#include "gesture.h"
#include "gesture_model.h"

#define DECIMATE 4
#define G_MS2 9.80665f

_Static_assert(N_CLASSES == GESTURE_COUNT && WINDOW == GESTURE_WINDOW, "gesture_model.h changed");

void gesture_init(struct gesture *g)
{
	memset(g, 0, sizeof(*g));
	g->cand = -1;
	g->shown = -1;
}

static int classify(const struct gesture *g)
{
	float f[N_FEATURES], best = 0.0f;
	int arg = 0;

	for (int ch = 0; ch < 2; ch++) {
		float sum = 0.0f, sq = 0.0f, mn = INFINITY, mx = -INFINITY;

		for (int i = 0; i < WINDOW; i++) {
			float v = g->win[i][ch];

			sum += v;
			mn = fminf(mn, v);
			mx = fmaxf(mx, v);
		}
		float mean = sum / WINDOW;

		for (int i = 0; i < WINDOW; i++) {
			float d = g->win[i][ch] - mean;

			sq += d * d;
		}
		f[ch * 4 + 0] = mean;
		f[ch * 4 + 1] = sqrtf(sq / WINDOW);
		f[ch * 4 + 2] = mn;
		f[ch * 4 + 3] = mx;
	}
	for (int c = 0; c < N_CLASSES; c++) {
		float s = model_b[c];

		for (int j = 0; j < N_FEATURES; j++) {
			s += model_W[c][j] * (logf(f[j] + 1e-6f) - model_mu[j]) / model_sigma[j];
		}
		if (c == 0 || s > best) {
			best = s;
			arg = c;
		}
	}
	return arg;
}

int gesture_push(struct gesture *g, const float acc[3], const float gyr[3])
{
	if (++g->skip < DECIMATE) {
		return g->shown;
	}
	g->skip = 0;
	g->win[g->head][0] = G_MS2 * sqrtf(acc[0] * acc[0] + acc[1] * acc[1] + acc[2] * acc[2]);
	g->win[g->head][1] = sqrtf(gyr[0] * gyr[0] + gyr[1] * gyr[1] + gyr[2] * gyr[2]);
	g->head = (g->head + 1) % WINDOW;
	if (g->filled < WINDOW) {
		g->filled++;
	}
	if (g->filled == WINDOW && ++g->since >= STEP) {
		int c = classify(g);

		g->since = 0;
		if (c == g->cand) {
			g->shown = c;
		}
		g->cand = c;
	}
	return g->shown;
}

const char *gesture_name(int state)
{
	return state >= 0 && state < N_CLASSES ? model_labels[state] : "...";
}