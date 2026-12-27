# road_monitor — spec (draft)

Bicycle road monitor on the XIAO nRF52840 Sense, IMU only (no GNSS):

- **Road surface classifier:** smooth / rough / gravel, plus a separate pothole event detector.
- **Heading:** relative heading and turn events from an MEKF (gyro + accel + gyro bias).
- **Display:** GC9A01 1.28" round 240×240 TFT shows heading, road class and recording status.
- **Data capture:** raw IMU streamed over BLE (Nordic UART Service) to a phone app.
- **Navigation (stage 6):** Google Maps turn-by-turn shown on the display, forwarded by a
  small Android app of ours (section 10).

`imu_ml` stays untouched as the gesture example.

**Status (2026-12-26):**
- Stage 1: done in Python, passes every synthetic scenario and the desk replay.
- Stage 2: `display_test` runs on the board with correct serial output; not yet looked
  at on a display.
- Stage 3: the logger runs on the board (208.44 Hz on the clean SDK); tag
  `stage3-logger`.
- Stage 4: the pipeline is built and passes end to end on synthetic rides; no real
  rides yet.
- Stage 5: the firmware's C matches the Python sample by sample on the PC. First run on
  the board 2026-12-26 (with stage 6b): 208.5 Hz, 0 fetch errors, 0 processing drops,
  heading locks; CPU ~10% at rest without a phone. Not yet checked: the display, phone
  streaming, turns, potholes. No trained model yet.
- Stage 6: 6b (board side) built and flashed, 467 KB flash, 140 KB RAM; its receiver
  passes the host test. The app (Gemini, plus two rounds of review fixes) compiles, passes
  29 JVM tests and runs on the S24 (Android 14). Its test pattern reached the board:
  MTU 247, 98 messages, 4 images, 0 bad, 0 processing drops; the board went back to the
  heading view 15 s later. Not yet seen on the display; no Maps capture (6a) yet.

## 1. Bike-specific facts the design depends on

1. **Mount on the frame** (seat post / top tube), rigid, same spot for training and riding.
   The handlebar turns with steering, so heading measured there would include steering angle.
2. **The accelerometer only measures gravity when the bike isn't accelerating.** Two cases
   fool it, and they look different:
   - **Braking / sprinting:** 0.4–0.6 g of braking tilts the apparent vertical by 22–31°,
     while the gyro reads almost nothing. `‖a‖` rises only to 1.08–1.17 g.
   - **Steady banked turn:** gravity + centripetal points along the leaning bike, so a
     20° lean reads "upright". `‖a‖` rises only to 1.064 g, but `‖ω‖` is clearly non-zero.
     Trusting the accel here under-measures turns by cos(lean) (90° reads ~85°).

   So the accel update is **gated on both** `|‖a‖ − g|` (braking, sprinting, bumps) **and**
   `‖ω‖` (steady turns). While gated, the gyro carries the attitude (it measures braking
   pitch and turn lean correctly). Refinements:
   - **Block averages, one update per block.** Average accel and gyro over blocks of
     ~0.25–0.5 s and do one gated update per block (2–4 Hz). Road vibration is zero-mean,
     so averaging removes it; a gate on raw accel would reject almost every update on
     gravel and leave the filter on gyro only. The gate and the measurement come from the
     same samples, so they are aligned in time. (A 0.5 s low-pass updated at 208 Hz would
     feed the filter ~100 near-identical measurements per time constant: it treats them as
     independent and becomes overconfident. And a gate on instantaneous `‖ω‖` would reopen
     while the low-pass still held the turn.)
   - Gate on the block's **yaw rate** (heading change over the block, bias-corrected,
     about the true vertical), not `‖mean ω‖`. Pedalling rocks the bike about a
     horizontal axis at ~0.3 rad/s; a 0.31 s block doesn't average that out, so the
     `‖mean ω‖` gate rejected 64% of gravel blocks in the simulator and did worse than
     no gate. A turn's yaw rate is what fools the accel, and it persists.
     (2026-12-26, `ml/test_mekf.py`; README exercise 3.)
   - In a steady turn the accel's apparent lean is ≈ v·ω/g, so a tolerated error ε at top
     speed v_max gives ω_thr ≈ ε·g/v_max (2° at 10 m/s ≈ 2 °/s). The raw gyro bias alone
     is ~4.5 °/s, so the gate must use bias-corrected ω.
   - Gentle braking (0.1 g → `‖a‖` = 1.005 g) is invisible to any magnitude gate, so the
     accel correction must also be **slow** (time constant of seconds, via its noise R).
   - **Compare `‖a‖` with a measured g, not 9.81.** At rest this board reads 10.14 m/s²
     with gravity on Z and 9.79 on Y: Z reads ~0.33 m/s² (0.034 g) high, about 7× the
     0.005 g of gentle braking (measured 2026-12-25, still recordings and a car drive).
     Use the `‖a‖` averaged over the power-on stillness window as g; that holds because
     the frame mount doesn't move. A 6-position offset calibration would remove it fully.
