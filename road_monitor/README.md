# road_monitor

Bike road monitor on the XIAO nRF52840 Sense. The design and stage plan are in
[SPEC.md](SPEC.md).

**Status (2026-12-26):** the full firmware is on the board and its first run is clean
(208.5 Hz, no drops); the display, phone streaming and directions are not yet checked. It
is the stage 3 logger (the IMU at ~208 Hz streamed over BLE, the Nordic UART Service,
with field labels and pothole markers from two buttons) plus processing on the board:
MEKF heading and turn events, road features, stopped and pothole detectors, the road
classifier (a placeholder until real rides are trained), the round display, and Google
Maps directions from the phone app in [android/](android/) (spec section 10). The
lightweight logger alone is the git tag **`stage3-logger`**. Both build on the clean SDK:
the 3 local edits to the SDK's board file are reverted (kept in
[sdk-local-edits.patch](sdk-local-edits.patch); the overlay sets the power rails).

## Wiring

| Part | XIAO pin | Note |
|---|---|---|
| Button A (label, heading reset) | D7 | to GND; internal pull-up |
| Button B (pothole) | D0 | to GND; internal pull-up (moved from D8, the display clock) |
| Display GC9A01 | D1 CS, D2 RST, D3 DC, D8 SCK, D10 MOSI, 3V3, GND | checked alone with `display_test` |
| Battery, 1S LiPo (e.g. 802030) | BAT+ / BAT− pads underneath | with a protection board; a switch in BAT+; charges over USB at 50 mA (spec section 3) |

**Case:** 3D-printable, for the top tube: [case/](case/README.md).

## Build and flash

nRF Connect sidebar → `road_monitor` → board `xiao_ble/nrf52840/sense` → Build
(pristine after changing `prj.conf` or the overlay). Double-tap reset, then Flash, or
copy `build/road_monitor/zephyr/zephyr.uf2` onto the `XIAO-SENSE` drive.

| Image | Size | Use |
|---|---|---|
| full firmware (this branch) | 550 KB flash, 140 KB RAM | dashboard, live detection, directions, and the same raw stream |
| logger (tag `stage3-logger`) | 179 KB flash, 70 KB RAM | rides for training, no display needed |

To build the logger again: `git worktree add ../logger stage3-logger` (its source, next to
this repo), then build `../logger/road_monitor` the same way.

## What the board shows

**Button A**, short press: cycles the label off → smooth → rough → gravel → off and sends
`# label <name>` (on release). **Held 1.5 s**: resets the heading to 0° (LED flashes cyan,
`# heading reset`). **Button B** sends `# pothole`, a look-back marker: press it
0.5–1.5 s *after* the impact, once it's safe to take a hand off (spec section 5).

| LED | Meaning |
|---|---|
| colour | the label: blue off, green smooth, yellow rough, magenta gravel |
| steady | streaming to a phone |
| blinking (1 Hz) | not streaming: no phone, or notifications off |
| white flash | pothole marker sent |
| cyan flash | heading reset |
| blinking red | start-up failed; the USB console repeats the reason every second |

**Display** (spec section 3): the thin outer ring is the road class (mint smooth, amber
rough, tan gravel, grey stopped, dark = no class yet) and turns red for 0.6 s on a
detected pothole. Top: the class name in its colour. Until `src/model.h` is trained on
rides, imu_ml's four desk states stand in for the road states (`src/gesture.c`): STILL
grey, HANDHELD mint, CIRCLE amber, SHAKE tan. The centre shows "hold still" until the gyro bias locks (the board must be
still for ~1.3 s), then a chevron pointing the heading, clockwise from the direction at
the lock or the last reset, with the degrees below. Bottom, alerts only: a grey
Bluetooth icon when no phone is connected, and a warning sign with the number of detected
potholes once there are any (the label is on the LED). While the phone app sends
directions, the screen shows Maps' turn arrow, the distance (number large, unit small)
and the instruction, and the ring counts down to the turn: over the last 500 m (or the
whole leg, if shorter) its coloured part shrinks towards the top. The heading view comes
back when navigation ends or after 15 s without a message. When the app ends a route,
the centre shows **RIDE TIME** for a minute: the time moving (h:mm) from the route's first
direction to its end.

A known pothole ahead, sent by the app, shows as an amber pill with its distance, over the
instruction or the degrees (spec section 11). A hit that looks like a wheelie landing
doesn't count as a pothole (`landings` in the status line, `# detected landing` in the
stream).

**Pothole map** (Road Nav app, off until switched on): the app places the board's hits on
the phone's GPS, merges repeat passes, and lists the potholes with an overview map. From
there: open one in Maps, report a confirmed one to the council through FixMyStreet's form
in the browser, or share the map as KML or GeoJSON. "Warn me before known potholes" sends
the amber pill to the board. Everything stays on the phone (spec section 11).

