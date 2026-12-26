/* Wheelie check (lift.h). */
#include <math.h>

#include "lift.h"

#define DEG 0.0174532925f
#define RATE_SMOOTH 6.0f /* samples: 29 ms, over road vibration */

static float dot(const float a[3], const float b[3])
{
	return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}

void lift_push(struct lift *l, const struct nav *nav, const float gyr[3])
{
	float up[3], w[3];

	if (!nav->locked) {
		return;
	}
	mekf_up(&nav->kf, up);
	for (int j = 0; j < 3; j++) {
		w[j] = gyr[j] - nav->kf.b[j];
	}
	float turn = dot(w, up); /* rotation about the vertical is steering, not tilting */

	for (int j = 0; j < 3; j++) {
		l->rate[j] += (w[j] - turn * up[j] - l->rate[j]) / RATE_SMOOTH;
	}
	const float fast = LIFT_RATE_DPS * DEG;

	if (dot(l->rate, l->rate) >= fast * fast) {
		l->slow = 0;
	} else if (l->slow <= LIFT_RATE_AGO) {
		l->slow++;
	}
	if (++l->skip < LIFT_STEP) {
		return;
	}
	l->skip = 0;
	for (int j = 0; j < 3; j++) {
		l->up[l->head][j] = up[j];
	}
	l->head = (l->head + 1) % LIFT_N;
	if (l->n < LIFT_N) {
		l->n++;
	}
}

bool lift_landing(const struct lift *l, const struct nav *nav)
{
	float up[3], least = 1.0f; /* cosine of the largest tilt undone */

	if (!nav->locked || l->slow > LIFT_RATE_AGO) {
		return false;
	}
	mekf_up(&nav->kf, up);
	for (int i = 0; i < l->n; i++) {
		least = fminf(least, dot(l->up[i], up));
	}
	return least < cosf(LIFT_TILT_DEG * DEG);
}