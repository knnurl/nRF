"""Wheelie check (src/lift.c) and the stand-in states (src/gesture.c), on the firmware's C.

    python ml/test_lift.py [--clang PATH]

Simulated rides (sim.py, random mounts and gyro bias) go through the real heading filter,
pothole detector and wheelie check, built for the PC as in test_parity.py:
  potholes riding straight, in a corner, right after a corner, and 2 s after a wheelie
  must stay potholes; wheelie landings must be tagged as landings.
Hard out-of-the-saddle rocking is reported, not required (see lift.h).
The stand-in states must match the labels of imu_ml's own recordings.
"""
import argparse
import concurrent.futures
import os
import pathlib
import subprocess
import sys
import tempfile

import numpy as np

import sim
from test_parity import CMSIS, CMSIS_SOURCES, ROOT

GESTURES = ("circle", "handheld", "shake", "still")     # src/gesture_model.h order
RIDES = 40
failures = []


def build(clang, exe):
    subprocess.run([clang, "-O2", "-std=c11", "-Wno-unused-const-variable", "-Wno-deprecated-declarations",
                    "-D_CRT_SECURE_NO_WARNINGS", "-I", str(ROOT / "src"), "-I", str(CMSIS / "Include"),
                    "-I", str(CMSIS / "PrivateInclude"),
                    *(str(ROOT / "src" / f) for f in ("monitor.c", "mekf.c", "features.c", "lift.c", "gesture.c")),
                    str(ROOT / "tests" / "lift_main.c"), *(str(CMSIS / s) for s in CMSIS_SOURCES),
                    "-o", str(exe)], check=True)


def run(exe, tmp, raw, dt, name="in"):
    inp = tmp / f"{name}.bin"
    with open(inp, "wb") as f:
        np.array([len(raw)], np.int32).tofile(f)
        np.array([dt], np.float32).tofile(f)
        np.ascontiguousarray(raw, np.int32).tofile(f)
    out = subprocess.run([str(exe), str(inp)], check=True, capture_output=True, text=True).stdout
    return [(w[0], *map(int, w[1:])) for w in map(str.split, out.splitlines())]


def one_ride(args):
    """make(track, rng, v) adds the event and names the truth list; returns verdicts at the true hits."""
    exe, tmp, make, seed = args
    rng = np.random.default_rng(seed)
    tr = sim.Track().still(4)
    v = float(rng.uniform(3, 8))
    tr.ramp(3, 0, v).ride(3, v)
    want = make(tr, rng, v)                           # "potholes" or "landings"
    tr.ride(2, v)
    raw, truth = sim.simulate(tr, mount=rng.uniform(-180, 180, 3), seed=seed)
    hits = [h for h in run(exe, tmp, raw, 1 / truth["odr"], f"{make.__name__}_{seed}") if h[0] != "state"]
    near = [[h for h in hits if -5 <= h[1] - t <= 30] for t in truth[want]]
    return [n[0][0] if n else "undetected" for n in near]


def verdicts(pool, exe, tmp, make):
    got = {"pothole": 0, "landing": 0, "undetected": 0}   # undetected: under the 2 g threshold
    for r in pool.map(one_ride, [(exe, tmp, make, s) for s in range(RIDES)], chunksize=5):
        for v in r:
            got[v] += 1
    return got

def straight(tr, rng, v):
    tr.pothole(1.0).ride(3, v, rng.choice(["smooth", "rough"]))
    return "potholes"


def in_corner(tr, rng, v):
    tr.pothole(rng.uniform(1.0, 3.0)).turn(rng.choice([-90, 90]), 4, v)
    return "potholes"


def after_corner(tr, rng, v):
    tr.pothole(rng.uniform(2.5, 3.2)).turn(rng.choice([-90, 90]), 3, v)
    return "potholes"


def after_wheelie(tr, rng, v):
    tr.wheelie(0.5, deg=25, hold_s=0.5, drop_s=0.35)
    tr.pothole(0.5 + 0.5 + 0.5 + 0.35 + 2.0).ride(6, v)
    return "potholes"


def wheelie(tr, rng, v):
    deg = rng.uniform(15, 40)
    fall = np.sqrt(2 * np.sin(np.radians(deg)) / 9.81)    # free fall of the wheel, 1 m wheelbase
    tr.wheelie(0.5, deg=deg, rise_s=rng.uniform(0.3, 0.8), hold_s=rng.uniform(0.1, 3),
               drop_s=fall * rng.uniform(1.0, 1.6))       # up to 1.6x slower: rider lets it down
    tr.ride(6, v, pedal=bool(rng.random() < 0.5))
    return "landings"


def rocking(tr, rng, v):
    tr.rock_deg = 8.0
    tr.pothole(1.0).ride(3, v)
    return "potholes"


def check(name, got, want):
    n = got["pothole"] + got["landing"]            # the check only sees detected hits
    ok = n >= RIDES // 2 and got[want] == n
    print(f"  {'ok  ' if ok else 'FAIL'} {name}: {got[want]}/{n} {want}"
          + ("" if ok else f"  {got}"))
    if not ok:
        failures.append(name)


def gestures(exe, tmp):
    """Each 50 Hz row four times: the firmware's every-4th-sample pick sees the recording itself."""
    right = total = 0
    for f in sorted((ROOT.parent / "imu_ml" / "ml" / "data").glob("*.csv")):
        d = np.loadtxt(f, delimiter=",", skiprows=1)
        raw = np.column_stack([d[:, :3] / 9.80665 * 1000, np.degrees(d[:, 3:]) * 1000]).round()
        states = [h for h in run(exe, tmp, np.repeat(raw, 4, axis=0), 1 / 208) if h[0] == "state"]
        want = GESTURES.index(f.stem.rsplit("_", 1)[0])
        seen = [s for _, _, s in states if s >= 0]
        right += seen == [want]                       # one state, the right one, never another
        total += 1
        if seen != [want]:
            print(f"       {f.name}: {[GESTURES[s] for s in seen]}")
    print(f"  {'ok  ' if right >= 0.9 * total else 'FAIL'} stand-in states: {right}/{total} recordings steady and right")
    if right < 0.9 * total:
        failures.append("gestures")


def main(clang):
    with tempfile.TemporaryDirectory(prefix="road_monitor_lift_") as d:
        tmp = pathlib.Path(d)
        exe = tmp / "lift.exe"
        build(clang, exe)
        with concurrent.futures.ProcessPoolExecutor(max(1, (os.cpu_count() or 2) // 2)) as pool:
            for name, make, want in (("pothole, straight", straight, "pothole"),
                                     ("pothole in a corner", in_corner, "pothole"),
                                     ("pothole right after a corner", after_corner, "pothole"),
                                     ("pothole 2 s after a wheelie", after_wheelie, "pothole"),
                                     ("wheelie landing, 15-40 deg", wheelie, "landing")):
                check(name, verdicts(pool, exe, tmp, make), want)
            got = verdicts(pool, exe, tmp, rocking)
        print(f"  info pothole while rocking +-8 deg out of the saddle: "
              f"{got['landing']}/{got['landing'] + got['pothole']} wrongly tagged as landings")
        gestures(exe, tmp)
    print("FAILED: " + ", ".join(failures) if failures else "all passed")
    return not failures

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--clang", default=r"C:\Program Files\LLVM\bin\clang.exe")
    sys.exit(0 if main(ap.parse_args().clang) else 1)