/*
 * IMU test for the XIAO nRF52840 Sense (on-board LSM6DS3TR-C).
 *
 * Works without a PC: the RGB LED shows which axis gravity points along.
 *   X axis down/up -> red, Y axis -> green, Z axis (lying flat) -> blue.
 *   Fast rotation (gyro above GYRO_SHAKE_DPS) -> all three on (white).
 *   LED blinking red -> the sensor did not start.
 * With USB connected, the values are also printed on the serial port.
 */

#include <math.h>
#include <stdio.h>
#include <zephyr/kernel.h>
#include <zephyr/device.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/regulator.h>
#include <zephyr/logging/log.h>
#include <zephyr/drivers/sensor.h>

LOG_MODULE_REGISTER(imu_test, LOG_LEVEL_INF);

#define SAMPLE_PERIOD_MS 100
#define GYRO_SHAKE_DPS   200.0
#define RAD_TO_DEG       57.29577951 /* M_PI is not defined in strict C17 */

static const struct device *const imu = DEVICE_DT_GET(DT_NODELABEL(lsm6ds3tr_c));
/* Raw I2C handle to the same chip: readiness check and failure diagnosis. */
static const struct i2c_dt_spec imu_i2c = I2C_DT_SPEC_GET(DT_NODELABEL(lsm6ds3tr_c));

static const struct gpio_dt_spec red = GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios);
static const struct gpio_dt_spec green = GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios);
static const struct gpio_dt_spec blue = GPIO_DT_SPEC_GET(DT_ALIAS(led2), gpios);

static void set_rgb(int r, int g, int b)
{
	gpio_pin_set_dt(&red, r);
	gpio_pin_set_dt(&green, g);
	gpio_pin_set_dt(&blue, b);
}

/* The IMU's first I2C transfer after boot hangs until the 500 ms I2C timeout
 * (measured: regulator on at 299 ms uptime, IMU answered at 810 ms), so poll
 * WHO_AM_I (0x0F, expect 0x6A) before starting the driver. With debug.conf,
 * the log says how long it took.
 */
static int wait_for_imu(int timeout_ms)
{
	const struct device *reg = DEVICE_DT_GET(DT_PATH(lsm6ds3tr_c_en));
	int64_t start = k_uptime_get();
	uint8_t who;

	LOG_INF("uptime %lld ms, IMU power regulator %s", start,
		regulator_is_enabled(reg) ? "on" : "off");

	while (k_uptime_get() - start < timeout_ms) {
		if (i2c_reg_read_byte_dt(&imu_i2c, 0x0F, &who) == 0 && who == 0x6A) {
			LOG_INF("IMU answered after %lld ms", k_uptime_get() - start);
			return 0;
		}
		k_msleep(10);
	}
	return -ETIMEDOUT;
}

/* Never returns: blink red so a failure is visible without a PC.
 * The message repeats, because a message printed once at boot is gone
 * before the PC opens the USB serial port.
 */
static void fail(const char *msg, int rc)
{
	uint8_t who = 0;
	/* WHO_AM_I (0x0F) should read 0x6A: tells whether I2C and power work. */
	int i2c_rc = i2c_reg_read_byte_dt(&imu_i2c, 0x0F, &who);

	while (1) {
		printf("ERROR: %s (rc=%d) | WHO_AM_I: i2c_rc=%d value=0x%02X (expect 0x6A)\n",
		       msg, rc, i2c_rc, who);
		set_rgb(1, 0, 0);
		k_msleep(500);
		set_rgb(0, 0, 0);
		k_msleep(500);
	}
}

int main(void)
{
	struct sensor_value accel[3], gyro[3];
	struct sensor_value odr = {.val1 = 104, .val2 = 0}; /* 104 Hz */

	gpio_pin_configure_dt(&red, GPIO_OUTPUT_INACTIVE);
	gpio_pin_configure_dt(&green, GPIO_OUTPUT_INACTIVE);
	gpio_pin_configure_dt(&blue, GPIO_OUTPUT_INACTIVE);

	int rc = wait_for_imu(2000);

	if (rc) {
		fail("IMU did not answer on I2C", rc);
	}

	/* Deferred in the board overlay: see boards/xiao_ble_nrf52840_sense.overlay. */
	rc = device_init(imu);

	if (rc) {
		fail("IMU driver init failed", rc);
	}

	/* The LSM6DSL driver starts with both sensors powered down. */
	rc = sensor_attr_set(imu, SENSOR_CHAN_ACCEL_XYZ, SENSOR_ATTR_SAMPLING_FREQUENCY, &odr);

	if (rc) {
		fail("cannot set accel sampling frequency", rc);
	}
	rc = sensor_attr_set(imu, SENSOR_CHAN_GYRO_XYZ, SENSOR_ATTR_SAMPLING_FREQUENCY, &odr);
	if (rc) {
		fail("cannot set gyro sampling frequency", rc);
	}

	while (1) {
		rc = sensor_sample_fetch(imu);
		if (rc < 0) {
			fail("sample fetch failed", rc);
		}
		sensor_channel_get(imu, SENSOR_CHAN_ACCEL_XYZ, accel);
		sensor_channel_get(imu, SENSOR_CHAN_GYRO_XYZ, gyro);

		double ax = sensor_value_to_double(&accel[0]);
		double ay = sensor_value_to_double(&accel[1]);
		double az = sensor_value_to_double(&accel[2]);
		double gx = sensor_value_to_double(&gyro[0]);
		double gy = sensor_value_to_double(&gyro[1]);
		double gz = sensor_value_to_double(&gyro[2]);

		/* Driver reports gyro in rad/s; convert to degrees/s. */
		double gyro_dps = sqrt(gx * gx + gy * gy + gz * gz) * RAD_TO_DEG;

		if (gyro_dps > GYRO_SHAKE_DPS) {
			set_rgb(1, 1, 1);
		} else if (fabs(ax) >= fabs(ay) && fabs(ax) >= fabs(az)) {
			set_rgb(1, 0, 0);
		} else if (fabs(ay) >= fabs(az)) {
			set_rgb(0, 1, 0);
		} else {
			set_rgb(0, 0, 1);
		}

		printf("accel m/s2 x:%7.2f y:%7.2f z:%7.2f | gyro rad/s x:%6.2f y:%6.2f z:%6.2f\n",
		       ax, ay, az, gx, gy, gz);

		k_msleep(SAMPLE_PERIOD_MS);
	}
}
