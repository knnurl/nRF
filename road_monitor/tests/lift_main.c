/*
 * Host build for ml/test_lift.py: the firmware's per-sample order (main.c proc_thread) on
 * raw stream integers.
 *
 *   lift <in.bin>     in.bin: int32 n, float dt, int32 raw[n][6]
 * prints "pothole <sample>" or "landing <sample>" per hit, and "state <sample> <0-3>" when
 * the stand-in state changes.
 */
#include <stdio.h>
#include <stdlib.h>

#include "gesture.h"
#include "lift.h"
#include "monitor.h"

int main(int argc, char **argv)
{
	static struct monitor m;
	static struct lift l;
	static struct gesture g;
	FILE *f = argc == 2 ? fopen(argv[1], "rb") : NULL;
	int32_t n, raw[6], state = -1;
	float dt;

	if (!f || fread(&n, 4, 1, f) != 1 || fread(&dt, 4, 1, f) != 1 || monitor_init(&m, dt) != 0) {
		return 1;
	}
	gesture_init(&g);
	for (int32_t i = 0; i < n; i++) {
		struct monitor_out out;
		float acc[3], gyr[3];

		if (fread(raw, 4, 6, f) != 6) {
			return 1;
		}
		monitor_units(raw, acc, gyr);
		monitor_step(&m, acc, gyr, &out);
		if (out.flags & FEAT_POTHOLE) {
			printf("%s %d\n", lift_landing(&l, &m.nav) ? "landing" : "pothole", (int)i);
		}
		lift_push(&l, &m.nav, gyr);
		int s = gesture_push(&g, acc, gyr);

		if (s != state) {
			state = s;
			printf("state %d %d\n", (int)i, s);
		}
	}
	return 0;
}