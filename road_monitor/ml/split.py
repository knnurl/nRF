"""Cut a ride into labelled segments and place the pothole events (spec section 5).

    python ml/split.py <log>        print the segments and pothole events of a ride

Labels come from the "# label <name>" markers. Presses lag the surface change, so
TRIM_S is dropped at both ends of every label run (not at stream gaps: the surface
didn't change there). Segments never cross lost samples, so a feature window never
spans a gap. "off" and anything before the first label are unlabelled.

Pothole: button B is pressed 0.5-1.5 s after the impact. The event is the largest
|r| peak (5 Hz high-passed, as the detector sees it) within [press - 2.5 s,
press + 0.5 s].
"""
import sys

import numpy as np

import features as ft
import ridelog

CLASSES = ("smooth", "rough", "gravel")
TRIM_S = 2.0
LOOK_BACK_S, LOOK_AHEAD_S = 2.5, 0.5


def segments(ride, trim_s=TRIM_S):
    """[(class index, start, end)] in array positions, end exclusive."""
    changes = ride.labels() + [(int(ride.idx[-1]) + 1, None)]
    trim = int(round(trim_s * ride.odr))
    out = []
    for (i0, name), (i1, _) in zip(changes[:-1], changes[1:]):
        if name not in CLASSES:
            continue
        a, b = ride.pos(i0 + trim), ride.pos(i1 - trim)
        for c0, c1 in ride.chunks():
            s, e = max(a, c0), min(b, c1)
            if e > s:
                out.append((CLASSES.index(name), s, e))
    return out


def highpass_all(ride, acc=None):
    """|high-passed r| over the whole ride, filtered chunk by chunk."""
    if acc is None:
        acc, _ = ride.units()
    hp = np.zeros(len(acc), np.float32)
    for c0, c1 in ride.chunks():
        hp[c0:c1] = np.abs(ft.highpass(ft.accel_norm(acc[c0:c1])))
    return hp


def potholes(ride, hp=None):
    """Array positions of the impacts that the pothole presses point back to."""
    if hp is None:
        hp = highpass_all(ride)
    out = []
    for p in ride.presses("pothole"):
        a = ride.pos(p - int(round(LOOK_BACK_S * ride.odr)))
        b = ride.pos(p + int(round(LOOK_AHEAD_S * ride.odr)) + 1)
        if b > a:
            out.append(a + int(np.argmax(hp[a:b])))
    return np.array(out, int)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    r = ridelog.read(sys.argv[1])
    ridelog.report(r)
    t0 = r.idx[0]
    for c, s, e in segments(r):
        print(f"  {CLASSES[c]:>6}: {(r.idx[s] - t0) / r.odr:7.1f} - {(r.idx[e - 1] - t0) / r.odr:7.1f} s")
    hp = highpass_all(r)
    for p in potholes(r, hp):
        print(f"  pothole at {(r.idx[p] - t0) / r.odr:7.2f} s, |hp| {hp[p]:.2f} g")
