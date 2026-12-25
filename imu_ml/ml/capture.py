"""Record labelled IMU samples from the XIAO running imu_ml.

Usage:  python capture.py auto wave 10     (or a port name such as COM5)
        -> after a 3 s countdown, records 10 s into data/wave_<n>.csv

Needs only pyserial. Close any other serial monitor on the port first.
"""
import pathlib
import sys
import time

import serial
import serial.tools.list_ports

COLUMNS = "ax,ay,az,gx,gy,gz"


def find_port(arg):
    """'auto' -> the app's USB port (VID 0x2FE3), not the bootloader's (0x2886)."""
    if arg.lower() != "auto":
        return arg
    for p in serial.tools.list_ports.comports():
        if p.vid == 0x2FE3:
            return p.device
    sys.exit("no XIAO app port (VID 0x2FE3) found - is imu_ml running?")


def main():
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    port, label, seconds = find_port(sys.argv[1]), sys.argv[2], float(sys.argv[3])
    if "_" in label:
        sys.exit("label must not contain '_' (train.py splits the file name on it)")

    data = pathlib.Path(__file__).parent / "data"
    data.mkdir(exist_ok=True)
    n = 0
    while (data / f"{label}_{n}.csv").exists():
        n += 1
    out = data / f"{label}_{n}.csv"

    with serial.Serial(port, 115200, timeout=1) as ser:
        for i in (3, 2, 1):
            print(f"{label}: starting in {i}...")
            time.sleep(1)
        ser.reset_input_buffer()
        print("RECORDING - do the movement now")

        rows, end = [], time.time() + seconds
        while time.time() < end:
            line = ser.readline().decode(errors="ignore").strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split(",")
            if len(parts) == 6:
                try:
                    [float(p) for p in parts]
                except ValueError:
                    continue
                rows.append(line)

    if not rows:
        sys.exit("no samples received - is the board running imu_ml?")
    out.write_text(COLUMNS + "\n" + "\n".join(rows) + "\n")
    print(f"saved {len(rows)} samples ({len(rows) / seconds:.0f} Hz) to {out}")


if __name__ == "__main__":
    main()
