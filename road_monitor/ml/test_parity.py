"""Stage 5 check: the firmware's C processing against the Python, on the same streams.

    python ml/test_parity.py [--clang PATH]

Builds tests/parity_main.c + src/{monitor,mekf,features}.c + the SDK's CMSIS-DSP FFT
with clang for the PC (no FMA contraction, like the float32 Python), then runs both
on: stage 1 scenarios (turns with a heading reset, braking, stops with ZARU), the desk
recordings, and synthetic rides through a model trained on other synthetic rides.
Compares every sample (lock, heading, quaternion, bias), every window (features,
stopped, class) and every event (turns, potholes). Exit code 0 = all within limits.
"""
import argparse
import pathlib
import shutil
import subprocess
import sys
import tempfile

import numpy as np

import features as ft
import monitor
import sim
import test_pipeline
import train

HERE = pathlib.Path(__file__).parent
ROOT = HERE.parent
CMSIS = ROOT.parent / "3.4.3" / "modules" / "lib" / "cmsis-dsp"
CMSIS_SOURCES = [f"Source/TransformFunctions/{n}.c" for n in (
    "arm_rfft_fast_f32", "arm_rfft_fast_init_f32", "arm_cfft_f32", "arm_cfft_init_f32",
    "arm_cfft_radix8_f32", "arm_bitreversal2")] + [
    f"Source/CommonTables/{n}.c" for n in ("arm_common_tables", "arm_const_structs")]
LIMITS = {"psi": 1.7e-4, "q": 1e-5, "bias": 1e-6, "x": 1e-4}   # rad, -, rad/s, ln units
failures = []


def build(clang, exe, model_h=None):
    cmd = [clang, "-O2", "-ffp-contract=off", "-std=c11", "-Wno-unused-const-variable",
           "-Wno-deprecated-declarations", "-I", str(ROOT / "src"), "-I", str(CMSIS / "Include"),
           "-I", str(CMSIS / "PrivateInclude"),
           *(str(ROOT / "src" / f) for f in ("monitor.c", "mekf.c", "features.c")),
           str(ROOT / "tests" / "parity_main.c"), *(str(CMSIS / s) for s in CMSIS_SOURCES), "-o", str(exe)]
    if model_h:
        cmd[1:1] = ["-include", str(model_h)]
    subprocess.run(cmd, check=True)


def run_c(exe, tmp, name, raw, dt, resets):
    inp = tmp / f"{name}.bin"
    with open(inp, "wb") as f:
        np.array([len(raw)], np.int32).tofile(f)
        np.array([dt], np.float32).tofile(f)
        np.array([len(resets)], np.int32).tofile(f)
        np.array(resets, np.int32).tofile(f)
        np.ascontiguousarray(raw, np.int32).tofile(f)
    prefix = str(tmp / f"{name}_")
    subprocess.run([str(exe), str(inp), prefix], check=True, capture_output=True)
    s = np.fromfile(prefix + "samples.bin", np.float32).reshape(-1, 9)
    w = np.fromfile(prefix + "windows.bin", np.float32).reshape(-1, 12)
    turns, pots = [], []
    for line in open(prefix + "events.txt"):
        p = line.split()
        if p[0] == "turn":
            turns.append((int(p[1]), int(p[2])))
        else:
            pots.append(int(p[1]))
    return s, w, turns, np.array(pots, int)


