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

## Exercises

1. **Flush a partly filled packet.** `tx_thread` sends a packet only when the next line
   doesn't fit, which takes ~35 ms at 208 Hz. At a lower rate, or for a marker that should
   arrive at once, add a flush after ~100 ms. Hint: give `k_msgq_get` a timeout instead of
   `K_FOREVER`, and send whatever is in `pkt` when it expires. Check with
   `stream_check.py` that no sample is lost or duplicated.
2. **Binary payload** (spec section 5 fallback): int16 raw counts, 12 B per sample after
   a 4 B index. Compare kB/s with the text stream in `stream_check.py`'s report.
