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
	char dist[NAV_DIST_MAX + 1];   /* distance to the next turn, as the app sent it */
	uint32_t msgs, bad, images;    /* counters for the status line */
};

/* Current state; also ends navigation after NAV_TIMEOUT_MS without a message. */
void nav_get(struct nav_status_view *v);

/* Copy a newly finished image of slot (NAV_ARROW, NAV_TEXT) into px, if there is one. */
bool nav_take(int slot, uint8_t *px, uint8_t *w, uint8_t *h);

#endif /* NAV_H */
