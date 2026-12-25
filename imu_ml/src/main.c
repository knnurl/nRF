/*
 * IMU data logger + on-device classifier for the XIAO nRF52840 Sense.
 *
 * Always: samples the LSM6DS3TR-C at SAMPLE_HZ and prints one CSV line per
 * sample over USB serial:  ax,ay,az,gx,gy,gz  (m/s^2, rad/s).
 * ml/capture.py records these lines into labelled CSV files.
 *
 * Once ml/train.py has written src/model.h, it also classifies every
 * STEP samples over the last WINDOW samples, prints "# pred: <label> <prob>"
 * (capture.py skips lines starting with '#') and lights the LED for the class.
 *
 * The features computed here MUST match features() in ml/train.py.
 */

#include <math.h>
#include <stdio.h>
#include <zephyr/kernel.h>
#include <zephyr/device.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/sensor.h>

#ifdef HAVE_MODEL /* set by CMakeLists.txt when src/model.h exists */
#include "model.h"
#else
#define HAVE_MODEL 0
#define SAMPLE_HZ 50
#endif

#define N_CH 6 /* ax, ay, az, gx, gy, gz */

static const struct device *const imu = DEVICE_DT_GET(DT_NODELABEL(lsm6ds3tr_c));
static const struct i2c_dt_spec imu_i2c = I2C_DT_SPEC_GET(DT_NODELABEL(lsm6ds3tr_c));

/* The IMU's first I2C transfer after boot hangs until the 500 ms timeout,
 * so poll WHO_AM_I (0x0F, expect 0x6A) before starting the driver (its
 * init is deferred in boards/xiao_ble_nrf52840_sense.overlay).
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

/* The driver starts at its most sensitive ranges (+/-2 g, +/-125 dps), which
 * clip during a shake (19.6 m/s^2 and 2.5 rad/s). Widen them to +/-8 g and
 * +/-1000 dps. Returns 0 on success, negative errno on failure.
 */
static int set_ranges(void)
{
	struct sensor_value range;
	int rc;
	
	sensor_g_to_ms2(8, &range);
	rc = sensor_attr_set(imu, SENSOR_CHAN_ACCEL_XYZ, SENSOR_ATTR_FULL_SCALE, &range);
	if(rc) {
		return rc;
	}

	sensor_degrees_to_rad(1000, &range);
	rc = sensor_attr_set(imu, SENSOR_CHAN_GYRO_XYZ, SENSOR_ATTR_FULL_SCALE, &range);
	if(rc) {
		return rc;
	}

	return 0;
}

static const struct gpio_dt_spec leds[] = {
	GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios), /* red */
	GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios), /* green */
	GPIO_DT_SPEC_GET(DT_ALIAS(led2), gpios), /* blue */
};

/* LED colour as bits: 1 = red, 2 = green, 4 = blue, 0 = off.
 * The colour per class comes from COLOURS in ml/train.py (model_colours).
 */
static void show_colour(uint8_t c)
{
	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_set_dt(&leds[i], (c >> i) & 1);
	}
}

#if HAVE_MODEL
#define N_MAG 2 /* |a|, |g|: do not depend on how the board is held */

static float window[WINDOW][N_MAG]; /* ring buffer of the last WINDOW samples */

/* Per magnitude: log of mean, std, min, max -> N_FEATURES = 4 * N_MAG. */
static void features(float out[N_FEATURES])
{
	for (int ch = 0; ch < N_MAG; ch++) {
		float sum = 0, sq = 0, mn = INFINITY, mx = -INFINITY;

		for (int i = 0; i < WINDOW; i++) {
			float v = window[i][ch]; /* order does not matter for these */

			sum += v;
			mn = MIN(mn, v);
			mx = MAX(mx, v);
		}
		float mean = sum / WINDOW;

		/* Second pass: sum of squared deviations. E[v^2] - mean^2 would
		 * cancel catastrophically in float (|a| ~ 9.8, std at rest ~ 0.02).
		 */
		for (int i = 0; i < WINDOW; i++) {
			float d = window[i][ch] - mean;

			sq += d * d;
		}

		out[ch * 4 + 0] = mean;
		out[ch * 4 + 1] = sqrtf(sq / WINDOW);
		out[ch * 4 + 2] = mn;
		out[ch * 4 + 3] = mx;
	}
	for (int j = 0; j < N_FEATURES; j++) {
		out[j] = logf(out[j] + 1e-6f);
	}
}

