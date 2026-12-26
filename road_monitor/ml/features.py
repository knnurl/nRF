"""Road-signal features, stopped detector and pothole detector (spec section 2).

float32 throughout, in the same operation order as src/features.c, so the C port
can be checked against this file (ml/test_parity.py).

Every HOP = 128 samples, over the last N = 256 (1.23 s at 208 Hz):
  r = |a| - 1 (g), mean removed, Hann window, real FFT (0.8125 Hz/bin)
  E_b  = mean-square of r in each band 5-10 / 10-20 / 20-50 / 50-100 Hz (g^2)
  rms  = sqrt(E_0 + E_1 + E_2 + E_3)                (Parseval: RMS of 5-100 Hz)
  crest = max|hp| / RMS(hp), hp = r through a 5 Hz 2nd-order Butterworth high-pass
  gyro mean (3), gyro std (norm of the per-axis std), accel mean (3)
  stopped = gyro std < stop_gyro_std AND rms < stop_rms
Classifier input: ln E_0..E_3, ln rms, ln crest.

signal="axes" replaces |a| by the sum of the 3 accel axes' band energies (spec
section 2, alternative); crest still uses r.

Pothole: |hp| > pothole_g on a sample, then 1 s refractory.
"""
import numpy as np
from scipy.signal import lfilter

F = np.float32
N = 256
HOP = 128
FS = 208.0                      # nominal rate the bins and high-pass are designed for
BANDS = ((7, 12), (13, 24), (25, 61), (62, 123))  # inclusive FFT bins at FS / N Hz
BAND_HZ = ("5-10", "10-20", "20-50", "50-100")
HP_B = np.array([0.898691833, -1.79738367, 0.898691833], F)   # butter(2, 5, 'hp', fs=208)
HP_A = np.array([1.0, -1.78709388, 0.807673514], F)
HANN = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(N) / N)).astype(F)  # periodic
SCALE = F(2.0 / (N * 96.0))     # 96 = sum(HANN^2): one-sided power -> mean square
EPS = F(1e-10)
REFRACTORY = 208                # pothole refractory, samples (1 s)
DEG2RAD = F(0.0174532925)
FEATURE_NAMES = tuple(f"ln E {b} Hz" for b in BAND_HZ) + ("ln rms", "ln crest")
N_FEATURES = len(FEATURE_NAMES)

# Until ml/train.py has seen real rides (src/model_placeholder.h holds the same).
DEFAULTS = {
    "signal": "norm",
    "stop_gyro_std": 0.02,      # rad/s (1.1 deg/s)
    "stop_rms": 0.008,          # g, 5-100 Hz
    "pothole_g": 2.0,           # g, |hp|
    "classes": ("smooth", "rough", "gravel"),
    "W": None,                  # no classifier yet
}


def to_units(raw):
    """Stream integers (mg, mdps), shape (n, 6) -> accel in g, gyro in rad/s (float32)."""
    raw = np.asarray(raw).astype(F)
    return raw[:, :3] / F(1000), raw[:, 3:] / F(1000) * DEG2RAD


def accel_norm(acc):
    """r = |a| - 1, in the C order ((x*x + y*y) + z*z)."""
    x, y, z = acc[:, 0], acc[:, 1], acc[:, 2]
    return np.sqrt(x * x + y * y + z * z) - F(1)


def highpass(r):
    """5 Hz high-pass, direct form II transposed, starting in steady state for r[0]."""
    zi = np.array([-HP_B[0] * r[0], HP_B[2] * r[0]], F)
    return lfilter(HP_B, HP_A, r, zi=zi)[0].astype(F)


def hop_ends(n_samples):
    """Index of the last sample of every window that fits in n_samples."""
    return np.arange(N - 1, n_samples, HOP)


def _band_energy(x):
    """x: (windows, N) float32 -> (windows, 4) mean-square per band."""
    x = (x - x.sum(1, keepdims=True) / F(N)) * HANN
    X = np.fft.rfft(x, axis=1)
    p = X.real * X.real + X.imag * X.imag
    return np.stack([p[:, lo:hi + 1].sum(1) for lo, hi in BANDS], 1) * SCALE


def windows(acc, gyr, signal="norm"):
    """Features of every window of one contiguous run of samples.

    acc, gyr: (n, 3) float32 in g and rad/s. Returns a dict of per-window arrays;
    "end" is the index of each window's last sample, and "hp" the whole high-pass.
    """
    r = accel_norm(acc)
    hp = highpass(r)
    ends = hop_ends(len(r))
    idx = (ends - (N - 1))[:, None] + np.arange(N)
    if signal == "norm":
        E = _band_energy(r[idx])
    elif signal == "axes":
        E = _band_energy(acc[idx, 0]) + _band_energy(acc[idx, 1]) + _band_energy(acc[idx, 2])
    else:
        raise ValueError(signal)
    rms = np.sqrt(E[:, 0] + E[:, 1] + E[:, 2] + E[:, 3])
    h = hp[idx]
    hp_rms = np.sqrt((h * h).sum(1) / F(N))
    crest = np.abs(h).max(1) / np.maximum(hp_rms, F(1e-9))
    g = gyr[idx]                                     # (windows, N, 3)
    g_mean = g.sum(1) / F(N)
    d = g - g_mean[:, None, :]
    var = (d * d).sum(1) / F(N)
    x = np.column_stack([np.log(E + EPS), np.log(rms + EPS), np.log(crest)]).astype(F)
    return {
        "end": ends, "x": x, "E": E, "rms": rms, "crest": crest,
        "gyro_mean": g_mean, "gyro_std": np.sqrt(var[:, 0] + var[:, 1] + var[:, 2]),
        "acc_mean": acc[idx].sum(1) / F(N), "hp": hp,
    }


def stopped(w, model=DEFAULTS):
    return (w["gyro_std"] < F(model["stop_gyro_std"])) & (w["rms"] < F(model["stop_rms"]))


def potholes(hp, threshold, refractory=REFRACTORY):
    """Sample indices where |hp| crosses threshold, at most one per refractory period."""
    events, last = [], -refractory
    for i in np.flatnonzero(np.abs(hp) > F(threshold)):
        if i - last >= refractory:
            events.append(i)
            last = i
    return np.array(events, int)


def classify(x, model):
    """Class index per row of x (windows, 6); -1 everywhere without a trained model."""
    if model.get("W") is None:
        return np.full(len(x), -1)
    z = (x - np.asarray(model["mu"], F)) / np.asarray(model["sigma"], F)
    return (z @ np.asarray(model["W"], F).T + np.asarray(model["b"], F)).argmax(1)
