"""Road channel check from the PC (spec section 11): plays the phone app.

    python tools/road_check.py [seconds] [--hazard METRES]

Subscribes to the board's road notifications and prints them; with --hazard it sends a
"pothole ahead" countdown from METRES, 1 per second, 5 m closer each time, then "none".
Rap the board's edge (over 2 g) for a pothole, press button B for a rider mark. Close
Road Nav first: the board takes one connection. Needs `pip install bleak`.
"""
import argparse
import asyncio
import struct
import sys
import time

from bleak import BleakClient, BleakScanner

UUID = "9638000{}-d9a3-4efa-ab9b-09316d025c94"
DESK = ("circle", "handheld", "shake", "still")
ROAD = ("smooth", "rough", "gravel")
KINDS = ("pothole", "rider's button", "wheelie landing")


def describe(m):
    if len(m) == 5 and m[0] == 0x81:
        _, flags, cls, potholes = struct.unpack("<BBBH", m)
        names = ROAD if flags & 1 else DESK
        return (f"state: {names[cls] if cls < len(names) else 'none yet'}"
                f"{'' if flags & 1 else ' (desk stand-in)'}{', stopped' if flags & 2 else ''}"
                f"{'' if flags & 4 else ', heading not locked'}, potholes {potholes}")
    if len(m) == 10 and m[0] == 0x82:
        _, kind, seq, age, peak = struct.unpack("<BBHIH", m)
        return f"hit #{seq}: {KINDS[kind]}, {age} ms ago, peak {peak / 100:.2f} g"
    return f"UNKNOWN {m.hex()}"


async def main(seconds, hazard):
    dev = await BleakScanner.find_device_by_name("road_monitor", timeout=15)
    if dev is None:
        sys.exit("road_monitor not found (is Road Nav or another app connected to it?)")
    t0 = time.time()
    n = 0

    def on_message(_, data):
        nonlocal n
        n += 1
        print(f"{time.time() - t0:6.2f} s  {describe(bytes(data))}", flush=True)

    async with BleakClient(dev) as c:
        await c.start_notify(UUID.format(3), on_message)
        end = time.time() + seconds
        d = hazard
        while time.time() < end:
            if d is not None:
                await c.write_gatt_char(UUID.format(2), struct.pack("<BH", 4, d if d > 0 else 0xFFFF), response=False)
                print(f"{time.time() - t0:6.2f} s  sent hazard {d if d > 0 else 'none'}", flush=True)
                d = d - 5 if d > 0 else None
            await asyncio.sleep(1)
    print(f"{n} messages")
    return n


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("seconds", nargs="?", type=float, default=30)
    ap.add_argument("--hazard", type=int)
    a = ap.parse_args()
    sys.exit(0 if asyncio.run(main(a.seconds, a.hazard)) else 1)
