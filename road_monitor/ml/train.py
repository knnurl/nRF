"""Train the road classifier, calibrate the stopped and pothole detectors, export the model.

    python ml/train.py rides/*.txt                  signal r = |a| - 1 (default)
    python ml/train.py rides/*.txt --signal axes    3-axis band-energy sum instead
    python ml/train.py rides/*.txt --compare        held-out accuracy for both, keep the better
    python ml/train.py rides/*.txt --out FILE       default: src/model.h

One log file per ride (ridelog.py format). Steps:
1. Stopped detector: the 5-100 Hz rms threshold sits in the valley between the
   stillness cluster and riding (log histogram over every window); the gyro std
   threshold is 2x the 95th percentile of the windows below it.
2. Road classes: windows wholly inside a trimmed label segment (split.py) and not
   stopped. Softmax regression on standardised features, tested leave-one-ride-out
   (whole rides: windows of one ride are near-copies of each other).
3. Pothole detector: |hp| threshold with 1 s refractory that best matches the
   aligned presses (F1, a detection within 0.25 s of an event).
4. Write src/model.h for the firmware, replacing the placeholder (and return the
   same float32 values). Rebuild the firmware afterwards.
"""
import argparse
import pathlib
import sys

import numpy as np

import features as ft
import ridelog
import split

HERE = pathlib.Path(__file__).parent
EPOCHS = 3000
LR = 0.1
L2 = 1e-3
MATCH_S = 0.25
STOP_GYRO_RANGE = (0.003, 0.1)      # rad/s: Otsu result is clamped to these
STOP_RMS_RANGE = (0.002, 0.05)      # g


def ride_windows(ride, signal):
    """All windows of a ride: features, label (-1 = none), detector inputs, end positions."""
    acc, gyr = ride.units()
    lab = np.full(len(acc), -1)
    for c, s, e in split.segments(ride):
        lab[s:e] = c
    run = np.concatenate([[0], np.cumsum(lab[1:] != lab[:-1])])   # label-run id per sample
    parts = []
    for c0, c1 in ride.chunks():
        if c1 - c0 < ft.N:
            continue
        w = ft.windows(acc[c0:c1], gyr[c0:c1], signal)
        end = c0 + w["end"]
        start = end - (ft.N - 1)
        y = np.where(run[start] == run[end], lab[end], -1)
        parts.append((w["x"], y, w["gyro_std"], w["rms"], end))
    if not parts:
        return None
    return {k: np.concatenate([p[i] for p in parts]) for i, k in enumerate(("x", "y", "gyro_std", "rms", "end"))}


