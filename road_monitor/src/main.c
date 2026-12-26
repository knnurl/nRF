/*
 * road_monitor (spec stage 5): the stage 3 logger plus on-board processing.
 * The lightweight logger alone is tag stage3-logger.
 *
 * Threads, highest priority first (spec section 2):
 *   IMU driver thread (cooperative): imu_ready() fetches each sample on its
 *     data-ready pulse and queues it twice: raw for BLE (unchanged from the
 *     logger) and for processing.
 *   proc_thread: monitor_step() per sample (src/monitor.c): features, MEKF,
 *     heading, turn events, stopped, potholes, road class. Detections go into
 *     the stream as markers: "locked", "turn left|right", "detected pothole",
 *     "detected landing" (a wheelie's, src/lift.c), "class smooth|rough|gravel|
 *     stopped", "heading reset". Until a road model is trained, src/gesture.c's
 *     desk states stand in for the class ("state still", ...).
 *   ble_stream's tx_thread.
 *   main(): RGB LED, display (5 Hz), USB status line once a second.
 * Directions from the phone app arrive in the Bluetooth RX thread (src/nav.c,
 * spec section 10) and replace the heading on the display while they last. The
 * app gets the road state and every hit back, for its pothole map (section 11).
 *
 * Button A, short press: cycle the label off -> smooth -> rough -> gravel ->
 *   off and send "# label <name>". Held 1.5 s: heading reset to 0 (cyan flash).
 * Button B: "# pothole", a look-back marker (pressed 0.5-1.5 s after impact).
 * LED: colour = label (blue off, green smooth, yellow rough, magenta gravel);
 *   steady = streaming to a phone, blinking = not; white flash = pothole
 *   marker; cyan flash = heading reset; blinking red = start-up failure (the
 *   USB console repeats the reason).
 */
#include <math.h>
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/device.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/sensor.h>
#include <zephyr/input/input.h>
#include <zephyr/spinlock.h>
#include <zephyr/sys/printk.h>

#include "ble_stream.h"
#include "gesture.h"
#include "lift.h"
#include "monitor.h"
#include "nav.h"
#include "ui.h"

#define REG_DRDY_PULSE_CFG_G 0x0B
#define DRDY_PULSED BIT(7)
#define REG_INT1_CTRL 0x0D
#define INT1_DRDY_XL BIT(0)

#define ODR_WINDOW_MS 10000   /* rate measured over 10 s, sent as "# odr" */
#define PROC_QUEUE_LEN 64     /* 0.3 s at 208 Hz */
#define FLASH_MS 300          /* LED flash for a button action */
#define POTHOLE_FLASH_MS 600  /* display ring red after a detected pothole */
#define PEAK_SAMPLES 21       /* a hit's peak is taken over 0.1 s from its detection */
#define RIDE_TIME_MS 60000    /* ride time shown after the app ends a route */
#define ROUTE_LOST_MS 600000  /* no directions this long: the route is over, no ride time */

enum { RED = 1, GREEN = 2, BLUE = 4, YELLOW = RED | GREEN, MAGENTA = RED | BLUE,
       CYAN = GREEN | BLUE, WHITE = 7 };

/* Field labels, cycled by button A. The marker text is sent as "# <text>". */
static const char *const label_mark[] = {"label off", "label smooth", "label rough",
					 "label gravel"};
static const uint8_t label_colour[] = {BLUE, GREEN, YELLOW, MAGENTA};
/* Display state markers: the 3 road classes (ml/split.py order), then stopped */
static const char *const class_mark[] = {"class smooth", "class rough", "class gravel",
					 "class stopped"};
/* The same for the desk stand-in states (src/gesture.h order) */
static const char *const state_mark[] = {"state circle", "state handheld", "state shake",
					 "state still"};

static atomic_t label;           /* index into label_mark */
static atomic_t markers;         /* button presses sent as markers */
static atomic_t flash_until;     /* k_uptime_get_32() until which the LED flashes */
static atomic_t flash_colour;
static atomic_t reset_request;   /* heading reset, done by proc_thread */
static atomic_t odr_centi;       /* measured rate for the MEKF time step, 0 = not yet */

