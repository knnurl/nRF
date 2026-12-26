/*
 * Host test of the protocol v1 receiver (src/nav_proto.c), spec section 10 step 6b:
 * chunks in order, out of order, missing, repeated, oversize; resends; end; timeout.
 *
 *   clang -std=c11 -Wall -Wextra -Werror -Isrc tests/nav_test.c src/nav_proto.c -o nav_test.exe
 *   nav_test.exe
 */
#include <stdio.h>
#include <string.h>

#include "nav_proto.h"

static int failures;

#define CHECK(cond)                                                                       \
	do {                                                                              \
		if (!(cond)) {                                                            \
			printf("FAIL line %d: %s\n", __LINE__, #cond);                    \
			failures++;                                                       \
		}                                                                         \
	} while (0)

static uint8_t arrow_stage[NAV_ARROW_MAX * NAV_ARROW_MAX];
static uint8_t text_stage[NAV_TEXT_MAX_W * NAV_TEXT_MAX_H];
static struct nav_rx rx;
static uint8_t shown[NAV_ARROW_MAX * NAV_ARROW_MAX]; /* what the display took */
static uint32_t now = 1000;

static void reset(void)
{
	struct nav_rx fresh = NAV_RX_INIT(arrow_stage, text_stage);

	rx = fresh;
	now = 1000;
}

static int send(const uint8_t *m, size_t len)
{
	return nav_rx_msg(&rx, m, len, now);
}

/* Chunks as the app builds them (NavProtocol.encodeImageChunks): at most mtu - 3 bytes. */
static int chunks(uint8_t slot, uint8_t id, uint8_t w, uint8_t h, const uint8_t *px, int mtu,
		  uint8_t out[][244], size_t *lens)
{
	int per = mtu - 3 - 7, n = 0;

	for (int off = 0; off < w * h; off += per, n++) {
		int k = (w * h - off < per) ? w * h - off : per;
		uint8_t hdr[7] = {0x02, slot, id, w, h, (uint8_t)off, (uint8_t)(off >> 8)};

		memcpy(out[n], hdr, 7);
		memcpy(out[n] + 7, px + off, k);
		lens[n] = 7 + k;
	}
	return n;
}

static uint8_t buf[600][244];
static size_t lens[600];

static void pattern(uint8_t *px, int size, int seed)
{
	for (int i = 0; i < size; i++) {
		px[i] = (uint8_t)(i * 7 + seed);
	}
}

/* Sends a whole image; returns the number of chunks */
static int send_image(uint8_t slot, uint8_t id, uint8_t w, uint8_t h, const uint8_t *px, int mtu)
{
	int n = chunks(slot, id, w, h, px, mtu, buf, lens);

	for (int i = 0; i < n; i++) {
		send(buf[i], lens[i]);
	}
	return n;
}

static bool take(int slot, const uint8_t *expect, uint8_t ew, uint8_t eh)
{
	uint8_t w = 0, h = 0;

	if (!nav_rx_take(&rx, slot, shown, &w, &h)) {
		return false;
	}
	return w == ew && h == eh && memcmp(shown, expect, (size_t)w * h) == 0;
}

int main(void)
{
	static uint8_t a1[6400], a2[6400], t1[4608];
	uint8_t w, h;

	pattern(a1, sizeof(a1), 1);
	pattern(a2, sizeof(a2), 2);
	pattern(t1, sizeof(t1), 3);

	/* In order, MTU 247 and 23, both slots */
	reset();
	CHECK(!nav_rx_active(&rx, now));
	CHECK(send_image(NAV_ARROW, 1, 80, 80, a1, 247) == 28);
	CHECK(rx.images == 1 && rx.bad == 0 && rx.msgs == 28);
	CHECK(nav_rx_active(&rx, now));
	CHECK(take(NAV_ARROW, a1, 80, 80));
	CHECK(!nav_rx_take(&rx, NAV_ARROW, shown, &w, &h)); /* taken once */
	CHECK(send_image(NAV_TEXT, 1, 144, 32, t1, 23) == 355);
	CHECK(rx.images == 2 && rx.bad == 0);
	CHECK(take(NAV_TEXT, t1, 144, 32));

	/* Smaller than the slot (the spec allows w, h up to the maximum) */
	reset();
	send_image(NAV_ARROW, 9, 40, 30, a2, 185);
	CHECK(take(NAV_ARROW, a2, 40, 30));

	/* A resend of the image on the display is ignored: no redraw, not bad */
	reset();
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(take(NAV_ARROW, a1, 80, 80));
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(rx.bad == 0 && rx.images == 1);
	CHECK(!nav_rx_take(&rx, NAV_ARROW, shown, &w, &h));

	/* ... and so is a resend of a finished image the display hasn't taken yet */
	reset();
	send_image(NAV_ARROW, 4, 80, 80, a1, 247);
	send_image(NAV_ARROW, 4, 80, 80, a1, 247);
	CHECK(rx.bad == 0 && rx.images == 1);
	CHECK(take(NAV_ARROW, a1, 80, 80));

	/* Missing chunk: the image is dropped, the display keeps the old one */
	reset();
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(take(NAV_ARROW, a1, 80, 80));
	int n = chunks(NAV_ARROW, 2, 80, 80, a2, 247, buf, lens);

	for (int i = 0; i < n; i++) {
		if (i != 5) {
			send(buf[i], lens[i]);
		}
	}
	CHECK(rx.bad == (uint32_t)(n - 6)); /* every chunk after the gap */
	CHECK(!nav_rx_take(&rx, NAV_ARROW, shown, &w, &h));
	send_image(NAV_ARROW, 2, 80, 80, a2, 247); /* the app's 30 s resend fixes it */
	CHECK(take(NAV_ARROW, a2, 80, 80));

	/* Out of order and repeated chunks drop the image too */
	reset();
	n = chunks(NAV_ARROW, 3, 80, 80, a1, 247, buf, lens);
	send(buf[0], lens[0]);
	send(buf[2], lens[2]);
	CHECK(rx.bad == 1);
	for (int i = 1; i < n; i++) {
		send(buf[i], lens[i]);
	}
	CHECK(!nav_rx_take(&rx, NAV_ARROW, shown, &w, &h));
	reset();
	send(buf[0], lens[0]);
	send(buf[1], lens[1]);
	CHECK(send(buf[1], lens[1]) == -1);
	CHECK(!nav_rx_take(&rx, NAV_ARROW, shown, &w, &h));

	/* A chunk that changes w, h or id mid-image drops it */
	reset();
	n = chunks(NAV_ARROW, 3, 80, 80, a1, 247, buf, lens);
	send(buf[0], lens[0]);
	buf[1][2] = 4;
	CHECK(send(buf[1], lens[1]) == -1);

	/* Oversize and malformed */
	reset();
	uint8_t big_arrow[] = {0x02, NAV_ARROW, 1, 81, 80, 0, 0, 255};
	uint8_t big_text[] = {0x02, NAV_TEXT, 1, 144, 33, 0, 0, 255};
	uint8_t wide_text[] = {0x02, NAV_TEXT, 1, 145, 32, 0, 0, 255};
	uint8_t bad_slot[] = {0x02, 2, 1, 10, 10, 0, 0, 255};
	uint8_t zero_w[] = {0x02, NAV_ARROW, 1, 0, 10, 0, 0, 255};
	uint8_t past_end[] = {0x02, NAV_ARROW, 1, 2, 2, 3, 0, 255, 255}; /* offset 3 + 2 > 4 */
	uint8_t no_pixels[] = {0x02, NAV_ARROW, 1, 2, 2, 0, 0};
	uint8_t empty[] = {0};
	uint8_t unknown[] = {0x04, 1};
	uint8_t long_end[] = {0x03, 0};

	CHECK(send(big_arrow, sizeof(big_arrow)) == -1);
	CHECK(send(big_text, sizeof(big_text)) == -1);
	CHECK(send(wide_text, sizeof(wide_text)) == -1);
	CHECK(send(bad_slot, sizeof(bad_slot)) == -1);
	CHECK(send(zero_w, sizeof(zero_w)) == -1);
	CHECK(send(past_end, sizeof(past_end)) == -1);
	CHECK(send(no_pixels, sizeof(no_pixels)) == -1);
	CHECK(send(empty, 0) == -1);
	CHECK(send(unknown, sizeof(unknown)) == -1);
	CHECK(send(long_end, sizeof(long_end)) == -1);
	CHECK(rx.bad == 10 && rx.msgs == 0 && !nav_rx_active(&rx, now));

	/* Distance: ASCII as sent, others '?', 1-16 bytes */
	reset();
	uint8_t d1[] = {0x01, '1', '2', '0', ' ', 'm'};
	uint8_t d2[] = {0x01, '1', ',', '2', ' ', 'k', 'm', 0xC5};
	uint8_t d_long[18] = {0x01};
	uint8_t d_16[17] = {0x01};

	memset(d_long + 1, 'x', 17);
	memset(d_16 + 1, 'y', 16);
	CHECK(send(d1, sizeof(d1)) == 0 && strcmp(rx.dist, "120 m") == 0);
	CHECK(nav_rx_active(&rx, now));
	CHECK(send(d2, sizeof(d2)) == 0 && strcmp(rx.dist, "1,2 km?") == 0);
	CHECK(send(d_long, sizeof(d_long)) == -1 && strcmp(rx.dist, "1,2 km?") == 0);
	CHECK(send(d_16, sizeof(d_16)) == 0 && strlen(rx.dist) == 16);
	CHECK(send(d1, 1) == -1);

	/* Distance messages between an image's chunks don't disturb it */
	reset();
	n = chunks(NAV_ARROW, 7, 80, 80, a1, 247, buf, lens);
	for (int i = 0; i < n; i++) {
		send(buf[i], lens[i]);
		send(d1, sizeof(d1));
	}
	CHECK(take(NAV_ARROW, a1, 80, 80));

	/* Both slots interleaved chunk by chunk */
	reset();
	static uint8_t b2[600][244];
	static size_t l2[600];
	int na = chunks(NAV_ARROW, 1, 80, 80, a1, 247, buf, lens);
	int nt = chunks(NAV_TEXT, 1, 144, 32, t1, 247, b2, l2);

	for (int i = 0; i < na || i < nt; i++) {
		if (i < na) {
			send(buf[i], lens[i]);
		}
		if (i < nt) {
			send(b2[i], l2[i]);
		}
	}
	CHECK(take(NAV_ARROW, a1, 80, 80) && take(NAV_TEXT, t1, 144, 32));

	/* A newer image replaces a finished one the display hasn't taken yet */
	reset();
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	send_image(NAV_ARROW, 2, 80, 80, a2, 247);
	CHECK(take(NAV_ARROW, a2, 80, 80));

	/* End: back to the heading view; the same ids show again on the next route */
	reset();
	send(d1, sizeof(d1));
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(take(NAV_ARROW, a1, 80, 80));
	uint8_t end[] = {0x03};

	CHECK(send(end, 1) == 0);
	CHECK(!nav_rx_active(&rx, now) && rx.dist[0] == '\0');
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(nav_rx_active(&rx, now));
	CHECK(take(NAV_ARROW, a1, 80, 80));

	/* End while an image is half in: it's dropped */
	reset();
	n = chunks(NAV_ARROW, 1, 80, 80, a1, 247, buf, lens);
	send(buf[0], lens[0]);
	send(end, 1);
	CHECK(send(buf[1], lens[1]) == -1);

	/* Timeout: 15 s without a message ends navigation, the counter wraps safely */
	reset();
	now = 0xFFFFF000u;
	send(d1, sizeof(d1));
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(take(NAV_ARROW, a1, 80, 80));
	CHECK(nav_rx_active(&rx, now + NAV_TIMEOUT_MS - 1));
	CHECK(!nav_rx_active(&rx, now + NAV_TIMEOUT_MS));
	CHECK(rx.dist[0] == '\0');
	now += NAV_TIMEOUT_MS + 5;
	send_image(NAV_ARROW, 1, 80, 80, a1, 247);
	CHECK(take(NAV_ARROW, a1, 80, 80));

	/* ended: set by 0x03 (the app ended the route), not by a timeout; cleared by traffic */
	reset();
	send(d1, sizeof(d1));
	CHECK(!rx.ended);
	send(end, 1);
	CHECK(rx.ended && !nav_rx_active(&rx, now));
	send(d1, sizeof(d1));
	CHECK(!rx.ended);
	CHECK(!nav_rx_active(&rx, now + NAV_TIMEOUT_MS) && !rx.ended);

	/* Hazard: on its own, with a timeout, without starting, extending or ending navigation */
	reset();
	uint8_t hz[] = {0x04, 0x2C, 0x01}, hz_none[] = {0x04, 0xFF, 0xFF}, hz_short[] = {0x04, 5};

	CHECK(nav_rx_hazard(&rx, now) == -1);
	CHECK(send(hz, 3) == 0 && nav_rx_hazard(&rx, now) == 300 && !nav_rx_active(&rx, now));
	CHECK(nav_rx_hazard(&rx, now + NAV_HAZARD_MS - 1) == 300);
	CHECK(nav_rx_hazard(&rx, now + NAV_HAZARD_MS) == -1);
	CHECK(send(hz, 3) == 0 && send(hz_none, 3) == 0 && nav_rx_hazard(&rx, now) == -1);
	CHECK(send(hz_short, 2) == -1 && rx.bad == 1);
	send(d1, sizeof(d1));
	now += NAV_TIMEOUT_MS - 1;
	send(hz, 3);
	CHECK(nav_rx_active(&rx, now) && !nav_rx_active(&rx, now + 1));
	CHECK(nav_rx_hazard(&rx, now + 1) == 300); /* a link timeout of the route leaves it */

	/* Road messages, byte for byte */
	uint8_t st[ROAD_STATE_LEN], ht[ROAD_HIT_LEN];
	const struct road_hit hit = {ROAD_LANDING, 0x0102, 0xFFFFFF00u, 345};
	const uint8_t want_st[] = {0x81, 0x05, 2, 0x34, 0x12};
	const uint8_t want_ht[] = {0x82, 2, 0x02, 0x01, 0x00, 0x03, 0x02, 0x00, 0x59, 0x01};

	road_state_msg(st, ROAD_REAL_MODEL | ROAD_LOCKED, 2, 0x1234);
	CHECK(memcmp(st, want_st, sizeof(st)) == 0);
	road_state_msg(st, 0, -1, 0);
	CHECK(st[2] == 0xFF);
	road_hit_msg(ht, &hit, 0x00020200u); /* age 0x20300 ms, across the clock's wrap */
	CHECK(memcmp(ht, want_ht, sizeof(ht)) == 0);

	/* Distance text to metres, as Maps writes it (the app turns U+00A0 into a space) */
	CHECK(nav_distance_m("120 m") == 120);
	CHECK(nav_distance_m("0 m") == 0);
	CHECK(nav_distance_m("1.2 km") == 1200);
	CHECK(nav_distance_m("1,2 km") == 1200);
	CHECK(nav_distance_m("15 km") == 15000);
	CHECK(nav_distance_m("0.3 mi") == 482);
	CHECK(nav_distance_m("500 ft") == 152);
	CHECK(nav_distance_m("50 yd") == 45);
	CHECK(nav_distance_m("120m") == 120);
	CHECK(nav_distance_m("") == -1);
	CHECK(nav_distance_m("m") == -1);
	CHECK(nav_distance_m("120 furlongs") == -1);
	CHECK(nav_distance_m("Starting navigat") == -1);
	CHECK(nav_distance_m("99999999999 m") == -1);

	if (failures) {
		printf("%d check(s) failed\n", failures);
		return 1;
	}
	printf("nav_test: all checks passed\n");
	return 0;
}
