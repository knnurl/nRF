"""Synthetic bike IMU data with known truth (spec stage 1 and the stage 4 pipeline test).

Bike frame: x forward, y left, z up. World: z up. Attitude R = Rz(yaw) Rx(roll).
- Turns are coordinated: roll = -atan(v * yaw_rate / g), so the specific force
  stays in the bike's plane (a 20 deg lean reads "upright" to the accel).
- Pedalling: 2 deg roll rocking at cadence, 0.05 g vertical at 2x cadence.
- Road vibration: band-limited noise per surface, scaled with speed; gyro gets
  a smaller band-limited part (no DC, so it does not drift the heading).
- Stops: rider sway, and optionally a foot-down lean at the start.
- Potholes: a front and a rear impact, decaying 18 Hz oscillation, 3-5 g.
Board: arbitrary mount rotation, gyro bias (desk value by default), accel
offset +0.034 g on board z (spec 1.2), white noise, then rounded to the
stream's integers (mg, mdps).
"""
import numpy as np
from scipy.signal import butter, sosfilt
from scipy.spatial.transform import Rotation as Rot

G = 9.80665
ODR = 208.44                          # the board's measured rate
DESK_BIAS = (0.02, -0.068, 0.034)     # rad/s
ACC_OFFSET = (0.0, 0.0, 0.034)        # g, board frame
CADENCE = 1.3                         # rev/s
SURFACES = {                          # vibration rms (g) and band (Hz) at 6 m/s
    "smooth": (0.04, 8.0, 30.0),
    "rough": (0.25, 5.0, 20.0),
    "gravel": (0.30, 20.0, 80.0),
}


class Track:
    """Builds per-sample speed, yaw rate and events; times in seconds."""

    def __init__(self, odr=ODR):
        self.odr = odr
        self.v, self.r, self.pedal, self.foot = [], [], [], []
        self.surface = []                  # name per sample, "" when stopped
        self.segments = []                 # (start, end, surface, v) for vibration
        self.potholes = []                 # sample index of the front impact
        self.wheelies = []                 # (start, rise, hold, drop samples, degrees)
        self.rock_deg = 2.0                # roll rocking while pedalling
        self.stops = []                    # (start, end) sample indices

    @property
    def n(self):
        return len(self.v)

    def _add(self, v, r, pedal, surface, foot=None):
        k = len(v)
        self.segments.append((self.n, self.n + k, surface, float(np.mean(v))))
        self.v += list(v)
        self.r += list(r)
        self.pedal += [pedal] * k
        self.surface += [surface] * k
        self.foot += list(np.zeros(k) if foot is None else foot)

    def _k(self, seconds):
        return int(round(seconds * self.odr))

    def still(self, seconds, foot_lean_deg=0.0):
        k = self._k(seconds)
        foot = np.radians(foot_lean_deg) * np.clip(np.arange(k) / (1.5 * self.odr), 0, 1)
        self.stops.append((self.n, self.n + k))
        self._add(np.zeros(k), np.zeros(k), False, "", foot)
        return self

    def ride(self, seconds, v, surface="smooth", pedal=True):
        k = self._k(seconds)
        self._add(np.full(k, v), np.zeros(k), pedal, surface)
        return self

    def ramp(self, seconds, v0, v1, surface="smooth"):
        """Speed change at constant acceleration (braking when v1 < v0)."""
        k = self._k(seconds)
        self._add(np.linspace(v0, v1, k), np.zeros(k), v1 > v0, surface)
        return self

    def turn(self, angle_deg, seconds, v, surface="smooth", pedal=True):
        """Raised-cosine yaw rate integrating to angle_deg (positive = left)."""
        k = self._k(seconds)
        t = np.arange(k) / k
        r = np.radians(angle_deg) * 2 / seconds * (1 - np.cos(2 * np.pi * t)) / 2
        self._add(np.full(k, v), r, pedal, surface)
        return self

    def pothole(self, after_s=0.0):
        self.potholes.append(self.n + self._k(after_s))
        return self

    def wheelie(self, after_s=0.0, deg=25.0, rise_s=0.5, hold_s=1.0, drop_s=0.35):
        """Front wheel up, held, dropped; the landing hits at the end of the drop."""
        self.wheelies.append((self.n + self._k(after_s), self._k(rise_s), self._k(hold_s),
                              self._k(drop_s), deg))
        return self


