/*
 * MEKF and heading logic: C port of ml/mekf.py (see its docstring for the
 * design). Keep the two in step: ml/test_parity.py runs both on the same
 * streams. Only + - * / and sqrtf in the filter, in the Python's order.
 */
#include <math.h>
#include <string.h>

#include "mekf.h"

static void qmul(const float p[4], const float q[4], float r[4])
{
	r[0] = p[0] * q[0] - p[1] * q[1] - p[2] * q[2] - p[3] * q[3];
	r[1] = p[0] * q[1] + p[1] * q[0] + p[2] * q[3] - p[3] * q[2];
	r[2] = p[0] * q[2] - p[1] * q[3] + p[2] * q[0] + p[3] * q[1];
	r[3] = p[0] * q[3] + p[1] * q[2] - p[2] * q[1] + p[3] * q[0];
}

static void qnormalize(float q[4])
{
	float n = sqrtf(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);

	for (int i = 0; i < 4; i++) {
		q[i] = q[i] / n;
	}
}

static void skew(const float v[3], float m[3][3])
{
	m[0][0] = 0.0f;  m[0][1] = -v[2]; m[0][2] = v[1];
	m[1][0] = v[2];  m[1][1] = 0.0f;  m[1][2] = -v[0];
	m[2][0] = -v[1]; m[2][1] = v[0];  m[2][2] = 0.0f;
}

static void inv3(const float m[3][3], float r[3][3])
{
	float a = m[0][0], b = m[0][1], c = m[0][2];
	float d = m[1][0], e = m[1][1], f = m[1][2];
	float g = m[2][0], h = m[2][1], i = m[2][2];
	float A = e * i - f * h, B = f * g - d * i, C = d * h - e * g;
	float inv_det = 1.0f / (a * A + b * B + c * C);

	r[0][0] = A * inv_det;
	r[0][1] = (c * h - b * i) * inv_det;
	r[0][2] = (b * f - c * e) * inv_det;
	r[1][0] = B * inv_det;
	r[1][1] = (a * i - c * g) * inv_det;
	r[1][2] = (c * d - a * f) * inv_det;
	r[2][0] = C * inv_det;
	r[2][1] = (b * g - a * h) * inv_det;
	r[2][2] = (a * e - b * d) * inv_det;
}

/* c = a * b, or a * b^T when bt; all 6x6 */
static void mat6_mul(const float a[6][6], const float b[6][6], float c[6][6], bool bt)
{
	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 6; j++) {
			float s = 0.0f;

			for (int k = 0; k < 6; k++) {
				s += a[i][k] * (bt ? b[j][k] : b[k][j]);
			}
			c[i][j] = s;
		}
	}
}

void mekf_up(const struct mekf *f, float up[3])
{
	const float *q = f->q;

	up[0] = 2.0f * (q[1] * q[3] - q[0] * q[2]);
	up[1] = 2.0f * (q[2] * q[3] + q[0] * q[1]);
	up[2] = 1.0f - 2.0f * (q[1] * q[1] + q[2] * q[2]);
}

void mekf_init(struct mekf *f, const float up[3], const float bias[3])
{
	float w = 1.0f + up[2];

	if (w < 1e-6f) { /* upside down: 180 deg about x */
		f->q[0] = 0.0f;
		f->q[1] = 1.0f;
		f->q[2] = 0.0f;
		f->q[3] = 0.0f;
	} else { /* shortest rotation taking up to z: [1 + up.z, up x z] */
		f->q[0] = w;
		f->q[1] = up[1];
		f->q[2] = -up[0];
		f->q[3] = 0.0f;
		qnormalize(f->q);
	}
	memcpy(f->b, bias, sizeof(f->b));
	memset(f->P, 0, sizeof(f->P));
	for (int i = 0; i < 3; i++) {
		f->P[i][i] = MEKF_P0_ATT * MEKF_P0_ATT;
		f->P[3 + i][3 + i] = MEKF_P0_BIAS * MEKF_P0_BIAS;
	}
}

