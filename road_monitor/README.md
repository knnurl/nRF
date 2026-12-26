# road_monitor

Bike road monitor on the XIAO nRF52840 Sense. The design and stage plan are in
[SPEC.md](SPEC.md). **Built so far:** the stage 3 logger, the IMU at ~208 Hz streamed
over BLE (Nordic UART Service) with field labels and pothole markers from two buttons.
It builds on the clean SDK: the 3 local edits to the SDK's board file are reverted
(kept in [sdk-local-edits.patch](sdk-local-edits.patch); the overlay sets the power rails).

## Wiring

| Part | XIAO pin | Note |
|---|---|---|
| Button A (label) | D7 | to GND; internal pull-up |
| Button B (pothole) | D0 | to GND; internal pull-up (moved from D8, the display clock) |
| Display (stage 2) | D1 CS, D2 RST, D3 DC, D8 SCK, D10 MOSI | see `display_test` |

## Build and flash

nRF Connect sidebar → `road_monitor` → board `xiao_ble/nrf52840/sense` → Build
(pristine after changing `prj.conf` or the overlay). Double-tap reset, then Flash, or
copy `build/road_monitor/zephyr/zephyr.uf2` onto the `XIAO-SENSE` drive.

## What the board shows

**Button A** cycles the label off → smooth → rough → gravel → off; each press sends
`# label <name>`. **Button B** sends `# pothole`, a look-back marker: press it 0.5–1.5 s
*after* the impact, once it's safe to take a hand off (spec section 5).

| LED | Meaning |
|---|---|
| colour | the label: blue off, green smooth, yellow rough, magenta gravel |
| steady | streaming to a phone |
| blinking (1 Hz) | not streaming: no phone, or notifications off |
| white flash | pothole marker sent |
| blinking red | start-up failed; the USB console repeats the reason every second |

The USB console prints a status line every second, for example:

```
# imu 20800 samples, 208.45 Hz, fetch errors 0 | label smooth, markers 3 | ble streaming,
  payload 244 B, interval 30000 us, phy 1, ll 251 B | packets 2900, send errors 0, queue drops 0
```

`payload` is bytes per notification (ATT MTU − 3), `phy 2` is the 2 Mbit/s radio mode,
`ll` the link-layer packet size. `queue drops` counts samples lost because the link fell
behind by more than ~2.5 s.

## Stream format

Each notification starts with `#s<index>` (the index of its first sample), then whole
lines `ax,ay,az,gx,gy,gz` in mg and mdps. The index counts every sample the IMU
delivered, so a jump in it is exactly the number of samples lost. Every 10 s a
`# odr <Hz>` line gives the measured sample rate (the IMU's clock isn't exactly 208 Hz),
followed by the current `# label <name>`, so a log that starts late still knows the label.
Button markers (`# label <name>`, `# pothole`) sit between the samples they were pressed
between. Lines starting with `#` are never data.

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
stream; the USB status line counts `markers 5`.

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

**After rides** (one phone log per ride, in e.g. `rides/`):
```
python ml/ridelog.py rides/*.txt                 # lost samples, rate, labels per ride
python ml/split.py rides/ride1.txt               # where the labelled segments and potholes are
python ml/train.py rides/*.txt --compare         # train; writes src/model.h
```
`train.py` reports leave-one-ride-out accuracy (needs ≥ 2 labelled rides), the confusion
matrix, the stopped thresholds and the pothole detector's precision/recall. `--compare`
tries both road signals (`|a|` and the 3-axis sum) and keeps the better one. Rebuild the
firmware after `src/model.h` changes.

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