def compare(exe, tmp, name, raw, odr, model=ft.DEFAULTS, resets=()):
    resets = list(resets)
    s, w, turns, pots = run_c(exe, tmp, name, raw, np.float32(1.0 / odr), resets)
    acc, gyr = ft.to_units(raw)
    py = monitor.run(acc, gyr, odr, model=model, resets=resets)
    locked_c = s[:, 0] > 0
    locked_p = ~np.isnan(py["psi"])
    both = locked_c & locked_p
    d_psi = np.abs(s[both, 1] - py["psi"][both]).max(initial=0)
    d_q = np.abs(s[both, 2:6] - py["q"][both]).max(initial=0)
    d_b = np.abs(s[both, 6:9] - py["bias"][both]).max(initial=0)
    pw = py["windows"]
    x_p = pw["x"]
    n = min(len(w), len(x_p))
    d_x = np.abs(w[:n, :6] - x_p[:n]).max(initial=0)
    stop_mis = int((w[:n, 9].astype(bool) != py["stopped"][:n]).sum())
    cls_mis = int((w[:n, 10].astype(int) != py["raw_class"][:n]).sum())
    shown_mis = int((w[:n, 11].astype(int) != py["shown"][:n]).sum())
    ok = (np.array_equal(locked_c, locked_p) and d_psi <= LIMITS["psi"] and d_q <= LIMITS["q"]
          and d_b <= LIMITS["bias"] and len(w) == len(x_p) and d_x <= LIMITS["x"]
          and stop_mis == cls_mis == shown_mis == 0 and turns == py["turns"]
          and np.array_equal(pots, py["potholes"]))
    lock = int(np.argmax(locked_c)) if locked_c.any() else -1
    print(f"  [{'pass' if ok else 'FAIL'}] {name}: {len(raw)} samples, lock at {lock} "
          f"({'same' if np.array_equal(locked_c, locked_p) else 'DIFFERENT'}); max |C - Py|: heading "
          f"{np.degrees(d_psi):.2e} deg, q {d_q:.1e}, bias {d_b:.1e} rad/s, features {d_x:.1e}; "
          f"{len(w)} windows, mismatches stopped {stop_mis} class {cls_mis} shown {shown_mis}; "
          f"turns {len(turns)} {'=' if turns == py['turns'] else '!='}, potholes {len(pots)} "
          f"{'=' if np.array_equal(pots, py['potholes']) else '!='}")
    if not ok:
        failures.append(name)


def main(clang):
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="road_monitor_parity_"))
    exe = tmp / "parity.exe"
    print(f"building {exe.name} (placeholder model)")
    build(clang, exe)

    print("\n1. Stage 1 scenarios (no model)")
    import test_mekf
    tr = test_mekf.build_turns()
    raw, truth = sim.simulate(tr, seed=1)
    compare(exe, tmp, "turns_reset", raw, truth["odr"], resets=[int(60 * tr.odr)])
    tr = sim.Track().still(5).ramp(30, 0, 15).ride(5, 15).ramp(3, 15, 0.3).ride(1, 0.3).ramp(1, 0.3, 0).still(10)
    raw, truth = sim.simulate(tr, seed=2)
    compare(exe, tmp, "braking", raw, truth["odr"])
    tr = sim.Track().still(5)
    for _ in range(4):
        tr.ramp(10, 0, 6).ride(50, 6, "gravel").ramp(5, 6, 0).still(15, foot_lean_deg=5)
    raw, truth = sim.simulate(tr, seed=3, bias_drift=(5e-6, -3e-6, 5e-6))
    compare(exe, tmp, "stops_gravel", raw, truth["odr"])

    print("\n2. Desk recordings (50 Hz)")
    data = ROOT.parent / "imu_ml" / "ml" / "data"
    for group in ((0, 1, 2, 3), (4, 5, 6, 7)):
        d = np.vstack([np.loadtxt(data / f"still_{i}.csv", delimiter=",", skiprows=1) for i in group])
        raw = np.column_stack([np.round(d[:, :3] / sim.G * 1000), np.round(np.degrees(d[:, 3:]) * 1000)])
        compare(exe, tmp, f"desk_still_{group[0]}-{group[-1]}", raw.astype(np.int32), 50.0)

    print("\n3. Synthetic rides through a trained model")
    rides = test_pipeline.make_rides(tmp, rides=3, minutes=3)
    model = train.train([p for p, *_ in rides[:2]], signal="norm")
    model_h = tmp / "model.h"
    train.export(model, model_h)
    exe_m = tmp / "parity_model.exe"
    build(clang, exe_m, model_h)
    raw, markers, first, truth = sim.synth_ride(seed=7, minutes=3)
    compare(exe_m, tmp, "ride_norm_model", raw, truth["odr"], model=model)
    model_a = train.train([p for p, *_ in rides[:2]], signal="axes")
    train.export(model_a, model_h)
    build(clang, exe_m, model_h)
    compare(exe_m, tmp, "ride_axes_model", raw, truth["odr"], model=model_a)

    if failures:
        print(f"\nFAILED: {', '.join(failures)} (inputs and outputs kept in {tmp})")
    else:
        shutil.rmtree(tmp)
        print("\nALL PASSED")
    return not failures


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--clang", default=r"C:\Program Files\LLVM\bin\clang.exe")
    sys.exit(0 if main(ap.parse_args().clang) else 1)
