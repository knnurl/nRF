#ifndef BLE_STREAM_H
#define BLE_STREAM_H

#include <stdbool.h>
#include <stdint.h>

/* One IMU sample in stream units. */
struct sample {
	uint32_t index; /* counts every sample the IMU delivered, sent or not */
	int32_t v[6];   /* ax, ay, az in mg; gx, gy, gz in mdps */
};

struct ble_stream_stats {
	bool connected;
	bool subscribed;      /* the phone turned notifications on: streaming */
	uint16_t payload_max; /* bytes per notification = ATT MTU - 3 */
	uint32_t interval_us; /* connection interval */
	uint8_t tx_phy;       /* 1 = 1M, 2 = 2M */
	uint16_t tx_len;      /* link-layer TX payload, bytes */
	uint32_t packets;     /* notifications sent */
	uint32_t send_errors;
	uint32_t queue_drops; /* samples lost because the queue was full */
};

/* Start Bluetooth and advertising. Returns 0 or a negative error code. */
int ble_stream_init(void);

/* Queue a sample for sending. Never blocks: when the queue is full the sample
 * is dropped and counted (the index gap in the stream shows it too).
 */
void ble_stream_put(const struct sample *s);

/* Queue the line "# <text>" right after the last sample put, so it keeps its
 * place in time (e.g. "label gravel", "pothole"). text must be a static
 * string: only the pointer is queued. Never blocks; counted when dropped.
 */
void ble_stream_mark(const char *text);

/* Send "# odr <rate>" at the start of the next packet; rate in 0.01 Hz. */
void ble_stream_set_odr(uint32_t centi_hz);

void ble_stream_get_stats(struct ble_stream_stats *st);

#endif /* BLE_STREAM_H */
