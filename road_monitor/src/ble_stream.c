/*
 * IMU samples over BLE with the Nordic UART Service (spec section 5).
 *
 * Text, one line per sample: "ax,ay,az,gx,gy,gz\n" in mg and mdps. Each
 * notification holds whole lines, as many as fit in ATT MTU - 3 bytes, and
 * starts with "#s<index>\n", the index of its first sample. The index counts
 * every sample the IMU delivered, so the gap between one packet's last sample
 * and the next packet's index is exactly the number of samples lost. Every
 * 10 s a "# odr <Hz>" line gives the measured sample rate. Markers such as
 * "# label gravel" or "# pothole" sit between the samples they were made
 * between. Lines starting with '#' are never data.
 *
 * The IMU thread only queues samples; tx_thread builds and sends packets.
 * bt_nus_send() blocks while the link's TX buffers are full, which slows only
 * this thread: the queue absorbs it, and if it overflows, ble_stream_put()
 * drops and counts samples instead of stalling the IMU.
 */
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <bluetooth/services/nus.h>

#include "ble_stream.h"

#define QUEUE_LEN 512   /* ~2.5 s at 208 Hz */
#define MIN_PAYLOAD 100 /* header + rate line + longest sample line fit in 75 B */

/* A queue entry is a sample, or a marker line when mark is set. */
struct entry {
	struct sample s;
	const char *mark;
};

K_MSGQ_DEFINE(queue, sizeof(struct entry), QUEUE_LEN, 4);

static struct ble_stream_stats stats;
static volatile uint32_t next_index; /* index of the sample after the last one put */
static atomic_t odr_pending; /* centi-Hz, 0 = none */
static struct k_work adv_work;

static const struct bt_data ad[] = {
	BT_DATA_BYTES(BT_DATA_FLAGS, (BT_LE_AD_GENERAL | BT_LE_AD_NO_BREDR)),
	BT_DATA(BT_DATA_NAME_COMPLETE, CONFIG_BT_DEVICE_NAME, sizeof(CONFIG_BT_DEVICE_NAME) - 1),
};

/* The NUS UUID in the scan response lets phone apps list the board as a UART. */
static const struct bt_data sd[] = {
	BT_DATA_BYTES(BT_DATA_UUID128_ALL, BT_UUID_NUS_VAL),
};

static void adv_start(struct k_work *work)
{
	ARG_UNUSED(work);
	bt_le_adv_start(BT_LE_ADV_CONN_FAST_2, ad, ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));
}

static void read_link(struct bt_conn *conn)
{
	struct bt_conn_info info;

	stats.payload_max = bt_gatt_get_mtu(conn) - 3;
	if (bt_conn_get_info(conn, &info) == 0) {
		stats.interval_us = info.le.interval_us;
	}
}

static void connected(struct bt_conn *conn, uint8_t err)
{
	if (err == 0) {
		stats.connected = true;
		read_link(conn);
	}
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(reason);
	stats.connected = false;
	stats.subscribed = false;
}

/* The connection object is free again: advertise for the next phone. */
static void recycled(void)
{
	k_work_submit(&adv_work);
}

static void param_updated(struct bt_conn *conn, uint16_t interval, uint16_t latency,
			  uint16_t timeout)
{
	ARG_UNUSED(interval);
	ARG_UNUSED(latency);
	ARG_UNUSED(timeout);
	read_link(conn);
}

static void phy_updated(struct bt_conn *conn, struct bt_conn_le_phy_info *param)
{
	ARG_UNUSED(conn);
	stats.tx_phy = param->tx_phy;
}

static void data_len_updated(struct bt_conn *conn, struct bt_conn_le_data_len_info *info)
{
	ARG_UNUSED(conn);
	stats.tx_len = info->tx_max_len;
}