**Preview on the PC** (no board or display): `python tools/ui_preview/render.py` builds
the firmware's `src/ui.c` with LVGL from the SDK (host clang, as for `test_parity.py`)
and renders each screen to `build_preview/out/*.png` and `sheet.png`.

The USB console prints a status line every second, for example:

```
# imu 20800 samples, 208.45 Hz, fetch errors 0 | label smooth, markers 3 | ble streaming,
  payload 244 B, interval 30000 us, phy 1, ll 251 B | packets 2900, send errors 0, queue drops 0
  | nav locked, heading 87 deg, handheld, potholes 1, landings 0, turns 2, proc drops 0 | cpu 10.1%
  | directions on '120 m', images 2, msgs 41, bad 0 | ride 1512 s
  | app listening, hazard -1 m
```

`payload` is bytes per notification (ATT MTU − 3), `phy 2` is the 2 Mbit/s radio mode,
`ll` the link-layer packet size. `queue drops` counts samples lost because the link fell
behind by more than ~2.5 s; `proc drops` samples the processing fell behind on (should
stay 0). `cpu` is the share of the last second the threads were busy (interrupt time that
lands while the CPU idles counts as idle, so it reads a little low). `directions`: on
while the app sends them, the distance as sent, images completed, messages received, and
`bad` ones (malformed or out of order; should stay 0). `ride`: seconds moving (heading
locked, not stopped) since the current or last route's first direction. `app`: whether
Road Nav receives the road channel; `hazard`: metres to the pothole it warned about.

## Stream format

Each notification starts with `#s<index>` (the index of its first sample), then whole
lines `ax,ay,az,gx,gy,gz` in mg and mdps. The index counts every sample the IMU
delivered, so a jump in it is exactly the number of samples lost. Every 10 s a
`# odr <Hz>` line gives the measured sample rate (the IMU's clock isn't exactly 208 Hz),
followed by the current `# label <name>`, so a log that starts late still knows the label.
Button markers (`# label <name>`, `# pothole`) sit between the samples they were pressed
between. Lines starting with `#` are never data.

The full firmware adds its own markers: `# locked` (bias lock), `# turn left` /
`# turn right`, `# detected pothole` (not `# pothole`, which is always the button),
`# class smooth|rough|gravel|stopped` when the display's class changes, and
`# heading reset`. `ml/split.py` uses only the button markers, so logs from either
image train the same way.

## Testing

**From the PC** (needs `pip install bleak` and the PC's Bluetooth on):
```
python tools/stream_check.py ble 30
```
It records 30 s, saves `stream_<time>.txt`, and reports notifications per second, packet
sizes, lost samples, the measured rate and whether accel and gyro look sane.

**With an Android phone:**
1. Install **Serial Bluetooth Terminal** (Kai Morich) or **nRF Connect for Mobile** (Nordic).
2. Serial Bluetooth Terminal: Devices → Bluetooth LE → scan → `road_monitor`, then
   connect. Lines of numbers should scroll and the LED turns green. Use the app's
   option to save or log the received data to a file.
   nRF Connect: connect to `road_monitor`, open Nordic UART Service, tap the notify
   (arrows) icon on the TX characteristic. Its log shows the negotiated MTU.
3. Copy the saved log to the PC and run `python tools/stream_check.py <log file>`.
   It ignores timestamps the app adds at the start of lines.

**Pass:** no lost samples while the phone stays close, rate 205–211 Hz, accel
|mean| ≈ 1.0–1.03 g with the board at rest (this board reads ~3% high on Z).

**Buttons:** while streaming, press A four times (the LED goes green, yellow, magenta,
blue) and B once (white flash). `stream_check.py` lists each marker with its time in the
stream; the USB status line counts `markers 5`. Full firmware: also hold A for 2 s (cyan
flash, the heading reads 0°, `markers 6`).

**Full firmware, first run** (no rides needed):
1. Board still on the desk at power-on: the display shows "hold still", then within ~2 s
   an arrow at 0°; status line `nav locked`; the stream has `# locked`.
2. Turn the board flat on the desk by 90° to the right over ~2 s: the arrow and the
   heading read ~90°; a `# turn right` marker and `turns 1`. Turn back: ~0°, `turn left`.
3. Leave it still for 10 minutes: the heading should drift by less than ~5°.
4. Rap the board's edge sharply (the threshold is 2 g of 5 Hz high-passed |a|):
   `# detected pothole`, the ring flashes red, `potholes 1`.
5. `proc drops 0` and `queue drops 0` throughout; the stream still checks clean with
   `stream_check.py`.
6. Note `cpu` while streaming and while the arrow turns: it's the real compute load (at
   rest, without a phone, the first run read ~10%). If you have a USB power meter, note
   the current with the display on, and with the display unplugged: the backlight is
   expected to dominate.

