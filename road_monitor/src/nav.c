/*
 * Nav GATT service (spec section 10): one characteristic the phone app writes protocol
 * v1 messages to (write and write without response), next to NUS on the same link.
 * nav_proto.c assembles them into per-slot staging buffers; main() copies finished
 * images to the display. A mutex, not a spinlock: both sides are threads, and the
 * 6.4 KB copy shouldn't hold interrupts off.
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

BT_GATT_SERVICE_DEFINE(nav_svc,
	BT_GATT_PRIMARY_SERVICE(BT_UUID_DECLARE_128(NAV_UUID(1))),
	BT_GATT_CHARACTERISTIC(BT_UUID_DECLARE_128(NAV_UUID(2)),
			       BT_GATT_CHRC_WRITE | BT_GATT_CHRC_WRITE_WITHOUT_RESP,
			       BT_GATT_PERM_WRITE, NULL, on_write, NULL),
);

void nav_get(struct nav_status_view *v)
{
	k_mutex_lock(&rx_lock, K_FOREVER);
	v->on = nav_rx_active(&rx, k_uptime_get_32());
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