BT_CONN_CB_DEFINE(conn_callbacks) = {
	.connected = connected,
	.disconnected = disconnected,
	.recycled = recycled,
	.le_param_updated = param_updated,
	.le_phy_updated = phy_updated,
	.le_data_len_updated = data_len_updated,
};

static void mtu_updated(struct bt_conn *conn, uint16_t tx, uint16_t rx)
{
	ARG_UNUSED(tx);
	ARG_UNUSED(rx);
	read_link(conn);
}

static void send_enabled(enum bt_nus_send_status status)
{
	stats.subscribed = (status == BT_NUS_SEND_STATUS_ENABLED);
}

static void send(const char *pkt, size_t len)
{
	if (bt_nus_send(NULL, (const uint8_t *)pkt, len) == 0) {
		stats.packets++;
	} else {
		stats.send_errors++;
	}
}

static void tx_thread(void *p1, void *p2, void *p3)
{
	static char pkt[CONFIG_BT_L2CAP_TX_MTU - 3];
	size_t len = 0;
	struct entry e;
	const struct sample *s = &e.s;

	ARG_UNUSED(p1);
	ARG_UNUSED(p2);
	ARG_UNUSED(p3);

	while (1) {
		k_msgq_get(&queue, &e, K_FOREVER);

		size_t max = MIN((size_t)stats.payload_max, sizeof(pkt));

		if (!stats.subscribed || max < MIN_PAYLOAD) {
			len = 0; /* nobody listening, or MTU not exchanged yet */
			continue;
		}

		char line[64];
		int n = e.mark ? snprintk(line, sizeof(line), "# %s\n", e.mark)
			       : snprintk(line, sizeof(line), "%d,%d,%d,%d,%d,%d\n", s->v[0],
					  s->v[1], s->v[2], s->v[3], s->v[4], s->v[5]);

		if (len > 0 && len + n > max) {
			send(pkt, len);
			len = 0;
		}
		if (len == 0) {
			uint32_t odr = atomic_set(&odr_pending, 0);

			len = snprintk(pkt, max, "#s%u\n", s->index);
			if (odr) {
				len += snprintk(pkt + len, max - len, "# odr %u.%02u\n", odr / 100,
						odr % 100);
			}
		}
		memcpy(pkt + len, line, n);
		len += n;
	}
}

K_THREAD_DEFINE(tx_tid, 2048, tx_thread, NULL, NULL, NULL, 5, 0, 0);

int ble_stream_init(void)
{
	static struct bt_gatt_cb gatt_cb = {.att_mtu_updated = mtu_updated};
	static struct bt_nus_cb nus_cb = {.send_enabled = send_enabled};
	int err;

	k_work_init(&adv_work, adv_start);
	err = bt_enable(NULL);
	if (err) {
		return err;
	}
	bt_gatt_cb_register(&gatt_cb);
	err = bt_nus_init(&nus_cb);
	if (err) {
		return err;
	}
	return bt_le_adv_start(BT_LE_ADV_CONN_FAST_2, ad, ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));
}

void ble_stream_put(const struct sample *s)
{
	const struct entry e = {.s = *s};

	next_index = s->index + 1;
	if (k_msgq_put(&queue, &e, K_NO_WAIT) != 0) {
		stats.queue_drops++;
	}
}

/* Callers run in other threads, but the IMU thread is cooperative, so a
 * marker can't land between a sample's index++ and its put: next_index is
 * always the index of the next sample to arrive. A packet that starts with
 * a marker therefore gets the right "#s" header.
 */
void ble_stream_mark(const char *text)
{
	const struct entry e = {.s = {.index = next_index}, .mark = text};

	if (k_msgq_put(&queue, &e, K_NO_WAIT) != 0) {
		stats.queue_drops++;
	}
}

void ble_stream_set_odr(uint32_t centi_hz)
{
	atomic_set(&odr_pending, centi_hz);
}

void ble_stream_get_stats(struct ble_stream_stats *st)
{
	*st = stats;
}
