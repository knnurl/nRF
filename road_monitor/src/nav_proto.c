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
		rx->ended = true;
		rx->msgs++;
		return 0;
	} else if (len == 3 && m[0] == 0x04) { /* doesn't touch navigation or its timeout */
		rx->hazard_m = (uint16_t)(m[1] | m[2] << 8);
		rx->hazard = rx->hazard_m != NAV_HAZARD_NONE;
		rx->hazard_ms = now_ms;
		rx->msgs++;
		return 0;
	}
	if (err) {
		rx->bad++;
		return -1;
	}
	rx->msgs++;
	rx->on = true;
	rx->ended = false;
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

int32_t nav_rx_hazard(struct nav_rx *rx, uint32_t now_ms)
{
	if (rx->hazard && now_ms - rx->hazard_ms >= NAV_HAZARD_MS) {
		rx->hazard = false;
	}
	return rx->hazard ? rx->hazard_m : -1;
}

static void put16(uint8_t *p, uint32_t v)
{
	p[0] = (uint8_t)v;
	p[1] = (uint8_t)(v >> 8);
}

void road_state_msg(uint8_t out[ROAD_STATE_LEN], uint8_t flags, int cls, uint32_t potholes)
{
	out[0] = 0x81;
	out[1] = flags;
	out[2] = cls < 0 ? 0xFF : (uint8_t)cls;
	put16(out + 3, potholes);
}

void road_hit_msg(uint8_t out[ROAD_HIT_LEN], const struct road_hit *h, uint32_t now_ms)
{
	uint32_t age = now_ms - h->t_ms;

	out[0] = 0x82;
	out[1] = h->kind;
	put16(out + 2, h->seq);
	put16(out + 4, age);
	put16(out + 6, age >> 16);
	put16(out + 8, h->peak_cg);
}

int32_t nav_distance_m(const char *s)
{
	static const struct {
		const char *unit;
		int32_t mm; /* millimetres per unit */
	} units[] = {{"m", 1000}, {"km", 1000000}, {"ft", 305}, {"yd", 914}, {"mi", 1609344}};
	int64_t whole = 0, frac = 0, div = 1;
	bool digits = false;

	for (; *s >= '0' && *s <= '9'; s++, digits = true) {
		whole = whole * 10 + (*s - '0');
		if (whole > 100000) {
			return -1;
		}
	}
	if (*s == '.' || *s == ',') {
		for (s++; *s >= '0' && *s <= '9'; s++, digits = true) {
			if (div < 1000) {
				frac = frac * 10 + (*s - '0');
				div *= 10;
			}
		}
	}
	while (*s == ' ') {
		s++;
	}
	for (size_t i = 0; digits && i < sizeof(units) / sizeof(units[0]); i++) {
		if (strcmp(s, units[i].unit) == 0) {
			/* thousandths of the unit * mm per unit / 1e6 = metres */
			return (int32_t)((whole * 1000 + frac * 1000 / div) * units[i].mm / 1000000);
		}
	}
	return -1;
}