static const struct device *const imu = DEVICE_DT_GET(DT_NODELABEL(lsm6ds3tr_c));
static const struct i2c_dt_spec imu_i2c = I2C_DT_SPEC_GET(DT_NODELABEL(lsm6ds3tr_c));

static const struct gpio_dt_spec leds[] = {
	GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios), /* red */
	GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios), /* green */
	GPIO_DT_SPEC_GET(DT_ALIAS(led2), gpios), /* blue */
};

static volatile uint32_t n_samples;    /* samples fetched since start */
static volatile uint32_t fetch_errors;
static volatile uint32_t proc_drops;   /* samples the processing fell behind on */

K_MSGQ_DEFINE(proc_q, sizeof(struct sample), PROC_QUEUE_LEN, 4);

/* What proc_thread found, for the display and the status line */
struct nav_status {
	bool locked, stopped;
	float psi;                 /* rad, counter-clockwise */
	int shown;                 /* road class (or desk state) on the display, -1 none */
	uint32_t potholes, landings, turns;
	uint32_t pothole_ms;       /* k_uptime_get_32() of the last detection */
};
static struct nav_status status = {.shown = -1};
static struct k_spinlock status_lock;
static struct monitor mon;
static struct lift lift;
static struct gesture gest;

static void show_colour(uint8_t c)
{
	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_set_dt(&leds[i], (c >> i) & 1);
	}
}

static void flash(uint8_t colour)
{
	atomic_set(&flash_colour, colour);
	atomic_set(&flash_until, (atomic_val_t)(k_uptime_get_32() + FLASH_MS));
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
	if (k_msgq_put(&proc_q, &s, K_NO_WAIT) != 0) {
		proc_drops++;
	}
}

/* Processes every sample on the stream's integers, as ml/monitor.py does on a log. */
static void proc_thread(void *p1, void *p2, void *p3)
{
	struct sample s;
	struct monitor_out out;
	uint32_t centi = 0;
	int ring = -1; /* last class marker sent: 0-2 class, 3 stopped; or desk state */
	int peak_left = 0;       /* samples until a hit is complete */
	float peak = 0.0f;
	uint8_t hit_kind = ROAD_POTHOLE;
	uint32_t hit_ms = 0;

	ARG_UNUSED(p1);
	ARG_UNUSED(p2);
	ARG_UNUSED(p3);
	if (monitor_init(&mon, 1.0f / MEKF_FS) != 0) {
		printk("# ERROR: FFT init failed: no processing\n");
		return;
	}
	gesture_init(&gest);
	while (1) {
		float acc[3], gyr[3];

		k_msgq_get(&proc_q, &s, K_FOREVER);
		uint32_t c = atomic_get(&odr_centi);

		if (c != centi) { /* measured every 10 s; nominal until then */
			centi = c;
			mon.nav.dt = 100.0f / (float)c;
		}
		if (atomic_cas(&reset_request, 1, 0)) {
			nav_reset_heading(&mon.nav);
			ble_stream_mark("heading reset");
		}
		bool was_locked = mon.nav.locked;

		monitor_units(s.v, acc, gyr);
		monitor_step(&mon, acc, gyr, &out);
		if (!was_locked && mon.nav.locked) {
			ble_stream_mark("locked");
		}
		if (out.turn) {
			ble_stream_mark(out.turn > 0 ? "turn left" : "turn right");
		}
		if (out.flags & FEAT_POTHOLE) {
			hit_kind = lift_landing(&lift, &mon.nav) ? ROAD_LANDING : ROAD_POTHOLE;
			ble_stream_mark(hit_kind == ROAD_LANDING ? "detected landing"
								 : "detected pothole");
			hit_ms = k_uptime_get_32();
			peak = 0.0f;
			peak_left = PEAK_SAMPLES;
		}
		if (peak_left > 0) {
			peak = fmaxf(peak, fabsf(mon.ft.hp[(mon.ft.head + FEAT_N - 1) % FEAT_N]));
			if (--peak_left == 0) {
				road_hit(hit_kind, hit_ms, peak);
			}
		}
		lift_push(&lift, &mon.nav, gyr);

		int shown = mon.shown;

		if (!features_have_model()) {
			shown = gesture_push(&gest, acc, gyr);
			if (shown >= 0 && shown != ring) {
				ring = shown;
				ble_stream_mark(state_mark[shown]);
			}
		} else if (out.flags & FEAT_WINDOW) {
			int now = out.w.stopped ? 3 : mon.shown;

			if (now >= 0 && now != ring) {
				ring = now;
				ble_stream_mark(class_mark[now]);
			}
		}

		k_spinlock_key_t key = k_spin_lock(&status_lock);

		status.locked = mon.nav.locked;
		status.psi = mon.nav.psi;
		status.shown = shown;
		if (out.flags & FEAT_WINDOW) {
			status.stopped = out.w.stopped;
		}
		if (out.turn) {
			status.turns++;
		}
		if (out.flags & FEAT_POTHOLE) {
			if (hit_kind == ROAD_LANDING) {
				status.landings++;
			} else {
				status.potholes++;
				status.pothole_ms = hit_ms;
			}
		}
		k_spin_unlock(&status_lock, key);
	}
}

