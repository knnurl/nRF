"""Train a gesture classifier on data/*.csv and export ../src/model.h.

Usage:  python train.py

Needs only numpy. Files are named <label>_<n>.csv (made by capture.py).
Model: per-window statistics of the accel and gyro signals with their window
mean removed (so they depend neither on how the board is held nor on the gyro's
bias), standardised, then softmax (multinomial logistic) regression trained by
gradient descent. Scored by leaving out one whole recording at a time; the
exported model is then trained on all recordings.
"""
import pathlib
import sys

import numpy as np

SAMPLE_HZ = 50     # must match the firmware's sample rate
WINDOW = 100       # samples per window (2 s at 50 Hz)
STEP = 25          # new window every 25 samples (0.5 s)
EPOCHS = 3000
LR = 0.1
L2 = 1e-3          # weight decay, keeps weights small on tiny datasets

# LED colour per label, as bits: 1 = red, 2 = green, 4 = blue (5 = violet).
# Labels not listed here get white (7).
COLOURS = {"circle": 1, "shake": 2, "still": 4, "handheld": 5}

HERE = pathlib.Path(__file__).parent


def features(win):
    """win: (WINDOW, 6) -> (7,). Must match features() in src/main.c.

    Columns: ax, ay, az (m/s^2), gx, gy, gz (rad/s). The features must not
    change when the board is rotated or the gyro has a different bias;
    check_invariance() tests both before training.
    Per 3-axis signal x (accel, then gyro):
      - RMS and max of |x - mean(x)|: how much it moves. Removing the window
        mean removes gravity's direction and the gyro bias.
      - RMS of |x[t] - x[t-1]|: how sharply. A sample-to-sample difference
        has no bias either; with the RMS it separates shakes from smooth circles.
    Plus std of |a|: motion along gravity only (|a| ignores sideways motion).
    Then log: the values span 0.001 (still) to 10+ (shake), and log makes a
    7x step count the same at either end. No min: a back-and-forth motion
    passes through its mean, so min |x - mean(x)| is ~0 and its log is noise.
    """
    a, g = win[:, :3], win[:, 3:]
    f = []
    for x in (a, g):
        d2 = ((x - x.mean(0)) ** 2).sum(1)        # squared |x - mean(x)| per sample
        j2 = (np.diff(x, axis=0) ** 2).sum(1)     # squared |x[t] - x[t-1]|
        f += [np.sqrt(d2.mean()), np.sqrt(d2.max()), np.sqrt(j2.mean())]
    f.append(np.linalg.norm(a, axis=1).std())
    return np.log(np.array(f) + 1e-6)


def check_invariance():
    """The same window with the board rotated and the gyro bias changed must
    give the same features.

    imu_ml's first features used |g|, which includes the gyro bias (~0.08 rad/s
    on this board): adding 0.1 rad/s of bias sent 'handheld' to the wrong class
    in almost every held-out window. This catches that before any training.
    """
    rng = np.random.default_rng(0)
    win = rng.normal(0, 1, (WINDOW, 6))
    win[:, 2] += 9.81                                   # gravity
    q, _ = np.linalg.qr(rng.normal(size=(3, 3)))
    q *= np.sign(np.linalg.det(q))                      # a rotation (det +1)
    moved = np.hstack([win[:, :3] @ q.T, win[:, 3:] @ q.T + [0.2, -0.15, 0.1]])
    err = np.max(np.abs(features(win) - features(moved)))
    if err > 1e-6:
        sys.exit(f"features() changes when the board is rotated or the gyro bias "
                 f"changes (max difference {err:.2g}): remove the window mean first")
    print(f"invariance check passed (max difference {err:.1g})")


def windows(sig):
    return [sig[i:i + WINDOW] for i in range(0, len(sig) - WINDOW + 1, STEP)]


def load():
    files = sorted((HERE / "data").glob("*.csv"))
    if not files:
        sys.exit("no data/*.csv yet - record some with capture.py")
    labels = sorted({f.stem.rsplit("_", 1)[0] for f in files})
    per_file = []  # (file name, label index, feature matrix) per recording
    for f in files:
        sig = np.loadtxt(f, delimiter=",", skiprows=1, ndmin=2)
        ws = windows(sig)
        if not ws:
            print(f"skip {f.name}: shorter than one window ({len(sig)} < {WINDOW})")
            continue
        per_file.append((f.name, labels.index(f.stem.rsplit("_", 1)[0]),
                         np.array([features(w) for w in ws])))
    return labels, per_file


