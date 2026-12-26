"""Stage 1 check: the MEKF on synthetic rides with known truth, then on desk and car data.

    python ml/test_mekf.py

Each scenario runs with the accel gate on and off (and ZARU on and off for the
stops), prints the errors side by side, and asserts the pass limits. Exit code
0 = all passed.
"""
import pathlib
import subprocess
import sys

import numpy as np

import features as ft
import mekf
import monitor
import sim

HERE = pathlib.Path(__file__).parent
failures = []


def check(name, ok, detail):
    print(f"  [{'pass' if ok else 'FAIL'}] {name}: {detail}")
    if not ok:
        failures.append(name)


def errors(out, truth, sl=slice(None)):
    """Tilt error (deg) per sample, heading error (deg) relative to the lock, bias error."""
    locked = ~np.isnan(out["psi"])
    i0 = int(np.argmax(locked))
    up = out["up"]
    tilt = np.degrees(np.arccos(np.clip((up * truth["up"]).sum(1), -1, 1)))
    head = np.degrees((out["psi"] - out["psi"][i0]) - (truth["yaw"] - truth["yaw"][i0]))
    return tilt[sl], head[sl], (out["bias"] - truth["bias"])[sl], i0


def run(track, gate=True, zaru=True, seed=1, acc_offset=(0, 0, 0), **kw):
    """Without the accel offset by default: it tilts the estimate by a fixed amount that
    no filter can remove (spec 1.2: a 6-position calibration does); scenario 1 checks it."""
    raw, truth = sim.simulate(track, seed=seed, acc_offset=acc_offset, **kw)
    acc, gyr = ft.to_units(raw)
    return monitor.run(acc, gyr, truth["odr"], gate=gate, zaru=zaru), truth


def sec(track, s):
    return int(round(s * track.odr))


def scenario_still():
    print("\n1. Still, 60 s (desk bias, arbitrary mount)")
    tr = sim.Track().still(60)
    out, truth = run(tr)
    tilt, head, berr, i0 = errors(out, truth, slice(None))
    lock_s = i0 / tr.odr
    check("locks within 1.5 s", lock_s <= 1.5, f"locked at {lock_s:.2f} s")
    check("bias error < 0.5 mrad/s", np.abs(berr[-1]).max() < 5e-4,
          f"final bias error {np.round(berr[-1] * 1000, 3)} mrad/s")
    check("heading flat (< 0.3 deg in 60 s)", abs(head[-1]) < 0.3, f"heading drift {head[-1]:+.3f} deg")
    check("tilt < 0.5 deg", np.nanmax(tilt) < 0.5, f"max tilt error {np.nanmax(tilt):.3f} deg")
    # With the board's +0.034 g z offset the measured "up" is tilted by a fixed angle
    out, truth = run(tr, acc_offset=sim.ACC_OFFSET)
    tilt, _, _, _ = errors(out, truth)
    u = truth["up"][-1]
    seen = u + sim.ACC_OFFSET
    expect = np.degrees(np.arccos(u @ seen / np.linalg.norm(seen)))
    check("offset tilt = the offset's own angle", abs(tilt[-1] - expect) < 0.1,
          f"{tilt[-1]:.2f} deg, offset alone explains {expect:.2f} deg; g_ref {out['nav'].g_ref:.4f} g "
          f"(|up + offset| = {np.linalg.norm(seen):.4f})")


def build_turns():
    tr = sim.Track().still(5).ramp(25, 0, 6)
    for a in (90, -90, 90, 90):
        tr.ride(8, 6).turn(a, 4, 6)
    return tr.ride(6, 6).ramp(25, 6, 0).still(5)