def _bandnoise(rng, k, rms, lo, hi, odr):
    lo, hi = max(lo, 2.0), min(hi, 0.45 * odr)
    x = sosfilt(butter(4, [lo, hi], "bandpass", fs=odr, output="sos"), rng.standard_normal(k + 500))[500:]
    return x * rms / (x.std() + 1e-12)


def simulate(track, mount=(20, -70, 35), bias=DESK_BIAS, bias_drift=(0, 0, 0), seed=0,
             acc_offset=ACC_OFFSET):
    """Returns raw stream integers (n, 6) and truth. bias_drift: rad/s per second."""
    rng = np.random.default_rng(seed)
    odr, dt = track.odr, 1.0 / track.odr
    n = track.n
    v = np.array(track.v)
    r = np.array(track.r)
    t = np.arange(n + 1) * dt
    yaw = np.concatenate([[0.0], np.cumsum(r) * dt])                    # n + 1 attitudes
    v1 = np.concatenate([v, v[-1:]])
    r1 = np.concatenate([r, r[-1:]])
    pedal = np.concatenate([track.pedal, track.pedal[-1:]]).astype(float)
    still = (v1 == 0).astype(float)
    roll = -np.arctan(v1 * r1 / G)
    roll += pedal * np.radians(track.rock_deg) * np.sin(2 * np.pi * CADENCE * t)
    roll += np.concatenate([track.foot, track.foot[-1:]])
    sway = still * np.radians(0.2) * np.sin(2 * np.pi * 0.3 * t + rng.uniform(0, 6))
    roll += sway
    pitch = still * np.radians(0.1) * np.sin(2 * np.pi * 0.23 * t)
    landings = []
    for p, rise, hold, drop, deg in track.wheelies:          # nose up = negative pitch (y left)
        up = np.concatenate([(1 - np.cos(np.pi * np.arange(rise) / rise)) / 2, np.ones(hold),
                             1 - (np.arange(drop) / drop) ** 2])           # falls faster and faster
        up = up[:max(n + 1 - p, 0)]
        pitch[p:p + len(up)] -= np.radians(deg) * up
        landings.append(p + rise + hold + drop)
    R = Rot.from_euler("ZXY", np.column_stack([yaw, roll, pitch]))       # R_world<-bike

    # gyro: rotation between consecutive attitudes; accel: specific force at each sample
    w_bike = (R[:-1].inv() * R[1:]).as_rotvec() / dt
    dv = np.gradient(v, dt)
    a_w = np.column_stack([dv * np.cos(yaw[:-1]) - v * r * np.sin(yaw[:-1]),
                           dv * np.sin(yaw[:-1]) + v * r * np.cos(yaw[:-1]),
                           pedal[:-1] * 0.05 * G * np.sin(2 * np.pi * 2 * CADENCE * t[:-1])])
    f_bike = R[:-1].inv().apply(a_w + [0, 0, G]) / G

    for start, end, surface, vs in track.segments:
        if not surface or vs < 1.0:          # walking pace: no road vibration
            continue
        rms, lo, hi = SURFACES[surface]
        s = vs / 6.0
        k = end - start
        f_bike[start:end] += np.column_stack([
            0.4 * _bandnoise(rng, k, rms * s, lo * s, hi * s, odr),
            0.3 * _bandnoise(rng, k, rms * s, lo * s, hi * s, odr),
            _bandnoise(rng, k, rms * s, lo * s, hi * s, odr)])
        w_bike[start:end] += np.column_stack([
            0.2 * _bandnoise(rng, k, rms * s, lo * s, hi * s, odr),
            0.2 * _bandnoise(rng, k, rms * s, lo * s, hi * s, odr),
            0.05 * _bandnoise(rng, k, rms * s, lo * s, hi * s, odr)])
    rear = []
    for p in track.potholes:
        for delay, gain in ((0.0, 1.0), (1.0 / max(v[min(p, n - 1)], 1.0), 0.7)):  # 1 m wheelbase
            k0 = p + int(round(delay * odr))
            if k0 >= n:
                continue
            if delay:
                rear.append(k0)
            tt = np.arange(min(60, n - k0)) * dt
            env = np.exp(-tt / 0.04)
            amp = gain * rng.uniform(3.0, 5.0)
            f_bike[k0:k0 + len(tt), 2] += amp * env * np.sin(2 * np.pi * 18 * tt)
            w_bike[k0:k0 + len(tt), 1] += gain * 0.8 * env * np.sin(2 * np.pi * 10 * tt)

    rng_w = np.random.default_rng(seed + 777)                # own stream: other rides stay the same
    for k0 in landings:
        tt = np.arange(max(min(60, n - k0), 0)) * dt
        env = np.exp(-tt / 0.04)
        f_bike[k0:k0 + len(tt), 2] += rng_w.uniform(3.0, 5.0) * env * np.sin(2 * np.pi * 18 * tt)
        w_bike[k0:k0 + len(tt), 1] += 0.8 * env * np.sin(2 * np.pi * 10 * tt)

    M = Rot.from_euler("xyz", mount, degrees=True)                       # R_bike<-board
    f_board = M.inv().apply(f_bike)
    w_board = M.inv().apply(w_bike)
    b = np.asarray(bias) + np.outer(t[:-1], bias_drift)
    acc = f_board + acc_offset + rng.normal(0, 0.0012, (n, 3))
    gyr = w_board + b + rng.normal(0, 0.0008, (n, 3))
    raw = np.column_stack([np.clip(np.round(acc * 1000), -16000, 16000),
                           np.clip(np.round(np.degrees(gyr) * 1000), -1000000, 1000000)])
    truth = {
        "up": (R[1:] * M).inv().apply([0, 0, 1]),     # board-frame up after each sample
        "yaw": yaw[1:],                               # heading after each sample, rad CCW
        "bias": b, "surface": np.array(track.surface), "potholes": np.array(track.potholes, int),
        "potholes_rear": np.array(rear, int), "landings": np.array(landings, int),
        "stops": track.stops, "odr": odr, "f_bike": f_bike,
    }
    return raw.astype(np.int32), truth


