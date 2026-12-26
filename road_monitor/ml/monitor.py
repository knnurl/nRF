"""The firmware's processing step in Python (twin of src/monitor.c).

Per sample, in this order: features (a window may end here), Nav.sample
(predict, heading, block update, turn event), then for a window end: Nav.hop
(lock / ZARU) and the classifier. Windows are computed up front with numpy;
the order of their effects matches the C, which computes them as it goes.

Shown class: held while stopped; otherwise changes only after CLASS_CONFIRM
windows in a row agree (no flicker on the display).
"""
import numpy as np

import features as ft
from mekf import FS, Nav

CLASS_CONFIRM = 2


def run(acc, gyr, odr=FS, model=ft.DEFAULTS, gate=True, zaru=True, resets=()):
    """acc, gyr: (n, 3) float32 in g and rad/s. resets: sample indices of a heading reset
    (applied before that sample). Returns per-sample, per-window and event arrays."""
    n = len(acc)
    w = ft.windows(acc, gyr, model["signal"])
    stop = ft.stopped(w, model)
    raw_class = ft.classify(w["x"], model)
    nav = Nav(odr, gate, zaru)
    out = {
        "psi": np.full(n, np.nan, np.float32), "up": np.full((n, 3), np.nan, np.float32),
        "q": np.full((n, 4), np.nan, np.float32), "bias": np.full((n, 3), np.nan, np.float32),
        "turns": [], "windows": w, "stopped": stop, "raw_class": raw_class,
        "shown": np.full(len(stop), -1), "potholes": ft.potholes(w["hp"], model["pothole_g"]),
    }
    ends = {e: h for h, e in enumerate(w["end"])}
    resets = set(resets)
    shown, cand, cand_n = -1, -1, 0
    for i in range(n):
        if i in resets:
            nav.reset_heading()
        ev = nav.sample(acc[i], gyr[i])
        if ev:
            out["turns"].append((i, ev))
        h = ends.get(i)
        if h is not None:
            nav.hop(stop[h], w["gyro_mean"][h], w["gyro_std"][h], w["acc_mean"][h])
            if not stop[h]:
                c = raw_class[h]
                cand_n = cand_n + 1 if c == cand else 1
                cand = c
                if cand_n >= CLASS_CONFIRM:
                    shown = c
            out["shown"][h] = shown
        if nav.locked:
            out["psi"][i] = nav.psi
            out["up"][i] = nav.kf.up()
            out["q"][i] = nav.kf.q
            out["bias"][i] = nav.kf.b
    out["nav"] = nav
    return out