void mekf_predict(struct mekf *f, const float gyro[3], float dt)
{
	float t[3], dq[4], q[4], s[3][3];
	float F[6][6] = {{0}}, tmp[6][6];

	for (int i = 0; i < 3; i++) {
		t[i] = (gyro[i] - f->b[i]) * dt;
	}
	float t2 = t[0] * t[0] + t[1] * t[1] + t[2] * t[2];
	float h = 0.5f * (1.0f - t2 / 24.0f); /* sin(|t|/2)/|t|, 2nd order */

	dq[0] = 1.0f - t2 / 8.0f;
	dq[1] = t[0] * h;
	dq[2] = t[1] * h;
	dq[3] = t[2] * h;
	qmul(f->q, dq, q);
	qnormalize(q);
	memcpy(f->q, q, sizeof(q));

	skew(t, s);
	for (int i = 0; i < 6; i++) {
		F[i][i] = 1.0f;
	}
	for (int i = 0; i < 3; i++) {
		for (int j = 0; j < 3; j++) {
			F[i][j] -= s[i][j];
		}
		F[i][3 + i] = -dt;
	}
	mat6_mul(F, f->P, tmp, false);
	mat6_mul(tmp, F, f->P, true);

	float qa = MEKF_GYRO_NOISE * MEKF_GYRO_NOISE * dt;
	float qb = MEKF_BIAS_WALK * MEKF_BIAS_WALK * dt;

	for (int i = 0; i < 3; i++) {
		f->P[i][i] += qa;
		if (f->P[3 + i][3 + i] < MEKF_BIAS_VAR_MAX) {
			f->P[3 + i][3 + i] += qb;
		}
	}
}

/* Kalman update with 3 measurements: H (3x6), noise variance r on each; Joseph form. */
static void update(struct mekf *f, const float H[3][6], const float y[3], float r)
{
	float PHt[6][3], S[3][3], Si[3][3], K[6][3], dx[6], A[6][6], tmp[6][6], P[6][6];

	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 3; j++) {
			float s = 0.0f;

			for (int k = 0; k < 6; k++) {
				s += f->P[i][k] * H[j][k];
			}
			PHt[i][j] = s;
		}
	}
	for (int i = 0; i < 3; i++) {
		for (int j = 0; j < 3; j++) {
			float s = 0.0f;

			for (int k = 0; k < 6; k++) {
				s += H[i][k] * PHt[k][j];
			}
			S[i][j] = s;
		}
		S[i][i] += r;
	}
	inv3(S, Si);
	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 3; j++) {
			K[i][j] = PHt[i][0] * Si[0][j] + PHt[i][1] * Si[1][j] + PHt[i][2] * Si[2][j];
		}
		dx[i] = K[i][0] * y[0] + K[i][1] * y[1] + K[i][2] * y[2];
	}
	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 6; j++) {
			A[i][j] = (i == j ? 1.0f : 0.0f) -
				  (K[i][0] * H[0][j] + K[i][1] * H[1][j] + K[i][2] * H[2][j]);
		}
	}
	mat6_mul(A, f->P, tmp, false);
	mat6_mul(tmp, A, P, true);
	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 6; j++) {
			P[i][j] += (K[i][0] * K[j][0] + K[i][1] * K[j][1] + K[i][2] * K[j][2]) * r;
		}
	}
	for (int i = 0; i < 6; i++) {
		for (int j = 0; j < 6; j++) {
			f->P[i][j] = (P[i][j] + P[j][i]) * 0.5f;
		}
	}

	float dq[4] = {1.0f, dx[0] * 0.5f, dx[1] * 0.5f, dx[2] * 0.5f}, q[4];

	qmul(f->q, dq, q);
	qnormalize(q);
	memcpy(f->q, q, sizeof(q));
	for (int i = 0; i < 3; i++) {
		f->b[i] = f->b[i] + dx[3 + i];
	}
}

void mekf_update_accel(struct mekf *f, const float up_meas[3])
{
	float u[3], s[3][3], H[3][6] = {{0}}, y[3];

	mekf_up(f, u);
	skew(u, s);
	for (int i = 0; i < 3; i++) {
		for (int j = 0; j < 3; j++) {
			H[i][j] = s[i][j];
		}
		y[i] = up_meas[i] - u[i];
	}
	update(f, H, y, MEKF_ACC_SIGMA * MEKF_ACC_SIGMA);
}

bool mekf_zaru(struct mekf *f, const float gyro_mean[3], float gyro_std)
{
	float y[3], H[3][6] = {{0}};

	for (int i = 0; i < 3; i++) {
		y[i] = gyro_mean[i] - f->b[i];
		H[i][3 + i] = 1.0f;
	}
	if (sqrtf(y[0] * y[0] + y[1] * y[1] + y[2] * y[2]) > MEKF_ZARU_GATE) {
		return false;
	}
	update(f, H, y,
	       MEKF_ZARU_SIGMA0 * MEKF_ZARU_SIGMA0 +
		       gyro_std * gyro_std / (3.0f * MEKF_ZARU_NEFF));
	return true;
}

