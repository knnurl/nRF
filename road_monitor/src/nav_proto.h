/*
 * Receiver for protocol v1, directions from the phone app (spec section 10).
 * Plain C with no Zephyr calls: tests/nav_test.c checks it on the PC.
 *
 * One GATT write is one message (little-endian):
 *   0x01 distance  01, then 1-16 B of ASCII ("120 m")
 *   0x02 image     02, slot, id, w, h, offset (u16), then 8-bit alpha pixels row by row
 *   0x03 end       03: navigation ended
 *   0x04 hazard    04, metres (u16) to a known pothole ahead; 0xFFFF = none any more.
 *                  Independent of navigation: works with or without a route.
 * Offset 0 starts an image. Each later chunk must continue it exactly (same slot, id,
 * w, h; offset = bytes so far), or the image is dropped until the next offset 0. A
 * finished image waits in its slot until the display takes it; until then the display
 * keeps the previous one. An image whose id is already on the display is ignored.
 */
#ifndef NAV_PROTO_H
#define NAV_PROTO_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

enum { NAV_ARROW, NAV_TEXT, NAV_SLOTS };

#define NAV_ARROW_MAX 80   /* arrow: w, h <= 80 */
#define NAV_TEXT_MAX_W 144 /* instruction text: w <= 144, h <= 32 */
#define NAV_TEXT_MAX_H 32
#define NAV_DIST_MAX 16    /* distance text, bytes */
#define NAV_TIMEOUT_MS 15000 /* back to the heading view after this long without a message */
#define NAV_HAZARD_MS 4000   /* a hazard warning ends this long after the last 0x04 */
#define NAV_HAZARD_NONE 0xFFFF

struct nav_slot {
	uint8_t max_w, max_h;
	uint8_t *px;      /* max_w * max_h bytes: the image being assembled, or finished */
	uint8_t id, w, h; /* of that image */
	uint16_t have;    /* bytes in so far; 0 = waiting for an offset-0 chunk */
	bool done;        /* finished, not yet taken by the display */
	bool shown;       /* shown_id is on the display */
	uint8_t shown_id;
	bool skip;        /* ignoring the chunks of skip_id: a resend of an image already here */
	uint8_t skip_id;
};

struct nav_rx {
	struct nav_slot slot[NAV_SLOTS];
	char dist[NAV_DIST_MAX + 1];
	bool on;          /* navigating: a good message within NAV_TIMEOUT_MS, no end since */
	bool ended;       /* the last good message was 0x03 (the app ended the route), not a timeout */
	uint32_t last_ms; /* time of the last good navigation message */
	bool hazard;      /* warning active, until NAV_HAZARD_MS after hazard_ms */
	uint16_t hazard_m;
	uint32_t hazard_ms;
	uint32_t msgs;    /* good messages */
	uint32_t bad;     /* malformed or out-of-order messages */
	uint32_t images;  /* images finished */
};

/* Staging buffers: NAV_ARROW_MAX^2 and NAV_TEXT_MAX_W * NAV_TEXT_MAX_H bytes */
#define NAV_RX_INIT(arrow_buf, text_buf)                                                      \
	{                                                                                     \
		.slot = {                                                                     \
			{.max_w = NAV_ARROW_MAX, .max_h = NAV_ARROW_MAX, .px = (arrow_buf)},  \
			{.max_w = NAV_TEXT_MAX_W, .max_h = NAV_TEXT_MAX_H, .px = (text_buf)}, \
		},                                                                            \
	}

/* Apply one message received at now_ms. Returns 0 if it was used (or ignored as a
 * resend), -1 if it was malformed or out of order (counted in bad).
 */
int nav_rx_msg(struct nav_rx *rx, const uint8_t *m, size_t len, uint32_t now_ms);

/* True while navigating. Ends navigation after NAV_TIMEOUT_MS without a message. */
bool nav_rx_active(struct nav_rx *rx, uint32_t now_ms);

/* If slot has a finished image, copy it to px (at least max_w * max_h bytes), mark it
 * shown and return true.
 */
bool nav_rx_take(struct nav_rx *rx, int slot, uint8_t *px, uint8_t *w, uint8_t *h);

/* Metres in a distance text as Maps writes it ("120 m", "1.2 km", "1,2 km", "0.3 mi",
 * "500 ft", "50 yd"), or -1 if it isn't one.
 */
int32_t nav_distance_m(const char *s);

/* Metres to the known pothole ahead, or -1 without a current warning. */
int32_t nav_rx_hazard(struct nav_rx *rx, uint32_t now_ms);

/*
 * Road messages, board -> app (notifications, spec section 11), little-endian:
 *   0x81 state  81, flags, class (0xFF none), potholes since power-on (u16)
 *   0x82 hit    82, kind, seq (u16), age ms (u32), peak in 0.01 g (u16)
 * age: how long ago it happened, so the app can place it on its GPS track even when the
 * message waited for a connection. seq counts every hit: a gap means one was lost.
 */
#define ROAD_REAL_MODEL 0x01 /* class is a road class; without it, a desk stand-in state */
#define ROAD_STOPPED 0x02
#define ROAD_LOCKED 0x04     /* heading filter running: the wheelie check works */
#define ROAD_STATE_LEN 5
#define ROAD_HIT_LEN 10

enum road_hit_kind {
	ROAD_POTHOLE, /* detected */
	ROAD_BUTTON,  /* the rider pressed button B, 0.5-1.5 s after the impact */
	ROAD_LANDING, /* detected, but it looks like a wheelie landing */
};

struct road_hit {
	uint8_t kind;
	uint16_t seq;
	uint32_t t_ms;   /* uptime of the hit */
	uint16_t peak_cg;
};

void road_state_msg(uint8_t out[ROAD_STATE_LEN], uint8_t flags, int cls, uint32_t potholes);
void road_hit_msg(uint8_t out[ROAD_HIT_LEN], const struct road_hit *h, uint32_t now_ms);

#endif /* NAV_PROTO_H */
