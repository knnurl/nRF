/*
 * Nav GATT service: directions from the phone app (spec section 10). Writes arrive in
 * the Bluetooth RX thread; main() reads them with these calls.
 */
#ifndef NAV_H
#define NAV_H

#include <stdbool.h>
#include <stdint.h>

#include "nav_proto.h"

struct nav_status_view {
	bool on;                       /* navigating */
	bool ended;                    /* off because the app ended the route (not a timeout) */
	char dist[NAV_DIST_MAX + 1];   /* distance to the next turn, as the app sent it */
	int32_t hazard_m;              /* metres to a known pothole ahead, -1 none */
	uint32_t msgs, bad, images;    /* counters for the status line */
};

/* Current state; also ends navigation after NAV_TIMEOUT_MS without a message. */
void nav_get(struct nav_status_view *v);

/* Copy a newly finished image of slot (NAV_ARROW, NAV_TEXT) into px, if there is one. */
bool nav_take(int slot, uint8_t *px, uint8_t *w, uint8_t *h);

/* Queue a hit for the app, from any thread. Kept until the app listens; when the queue is
 * full the oldest is dropped.
 */
void road_hit(uint8_t kind, uint32_t t_ms, float peak_g);

/* Send waiting hits, and the state when it changes and every 10 s. Call often, from main(). */
void road_poll(uint8_t flags, int cls, uint32_t potholes);

/* The app has turned road notifications on */
bool road_listening(void);

#endif /* NAV_H */