**Directions (stage 6):**
1. On the PC, the receiver's test (host clang):
   `clang -std=c11 -Wall -Wextra -Werror -Isrc tests/nav_test.c src/nav_proto.c -o nav_test.exe`,
   then `nav_test.exe`: "all checks passed".
2. Road Nav app → Start forwarding → it finds `road_monitor` → Send test pattern. Status
   line: `directions on`, `images 2`, `bad 0`; the display shows a left arrow and the test
   text. 15 s later the heading view comes back.
3. A real Maps route: the board follows the phone's notification within ~1 s.

## PC side (`ml/`)

Python 3.10 with numpy ≥ 2 and scipy. Everything numeric is float32, in the same order as
the C, so the firmware can be checked against it.

| File | What |
|---|---|
| `features.py` | road features per 1.23 s window, stopped and pothole detectors |
| `mekf.py` | MEKF (attitude + gyro bias), stillness lock, gated accel updates, ZARU, heading, turn events |
| `monitor.py` | the firmware's per-sample step in Python (twin of `src/monitor.c`) |
| `sim.py` | synthetic bike IMU data with known truth, and whole labelled rides |
| `test_mekf.py` | stage 1 check: `python ml/test_mekf.py` |
| `ridelog.py` | reads a phone log; reports lost samples, gaps, rate, labels, presses |
| `split.py` | labelled segments (2 s trimmed at each label change) and pothole events |
| `train.py` | stopped detector, road classifier, pothole threshold → `src/model.h` |
| `test_pipeline.py` | stage 4 check on synthetic rides: `python ml/test_pipeline.py` |
| `test_lift.py` | the wheelie check on simulated rides and the stand-in states on imu_ml's recordings, both on the firmware's C: `python ml/test_lift.py` (~30 s) |
| `test_parity.py` | stage 5 check: builds `src/{monitor,mekf,features}.c` + the SDK's CMSIS-DSP with clang for the PC (`tests/parity_main.c`) and compares C with Python sample by sample: `python ml/test_parity.py` |

**After rides** (one phone log per ride, in e.g. `rides/`):
```
python ml/ridelog.py rides/*.txt                 # lost samples, rate, labels per ride
python ml/split.py rides/ride1.txt               # where the labelled segments and potholes are
python ml/train.py rides/*.txt --compare         # train; writes src/model.h
```
`train.py` reports leave-one-ride-out accuracy (needs ≥ 2 labelled rides), the confusion
matrix, the stopped thresholds and the pothole detector's precision/recall. `--compare`
tries both road signals (`|a|` and the 3-axis sum) and keeps the better one. It
overwrites the placeholder `src/model.h` (kept in git so the build always tracks it);
rebuild and flash afterwards. Board-vs-PC check: replay a ride log from the full firmware
through `ml/monitor.py` and compare its `# turn`, `# class` and `# detected pothole`
markers with the board's (heading uses the nominal 208 Hz until the first `# odr`).

`test_mekf.py` runs the spec's scenarios (still, 90° turns, 0.5 g braking, a 20° banked
turn, gravel, stops with ZARU, power-on while riding, a slow U-turn, heading reset) with
the accel gate on and off, then replays the desk recordings in `imu_ml/ml/data`.

Turn event: heading change ≥ 45° within 4 s, then 5 s refractory (`TURN_*` in `mekf.py`
and `src/mekf.h`). Heading reset: hold button A ≥ 1.5 s.

## Exercises

1. **Flush a partly filled packet.** `tx_thread` sends a packet only when the next line
   doesn't fit, which takes ~35 ms at 208 Hz. At a lower rate, or for a marker that should
   arrive at once, add a flush after ~100 ms. Hint: give `k_msgq_get` a timeout instead of
   `K_FOREVER`, and send whatever is in `pkt` when it expires. Check with
   `stream_check.py` that no sample is lost or duplicated.
2. **Binary payload** (spec section 5 fallback): int16 raw counts, 12 B per sample after
   a 4 B index. Compare kB/s with the text stream in `stream_check.py`'s report.
3. **The accel gating rule** (spec 1.2, reserved for you; implemented as `accel_gate()`
   in `ml/mekf.py`). The gate decides when a block's mean accel is gravity. The current
   rule: `| |mean a| − g_ref | < 0.04 g` **and** `|yaw rate over the block| < 2 °/s`.
   The spec's first version used `|mean gyro − bias|`; the simulator showed pedalling
   rocking (a roll rate of ~0.3 rad/s) defeats it on 64% of gravel blocks, while the
   accel is fine then. Try other rules and compare `test_mekf.py`'s scenarios 3, 4 and 5
   with the gate on and off: `|a|` only; rate only; a chi-square test on the innovation
   `y = a/|a| − up`; a soft weight (scale `ACC_SIGMA` with `|a| − g_ref`) instead of a
   hard gate. Also try a gentle 0.1 g acceleration for 20 s (scenario 7 shows ~2°):
   which rule could see it at all?