def valley(v, lo, hi, bins=80):
    """Threshold in the density valley above the lowest cluster of log10(v), clamped.

    The lowest cluster is stillness (every ride starts with the power-on lock). Otsu's
    method is not used: it assumes classes of similar size, and stops are ~10% of a
    ride, so it splits smooth from rough instead (seen on the synthetic rides).
    """
    x = np.log10(np.maximum(v, 1e-9))
    h, e = np.histogram(x, bins)
    s = np.convolve(h, np.ones(3) / 3, "same")
    c = (e[:-1] + e[1:]) / 2
    first = next(i for i in range(bins)
                 if h[max(0, i - 2):i + 3].sum() >= 0.01 * len(x) and (i == bins - 1 or s[i] >= s[i + 1]))
    if first >= bins - 4:
        return float(np.clip(10 ** e[-1], lo, hi))
    second = first + 3 + int(np.argmax(s[first + 3:]))
    low = np.flatnonzero(s[first:second + 1] == s[first:second + 1].min()) + first
    return float(np.clip(10 ** c[low[len(low) // 2]], lo, hi))


def calibrate_stopped(gyro_std, rms):
    """rms separates stillness from riding by a decade; gyro std only has to reject
    turning the board by hand, so it is set from the quiet windows themselves."""
    thr_r = valley(rms, *STOP_RMS_RANGE)
    quiet = rms < thr_r
    # 2x the 95th percentile: rider sway passes; the few quiet windows where pedalling
    # starts at walking pace (rocking, no vibration yet) don't stretch it
    thr_g = 2 * np.percentile(gyro_std[quiet], 95) if quiet.any() else ft.DEFAULTS["stop_gyro_std"]
    return float(np.clip(thr_g, *STOP_GYRO_RANGE)), thr_r


def standardiser(X):
    mu, sigma = X.mean(0), X.std(0)
    sigma[sigma < 1e-6] = 1.0
    return mu, sigma


def softmax(z):
    z = z - z.max(1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(1, keepdims=True)


def fit(X, y, k):
    W, b = np.zeros((k, X.shape[1])), np.zeros(k)
    Y = np.eye(k)[y]
    for _ in range(EPOCHS):
        grad = softmax(X @ W.T + b) - Y
        W -= LR * (grad.T @ X / len(X) + L2 * W)
        b -= LR * grad.mean(0)
    return W, b


def loro(per_ride, k):
    """Leave one ride out, for every ride. per_ride: [(name, X, y)]. Returns y_true, y_pred."""
    yt, yp = [], []
    for i, (name, X_te, y_te) in enumerate(per_ride):
        rest = [r for j, r in enumerate(per_ride) if j != i]
        X_tr = np.vstack([x for _, x, _ in rest])
        y_tr = np.concatenate([y for _, _, y in rest])
        mu, sigma = standardiser(X_tr)
        W, b = fit((X_tr - mu) / sigma, y_tr, k)
        pred = (((X_te - mu) / sigma) @ W.T + b).argmax(1)
        print(f"    held out {name}: {(pred == y_te).mean():.1%} of {len(y_te)} windows")
        yt.append(y_te)
        yp.append(pred)
    return np.concatenate(yt), np.concatenate(yp)


def confusion(y, pred, labels):
    k = len(labels)
    cm = np.zeros((k, k), int)
    np.add.at(cm, (y, pred), 1)
    print("            " + " ".join(f"{l:>7}" for l in labels) + "   <- predicted")
    for l, row in zip(labels, cm):
        print(f"    {l:>7} " + " ".join(f"{v:7d}" for v in row))
    return cm


def match(det, events, tol):
    """Greedy one-to-one matching; returns true positives."""
    used, tp = set(), 0
    for e in events:
        near = [d for d in det if abs(d - e) <= tol and d not in used]
        if near:
            used.add(min(near, key=lambda d: abs(d - e)))
            tp += 1
    return tp


def tune_pothole(rides):
    """rides: [(ride, hp signed per chunk, aligned events)]. Returns threshold, P, R, F1."""
    best = None
    for thr in np.round(np.arange(0.5, 8.01, 0.1), 2):
        tp = fp = fn = 0
        for ride, hp, events in rides:
            det = np.concatenate([c0 + ft.potholes(hp[c0:c1], thr) for c0, c1 in ride.chunks()])
            t = match(det, events, MATCH_S * ride.odr)
            tp, fp, fn = tp + t, fp + len(det) - t, fn + len(events) - t
        f1 = 2 * tp / max(2 * tp + fp + fn, 1)
        if best is None or f1 >= best[3]:
            best = (float(thr), tp / max(tp + fp, 1), tp / max(tp + fn, 1), f1)
    return best


def train(paths, signal="norm", compare=False):
    rides = [ridelog.read(p) for p in paths]
    for r in rides:
        ridelog.report(r)
    model = dict(ft.DEFAULTS, classes=split.CLASSES)

    signals = ("norm", "axes") if compare else (signal,)
    results = {}
    for sig in signals:
        print(f"\nsignal {sig}:")
        wins = [(pathlib.Path(r.path).name, ride_windows(r, sig)) for r in rides]
        wins = [(n, w) for n, w in wins if w is not None]
        g = np.concatenate([w["gyro_std"] for _, w in wins])
        rms = np.concatenate([w["rms"] for _, w in wins])
        thr_g, thr_r = calibrate_stopped(g, rms)
        stop = lambda w: (w["gyro_std"] < np.float32(thr_g)) & (w["rms"] < np.float32(thr_r))
        print(f"  stopped detector: gyro std < {thr_g:.4f} rad/s and rms < {thr_r:.4f} g -> "
              f"{np.mean(np.concatenate([stop(w) for _, w in wins])):.1%} of windows stopped")
        per_ride = []
        for n, w in wins:
            keep = (w["y"] >= 0) & ~stop(w)
            if keep.any():
                per_ride.append((n, w["x"][keep], w["y"][keep]))
        counts = np.bincount(np.concatenate([y for _, _, y in per_ride]), minlength=3)
        print(f"  labelled riding windows: " + ", ".join(f"{c} {n}" for c, n in zip(split.CLASSES, counts)))
        acc = None
        if len(per_ride) >= 2:
            print("  leave-one-ride-out:")
            yt, yp = loro(per_ride, len(split.CLASSES))
            acc = float((yt == yp).mean())
            print(f"  accuracy {acc:.1%} on {len(yt)} windows")
            confusion(yt, yp, split.CLASSES)
        else:
            print("  only one labelled ride: no held-out test (record at least 2)")
        results[sig] = (acc, thr_g, thr_r, per_ride)

    sig = max(results, key=lambda s: results[s][0] or 0)
    acc, thr_g, thr_r, per_ride = results[sig]
    if compare:
        print(f"\nusing signal {sig}")
    X = np.vstack([x for _, x, _ in per_ride])
    y = np.concatenate([yy for _, _, yy in per_ride])
    mu, sigma = standardiser(X)
    W, b = fit((X - mu) / sigma, y, len(split.CLASSES))

    pot = []
    for r in rides:
        acc_g, _ = r.units()
        hp = np.zeros(len(acc_g), np.float32)
        for c0, c1 in r.chunks():
            hp[c0:c1] = ft.highpass(ft.accel_norm(acc_g[c0:c1]))
        pot.append((r, hp, split.potholes(r, np.abs(hp))))
    n_events = sum(len(e) for _, _, e in pot)
    if n_events:
        thr_p, prec, rec, f1 = tune_pothole(pot)
        print(f"\npothole detector: |hp| > {thr_p:.1f} g: precision {prec:.0%}, recall {rec:.0%}, "
              f"F1 {f1:.2f} over {n_events} marked potholes")
    else:
        thr_p, f1 = ft.DEFAULTS["pothole_g"], None
        print(f"\nno pothole presses: keeping the default threshold {thr_p} g")

    f32 = lambda a: np.asarray(a, np.float32)
    model.update(signal=sig, stop_gyro_std=float(np.float32(thr_g)), stop_rms=float(np.float32(thr_r)),
                 pothole_g=float(np.float32(thr_p)), mu=f32(mu), sigma=f32(sigma), W=f32(W), b=f32(b),
                 loro_accuracy=acc, pothole_f1=f1, n_rides=len(rides))
    return model


def c_floats(a):
    return ", ".join(f"{v:.9g}f" for v in np.ravel(a))


def export(model, path):
    W = np.asarray(model["W"])
    rows = ",\n\t".join("{" + c_floats(r) + "}" for r in W)
    names = ", ".join(f'"{c}"' for c in model["classes"])
    acc = model.get("loro_accuracy")
    pathlib.Path(path).write_text(f"""/* Generated by ml/train.py from {model.get('n_rides', '?')} rides - do not edit.
 * Leave-one-ride-out accuracy: {'n/a' if acc is None else f'{acc:.1%}'}.
 */
#ifndef MODEL_H
#define MODEL_H

#define HAVE_MODEL 1
#define MODEL_SIGNAL_AXES {1 if model['signal'] == 'axes' else 0}
#define MODEL_N_CLASSES {W.shape[0]}
#define MODEL_STOP_GYRO_STD {model['stop_gyro_std']:.9g}f
#define MODEL_STOP_RMS {model['stop_rms']:.9g}f
#define MODEL_POTHOLE_G {model['pothole_g']:.9g}f

static const char *const model_classes[MODEL_N_CLASSES] = {{{names}}};
static const float model_mu[{W.shape[1]}] = {{{c_floats(model['mu'])}}};
static const float model_sigma[{W.shape[1]}] = {{{c_floats(model['sigma'])}}};
static const float model_W[MODEL_N_CLASSES][{W.shape[1]}] = {{
\t{rows}
}};
static const float model_b[MODEL_N_CLASSES] = {{{c_floats(model['b'])}}};

#endif
""")
    print(f"wrote {path}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("logs", nargs="+")
    ap.add_argument("--signal", choices=("norm", "axes"), default="norm")
    ap.add_argument("--compare", action="store_true")
    ap.add_argument("--out", default=str(HERE.parent / "src" / "model.h"))
    a = ap.parse_args()
    if len(a.logs) < 1:
        sys.exit(__doc__)
    export(train(a.logs, a.signal, a.compare), a.out)
