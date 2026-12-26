/*
 * Per-sample step, in the same order as ml/monitor.py: features (a window
 * may end here), nav_sample (predict, heading, block update, turn), then for
 * a window: nav_hop (lock / ZARU) and the shown class (held while stopped,
 * changed after MONITOR_CLASS_CONFIRM agreeing windows).
 */
#include "monitor.h"

int monitor_init(struct monitor *m, float dt)
{
	nav_init(&m->nav, dt);
	m->shown = -1;
	m->cand = -1;
	m->cand_n = 0;
	return features_init(&m->ft);
}

void monitor_step(struct monitor *m, const float acc[3], const float gyr[3],
		  struct monitor_out *out)
{
	out->flags = features_push(&m->ft, acc, gyr, &out->w);
	out->turn = nav_sample(&m->nav, acc, gyr);
	if (!(out->flags & FEAT_WINDOW)) {
		return;
	}
	const struct feat_window *w = &out->w;

	nav_hop(&m->nav, w->stopped, w->gyro_mean, w->gyro_std, w->acc_mean);
	if (!w->stopped) {
		m->cand_n = w->cls == m->cand ? m->cand_n + 1 : 1;
		m->cand = w->cls;
		if (m->cand_n >= MONITOR_CLASS_CONFIRM) {
			m->shown = w->cls;
		}
	}
}