def scenario_turns():
    print("\n2. Four 90 deg turns at 6 m/s (left, right, left, left), 4 s each")
    tr = build_turns()
    res = {}
    for gate in (True, False):
        out, truth = run(tr, gate=gate)
        tilt, head, _, _ = errors(out, truth)
        end = sec(tr, 5 + 25 + 4 * 12 + 6)
        res[gate] = (np.nanmax(tilt), head[end], out["turns"])
        print(f"  gate {'on ' if gate else 'off'}: max tilt {res[gate][0]:5.2f} deg, heading error "
              f"after 4 turns {res[gate][1]:+6.2f} deg, events {[e for _, e in out['turns']]}")
    events = [e for _, e in res[True][2]]
    check("4 turn events, directions L R L L", events == [1, -1, 1, 1], f"{events}")
    check("heading error < 2 deg after 360 deg of turns", abs(res[True][1]) < 2, f"{res[True][1]:+.2f} deg")
    check("tilt < 3 deg", res[True][0] < 3, f"{res[True][0]:.2f} deg")


def scenario_braking():
    print("\n3. Braking at 0.5 g for 3 s (15 -> 0.3 m/s)")
    tr = sim.Track().still(5).ramp(30, 0, 15).ride(5, 15).ramp(3, 15, 0.3).ride(1, 0.3).ramp(1, 0.3, 0).still(10)
    t0, t1 = sec(tr, 40), sec(tr, 55)
    res = {}
    for gate in (True, False):
        out, truth = run(tr, gate=gate)
        tilt, _, _, _ = errors(out, truth)
        res[gate] = (np.nanmax(tilt[t0:t1]), np.nanmax(tilt[:t0]))
        print(f"  gate {'on ' if gate else 'off'}: max tilt error braking + 10 s after "
              f"{res[gate][0]:5.2f} deg (before braking {res[gate][1]:.2f} deg); "
              f"blocks gated {out['nav'].n_gated}/{out['nav'].n_gated + out['nav'].n_updates}")
    check("gated tilt error < 2 deg", res[True][0] < 2, f"{res[True][0]:.2f} deg")
    check("gate helps by > 3x", res[False][0] > 3 * res[True][0],
          f"ungated {res[False][0]:.2f} deg vs gated {res[True][0]:.2f} deg")


def scenario_banked():
    print("\n4. Steady 20 deg banked turn for 5 s at 8 m/s")
    r = np.tan(np.radians(20)) * sim.G / 8
    angle = np.degrees(r) * 5                        # turn() is raised-cosine: same total angle
    tr = sim.Track().still(5).ramp(30, 0, 8).ride(5, 8).turn(angle, 5, 8, pedal=False).ride(10, 8).ramp(20, 8, 0).still(5)
    t0, t1 = sec(tr, 40), sec(tr, 55)
    res = {}
    for gate in (True, False):
        out, truth = run(tr, gate=gate)
        tilt, head, _, _ = errors(out, truth)
        res[gate] = (np.nanmax(tilt[t0:t1]), head[t1] - head[t0])
        print(f"  gate {'on ' if gate else 'off'}: max tilt error {res[gate][0]:5.2f} deg, "
              f"heading error over the {angle:.0f} deg turn {res[gate][1]:+.2f} deg, "
              f"turn events {[e for _, e in out['turns']]}")
    check("gated tilt error < 2 deg", res[True][0] < 2, f"{res[True][0]:.2f} deg")
    check("gated turn angle error < 2 deg", abs(res[True][1]) < 2, f"{res[True][1]:+.2f} deg")
    check("gate helps tilt by > 3x", res[False][0] > 3 * res[True][0],
          f"ungated {res[False][0]:.2f} vs gated {res[True][0]:.2f} deg")


def scenario_gravel():
    print("\n5. Gravel vibration, 60 s at 6 m/s")
    tr = sim.Track().still(5).ramp(25, 0, 6).ride(60, 6, "gravel").ramp(25, 6, 0).still(5)
    t0, t1 = sec(tr, 30), sec(tr, 90)
    res = {}
    for gate in (True, False):
        out, truth = run(tr, gate=gate)
        tilt, head, _, _ = errors(out, truth)
        nav = out["nav"]
        res[gate] = (np.nanmax(tilt[t0:t1]), head[t1] - head[t0], nav.n_updates / (nav.n_updates + nav.n_gated))
        print(f"  gate {'on ' if gate else 'off'}: max tilt error {res[gate][0]:5.2f} deg, heading drift "
              f"{res[gate][1]:+.2f} deg/min, accel updates accepted {res[gate][2]:.0%}")
    check("tilt < 2 deg on gravel", res[True][0] < 2, f"{res[True][0]:.2f} deg")
    check("heading drift < 1 deg/min", abs(res[True][1]) < 1, f"{res[True][1]:+.2f} deg")
    check("most accel blocks still used (> 50%)", res[True][2] > 0.5, f"{res[True][2]:.0%}")


