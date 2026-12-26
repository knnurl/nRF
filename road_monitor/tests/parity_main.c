/*
 * Host build of the firmware's processing (src/monitor.c, mekf.c, features.c
 * with CMSIS-DSP) for ml/test_parity.py.
 *
 *   parity <in.bin> <out prefix>
 * in.bin: int32 n, float dt, int32 n_resets, int32 resets[n_resets], int32 raw[n][6]
 * writes <prefix>samples.bin  n x {locked, psi, q0..q3, b0..b2} float32
 *        <prefix>windows.bin  per window {x0..x5, rms, crest, gyro_std, stopped, cls, shown}
 *        <prefix>events.txt   "turn <sample> <dir>" and "pothole <sample>" lines
 */
#include <stdio.h>
#include <stdlib.h>

#include "monitor.h"

static struct monitor m;

static void read_all(FILE *f, void *p, size_t size, size_t n)
{
	if (fread(p, size, n, f) != n) {
		fprintf(stderr, "short input\n");
		exit(1);
	}
}

static FILE *open_out(const char *prefix, const char *name, const char *mode)
{
	char path[1024];

	snprintf(path, sizeof(path), "%s%s", prefix, name);
	FILE *f = fopen(path, mode);

	if (!f) {
		perror(path);
		exit(1);
	}
	return f;
}

int main(int argc, char **argv)
{
	if (argc != 3) {
		fprintf(stderr, "usage: parity <in.bin> <out prefix>\n");
		return 2;
	}
	FILE *in = fopen(argv[1], "rb");

	if (!in) {
		perror(argv[1]);
		return 1;
	}
	int32_t n, n_resets;
	float dt;

	read_all(in, &n, sizeof(n), 1);
	read_all(in, &dt, sizeof(dt), 1);
	read_all(in, &n_resets, sizeof(n_resets), 1);
	int32_t *resets = calloc(n_resets + 1, sizeof(int32_t));
	int32_t(*raw)[6] = malloc(sizeof(*raw) * n);

	read_all(in, resets, sizeof(int32_t), n_resets);
	read_all(in, raw, sizeof(*raw), n);
	fclose(in);

	FILE *fs = open_out(argv[2], "samples.bin", "wb");
	FILE *fw = open_out(argv[2], "windows.bin", "wb");
	FILE *fe = open_out(argv[2], "events.txt", "w");

	if (monitor_init(&m, dt) != 0) {
		fprintf(stderr, "FFT init failed\n");
		return 1;
	}
	int next_reset = 0;

	for (int32_t i = 0; i < n; i++) {
		struct monitor_out out;
		float acc[3], gyr[3];

		if (next_reset < n_resets && resets[next_reset] == i) {
			nav_reset_heading(&m.nav);
			next_reset++;
		}
		monitor_units(raw[i], acc, gyr);
		monitor_step(&m, acc, gyr, &out);

		const struct nav *nv = &m.nav;
		float s[9] = {nv->locked ? 1.0f : 0.0f, nv->psi,    nv->kf.q[0], nv->kf.q[1], nv->kf.q[2],
			      nv->kf.q[3],		 nv->kf.b[0], nv->kf.b[1], nv->kf.b[2]};

		fwrite(s, sizeof(s), 1, fs);
		if (out.turn) {
			fprintf(fe, "turn %d %d\n", i, out.turn);
		}
		if (out.flags & FEAT_POTHOLE) {
			fprintf(fe, "pothole %d\n", i);
		}
		if (out.flags & FEAT_WINDOW) {
			const struct feat_window *w = &out.w;
			float r[12] = {w->x[0],	 w->x[1],      w->x[2],	     w->x[3],
				       w->x[4],	 w->x[5],      w->rms,	     w->crest,
				       w->gyro_std, (float)w->stopped, (float)w->cls, (float)m.shown};

			fwrite(r, sizeof(r), 1, fw);
		}
	}
	fclose(fs);
	fclose(fw);
	fclose(fe);
	printf("%d samples, locked %d, updates %u, gated %u, zaru %u/%u\n", n, m.nav.locked,
	       m.nav.n_updates, m.nav.n_gated, m.nav.n_zaru, m.nav.n_zaru_rejected);
	return 0;
}
