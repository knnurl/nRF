/*
 * Stand-in for the road classifier until it is trained on real rides: imu_ml's gesture
 * model (circle, handheld, shake, still), so the display, the stream and the phone link
 * can be tried on the desk. Not a road condition: never report these as one. Unused once
 * src/model.h has a real model (features_have_model()).
 */
#ifndef GESTURE_H
#define GESTURE_H

#define GESTURE_COUNT 4  /* gesture_model.h order: circle, handheld, shake, still */
#define GESTURE_WINDOW 100

struct gesture {
	float win[GESTURE_WINDOW][2]; /* |a| m/s^2, |g| rad/s; ring buffer */
	int skip, head, filled, since;
	int cand, shown;              /* shown changes after 2 agreeing windows */
};

void gesture_init(struct gesture *g);
/* One 208 Hz sample (g, rad/s). Returns the state to show, -1 until the first one. */
int gesture_push(struct gesture *g, const float acc[3], const float gyr[3]);
const char *gesture_name(int state);

#endif