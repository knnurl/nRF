"""Stage 4 check: the whole PC pipeline on synthetic rides, before real rides exist.

    python ml/test_pipeline.py [--keep]

Generates labelled rides (sim.synth_ride: surfaces at random speeds, turns, stops,
potholes, late label and pothole presses, random board mount), writes them as phone
logs with lost notifications, timestamps and CRLF line ends, then checks every step
against the truth: reader and gap check, split, pothole alignment, training
(leave-one-ride-out), stopped and pothole detectors, model.h export. Exit code 0 =
all passed. --keep leaves the logs and model.h in the temp folder it prints.
"""
import pathlib
import shutil
import sys
import tempfile

import numpy as np

import features as ft
import ridelog
import sim
import split
import train

RIDES = 4
MINUTES = 5.0
DROP = 0.004                       # fraction of notifications lost
failures = []


def check(name, ok, detail):
    print(f"  [{'pass' if ok else 'FAIL'}] {name}: {detail}")
    if not ok:
        failures.append(name)


def make_rides(folder, rides=RIDES, minutes=MINUTES):
    out = []
    for k in range(rides):
        raw, markers, first, truth = sim.synth_ride(seed=k, minutes=minutes)
        path = folder / f"ride_{k}.txt"
        lost = ridelog.write(path, raw, markers, odr=truth["odr"], first=first, drop=DROP, seed=k,
                             timestamps=k % 2 == 1, crlf=k == 2)
        out.append((path, raw, markers, first, truth, lost))
    return out


def main(keep=False):
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="road_monitor_"))
    print(f"synthetic rides in {tmp}")
    rides = make_rides(tmp)

    print("\n1. Reader and gap check")
    for path, raw, markers, first, truth, lost in rides:
        r = ridelog.read(path)
        inside = lost[(lost > r.idx[0]) & (lost < r.idx[-1])]          # a lost tail is no gap
        n_gap = sum(k for _, k in r.gaps)
        check(f"{path.name}: lost samples found", n_gap == len(inside),
              f"{n_gap} in {len(r.gaps)} gaps, {len(inside)} dropped")
        check(f"{path.name}: samples intact", np.array_equal(r.raw, raw[r.idx]) and r.duplicates == 0,
              f"{len(r.idx)} samples, {r.junk} junk lines")
        check(f"{path.name}: rate", abs(r.odr - truth["odr"]) < 0.01, f"{r.odr:.2f} Hz")

    print("\n2. Split: labelled segments vs the true surface")
    for path, raw, markers, first, truth, lost in rides:
        r = ridelog.read(path)
        segs = split.segments(r)
        right = total = 0
        for c, s, e in segs:
            surf = truth["surface"][r.idx[s:e]]
            moving = surf != ""
            right += (surf[moving] == split.CLASSES[c]).sum()
            total += moving.sum()
        cover = total / truth["moving"][r.idx[0]:].sum()
        check(f"{path.name}: segment labels right", right / total > 0.99,
              f"{right / total:.2%} of {len(segs)} segments' moving samples; {cover:.0%} of riding labelled")

    print("\n3. Pothole look-back alignment (the largest peak may be the front or the rear wheel)")
    errs = []
    for path, raw, markers, first, truth, lost in rides:
        r = ridelog.read(path)
        impacts = np.concatenate([truth["potholes"], truth["potholes_rear"]])
        for e in r.idx[split.potholes(r)]:
            errs.append(np.min(np.abs(impacts - e)) / truth["odr"])
    errs = np.array(errs)
    check("aligned within 0.1 s of an impact", (errs <= 0.1).mean() >= 0.95,
          f"{(errs <= 0.1).mean():.0%} of {len(errs)} presses; median {np.median(errs) * 1000:.0f} ms")

    print("\n4. Training (both road signals compared)")
    model = train.train([p for p, *_ in rides], compare=True)
    check("leave-one-ride-out accuracy >= 85%", (model["loro_accuracy"] or 0) >= 0.85,
          f"{model['loro_accuracy']:.1%} with signal {model['signal']}")
    check("pothole F1 >= 0.8", (model["pothole_f1"] or 0) >= 0.8, f"F1 {model['pothole_f1']:.2f} at "
          f"{model['pothole_g']:.1f} g")
    tp = fp = fn = mixed = 0
    for path, raw, markers, first, truth, lost in rides:
        r = ridelog.read(path)
        acc, gyr = r.units()
        for c0, c1 in r.chunks():
            if c1 - c0 < ft.N:
                continue
            w = ft.windows(acc[c0:c1], gyr[c0:c1], model["signal"])
            pred = ft.stopped(w, model)
            moving = np.array([truth["moving"][i - ft.N + 1:i + 1].sum() for i in r.idx[c0 + w["end"]]])
            true, clear = moving == 0, (moving == 0) | (moving == ft.N)   # skip windows half in a stop
            mixed += (~clear).sum()
            pred, true = pred[clear], true[clear]
            tp, fp, fn = tp + (pred & true).sum(), fp + (pred & ~true).sum(), fn + (~pred & true).sum()
    check("stopped detector precision and recall >= 0.9", tp / (tp + fp) >= 0.9 and tp / (tp + fn) >= 0.9,
          f"precision {tp / (tp + fp):.1%}, recall {tp / (tp + fn):.1%} over {tp + fn} wholly stopped "
          f"windows ({mixed} windows straddling a stop's start or end not scored)")

    print("\n5. Export")
    out = tmp / "model.h"
    train.export(model, out)
    text = out.read_text()
    check("model.h has the model", "#define HAVE_MODEL 1" in text and "model_W" in text,
          f"{len(text)} bytes")

    if keep:
        print(f"\nkept {tmp}")
    else:
        shutil.rmtree(tmp)
    print(f"\n{'ALL PASSED' if not failures else 'FAILED: ' + ', '.join(failures)}")
    return not failures


if __name__ == "__main__":
    sys.exit(0 if main("--keep" in sys.argv) else 1)