def scenario_stops():
    print("\n6. Stops with ZARU: bias drifts 0.3 mrad/s per minute; 4 stops of 15 s with a 5 deg "
          "foot-down lean")
    tr = sim.Track().still(5)
    for _ in range(4):
        tr.ramp(10, 0, 6).ride(50, 6).ramp(5, 6, 0).still(15, foot_lean_deg=5)
    drift = (5e-6, -3e-6, 5e-6)
    res = {}
    for zaru in (True, False):
        out, truth = run(tr, zaru=zaru, bias_drift=drift)
        _, head, berr, _ = errors(out, truth)
        nav = out["nav"]
        res[zaru] = (np.abs(berr[-1]).max(), head[-1], nav.n_zaru, nav.n_zaru_rejected)
        print(f"  ZARU {'on ' if zaru else 'off'}: final bias error {res[zaru][0] * 1000:.2f} mrad/s, "
              f"heading error {res[zaru][1]:+.2f} deg after {tr.n / tr.odr:.0f} s, "
              f"ZARU used {res[zaru][2]}, rejected {res[zaru][3]}")
    check("ZARU keeps bias error < 0.5 mrad/s", res[True][0] < 5e-4, f"{res[True][0] * 1000:.2f} mrad/s")
    check("ZARU reduces heading error", abs(res[True][1]) < abs(res[False][1]),
          f"{res[True][1]:+.2f} vs {res[False][1]:+.2f} deg")


def scenario_lock():
    print("\n7. Power-on while riding: no lock until the first stop")
    tr = sim.Track().ride(30, 6).ramp(4, 6, 0).still(10).ramp(10, 0, 6).ride(10, 6)
    out, truth = run(tr)
    locked = ~np.isnan(out["psi"])
    stop_at = sec(tr, 34)
    lock_at = int(np.argmax(locked))
    tilt, _, _, _ = errors(out, truth)
    check("not locked while riding", not locked[:stop_at].any(), f"first lock at {lock_at / tr.odr:.2f} s")
    check("locks within 2.5 s of stopping", 0 <= (lock_at - stop_at) / tr.odr <= 2.5,
          f"{(lock_at - stop_at) / tr.odr:.2f} s after the stop")
    still_end = sec(tr, 44)
    check("tilt < 1 deg from lock to end of the stop", np.nanmax(tilt[:still_end]) < 1,
          f"{np.nanmax(tilt[:still_end]):.2f} deg (then {np.nanmax(tilt[still_end:]):.2f} deg while "
          f"accelerating at 0.06 g, which no gate can see: spec 1.2)")


def scenario_reset_and_refractory():
    print("\n8. Heading reset; one slow 180 deg U-turn")
    tr = sim.Track().still(5).ramp(25, 0, 5).ride(5, 5).turn(180, 10, 5).ride(10, 5).ramp(20, 5, 0).still(5)
    reset_at = sec(tr, 50)
    raw, truth = sim.simulate(tr, seed=3)
    acc, gyr = ft.to_units(raw)
    out = monitor.run(acc, gyr, truth["odr"], resets=[reset_at])
    events = [e for _, e in out["turns"]]
    check("U-turn over 10 s gives one event", events == [1], f"{events}")
    check("reset sets heading to 0", abs(out["psi"][reset_at]) < 1e-3, f"psi after reset {out['psi'][reset_at]:.5f} rad")