K_THREAD_DEFINE(proc_tid, 3072, proc_thread, NULL, NULL, NULL, 4, 0, 0);

/* Debounced key events, in the input thread. Button A arrives through the
 * longpress node (overlay) as INPUT_KEY_L (short) or INPUT_KEY_H (held 1.5 s);
 * its raw INPUT_KEY_A is ignored. Presses only.
 */
static void on_key(struct input_event *evt, void *user_data)
{
	ARG_UNUSED(user_data);
	if (evt->type != INPUT_EV_KEY || evt->value != 1) {
		return;
	}
	if (evt->code == INPUT_KEY_L) {
		atomic_val_t l = (atomic_get(&label) + 1) % ARRAY_SIZE(label_mark);

		atomic_set(&label, l);
		ble_stream_mark(label_mark[l]);
	} else if (evt->code == INPUT_KEY_H) {
		atomic_set(&reset_request, 1);
		flash(CYAN);
	} else if (evt->code == INPUT_KEY_B) {
		ble_stream_mark("pothole");
		road_hit(ROAD_BUTTON, k_uptime_get_32(), 0.0f);
		flash(WHITE);
	} else {
		return;
	}
	atomic_inc(&markers);
}

INPUT_CALLBACK_DEFINE(NULL, on_key, NULL);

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

/* Heading for people: degrees clockwise from the start direction, 0..360 */
static float heading_deg(float psi)
{
	float d = fmodf(-psi * 57.2957795f, 360.0f);

	return d < 0.0f ? d + 360.0f : d;
}

