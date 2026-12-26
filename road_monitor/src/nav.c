/*
 * Nav GATT service (spec section 10): one characteristic the phone app writes protocol
 * v1 messages to (write and write without response), next to NUS on the same link.
 * nav_proto.c assembles them into per-slot staging buffers; main() copies finished
 * images to the display. A mutex, not a spinlock: both sides are threads, and the
 * 6.4 KB copy shouldn't hold interrupts off.
 * A second characteristic notifies the app of the road state and of hits (section 11).
 */
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/uuid.h>

#include "nav.h"

#define NAV_UUID(n) BT_UUID_128_ENCODE(0x96380000 + (n), 0xd9a3, 0x4efa, 0xab9b, 0x09316d025c94)

static uint8_t arrow_stage[NAV_ARROW_MAX * NAV_ARROW_MAX];
static uint8_t text_stage[NAV_TEXT_MAX_W * NAV_TEXT_MAX_H];
static struct nav_rx rx = NAV_RX_INIT(arrow_stage, text_stage);
K_MUTEX_DEFINE(rx_lock);

#define ROAD_STATE_MS 10000 /* the state again, unchanged: the app sees the link is alive */
#define ROAD_ATTR 4         /* nav_svc attribute index of the road characteristic's value */

K_MSGQ_DEFINE(hits, sizeof(struct road_hit), 32, 4);
static atomic_t hit_seq;
static atomic_t listening;

static ssize_t on_write(struct bt_conn *conn, const struct bt_gatt_attr *attr, const void *buf,
			uint16_t len, uint16_t offset, uint8_t flags)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(attr);
	ARG_UNUSED(flags);
	if (offset != 0) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_OFFSET); /* one write is one message */
	}
	k_mutex_lock(&rx_lock, K_FOREVER);
	nav_rx_msg(&rx, buf, len, k_uptime_get_32());
	k_mutex_unlock(&rx_lock);
	return len; /* bad messages are counted, not refused: the app can't fix them */
}

static void on_listen(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	atomic_set(&listening, value == BT_GATT_CCC_NOTIFY);
}

BT_GATT_SERVICE_DEFINE(nav_svc,
	BT_GATT_PRIMARY_SERVICE(BT_UUID_DECLARE_128(NAV_UUID(1))),
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(NAV_UUID(2)),
			       BT_GATT_CHRC_WRITE | BT_GATT_CHRC_WRITE_WITHOUT_RESP,
			       BT_GATT_PERM_WRITE, NULL, on_write, NULL),
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(NAV_UUID(3)), BT_GATT_CHRC_NOTIFY,
			       BT_GATT_PERM_NONE, NULL, NULL, NULL),
	BT_GATT_CCC(on_listen, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
);

void road_hit(uint8_t kind, uint32_t t_ms, float peak_g)
{
	const struct road_hit h = {
		.kind = kind,
		.seq = (uint16_t)atomic_inc(&hit_seq),
		.t_ms = t_ms,
		.peak_cg = (uint16_t)CLAMP(peak_g * 100.0f, 0.0f, 65535.0f),
	};
	struct road_hit oldest;

	while (k_msgq_put(&hits, &h, K_NO_WAIT) != 0) {
		k_msgq_get(&hits, &oldest, K_NO_WAIT);
	}
}

bool road_listening(void)
{
	return atomic_get(&listening);
}

void road_poll(uint8_t flags, int cls, uint32_t potholes)
{
	static uint8_t sent[ROAD_STATE_LEN];
	static uint32_t sent_ms;
	static bool was_listening;
	const struct bt_gatt_attr *attr = &nav_svc.attrs[ROAD_ATTR];
	uint32_t now = k_uptime_get_32();
	struct road_hit h;
	uint8_t msg[ROAD_HIT_LEN];

	if (!road_listening()) {
		was_listening = false;
		return;
	}
	road_state_msg(msg, flags, cls, potholes);
	if (!was_listening || memcmp(msg, sent, sizeof(sent)) != 0 || now - sent_ms >= ROAD_STATE_MS) {
		if (bt_gatt_notify(NULL, attr, msg, ROAD_STATE_LEN) == 0) {
			memcpy(sent, msg, sizeof(sent));
			sent_ms = now;
			was_listening = true;
		}
	}
	/* a hit leaves the queue only once the stack has taken it */
	while (k_msgq_peek(&hits, &h) == 0) {
		road_hit_msg(msg, &h, k_uptime_get_32());
		if (bt_gatt_notify(NULL, attr, msg, ROAD_HIT_LEN) != 0) {
			break;
		}
		k_msgq_get(&hits, &h, K_NO_WAIT);
	}
}

void nav_get(struct nav_status_view *v)
{
	k_mutex_lock(&rx_lock, K_FOREVER);
	v->on = nav_rx_active(&rx, k_uptime_get_32());
	v->ended = rx.ended;
	v->hazard_m = nav_rx_hazard(&rx, k_uptime_get_32());
	memcpy(v->dist, rx.dist, sizeof(v->dist));
	v->msgs = rx.msgs;
	v->bad = rx.bad;
	v->images = rx.images;
	k_mutex_unlock(&rx_lock);
}

bool nav_take(int slot, uint8_t *px, uint8_t *w, uint8_t *h)
{
	k_mutex_lock(&rx_lock, K_FOREVER);
	bool got = nav_rx_take(&rx, slot, px, w, h);

	k_mutex_unlock(&rx_lock);
	return got;
}