/* Softmax regression: standardise, then logits = W z + b. */
static int classify(const float f[N_FEATURES], float *prob)
{
	float logits[N_CLASSES], best = -INFINITY, total = 0;
	int arg = 0;

	for (int c = 0; c < N_CLASSES; c++) {
		float s = model_b[c];

		for (int j = 0; j < N_FEATURES; j++) {
			s += model_W[c][j] * (f[j] - model_mu[j]) / model_sigma[j];
		}
		logits[c] = s;
		if (s > best) {
			best = s;
			arg = c;
		}
	}
	for (int c = 0; c < N_CLASSES; c++) {
		total += expf(logits[c] - best);
	}
	*prob = 1.0f / total;
	return arg;
}
#endif

int main(void)
{
	struct sensor_value odr = {.val1 = 104, .val2 = 0};
	struct sensor_value a[3], g[3];

	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_configure_dt(&leds[i], GPIO_OUTPUT_INACTIVE);
	}

	if (wait_for_imu(2000) || device_init(imu) || set_ranges() ||
	    sensor_attr_set(imu, SENSOR_CHAN_ACCEL_XYZ, SENSOR_ATTR_SAMPLING_FREQUENCY, &odr) ||
	    sensor_attr_set(imu, SENSOR_CHAN_GYRO_XYZ, SENSOR_ATTR_SAMPLING_FREQUENCY, &odr)) {
		while (1) { /* blink red: IMU failed */
			show_colour(1);
			k_msleep(200);
			show_colour(0);
			k_msleep(200);
		}
	}

	printf("# imu_ml: %d Hz, model %s\n", SAMPLE_HZ, HAVE_MODEL ? "loaded" : "none");

	int64_t next = k_uptime_get();
#if HAVE_MODEL
	int head = 0, filled = 0, since = 0;
#endif

	while (1) {
		/* Fixed-rate loop: sleep until an absolute time, so print time
		 * does not stretch the sample period.
		 */
		next += 1000 / SAMPLE_HZ;
		k_sleep(K_TIMEOUT_ABS_MS(next));

		if (sensor_sample_fetch(imu) < 0) {
			continue;
		}
		sensor_channel_get(imu, SENSOR_CHAN_ACCEL_XYZ, a);
		sensor_channel_get(imu, SENSOR_CHAN_GYRO_XYZ, g);

		float s[N_CH] = {
			sensor_value_to_float(&a[0]), sensor_value_to_float(&a[1]),
			sensor_value_to_float(&a[2]), sensor_value_to_float(&g[0]),
			sensor_value_to_float(&g[1]), sensor_value_to_float(&g[2]),
		};

		printf("%.3f,%.3f,%.3f,%.3f,%.3f,%.3f\n", (double)s[0], (double)s[1],
		       (double)s[2], (double)s[3], (double)s[4], (double)s[5]);

#if HAVE_MODEL
		window[head][0] = sqrtf(s[0] * s[0] + s[1] * s[1] + s[2] * s[2]);
		window[head][1] = sqrtf(s[3] * s[3] + s[4] * s[4] + s[5] * s[5]);
		head = (head + 1) % WINDOW; /* head now points at the oldest sample */
		filled = MIN(filled + 1, WINDOW);

		if (filled == WINDOW && ++since >= STEP) {
			float f[N_FEATURES], p;
			int cls;

			since = 0;
			features(f);
			cls = classify(f, &p);
			show_colour(model_colours[cls]);
			printf("# pred: %s %.2f\n", model_labels[cls], (double)p);
		}
#endif
	}
}