bool accel_gate(float acc_norm, float g_ref, float yaw_rate)
{
	return fabsf(acc_norm - g_ref) < MEKF_ACC_GATE && fabsf(yaw_rate) < MEKF_GYRO_GATE;
}

void nav_init(struct nav *n, float dt)
{
	memset(n, 0, sizeof(*n));
	n->gate = true;
	n->zaru = true;
	n->dt = dt;
	n->g_ref = 1.0f;
}

void nav_reset_heading(struct nav *n)
{
	n->blk_psi = n->blk_psi - n->psi; /* keeps this block's yaw rate right */
	n->psi = 0.0f;
	n->hist_n = 0;
	n->hist_head = 0;
	n->refractory = 0;
}

static int turn(struct nav *n)
{
	if (n->refractory > 0) {
		if (--n->refractory > 0) {
			return 0;
		}
		n->hist_n = 0; /* re-arm: the window restarts here */
		n->hist_head = 0;
	}
	n->hist[n->hist_head] = n->psi;
	n->hist_head = (n->hist_head + 1) % TURN_WINDOW;
	if (n->hist_n < TURN_WINDOW) {
		n->hist_n++;
	}
	float lo = n->psi, hi = n->psi;

	for (int i = 0; i < n->hist_n; i++) {
		lo = fminf(lo, n->hist[i]);
		hi = fmaxf(hi, n->hist[i]);
	}
	int event = n->psi - lo >= TURN_ANGLE ? 1 : hi - n->psi >= TURN_ANGLE ? -1 : 0;

	if (event) {
		n->refractory = TURN_REFRACTORY;
	}
	return event;
}

int nav_sample(struct nav *n, const float acc[3], const float gyr[3])
{
	float u[3], w[3];

	if (!n->locked) {
		return 0;
	}
	mekf_predict(&n->kf, gyr, n->dt);
	mekf_up(&n->kf, u);
	for (int i = 0; i < 3; i++) {
		w[i] = gyr[i] - n->kf.b[i];
	}
	n->psi = n->psi + (u[0] * w[0] + u[1] * w[1] + u[2] * w[2]) * n->dt;
	for (int i = 0; i < 3; i++) {
		n->blk_a[i] = n->blk_a[i] + acc[i];
	}
	if (++n->blk_n < MEKF_BLOCK) {
		return 0;
	}
	float a[3];

	for (int i = 0; i < 3; i++) {
		a[i] = n->blk_a[i] / (float)MEKF_BLOCK;
		n->blk_a[i] = 0.0f;
	}
	float yaw_rate = (n->psi - n->blk_psi) / ((float)MEKF_BLOCK * n->dt);

	n->blk_psi = n->psi;
	n->blk_n = 0;
	float norm = sqrtf(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);

	if (!n->gate || accel_gate(norm, n->g_ref, yaw_rate)) {
		for (int i = 0; i < 3; i++) {
			a[i] = a[i] / norm;
		}
		mekf_update_accel(&n->kf, a);
		n->n_updates++;
	} else {
		n->n_gated++;
	}
	return turn(n);
}

void nav_hop(struct nav *n, bool stopped, const float gyro_mean[3], float gyro_std,
	     const float acc_mean[3])
{
	if (!n->locked) {
		if (stopped) {
			float norm = sqrtf(acc_mean[0] * acc_mean[0] + acc_mean[1] * acc_mean[1] +
					   acc_mean[2] * acc_mean[2]);
			float up[3] = {acc_mean[0] / norm, acc_mean[1] / norm, acc_mean[2] / norm};

			mekf_init(&n->kf, up, gyro_mean);
			n->g_ref = norm;
			n->locked = true;
		}
		return;
	}
	n->stop_run = stopped ? n->stop_run + 1 : 0;
	if (n->zaru && n->stop_run >= 3 && n->have_prev) {
		if (mekf_zaru(&n->kf, n->prev_mean, n->prev_std)) {
			n->n_zaru++;
		} else {
			n->n_zaru_rejected++;
		}
	}
	memcpy(n->prev_mean, gyro_mean, sizeof(n->prev_mean));
	n->prev_std = gyro_std;
	n->have_prev = true;
}
