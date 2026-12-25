"""Log the board's CSV stream to a file until stopped, forcing it to disk every second.

Usage:  python stream_log.py field/car140_stream.csv
Waits for the port if another program holds it, and reopens it after a USB glitch.
"""
import os
import pathlib
import sys
import time

import serial
import serial.tools.list_ports

out = pathlib.Path(__file__).parent / sys.argv[1]
out.parent.mkdir(exist_ok=True)
with open(out, "a") as f:
    if f.tell() == 0:
        f.write("ax,ay,az,gx,gy,gz\n")
    last_sync, n = time.time(), 0
    while True:
        try:
            port = next(p.device for p in serial.tools.list_ports.comports() if p.vid == 0x2FE3)
            with serial.Serial(port, 115200, timeout=1) as ser:
                print(f"logging {port} -> {out}", flush=True)
                ser.readline()  # may start mid-line, and a cut line can still have 5 commas
                while True:
                    line = ser.readline().decode(errors="ignore").strip()
                    if line and not line.startswith("#") and line.count(",") == 5:
                        f.write(line + "\n")
                        n += 1
                    if time.time() - last_sync >= 1:
                        f.flush()
                        os.fsync(f.fileno())
                        last_sync = time.time()
        except (StopIteration, serial.SerialException, OSError):
            f.flush()
            os.fsync(f.fileno())
            time.sleep(0.5)  # port busy or gone: retry