def load_csv(text):
    """imu_ml CSV (m/s^2, rad/s) -> float32 g, rad/s."""
    d = np.loadtxt(text.splitlines(), delimiter=",", skiprows=1, ndmin=2)
    return (d[:, :3] / sim.G).astype(np.float32), d[:, 3:].astype(np.float32)


def desk_replay():
    print("\n9. Desk recordings (imu_ml/ml/data, 50 Hz): 4 x 10 s flat, then 4 x 10 s on its side")
    data = HERE.parent.parent / "imu_ml" / "ml" / "data"
    for group in ((0, 1, 2, 3), (4, 5, 6, 7)):
        parts = [load_csv((data / f"still_{i}.csv").read_text()) for i in group]
        acc = np.concatenate([p[0] for p in parts])
        gyr = np.concatenate([p[1] for p in parts])
        out = monitor.run(acc, gyr, odr=50.0)
        nav = out["nav"]
        b = out["bias"][-1]
        i0 = int(np.argmax(~np.isnan(out["psi"])))
        drift = np.degrees(out["psi"][-1])
        print(f"  still_{group[0]}-{group[-1]}: locked at {i0 / 50:.1f} s, g_ref {nav.g_ref:.4f} g, "
              f"bias {np.round(b, 4)} rad/s (mean gyro {np.round(gyr.mean(0), 4)}), "
              f"ZARU {nav.n_zaru}, heading {drift:+.3f} deg in {(len(acc) - i0) / 50:.0f} s")
        check(f"still_{group[0]}-{group[-1]} bias = mean gyro within 0.5 mrad/s",
              np.abs(b - gyr.mean(0)).max() < 5e-4, f"{np.round((b - gyr.mean(0)) * 1000, 3)} mrad/s")
        rate = drift / ((len(acc) - i0) / 50 / 60)
        check(f"still_{group[0]}-{group[-1]} heading flat (< 1 deg/min)", abs(rate) < 1, f"{rate:+.2f} deg/min")


def car_replay():
    print("\n10. Car at 140 km/h, board loose on a seat (imu-ml-bias-free branch, 50 Hz), informational")
    try:
        text = subprocess.run(["git", "show", "imu-ml-bias-free:imu_ml/ml/field/car140_0.csv"],
                              capture_output=True, text=True, check=True, cwd=HERE).stdout
    except (subprocess.CalledProcessError, FileNotFoundError):
        print("  skipped: branch imu-ml-bias-free not available")
        return
    acc, gyr = load_csv(text)
    a0 = acc[:256].mean(0)
    nav = mekf.Nav(odr=50.0)
    nav.hop(True, np.array([0.0209, -0.0676, 0.0299], np.float32), 0.001, a0)   # lock with the desk bias
    up0 = nav.kf.up()
    psi = []
    for a, g in zip(acc, gyr):
        nav.sample(a, g)
        psi.append(nav.psi)
    tilt = np.degrees(np.arccos(np.clip(up0 @ nav.kf.up(), -1, 1)))
    print(f"  {len(acc) / 50:.0f} s: tilt moved {tilt:.2f} deg, heading {np.degrees(psi[-1]):+.1f} deg "
          f"(highway: lane changes and curves), accel blocks accepted "
          f"{nav.n_updates}/{nav.n_updates + nav.n_gated}")


if __name__ == "__main__":
    print(f"MEKF: block {mekf.BLOCK} samples, gates |a| {mekf.ACC_GATE} g and rate {mekf.GYRO_GATE} rad/s; "
          f"turns {mekf.TURN_ANGLE_DEG} deg in {mekf.TURN_WINDOW_S} s, refractory {mekf.TURN_REFRACTORY_S} s")
    for f in (scenario_still, scenario_turns, scenario_braking, scenario_banked, scenario_gravel,
              scenario_stops, scenario_lock, scenario_reset_and_refractory, desk_replay, car_replay):
        f()
    print(f"\n{'ALL PASSED' if not failures else 'FAILED: ' + ', '.join(failures)}")
    sys.exit(1 if failures else 0)