3. **Pedalling shows up below ~5 Hz.** Cadence 60–90 rpm = 1–1.5 rev/s. Lateral rocking is
   at 1× cadence, but vertical pedal force peaks twice per revolution (left + right
   downstroke) → **2–3 Hz**, plus harmonics. Road bands therefore start at **5 Hz**, not 3.
   (Expected from biomechanics; confirm on the first ride's spectrum.)
4. **Gyro bias calibration needs real stillness.** At power-on, wait for a **low-variance
   window** (gyro std below threshold for ≥ 1 s) before locking the bias. Don't just
   average the first seconds after boot, because you may still be mounting the bike. The
   display shows "hold still" until it locks.
   At stops the bike is held, not still: refine the bias with a **zero-rate update (ZARU)**
   from the *mean* gyro over the stop (tolerates hand tremor). Use only the settled middle
   of the stop (skip ~1 s at each end): putting a foot down leans the bike, and 5° of slow
   drift over a 10 s stop is 0.5 °/s, as large as the bias change being corrected.
5. **No speed signal.** Vibration grows with speed; use band-energy *ratios* (spectral
   shape) more than absolute energy, and train across the normal speed range.
   Expected weakest pair: gravel vs rough. Later fix if needed: wheel-magnet speed sensor.
6. **Range:** potholes can exceed 8 g → accel ±16 g; gyro ±1000 °/s.
7. **No magnetometer → yaw and part of the gyro bias are unobservable.** Accel updates see
   roll/pitch only, so the bias component **along the world vertical** can't be corrected
   while riding. Its covariance grows without bound, and in turns (when the leaning bike
   mixes axes) it can leak into roll/pitch. Handling:
   - ZARU at stops and at power-on anchors **all 3** bias axes.
   - Keep the bias process noise Q_b small, so P grows slowly between stops.
   - The unobservable direction is the vertical **in body coordinates**, which depends on
     how the board is mounted. So don't freeze a fixed body axis ("P_bz"); cap the bias
     block of P instead.
   - Heading is relative and drifts: every 0.1 °/s of residual vertical bias is 6°/min.
     Turns over a few seconds are accurate. Road features use only yaw-free quantities.

## 2. Architecture

```
IMU ~208 Hz (data-ready IRQ, P0.11, pulsed) ─► MEKF predict (gyro − bias) ─► q, bias
                                               MEKF update (block-mean accel, 2–4 Hz, GATED) ─┘
                                               ZARU update (when stopped) ────────────────────┘
   ├─► heading (yaw about true vertical, relative) + turn events ──────────────► display, BLE
   ├─► road signal r = ‖a‖ − g (orientation-free, no MEKF) ─► N = 256 (1.23 s), hop 128 (0.62 s)
   │      ─► subtract mean ─► Hann window ─► arm_rfft_fast_f32 (0.81 Hz/bin)
   │      ─► band energies 5–10 / 10–20 / 20–50 / 50–100 Hz + RMS (band sum)
   │         + peak/RMS of r high-passed at 5 Hz ─► log
   │      ─► [stopped? hold last class] ─► softmax ─► smooth / rough / gravel ──► display, BLE
   ├─► r spike detector (1 s refractory) ─► pothole event ────────────────────► display, BLE
   └─► stopped detector: gyro std below threshold AND 5–100 Hz r RMS below floor for ≥ 1 s
          ─► classifier shows "stopped" / holds last class; triggers ZARU; gates power-on calibration
BLE NUS ─► phone app logs one file per ride (raw 6-axis + markers) ─► PC: train.py
```

- **One stopped detector, three uses:** classifier gate, ZARU bias update, power-on
  calibration. Without the gate, at a red light all bands drop to sensor noise and the
  class would flip at random. It uses gyro **std**, which doesn't depend on the bias:
  before calibration, raw `‖ω‖` already includes ‖bias‖ ≈ 0.079 rad/s (4.5 °/s).
- **Road signal without the MEKF.** The bands start at 5 Hz, so braking and cornering
  (< 2 Hz) are already removed. In a lean, bumps act along the bike's plane, not the world
  vertical, so projecting on the vertical would shrink them by cos(lean). `‖a‖` needs no
  orientation (same lesson as `imu_ml`'s magnitude features) and keeps the MEKF off the
  classifier's critical path. Alternative: the sum of the 3 axes' band energies. Both come
  from the logged raw data, so the choice is made in Python on the first rides.
- **Mean removal + Hann window** stop DC and pedalling energy leaking into the 5–10 Hz band.
  RMS and peak/RMS exclude pedalling too: RMS is the band sum (Parseval), peak/RMS is taken
  after a 5 Hz high-pass (one biquad). A 256-point real FFT is ~100–150 µs on the M4F with
  `CONFIG_FPU=y` (to be measured).
- **Top band:** 50–100 Hz reaches the 104 Hz Nyquist limit, where the chip's own filter is
  rolling off. Treat it as a learned feature, not a calibrated 50–100 Hz measurement.

### Threads and sampling

Priority high → low: IMU + MEKF predict (every sample; accel update per block) →
features/classifier (every hop) → BLE TX → display (≤ 5 Hz, partial redraws only).
Display SPI uses DMA, so rendering never blocks sampling.

**Data-ready stall (found in the driver source):** `lsm6dsl_trigger.c` re-arms the
interrupt as *edge*-triggered after each handler, without rechecking the line level.
Accel and gyro ready are OR'd on INT1 and latched. If either becomes ready while the
interrupt is disarmed, the line stays high, no new edge comes, and **sampling stops
forever.** Fixes:
1. After `device_init()`, set `DRDY_PULSED` (reg `0x0B`, bit 7): every sample gives a
   fresh ~75 µs pulse, so a late read can't jam the line.
2. The driver routes **both** accel-ready and gyro-ready to INT1 (`lsm6dsl_init_interrupt`),
   which in pulsed mode may give two pulses per sample. In the same step, clear
   `INT1_DRDY_XL` (reg `0x0D`, bit 0) so only gyro-ready remains: one pulse per sample.
3. A sample counter, reported over BLE and on the debug console.
4. No watchdog: pulsed mode makes the stall impossible, and a fetch from a second thread
   would race the driver thread over its unlocked sample buffers. The counter shows any failure.

**Measured rate:** the IMU's ~208 Hz comes from its own oscillator, not the nRF's
32.768 kHz crystal (50 ppm, `K32SRC_XTAL=y`). Measure the real rate against `k_uptime`
and use it for the MEKF time step and for Hz per bin; send it in the stream (section 5).
A 2% rate error is a 2% error on every turn.

IMU bring-up order (lessons from `imu_ml`): `wait_for_imu()` → `device_init()` (applies
ranges and ODR from Kconfig) → raw writes: `DRDY_PULSED`, INT1 = gyro-ready only →
`sensor_trigger_set()`.
The trigger handler runs in the driver's own thread (not an ISR), so fetching there is
fine, **but only with** `CONFIG_LSM6DSL_TRIGGER_OWN_THREAD=y` (`imu_ml` builds with
`TRIGGER_NONE`). It is a cooperative thread (priority 10) with a 1024 B default stack;
the MEKF runs there, so raise the stack and check it with the thread analyzer.

Kconfig the design depends on. The FPU is **off** by default on this board; without it,
all float maths runs ~10× slower in software. (Comments go on their own lines: Kconfig
reads a trailing comment as part of the value.)

```conf
CONFIG_FPU=y
# IMU, feature and LVGL threads all use floats
CONFIG_FPU_SHARING=y
# arm_rfft_fast_f32
CONFIG_CMSIS_DSP=y
CONFIG_CMSIS_DSP_TRANSFORM=y
CONFIG_LSM6DSL_TRIGGER_OWN_THREAD=y
CONFIG_LSM6DSL_THREAD_STACK_SIZE=2048
# ±16 g, ±1000 °/s, 208 Hz (ODR index 5) for both sensors
CONFIG_LSM6DSL_ACCEL_FS=16
CONFIG_LSM6DSL_GYRO_FS=1000
CONFIG_LSM6DSL_ACCEL_ODR=5
CONFIG_LSM6DSL_GYRO_ODR=5
```

## 3. Display (GC9A01)

No driver to write: Zephyr has `galaxycore,gc9x01x`. Seeed's round display shield
(`boards/shields/seeed_xiao_round_display`) uses the same chip; copy its display node,
not the whole shield (it also has touch, RTC, SD).

### Wiring

| Module | XIAO | nRF pin | Note |
|---|---|---|---|
| VCC | 3V3 | — | onboard LDO (U3); backlight is always on (no BL pin) |
| GND | GND | — | |
| SCL | D8 | P1.13 | SPI SCK (**was l2_e2 button1 — move that button**) |
| SDA | D10 | P1.15 | SPI MOSI |
| DC | D3 | P0.29 | same as Seeed shield |
| CS | D1 | P0.03 | wire it even though optional (resync after glitches) |
| RST | D2 | P0.28 | wire it even though optional (deterministic init) |

### Display overlay (verified against Zephyr 4.4; builds in `display_test`)

```dts
#include <zephyr/dt-bindings/mipi_dbi/mipi_dbi.h>
#include <zephyr/dt-bindings/display/panel.h>

/ {
	chosen {
		zephyr,display = &gc9a01_lcd;
	};

	mipi_dbi_lcd {
		compatible = "zephyr,mipi-dbi-spi";
		spi-dev = <&xiao_spi>;
		dc-gpios = <&xiao_d 3 GPIO_ACTIVE_HIGH>;
		reset-gpios = <&xiao_d 2 GPIO_ACTIVE_LOW>;
		write-only;
		#address-cells = <1>;
		#size-cells = <0>;

		gc9a01_lcd: gc9a01@0 {
			compatible = "galaxycore,gc9x01x";
			reg = <0>;
			mipi-max-frequency = <DT_FREQ_M(8)>;
			mipi-mode = "MIPI_DBI_MODE_SPI_4WIRE";   /* string in Zephyr 4.4 */
			pixel-format = <PANEL_PIXEL_FORMAT_RGB_565>;
			width = <240>;
			height = <240>;
			display-inversion;
		};
	};
};

&xiao_spi {   /* = spi2; board default is legacy nordic,nrf-spi (no DMA) */
	compatible = "nordic,nrf-spim";
	status = "okay";
	cs-gpios = <&xiao_d 1 GPIO_ACTIVE_LOW>;
};
```

### Limits

- **Speed:** full frame = 240×240×16 bit ≈ 0.92 Mbit ≈ 115 ms at 8 MHz (~8 fps).
  Fine for a dashboard with partial updates. SPIM3 (32 MHz) only if ever needed.
- **RAM:** a full framebuffer would be 115 KB of 256 KB. Use LVGL partial buffers (1/10 screen ≈ 11.5 KB).
- **Sunlight:** TFT is hard to read in direct sun; design for big shapes/colours, not small text.
- **Power:** backlight always on; current measured in stage 2.
- **Battery (2026-12-26):** a 1S LiPo, 802030 (~8 × 20 × 30 mm, typically 400 mAh; check
  the label), soldered to the XIAO's BAT+/BAT− pads. Use a cell with a protection board:
  the XIAO's charger (BQ25101) has no low-voltage cut-off and the firmware never sleeps.
  A slide switch in BAT+ turns the board off (USB then charges only with it on). Charge
  current is the default 50 mA (~8 h from empty); P0.13 low would give 100 mA. The
  overlay holds VBAT_ENABLE (P0.14) low, as Seeed asks while a cell is connected; that
  also puts battery/3 on P0.31 for a level reading later. Runtime estimate 10–20 h with
  the display, to be replaced by a measurement.

### UI

- **Outer ring colour = road class** (8 px): mint smooth, amber rough, tan gravel, grey
  stopped, dark track = none yet; flashes red on a pothole. The class name sits at the top
  in the same colour.
- **Centre:** a filled chevron pointing the heading (0° = direction at start/reset) and
  the degrees in grey below; "hold still" until bias locks.
- **Status row, alerts only** (chosen from 4 rendered options): nothing while all is
  well; a grey Bluetooth icon when no phone is connected; a warning sign and count once
  potholes were detected. The recording label stays on the LED. (The old "BLE live |
  smooth | P 2" text line ran into the ring.)
- **Nav view** (section 10): Maps' arrow, the distance in Montserrat 48 with the unit in
  20, the instruction image; class name and status row hidden. **Distance graphic:** the
  ring counts down to the turn: dark track, with the class colour shrinking towards the
  top over the last 500 m (or the whole leg if shorter). The board reads metres from the
  distance text (`nav_distance_m`: m, km, ft, yd, mi; "1,2 km" too); a new leg starts
  with a new arrow or when the distance jumps up. Chosen from three rendered options (an
  arc inside the ring and a 5-segment bar were the others).
- **Ride time:** moving time (heading locked, not stopped) from a route's first direction
  until the app ends it (`0x03`); then the centre shows RIDE TIME h:mm for 60 s. A link
  timeout doesn't end the route; 10 min without directions does, with no ride time (the
  app may have been killed). The board can't tell arrival from a cancelled route.
- **Redesign 2026-12-26**, judged on PC renders (`tools/ui_preview/render.py`: the real
  `ui.c` on LVGL 9.5 built with host clang), not on the display yet. Fonts 14, 20 and 48:
  550 KB flash in all.

### Troubleshooting

Backlight on but black → check DC/RST, then logs. Colours inverted → remove `display-inversion`.
Red/blue swapped → byte order / RGB-BGR, not wiring. Works at 1 MHz but not 8 → shorten wires.

## 4. Pins, buttons and the rest of the overlay

| XIAO | nRF | Use |
|---|---|---|
| D0 | P0.02 | **button B: pothole marker** (moved from P1.13) |
| D1, D2, D3 | P0.03, P0.28, P0.29 | display CS, RST, DC |
| D4, D5 | P0.04, P0.05 | free (i2c1; keep for a future speed sensor) |
| D6 | P1.11 | free (uart0 TX) |
| D7 | P1.12 | **button A: label / record** (l2_e2 button0, already wired) |
| D8, D10 | P1.13, P1.15 | display SCK, MOSI |
| D9 | P1.14 | reserved (claimed by spi2 pinctrl as MISO) |
| — | P0.11 | IMU data-ready interrupt (internal) |

Overlay additions on top of the display section:

```dts
&lsm6ds3tr_c {
	zephyr,deferred-init;   /* first I2C transfer after boot hangs (imu_ml README) */
};

&uart0 {
	status = "disabled";    /* D7 is its RX pin; the console is USB */
};

/ {
	buttons {
		compatible = "gpio-keys";
		button_a: button_a {
			gpios = <&xiao_d 7 (GPIO_PULL_UP | GPIO_ACTIVE_LOW)>;
			label = "label / record";
		};
		button_b: button_b {
			gpios = <&xiao_d 0 (GPIO_PULL_UP | GPIO_ACTIVE_LOW)>;
			label = "pothole marker";
		};
	};
};
```

The PDM microphone stays powered off. Upstream doesn't mark its regulator always-on; only
the local SDK edit does (see section 9).

## 5. Field labelling and BLE (bike: no PC, no file renaming mid-ride)

- **Button A** cycles the label: off → smooth → rough → gravel → off. The display shows it
  large (in the stage 3 logger, before the display is integrated, the onboard RGB LED
  shows it). Each change sends a marker `# label gravel` in the stream.
  **Held ≥ 1.5 s** it resets the heading to 0° instead (stage 5; the label then changes
  on release of a short press).
- **Button B** sends `# pothole`. It's a **look-back** marker: you press it 0.5–1.5 s
  *after* the impact, once it's safe to take a hand off. `ml/split.py` places the event at
  the largest `r` peak within **[−2.5 s, +0.5 s]** of the press.
- One phone log file per ride. `ml/split.py` cuts it into labelled segments by marker and
  drops ~2 s on each side of a label change (presses lag the surface change).
- **BLE packets:** fill each notification with as many whole samples as fit in
  `bt_gatt_get_mtu(conn) − 3` bytes. Request ATT MTU 247 + data-length extension, but
  phones don't always grant it (185 is common on iPhones). Each packet starts with a
  **sequence number**, so drops are visible instead of silent. One notification per
  sample (208/s) would be fragile on phones.
- **Payload:** start with integer text (mg, mdps), ~7 KB/s: readable, and any phone serial
  app can log it. A line is ~33 B while riding (the gyro bias alone is 1000–4000 mdps and
  turns reach 5 digits), so only ~5–7 lines fit per packet, not a fixed 8. Switch to binary
  int16 (~2.5 KB/s; e.g. 20 samples × 12 B + 2 B seq = 242 B at MTU 247) if the sequence
  numbers show drops on your phone.
- **Rate header:** send the measured IMU rate (`# odr 207.6`) every 10 s, so a log that
  starts late still has it.
- **Fallback:** the onboard 2 MB QSPI flash (`p25q16h`) holds ~14 min of binary 208 Hz data
  (12 B × 208/s).

## 6. Key decisions

| Decision | Choice | Why |
|---|---|---|
| MEKF state | attitude error (3) + gyro bias (3) | standard; 6×6, about 20–50 µs per step on the M4F with `CONFIG_FPU=y` (off by default here) |
| Measurement updates | block-mean accel, one update per 64-sample block (3.3 Hz), gated on `‖ā‖` vs g and the bias-corrected yaw rate of the same block; ZARU when stopped | braking and banked turns both fool the accel; one update per block keeps measurements near-independent and the gate aligned with them; ZARU anchors the vertical bias |
| Filter rate | 208 Hz nominal; measured rate used as the time step | fast bike turns; integration accuracy; the IMU clock isn't the nRF crystal |
| Sampling | data-ready IRQ in the driver's own thread, pulsed DRDY, INT1 = gyro-ready only, sample counter | avoids the driver's edge-IRQ stall; one pulse per sample; drops are counted; no second fetch path |
| Road signal | `r = ‖a‖ − g` (default) or the 3-axis band-energy sum, chosen in Python on the first rides | orientation-free; bands ≥ 5 Hz already remove braking/cornering; keeps the MEKF off the classifier's path |
| Features | N=256 mean-removed Hann FFT; log band energies from 5 Hz + RMS (band sum) + crest of the 5 Hz high-passed `r` | road texture is spectral; ratios fight the speed problem; 5 Hz clears 2× cadence, for every feature |
| Stopped handling | one detector (gyro std + band RMS) → classifier hold, ZARU, calibration gate | band ratios are noise at a standstill; std works before the bias is known |
| Classifier | existing softmax pipeline | proven in imu_ml; trains in seconds |
| Training data | raw 6-axis over BLE; MEKF + features in Python | one dataset, re-tunable without re-riding |
| Python/C parity | float32 replay + board-vs-PC on the same stream | same method that verified imu_ml's features |
| Display | Zephyr gc9x01x + LVGL, partial buffers, SPIM DMA | no custom driver; RAM-safe; never blocks sampling |
| Flash runner | `set(BOARD_FLASH_RUNNER uf2)` **unconditional**, before `find_package` | the `if(BOARD MATCHES ...)` form is always false under sysbuild (verified) |

## 7. Stages (each verified before the next)

| # | Work | Verified by | Flashes |
|---|---|---|---|
| 1 | `ml/mekf.py` (in parallel with stages 2–3) | **Synthetic scenarios with known truth:** still, 90° turns, 0.5 g braking for 3 s, 20° banked turn for 5 s, gravel-like vibration. Tilt and heading error with vs without the gate (your gating rule). Then replay desk recordings: bias → ~(0.02, −0.068, 0.034) rad/s, heading flat | 0 |
| 2 | Display bring-up: `display_test`, then LVGL hello (independent; any time before stage 5) | white circle fills screen; LVGL label visible; current draw measured | 1–2 |
| 3 | **Logger:** `road_monitor` with ~208 Hz pulsed DRDY, Kconfig ranges/ODR, measured rate, BLE NUS (MTU-sized packets + seq + rate header), buttons, label markers, label on the RGB LED, USB serial; **built on the clean SDK** (section 9) | sample counter stable at the measured rate; BLE seq has no gaps; markers present; IMU still powers up without the SDK edits | 1 |
| 4 | Ride and record (labelled). In Python: confirm the pedalling spectrum, choose the road signal, re-run `mekf.py` on real braking and turns, train road classes + stopped gate + pothole detector | held-out test **by ride**; pothole look-back alignment checked; gate holds on real braking and turns | 0 |
| 5 | `road_monitor` full: `src/mekf.c`, features, classifier, pothole detector, display | float32 replay == Python; "rotate 90° on desk" test; live check on a known route | 1–2 |
| 6 | Google Maps directions on the display: Android app + board nav service (section 10) | 6a–6c in section 10 | 1 |

Collecting rides is the slowest step and needs only the logger, because the MEKF and the
features run in Python on the raw data. So the logger comes before any on-board MEKF, and
stage 1 is checked on real rides, not only synthetic ones.

Learning piece reserved for you: the **accel gating rule** (stage 1), tested against the
braking and banked-turn scenarios. Starting point: section 1, fact 2.

## 8. Open risks

- BLE throughput depends on the phone (sequence numbers will show it; fallback: binary or QSPI).
- Without speed, rough-fast vs gravel-slow may stay confused (fallback: wheel speed sensor on D4/D5).
- Pedalling at 2× cadence is expected from biomechanics, not yet measured on your bike.
- RAM/flash for BLE + LVGL + app: measured at stage 5, 465 KB of 788 KB flash (57.6%)
  and 118 KB of 256 KB RAM (44.9%); a trained model adds ~0.2 KB.
- l2_e2's button1 is on P0.02 (D0) in its overlay now; the wire must move there too.
- **Decided 2026-12-26:** a turn event is a heading change ≥ 45° within 4 s, then 5 s
  refractory after which the window restarts, so one corner gives one event
  (`TURN_*` in `ml/mekf.py` and `src/mekf.h`; a 180° U-turn over 10 s gives one event).
  Heading reset to 0°: hold button A ≥ 1.5 s (Zephyr `input-longpress`; a short press
  still cycles the label, now on release).
- The stopped detector's thresholds are calibrated per training set: rms in the density
  valley above the stillness cluster, gyro std at 2× the 95th percentile of the quiet
  windows (Otsu split smooth from rough instead: stops are only ~10% of windows).
- Gentle acceleration (0.05–0.1 g for 10+ s) still tilts the estimate by ~2–3°: no gate
  can see it (spec 1.2). It doesn't touch the road features; heading error stays < 1°
  per 360° of turns in the simulator.

## 9. Repo hygiene found during review

- **Local SDK edits:** `3.4.3/zephyr/boards/seeed/xiao_ble/xiao_ble_nrf52840_sense.dts`
  has 3 added lines (mic regulator always-on; IMU regulator `status`/always-on). The SDK
  folder isn't in git, so a fresh checkout would build differently. Upstream keeps the IMU
  regulator on via `regulator-boot-on`. Plan: revert the file
  (`git -C 3.4.3/zephyr checkout -- boards/seeed/xiao_ble/xiao_ble_nrf52840_sense.dts`)
  and put anything still needed in app overlays. **Done** (2026-12-26): reverted; the
  patch is kept in `road_monitor/sdk-local-edits.patch`; the IMU still powers up
  (208.44 Hz on the stage 3 logger).
- **Broken UF2 runner snippet** in Blinky, l2_e2, lsm6dsl, imu_test, imu_ml, tflm_hello:
  their `runners.yaml` says `nrfutil`, so `west flash` would fail. Manual UF2 copying is
  unaffected. **Fixed** (2026-12-26) with the one-line unconditional form above.

## 10. Stage 6: Google Maps directions on the display (plan, 2026-12-26)

Google Maps does the routing on the phone. A small Android app of ours reads Maps'
navigation notification and writes the next instruction to the board over the existing
BLE link. The display's centre shows it; the ring (road class, pothole flash), class name
and status line stay. Android only: iOS doesn't let apps read other apps' notifications.
Gadgetbridge isn't used; it reads the same notification, but only feeds the watches it
knows.

```
Google Maps (navigating) ─► ongoing notification
  └─► app: NotificationListenerService ─► foreground service ─► BLE write
        └─► board: nav GATT service ─► staging buffer ─► main loop (5 Hz) ─► LVGL nav view
```

### Key decisions (proposed)

| Decision | Choice | Why |
|---|---|---|
| Source | Maps' ongoing navigation notification, read by a `NotificationListenerService` | Maps has no public turn-by-turn API; Gadgetbridge and Chronos read the same notification |
| Fields | **Confirmed by the first 6a capture** (S24, Android 14, 2026-12-26; 3 routes started, no turns ridden yet): category `navigation` on every navigation post; title = distance (`"0 m"`, U+00A0 between number and unit); text = instruction; sub-text = `"39 min · 2.8 km · 23:52 ETA"`; large icon = arrow, 90×90 white on transparent. Maps first posts "Starting navigation…" with no arrow and no text: the parser skips posts without both | Maps changes its layout; "Live Updates" on Android 16 already did (Gadgetbridge issue #5420); this phone is on Android 14 |
| Turn arrow | Forward Maps' own arrow image, not a recognised turn type: the phone scales it to ≤ 80×80 8-bit alpha (6.4 KB), sent only when it changes; the board draws it as an LVGL A8 image tinted with `image_recolor` (LVGL 9.5's software renderer blends A8 as a mask in the recolour colour) | covers every manoeuvre Maps has (roundabout exits, ferries); no icon table to keep up to date; no language parsing |
| Instruction text | Rendered on the phone into an alpha image ≤ 144×32 (4.6 KB; fits inside the ring above the status line), one or two lines, sent only when it changes | Android's text engine handles any language and street name; the board's Montserrat fonts are ASCII-only (ş, ğ, ı would show as boxes) |
| Distance | Short text (`"120 m"`, `"1,2 km"`), Montserrat 28 | changes every few seconds, so it must stay small; digits and units are ASCII in English and Turkish |
| BLE | One new GATT service with one write-without-response characteristic, next to NUS on the same link; the board stays peripheral with 1 connection | Android shares one link between apps, so a serial logger app can stay connected at the same time |
| Messages | Protocol v1 below: distance text, image chunks, end | an image is shown only once every byte of one id has arrived; a lost chunk keeps the old image; sizes over the slot are rejected |
| Radio when not logging | **Deferred:** keep the 15–30 ms interval. A 100–200 ms interval while the raw stream isn't subscribed would save well under 1 mA (estimate) against an always-on backlight, and slow image transfers | revisit if the backlight becomes switchable |
| Board threading | Each slot has its own staging buffer, filled in the Bluetooth RX thread under a mutex (`src/nav.c`, `src/nav_proto.c`); the main loop's UI update copies finished images in | LVGL is touched only from main; the IMU and processing threads never wait. Per-slot staging because the text image follows the arrow within milliseconds, before the 5 Hz display loop could empty a shared buffer; a mutex because both sides are threads and a 6.4 KB copy shouldn't hold interrupts off |
| Screen | The nav view (arrow, distance, text) replaces the heading arrow and degrees while messages arrive; heading view again after `0x03` or 15 s without a message | the road monitor stays visible during navigation |
| App | Kotlin, the platform BLE API (no libraries), foreground service of type `connectedDevice`, sideloaded APK | fewest moving parts; Play Store rules on notification access don't apply to a personal app |

RAM: (arrow 6.4 KB + text 4.6 KB) × 2 (staging and display) = 22 KB; the build went from
118 to 140 KB of 256 KB.

### Protocol v1 (app → board)

Service `96380001-d9a3-4efa-ab9b-09316d025c94`, one characteristic
`96380002-d9a3-4efa-ab9b-09316d025c94` (write, write without response). One write is one
message of at most ATT MTU − 3 bytes (244 at MTU 247). Numbers are little-endian.

| Type | Bytes | Meaning |
|---|---|---|
| `0x01` distance | `01`, then 1–16 B of ASCII | distance to the next turn, shown as sent (`"120 m"`); the app replaces non-ASCII characters with `?` |
| `0x02` image chunk | `02`, slot, id, w, h, offset (u16), then pixels | slot 0 = arrow (w, h ≤ 80), slot 1 = instruction text (w ≤ 144, h ≤ 32); pixels are 8-bit alpha (0 = background, 255 = full colour), row by row, w·h bytes per image |
| `0x03` end | `03` | navigation ended: back to the heading view |
| `0x04` hazard | `04`, metres (u16) | a known pothole ahead (section 11); `FFFF` = none; ends by itself 4 s after the last one; independent of navigation |

- Offset 0 starts an image. Each later chunk must have the same slot, id, w and h, and
  start exactly where the previous chunk ended; otherwise the board drops that image and
  waits for the next offset 0. The image appears once all w·h bytes are in.
- The app gives each new picture in a slot the next id (mod 256). A complete image whose
  id is already shown is ignored, so re-sending costs no redraw.
- While navigating, the app sends `0x01` on every Maps update and at least every 5 s, and
  re-sends both images every 30 s (this covers a board reset). The board returns to the
  heading view after 15 s without a message.

### Steps

| # | Work | Verified by | Flashes |
|---|---|---|---|
| 6a | **Capture app:** notification listener only, no BLE. Saves every Maps notification (all extras, icons as PNG) to a file and shows the parsed fields and both rendered images | one real cycling navigation on your phone with left, right and roundabout turns: each field identified; arrow and text images readable at board size; Live Updates checked on and off | 0 |
| 6b | Board: nav service, message assembler, nav view. **Built and flashed 2026-12-26** with stage 5 | host C test of the assembler (`tests/nav_test.c`: in order, out of order, missing, repeated, oversize, resends, end, timeout; **passes**, and fails on 3 deliberately broken variants); the app's "Send test pattern" (replaces the planned `tools/nav_send.py`): status line `images 2, bad 0`, arrow and text on the display; no new IMU sequence gaps while images arrive | 1 (done) |
| 6c | App: BLE link, forwarding, reconnect, background survival | real Maps navigation with the phone screen off for 10 min: board matches the phone within 1 s; link recovers after a board reset | 0 |

Later, not in stage 6: the app saves the IMU stream per ride (replacing the serial terminal
app) and adds phone GPS fixes to it. That gives a pothole map, and an absolute heading
(GPS course over ground anchors the MEKF's relative heading while moving).

### Risks

- Maps changes its notification. The 6a capture screen stays in the app for re-checking
  after Maps updates.
- Android 16 Live Updates (Pixels first) changes the layout. Until the parser handles it,
  turn it off in Settings → Apps → Maps → Notifications.
- Samsung's battery saver (your S24) stops background apps: set the app's battery use to
  Unrestricted (Settings → Apps → Road Nav → Battery).
- Captures (and later GPS logs) contain street names near home: keep them out of git.
- The app is built in Android Studio with Gemini from
  [ANDROID_APP_PROMPT.md](ANDROID_APP_PROMPT.md), in `road_monitor/android/`. Gemini's
  code gets the same checks as ours: the protocol tests in the prompt, then the 6a capture.
  A read-through review of milestones 1 and 2 (2026-12-26) found 9 bugs and several
  device risks. They're in [ANDROID_APP_FIXES_PROMPT.md](ANDROID_APP_FIXES_PROMPT.md),
  the follow-up for Gemini. One of them comes from the first prompt's own image rule: a
  white arrow on a transparent background could be inverted to nothing.

## 11. Pothole map, warnings and council reports (2026-12-26)

**Goal:** a map of the potholes on the user's rides; an optional warning before a known
one; an optional report to the council, with locations.

```
board: hit > 2 g ─► wheelie check ─► notify {kind, age, peak} ─► phone: place on GPS track
   ▲                                                              ├─► merge into spots (the map)
   └── 0x04 "pothole in 40 m" ◄── spot ahead on the GPS course ◄──┤
                                                                  └─► the user reviews ─► council
```

| Decision | Choice | Why |
|---|---|---|
| Who does what | The board detects; the phone locates, stores, warns and reports | the board has no GPS; the phone already runs Road Nav during rides |
| Position | The phone keeps its last minutes of GPS fixes and interpolates at (receive time − age); for button B, 1 s earlier | hits wait in the board's queue (32) while disconnected; phone GPS is good to ~3–5 m |
| One pothole or two | Hits riding the same way (within 90°) and within 2.5 × the GPS accuracy (8–15 m) are one spot; its place is the average of the passes | two passes differ by up to ~2.5 × the accuracy; the other side of the road is another pothole, and the council needs to know which |
| Real pothole? | **Confirmed** after a second pass 10 min or more later, or a button B press; otherwise only "seen once". Hits below 1.5 m/s, without good GPS around them, or tagged as a landing are left out. A clean pass proves nothing: riders steer around known potholes. The rider deletes repaired ones | one hit can be a kerb or a drain cover (Boston's Street Bump found those most often); combining passes is what the literature recommends |
| Warning | Off by default; confirmed spots only, same direction (45°), within 8 m of the line of travel, 5 s ahead (20–60 m) | early enough to steer, late enough to matter |
| Council | **FixMyStreet**, one report per spot: Road Nav opens its report form in the browser with the place, title and facts filled in (checked 2026-12-26). The rider sees reports already made there, adds a photo and submits. Also: the map as KML (Google My Maps) or GeoJSON | it routes to the right council anywhere in the UK; nothing is sent without a person; Road Nav needs no internet permission and never handles a name or email. Its `POST /import` would need both; its Open311 API is read-only; its rules forbid flooding, so no bulk sending |
| Collective map | First: all of one user's rides. Several users: merge exported files; a shared server only if that proves useful | a server means accounts, location data protection and moderation |
| Privacy | Location only while forwarding runs; everything stays on the phone until exported or reported; only the spots are shared, never the ride's track | ride tracks show home and habits |
| Stand-in states | The board flags them (no `ROAD_REAL_MODEL`): the app must never report a road class without that flag | SHAKE is not a road condition |

### Road channel (board → app)

Characteristic `96380003-d9a3-4efa-ab9b-09316d025c94` (notify) in the nav service, little-endian:

| Type | Bytes | Meaning |
|---|---|---|
| `0x81` state | `81`, flags, class, potholes (u16) | on change and every 10 s. Flags: 1 = real road model, 2 = stopped, 4 = heading locked. Class: 0 smooth, 1 rough, 2 gravel; without flag 1: 0 circle, 1 handheld, 2 shake, 3 still; `FF` none |
| `0x82` hit | `82`, kind, seq (u16), age ms (u32), peak 0.01 g (u16) | kind 0 pothole, 1 button B, 2 wheelie landing (kept, not mapped). A gap in seq = a lost hit |

**Wheelie check** (`src/lift.c`): a hit is a landing when the bike was tilting faster than
70°/s within 0.1 s before it **and** 10° or more of tilt was undone in the last second. On
simulated rides (`ml/test_lift.py`, any mounting angle): 28/28 landings recognised; 0 of
143 potholes mistaken (straight, in and after corners, after a wheelie, rocking ±8°).
Needs checking with real wheelies.

### Steps

| # | Work | Verified by |
|---|---|---|
| 7a | Board: road channel, wheelie check, `0x04` warning on the display. **Built and flashed 2026-12-26** | host tests pass; over the air: `tools/road_check.py` (not run yet: the PC's Bluetooth was off) |
| 7b | App: location, hit placement, spots, list, overview and map file export. **Built 2026-12-26** | 52 JVM tests; 200 simulated sets of rides with GPS errors: 800/800 potholes confirmed within 6 m, 1 duplicate. Still to do: one ride past a known pothole, twice |
| 7c | App: warning toggle. **Built** | the same simulation: warned 12–45 m ahead every time, no false or wrong-way warning; on the virtual phone with simulated GPS. Still to do: on the display |
| 7d | App: council report from the list. **Built** | the form opens filled in. Still to do: one real report |

## Review log

2026-12-25: external review checked against the SDK.
- **Accepted:** vertical-bias observability (with the body-frame correction), braking gate,
  low-variance calibration, stopped gate, N=256 Hann FFT, pothole look-back + refractory,
  deferred IMU init, batched BLE with seq, QSPI fallback.
- **Corrected:** the mic regulator always-on is a local SDK edit, not upstream (fix: revert,
  no overlay). The UF2 runner fix is simpler than the 12-line SYSBUILD_CACHE version.
- **Added from verification:** data-ready edge-IRQ stall in the driver (pulsed DRDY +
  watchdog), low-passed accel for the gate, pedalling at 2× cadence (bands start at 5 Hz).

2026-12-25: second review, checked against the SDK and `imu_ml`'s build config.
- **Corrected:** the FPU is off by default (Kconfig block added). The stopped detector uses
  gyro std (raw `‖ω‖` includes the bias before calibration). The accel update is one per
  block instead of a low-pass at 208 Hz (correlated measurements; gate misaligned in time).
  8 text samples don't fit a 244 B notification (packets are sized from the MTU). Trigger
  thread mode and stack are named. The watchdog is dropped (a second fetch path races the
  driver thread).
- **Added:** measured IMU rate for the time step and Hz per bin; INT1 = gyro-ready only;
  road signal `‖a‖` without the MEKF; RMS and crest above 5 Hz; ZARU on the settled middle
  of a stop; label-edge trimming; QSPI ~14 min; logger before the on-board MEKF (stages
  reordered).

2026-12-25: first vehicle data (`imu_ml/ml/field/car140_*.csv`: board resting in a car at
140 km/h, imu_ml polling at 50 Hz).
- 48% of the `|a|` vibration power and 93% of the gyro power sit at 12–25 Hz, the top of
  what 50 Hz shows, so road texture needs the 208 Hz data-ready sampling planned here.
  Polling below the IMU's ODR (imu_ml: 50 Hz from 104 Hz) folds 25–52 Hz content down.
- Gyro bias in the car matched the desk value to within 0.004 rad/s (supports small Q_b).
- **Added:** accel Z offset ~+0.33 m/s² → compare `‖a‖` with g measured at power-on.

2026-12-26: stages 1, 4 and 5 built without the board (synthetic rides with known truth,
the desk recordings, and a host build of the C).
- **Changed:** the accel gate uses the block's yaw rate (section 1.2). Bias random walk
  5e-5 rad/s/√s, matched to a plausible temperature drift.
- **Found:** the 0.034 g accel offset alone tilts the estimate by ~1.8° on an arbitrary
  mount; only the 6-position calibration removes it. A pothole's largest peak may be the
  rear wheel's (0.1–0.25 s after the front): the look-back alignment accepts either.
- **Measured:** desk heading drift 0.35°/min on real data (bias residual ~0.006 °/s).
  C vs Python on the same streams: heading within 1.4e-4°, features within 6e-6, every
  discrete decision identical. Full firmware: 465 KB flash, 118 KB RAM; the processing
  thread's worst call chain needs ~1.1 KB of its 3 KB stack.