int main(void)
{
	struct ble_stream_stats st;
	struct nav_status ns;
	struct nav_status_view nv;
	k_thread_runtime_stats_t rt, rt0 = {0};
	uint32_t odr = 0, n0, cpu = 0;
	int64_t t0, prev, route_ms = 0, ride_shown_until = 0, nav_seen = 0;
	uint32_t ride_s = 0;  /* moving time of the last route that ended */
	bool route = false;   /* from a route's first direction until the app ends it */
	int err;

	for (int i = 0; i < ARRAY_SIZE(leds); i++) {
		gpio_pin_configure_dt(&leds[i], GPIO_OUTPUT_INACTIVE);
	}

	start_imu();
	err = ble_stream_init();
	if (err) {
		fail("Bluetooth start failed", err);
	}
	bool display = ui_init() == 0;

	t0 = k_uptime_get();
	prev = t0;
	n0 = n_samples;
	for (uint32_t tick = 1;; tick++) {
		k_msleep(100);

		int64_t now = k_uptime_get();
		atomic_val_t l = atomic_get(&label);

		ble_stream_get_stats(&st);
		nav_get(&nv);
		k_spinlock_key_t key = k_spin_lock(&status_lock);

		ns = status;
		k_spin_unlock(&status_lock, key);

		/* Ride time: moving (heading locked, not stopped) from a route's first direction
		 * until the app ends it (0x03); the display then shows it for a minute. A link
		 * timeout doesn't end the route, ROUTE_LOST_MS without directions does (no ride
		 * time then: the app may have been killed).
		 */
		if (nv.on) {
			if (!route) {
				route = true;
				route_ms = 0;
			}
			nav_seen = now;
		}
		if (route && ns.locked && !ns.stopped) {
			route_ms += now - prev;
		}
		prev = now;
		if (route && !nv.on && nv.ended) {
			route = false;
			ride_s = (uint32_t)(route_ms / 1000);
			ride_shown_until = now + RIDE_TIME_MS;
		} else if (route && now - nav_seen > ROUTE_LOST_MS) {
			route = false;
		}

		/* wrap-safe: true while the flash end time is still ahead */
		if ((int32_t)((uint32_t)atomic_get(&flash_until) - k_uptime_get_32()) > 0) {
			show_colour(atomic_get(&flash_colour));
		} else if (!st.subscribed && (tick / 5) % 2) {
			show_colour(0); /* blink at 1 Hz: not streaming */
		} else {
			show_colour(label_colour[l]);
		}

		if (display && tick % 2 == 0) { /* 5 Hz */
			struct ui_state u = {
				.locked = ns.locked,
				.heading_deg = heading_deg(ns.psi),
				.cls = ns.shown,
				.have_model = features_have_model(),
				/* a desk state shows as it is, not as STOPPED */
				.stopped = ns.stopped && features_have_model(),
				.pothole_flash = ns.potholes > 0 &&
						 k_uptime_get_32() - ns.pothole_ms < POTHOLE_FLASH_MS,
				.ble = st.subscribed ? "live" : st.connected ? "conn" : "adv",
				.potholes = ns.potholes,
				.arrived = now < ride_shown_until,
				.ride_s = ride_s,
				.hazard_m = nv.hazard_m,
				.nav = nv.on,
			};

			memcpy(u.nav_dist, nv.dist, sizeof(u.nav_dist));
			ui_update(&u);
		}

		road_poll((features_have_model() ? ROAD_REAL_MODEL : 0) |
				  (ns.stopped ? ROAD_STOPPED : 0) | (ns.locked ? ROAD_LOCKED : 0),
			  ns.shown, ns.potholes);

		if (tick % 10) {
			continue; /* the rest once a second */
		}
		if (now - t0 >= ODR_WINDOW_MS) {
			uint32_t n = n_samples;

			odr = (uint32_t)((uint64_t)(n - n0) * 100000U / (uint64_t)(now - t0));
			ble_stream_set_odr(odr);
			atomic_set(&odr_centi, odr);
			/* repeat the label, so a log that starts late still has it */
			ble_stream_mark(label_mark[l]);
			t0 = now;
			n0 = n;
		}
		/* CPU load over the last second, in 0.1 %: busy thread time / all time.
		 * Interrupts count towards the thread they interrupted (often idle).
		 */
		if (k_thread_runtime_stats_all_get(&rt) == 0 &&
		    rt.execution_cycles > rt0.execution_cycles) {
			cpu = (uint32_t)((rt.total_cycles - rt0.total_cycles) * 1000U /
					 (rt.execution_cycles - rt0.execution_cycles));
			rt0 = rt;
		}
		printk("# imu %u samples, %u.%02u Hz, fetch errors %u | %s, markers %u | ble %s, "
		       "payload %u B, interval %u us, phy %u, ll %u B | packets %u, "
		       "send errors %u, queue drops %u | nav %s, heading %d deg, %s, "
		       "potholes %u, landings %u, turns %u, proc drops %u | cpu %u.%u%% | "
		       "directions %s '%s', images %u, msgs %u, bad %u | ride %u s | "
		       "app %s, hazard %d m\n",
		       n_samples, odr / 100, odr % 100, fetch_errors, label_mark[l],
		       (unsigned int)atomic_get(&markers),
		       st.subscribed ? "streaming" : st.connected ? "connected" : "advertising",
		       st.payload_max, st.interval_us, st.tx_phy, st.tx_len, st.packets,
		       st.send_errors, st.queue_drops, ns.locked ? "locked" : "hold still",
		       (int)heading_deg(ns.psi), !features_have_model() ? gesture_name(ns.shown)
		       : ns.stopped ? "stopped" : features_class_name(ns.shown),
		       ns.potholes, ns.landings, ns.turns, proc_drops, cpu / 10, cpu % 10, nv.on ? "on" : "off",
		       nv.dist, nv.images, nv.msgs, nv.bad, (unsigned int)(route_ms / 1000),
		       road_listening() ? "listening" : "not listening", nv.hazard_m);
	}
}
