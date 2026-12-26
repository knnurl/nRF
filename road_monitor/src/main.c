/*
 * road_monitor, logger part 1: the IMU at ~208 Hz streamed over BLE
 * (spec sections 2 and 5).
 *
 * The IMU's data-ready pulse (P0.11) wakes the driver's own thread, which
 * fetches one sample in imu_ready() and queues it for ble_stream. main()
 * measures the real sample rate, prints a status line over USB once a second
 * and shows the BLE state on the RGB LED:
 *   blue = advertising, cyan = connected, green = streaming,
 *   blinking red = start-up failure (the USB console repeats the reason).
 */
#include <zephyr/kernel.h>
#include <zephyr/device.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/sensor.h>
#include <zephyr/sys/printk.h>

#include "ble_stream.h"

#define REG_DRDY_PULSE_CFG_G 0x0B
#define DRDY_PULSED BIT(7)
#define REG_INT1_CTRL 0x0D
#define INT1_DRDY_XL BIT(0)

#define ODR_WINDOW_MS 10000 /* rate measured over 10 s, sent as "# odr" */

enum { RED = 1, GREEN = 2, BLUE = 4, CYAN = GREEN | BLUE };

static const struct device *const imu = DEVICE_DT_GET(DT_NODELABEL(lsm6ds3tr_c));
static const struct i2c_dt_spec imu_i2c = I2C_DT_SPEC_GET(DT_NODELABEL(lsm6ds3tr_c));

static const struct gpio_dt_spec leds[] = {
	GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios), /* red */
	GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios), /* green */
	GPIO_DT_SPEC_GET(DT_ALIAS(led2), gpios), /* blue */
};

static volatile uint32_t n_samples;    /* samples fetched since start */
static volatile uint32_t fetch_errors;

static void show_colour(uint8_t c)
{
	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_set_dt(&leds[i], (c >> i) & 1);
	}
}

/* Blink red forever, repeating the reason: a serial monitor opened after
 * boot would miss a message printed once.
 */
static void fail(const char *why, int err)
{
	while (1) {
		printk("# ERROR: %s (%d)\n", why, err);
		show_colour(RED);
		k_msleep(500);
		show_colour(0);
		k_msleep(500);
	}
}

/* The IMU's first I2C transfer after boot hangs until the 500 ms timeout,
 * so poll WHO_AM_I (0x0F, expect 0x6A) before starting the driver.
 */
static int wait_for_imu(int timeout_ms)
{
	int64_t start = k_uptime_get();
	uint8_t who;

	while (k_uptime_get() - start < timeout_ms) {
		if (i2c_reg_read_byte_dt(&imu_i2c, 0x0F, &who) == 0 && who == 0x6A) {
			return 0;
		}
		k_msleep(10);
	}
	return -ETIMEDOUT;
}

/* Runs in the driver's own thread on every data-ready pulse. */
static void imu_ready(const struct device *dev, const struct sensor_trigger *trig)
{
	struct sensor_value a[3], g[3];
	struct sample s;

	ARG_UNUSED(trig);
	if (sensor_sample_fetch(dev) < 0 ||
	    sensor_channel_get(dev, SENSOR_CHAN_ACCEL_XYZ, a) < 0 ||
	    sensor_channel_get(dev, SENSOR_CHAN_GYRO_XYZ, g) < 0) {
		fetch_errors++;
		return;
	}
	for (int k = 0; k < 3; k++) {
		s.v[k] = sensor_ms2_to_mg(&a[k]);
		s.v[3 + k] = sensor_rad_to_10udegrees(&g[k]) / 100; /* mdps */
	}
	s.index = n_samples++;
	ble_stream_put(&s);
}

/* Bring-up order from spec section 2. Any error ends in fail(). */
static void start_imu(void)
{
	static const struct sensor_trigger trig = {
		.type = SENSOR_TRIG_DATA_READY,
		.chan = SENSOR_CHAN_ALL,
	};
	int err;

	err = wait_for_imu(2000);
	if (err) {
		fail("IMU did not answer WHO_AM_I on I2C", err);
	}
	err = device_init(imu); /* also applies ranges and ODR from prj.conf */
	if (err) {
		fail("IMU driver init failed", err);
	}
	/* Pulsed data-ready: every sample gives a fresh pulse, so a late read
	 * can't leave the line high and stall the driver's edge interrupt.
	 * INT1 = gyro-ready only: one pulse per sample, not two.
	 */
	err = i2c_reg_update_byte_dt(&imu_i2c, REG_DRDY_PULSE_CFG_G, DRDY_PULSED, DRDY_PULSED);
	if (!err) {
		err = i2c_reg_update_byte_dt(&imu_i2c, REG_INT1_CTRL, INT1_DRDY_XL, 0);
	}
	if (err) {
		fail("IMU data-ready register setup failed", err);
	}
	sensor_sample_fetch(imu); /* clears a data-ready latched before pulsed mode */
	err = sensor_trigger_set(imu, &trig, imu_ready);
	if (err) {
		fail("IMU data-ready trigger failed", err);
	}
}

int main(void)
{
	struct ble_stream_stats st;
	uint32_t odr = 0, n0;
	int64_t t0;
	int err;

	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_configure_dt(&leds[i], GPIO_OUTPUT_INACTIVE);
	}

	start_imu();
	err = ble_stream_init();
	if (err) {
		fail("Bluetooth start failed", err);
	}

	t0 = k_uptime_get();
	n0 = n_samples;
	while (1) {
		k_msleep(1000);

		int64_t now = k_uptime_get();

		if (now - t0 >= ODR_WINDOW_MS) {
			uint32_t n = n_samples;

			odr = (uint32_t)((uint64_t)(n - n0) * 100000U / (uint64_t)(now - t0));
			ble_stream_set_odr(odr);
			t0 = now;
			n0 = n;
		}

		ble_stream_get_stats(&st);
		show_colour(st.subscribed ? GREEN : st.connected ? CYAN : BLUE);
		printk("# imu %u samples, %u.%02u Hz, fetch errors %u | ble %s, payload %u B, "
		       "interval %u us, phy %u, ll %u B | packets %u, send errors %u, "
		       "queue drops %u\n",
		       n_samples, odr / 100, odr % 100, fetch_errors,
		       st.subscribed ? "streaming" : st.connected ? "connected" : "advertising",
		       st.payload_max, st.interval_us, st.tx_phy, st.tx_len, st.packets,
		       st.send_errors, st.queue_drops);
	}
}
