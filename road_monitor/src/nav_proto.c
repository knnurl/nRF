/* Protocol v1 receiver (nav_proto.h). */
#include <string.h>

#include "nav_proto.h"

#define CHUNK_HEADER 7 /* 02, slot, id, w, h, offset u16 */

/* Navigation ended: drop everything, so the next route's images are shown even if the
 * app's ids repeat.
 */
static void forget(struct nav_rx *rx)
{
	for (int i = 0; i < NAV_SLOTS; i++) {
		struct nav_slot *s = &rx->slot[i];

		s->have = 0;
		s->done = false;
		s->shown = false;
		s->skip = false;
	}
	rx->dist[0] = '\0';
	rx->on = false;
}

static int distance(struct nav_rx *rx, const uint8_t *m, size_t len)
{
	size_t n = len - 1;

	if (n < 1 || n > NAV_DIST_MAX) {
		return -1;
	}
	for (size_t i = 0; i < n; i++) {
		uint8_t c = m[1 + i];

		rx->dist[i] = (c >= 0x20 && c <= 0x7E) ? (char)c : '?';
	}
	rx->dist[n] = '\0';
	return 0;
}

static int chunk(struct nav_rx *rx, const uint8_t *m, size_t len)
{
	if (len <= CHUNK_HEADER || m[1] >= NAV_SLOTS) {
		return -1;
	}
	struct nav_slot *s = &rx->slot[m[1]];
	uint8_t id = m[2], w = m[3], h = m[4];
	size_t off = m[5] | (size_t)m[6] << 8;
	size_t n = len - CHUNK_HEADER;
	size_t size = (size_t)w * h;

	if (w == 0 || h == 0 || w > s->max_w || h > s->max_h || off + n > size) {
		s->have = 0;
		return -1;
	}
	if (off == 0) {
		/* the newest image the board has for this slot: waiting, or on the display */
		int latest = s->done ? s->id : s->shown ? s->shown_id : -1;

		if (id == latest) {
			s->skip = true;
			s->skip_id = id;
			return 0;
		}
		s->skip = false;
		s->id = id;
		s->w = w;
		s->h = h;
		s->have = 0;
		s->done = false;
	} else if (s->skip && id == s->skip_id) {
		return 0; /* the rest of a resend */
	} else if (s->have == 0 || id != s->id || w != s->w || h != s->h || off != s->have) {
		s->have = 0;
		return -1;
	}
	memcpy(s->px + off, m + CHUNK_HEADER, n);
	s->have += (uint16_t)n;
	if (s->have == size) {
		s->done = true;
		rx->images++;
	}
	return 0;
}

int nav_rx_msg(struct nav_rx *rx, const uint8_t *m, size_t len, uint32_t now_ms)
{
	int err = -1;

	if (len >= 1 && m[0] == 0x01) {
		err = distance(rx, m, len);
	} else if (len >= 1 && m[0] == 0x02) {
		err = chunk(rx, m, len);
	} else if (len == 1 && m[0] == 0x03) {
		forget(rx);
		rx->msgs++;
		return 0;
	}
	if (err) {
		rx->bad++;
		return -1;
	}
	rx->msgs++;
	rx->on = true;
	rx->last_ms = now_ms;
	return 0;
}

bool nav_rx_active(struct nav_rx *rx, uint32_t now_ms)
{
	if (rx->on && now_ms - rx->last_ms >= NAV_TIMEOUT_MS) {
		forget(rx);
	}
	return rx->on;
}

bool nav_rx_take(struct nav_rx *rx, int slot, uint8_t *px, uint8_t *w, uint8_t *h)
{
	struct nav_slot *s = &rx->slot[slot];

	if (!s->done) {
		return false;
	}
	memcpy(px, s->px, (size_t)s->w * s->h);
	*w = s->w;
	*h = s->h;
	s->done = false;
	s->shown = true;
	s->shown_id = s->id;
	return true;
}