LABELS = ("off", "smooth", "rough", "gravel")       # button A's cycle


def synth_ride(seed, minutes=5.0):
    """A labelled ride: surfaces at random speeds, turns, potholes, stops, button presses.

    Returns raw (n, 6), markers [(sample index, text)], first logged sample (the phone
    subscribes a few seconds after power-on) and truth (as simulate, plus "moving").
    """
    rng = np.random.default_rng(seed)
    tr = Track().still(6)                     # power-on, board still
    presses, label = [], 0
    order = []
    while tr.n < minutes * 60 * tr.odr:
        if not order:
            order = list(rng.permutation(["smooth", "rough", "gravel"]))
        surface = order.pop()
        v = float(rng.uniform(4, 9))
        t_change = tr.n / tr.odr
        target = LABELS.index(surface)
        lag = rng.uniform(0.5, 2.0)
        for k in range((target - label) % 4):     # e.g. gravel -> off -> smooth
            presses.append((t_change + lag + 0.4 * k, "label " + LABELS[(label + k + 1) % 4]))
        label = target
        v0 = tr.v[-1] if tr.v else 0.0
        tr.ramp(3, v0, v, surface)
        seg_end = tr.n / tr.odr + rng.uniform(35, 60)
        while tr.n / tr.odr < seg_end:
            piece = rng.uniform(4, 10)
            if rng.random() < 0.3:
                tr.turn(rng.choice([-90, 90, 60, -60]), 4, v, surface)
            elif surface != "gravel" and rng.random() < 0.5:
                at = rng.uniform(1, piece - 1)
                tr.pothole(at)
                presses.append((tr.n / tr.odr + at + rng.uniform(0.5, 1.5), "pothole"))
                tr.ride(piece, v, surface)
            else:
                tr.ride(piece, v, surface)
        if rng.random() < 0.4:                    # stop, then pull away on the same surface
            tr.ramp(4, v, 0, surface).still(rng.uniform(8, 15), foot_lean_deg=3).ramp(3, 0, v, surface)
    tr.ramp(4, tr.v[-1], 0, tr.surface[-1]).still(5)
    mount = rng.uniform(-180, 180, 3)
    bias = np.array(DESK_BIAS) + rng.normal(0, 0.005, 3)
    raw, truth = simulate(tr, mount=mount, bias=bias, seed=seed + 1000)
    truth["moving"] = np.array(tr.v) > 0
    markers = [(int(round(t * tr.odr)), text) for t, text in presses if t * tr.odr < tr.n]
    return raw, markers, int(rng.uniform(1, 4) * tr.odr), truth
