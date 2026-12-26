"""Check road_monitor's BLE stream: lost samples, real rate, packet sizes, sensor sanity.

Usage:
    python stream_check.py ble [seconds]   record live over the PC's Bluetooth (needs bleak),
                                           save to stream_<time>.txt, then check it
    python stream_check.py <log file>      check a log saved by a phone app

Stream format (src/ble_stream.c): each notification starts with "#s<index>" (index of
its first sample), then whole lines "ax,ay,az,gx,gy,gz" in mg and mdps; every 10 s a
"# odr <Hz>" line and the current "# label <name>"; button presses add "# label <name>"
or "# pothole" between the samples they came between. The full firmware also sends its
detections ("# turn left", "# class rough", "# detected pothole", ...). Lines may carry
a prefix such as a phone app's timestamp.
"""
import asyncio
import re
import sys
import time

import numpy as np

NUS_TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"  # notifications, board -> phone
HEADER = re.compile(r"#s(\d+)\s*$")
ODR = re.compile(r"# odr (\d+\.\d+)")
SAMPLE = re.compile(r"(-?\d+),(-?\d+),(-?\d+),(-?\d+),(-?\d+),(-?\d+)\s*$")
MARKER = re.compile(r"# (\S.*?)\s*$")  # buttons, and the full firmware's detections


async def record(seconds):
    from bleak import BleakClient, BleakScanner

    print("scanning for road_monitor...")
    dev = await BleakScanner.find_device_by_name("road_monitor", timeout=15)
    if dev is None:
        sys.exit("road_monitor not found: is the LED blue (advertising)?")
    packets = []
    async with BleakClient(dev) as client:
        print(f"connected {dev.address}, ATT MTU {client.mtu_size}")
        await client.start_notify(NUS_TX, lambda _, data: packets.append(bytes(data)))
        await asyncio.sleep(seconds)
        await client.stop_notify(NUS_TX)
    if not packets:
        sys.exit("connected, but no notifications arrived")
    sizes = np.array([len(p) for p in packets])
    bad = sum(not p.startswith(b"#s") for p in packets)
    print(f"{len(packets)} notifications in {seconds} s ({len(packets) / seconds:.1f}/s), "
          f"{sizes.mean():.0f} B average, {sizes.max()} B max, "
          f"{sizes.sum() / seconds / 1000:.1f} kB/s; {bad} not starting with #s")
    out = f"stream_{time.strftime('%Y%m%d_%H%M%S')}.txt"
    with open(out, "wb") as f:
        f.write(b"".join(packets))
    print(f"saved {out}")
    return out


def check(path):
    starts, counts, rows, odrs, marks, junk = [], [], [], [], [], 0
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.rstrip("\r\n")
        if m := HEADER.search(line):
            starts.append(int(m.group(1)))
            counts.append(0)
        elif m := ODR.search(line):
            odrs.append(float(m.group(1)))
        elif m := MARKER.search(line):
            if starts:  # sample index the marker comes before
                marks.append((starts[-1] + counts[-1], m.group(1)))
        elif m := SAMPLE.search(line):
            if counts:
                counts[-1] += 1
                rows.append([int(v) for v in m.groups()])
        elif line.strip():
            junk += 1
    if not starts:
        sys.exit("no '#s<index>' packet headers found: is this a road_monitor stream?")

    starts, counts = np.array(starts), np.array(counts)
    gaps = starts[1:] - (starts[:-1] + counts[:-1])  # >0: samples lost between packets
    received, span = counts.sum(), starts[-1] + counts[-1] - starts[0]
    print(f"\n{len(starts)} packets, {received} samples received of {span} sent "
          f"({span - received} lost, {(span - received) / span:.2%}); "
          f"{(gaps > 0).sum()} gaps, largest {gaps.max(initial=0)} samples; "
          f"{(gaps < 0).sum()} overlaps (should be 0); {junk} unparsable lines")
    print(f"samples per packet: {counts.min()}-{counts.max()}, median {np.median(counts):.0f}")
    if odrs:
        print(f"measured IMU rate (# odr): {min(odrs):.2f}-{max(odrs):.2f} Hz over "
              f"{len(odrs)} reports; stream length {span / np.mean(odrs):.1f} s")
    else:
        print("no '# odr' line yet (the first comes 10 s after power-on)")

    # Label changes (not the 10 s repeats) and pothole presses, in stream seconds;
    # the full firmware's own markers (turns, classes, detections) just counted
    hz = np.mean(odrs) if odrs else 208.0
    shown, last_label, other = [], None, {}
    for idx, text in marks:
        if text.startswith("label"):
            if text == last_label:
                continue
            last_label = text
        elif text != "pothole":
            other[text] = other.get(text, 0) + 1
            continue
        shown.append(f"{text} at {(idx - starts[0]) / hz:.2f} s")
    print(f"markers: {len(marks)} lines; " + ("; ".join(shown) if shown else "no button markers"))
    if other:
        print("board markers: " + ", ".join(f"{t} x{n}" for t, n in sorted(other.items())))

    x = np.array(rows, dtype=float)
    acc_g = np.linalg.norm(x[:, :3].mean(0)) / 1000
    print(f"accel: |mean| {acc_g:.3f} g (expect ~1.0-1.03 at rest), "
          f"RMS about the mean {np.sqrt(((x[:, :3] - x[:, :3].mean(0)) ** 2).sum(1).mean()):.1f} mg")
    print(f"gyro: mean {np.round(x[:, 3:].mean(0) / 1000, 3)} dps "
          f"(the desk bias was ~(1.2, -3.9, 1.8) dps), peak {np.abs(x[:, 3:]).max() / 1000:.1f} dps")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    if sys.argv[1] == "ble":
        check(asyncio.run(record(float(sys.argv[2]) if len(sys.argv) > 2 else 30)))
    else:
        check(sys.argv[1])