def standardiser(X):
    mu, sigma = X.mean(0), X.std(0)
    sigma[sigma < 1e-6] = 1.0  # constant feature: avoid divide-by-zero
    return mu, sigma


def loro(per_file, k, fit_predict):
    """Leave one recording out, for every recording: train on the rest, test on it.

    Whole recordings, not windows: overlapping windows from one recording are
    near-copies, so mixing them would fake a high score. Every recording is
    tested once, which matters with only a few recordings per label.
    fit_predict(X_train, y_train, X_test, k) returns predicted labels for X_test.
    """
    y_true, y_pred = [], []
    for i, (name, c, X_te) in enumerate(per_file):
        rest = [r for j, r in enumerate(per_file) if j != i]
        X_tr = np.vstack([x for _, _, x in rest])
        y_tr = np.concatenate([[cc] * len(x) for _, cc, x in rest]).astype(int)
        mu, sigma = standardiser(X_tr)
        pred = fit_predict((X_tr - mu) / sigma, y_tr, (X_te - mu) / sigma, k)
        if (pred != c).any():
            print(f"  held out {name}: {(pred == c).mean():.0%} correct")
        y_true.append(np.full(len(X_te), c))
        y_pred.append(pred)
    return np.concatenate(y_true), np.concatenate(y_pred)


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


def softmax_fit_predict(X_tr, y_tr, X_te, k):
    W, b = fit(X_tr, y_tr, k)
    return (X_te @ W.T + b).argmax(1)


def report(name, y, pred, labels):
    print(f"{name} accuracy: {(pred == y).mean():.1%} on {len(y)} windows")
    k = len(labels)
    cm = np.zeros((k, k), int)
    np.add.at(cm, (y, pred), 1)
    width = max(len(l) for l in labels)
    print(" " * (width + 2) + " ".join(f"{l[:6]:>6}" for l in labels) + "   <- predicted")
    for l, row in zip(labels, cm):
        print(f"{l:>{width}}  " + " ".join(f"{v:6d}" for v in row))


def c_array(a):
    return ", ".join(f"{v:.6g}f" for v in np.ravel(a))


def export(labels, mu, sigma, W, b):
    k, n = W.shape
    rows = ",\n\t".join("{" + c_array(r) + "}" for r in W)
    names = ", ".join(f'"{l}"' for l in labels)
    colours = ", ".join(str(COLOURS.get(l, 7)) for l in labels)
    (HERE.parent / "src" / "model.h").write_text(f"""/* Generated by ml/train.py - do not edit. */
#ifndef MODEL_H
#define MODEL_H

#define SAMPLE_HZ {SAMPLE_HZ}
#define WINDOW {WINDOW}
#define STEP {STEP}
#define N_CLASSES {k}
#define N_FEATURES {n}

static const char *const model_labels[N_CLASSES] = {{{names}}};
static const unsigned char model_colours[N_CLASSES] = {{{colours}}};
static const float model_mu[N_FEATURES] = {{{c_array(mu)}}};
static const float model_sigma[N_FEATURES] = {{{c_array(sigma)}}};
static const float model_W[N_CLASSES][N_FEATURES] = {{
\t{rows}
}};
static const float model_b[N_CLASSES] = {{{c_array(b)}}};

#endif
""")
    print(f"wrote src/model.h ({k} classes: {', '.join(labels)})")


def main():
    check_invariance()
    labels, per_file = load()
    if len(labels) < 2:
        sys.exit(f"need at least 2 labels, have {labels}")
    k = len(labels)

    y, pred = loro(per_file, k, softmax_fit_predict)
    report("test (leave one recording out)", y, pred, labels)

    # The exported model learns from every recording.
    X = np.vstack([x for _, _, x in per_file])
    y = np.concatenate([[c] * len(x) for _, c, x in per_file]).astype(int)
    mu, sigma = standardiser(X)
    W, b = fit((X - mu) / sigma, y, k)
    report("train (all recordings)", y, ((X - mu) / sigma @ W.T + b).argmax(1), labels)
    export(labels, mu, sigma, W, b)


if __name__ == "__main__":
    main()
