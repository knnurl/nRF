"""MEKF attitude + gyro bias, and the heading / turn logic around it (spec sections 1, 2, 6).

float32 throughout, in the same operation order as src/mekf.c (checked by
ml/test_parity.py). No sin/cos/atan in the filter: only + - * / and sqrt, which
IEEE float32 rounds the same way in numpy and in C.

Mekf: state q (body -> world quaternion w,x,y,z; world z up) and gyro bias b
(rad/s); 6x6 error covariance P over [attitude error (body frame), bias error].
  predict(gyro, dt)       every sample
  update_accel(up)        unit specific-force direction = body "up", one per block
  zaru(gyro_mean, std)    zero-rate update: mean gyro while stopped measures b

Nav runs the filter on the stream:
  - waits for the first stopped window, then locks: tilt from the mean accel,
    b from the mean gyro, g_ref = |mean accel| (spec 1.2: measured g), heading 0;
  - accel update once per BLOCK samples, gated on |mean a| vs g_ref and on the
    block's yaw rate (see accel_gate below);
  - ZARU from the settled middle of a stop: when 3 hops in a row are stopped,
    the middle one's window is used, so neither end of the stop is;
  - heading psi = integral of (up . (gyro - b)) dt: rotation about the true
    vertical, positive counter-clockwise seen from above (a left turn), so it
    does not depend on how the board is mounted;
  - turn event: |psi change| >= TURN_ANGLE_DEG within TURN_WINDOW_S, then
    TURN_REFRACTORY_S of silence, after which the window restarts, so one
    corner gives one event.
"""
import numpy as np

F = np.float32
FS = 208.0               # nominal sample rate (blocks and turn windows are in samples)
BLOCK = 64               # samples per accel update: 0.31 s, 3.3 Hz (spec: 2-4 Hz)

# Noise model (tuned on ml/sim.py scenarios; re-check on real rides)
GYRO_NOISE = F(0.002)    # rad/s/sqrt(Hz): attitude process noise (gyro noise + vibration)
BIAS_WALK = F(5e-5)      # rad/s/sqrt(s): bias random walk (~temperature drift)
BIAS_VAR_MAX = F(0.01 ** 2)  # cap on each bias variance (spec 1.7: unobservable direction)
ACC_SIGMA = F(0.05)      # per-block noise on the unit "up" measurement
P0_ATT = F(0.02)         # rad, attitude std at lock (~1 deg)
P0_BIAS = F(0.002)       # rad/s, bias std at lock

# Accel gate (spec 1.2). Learning exercise in the README: see accel_gate().
ACC_GATE = F(0.04)       # g: | |mean a| - g_ref | above this = braking, sprinting, bumps
GYRO_GATE = F(0.035)     # rad/s (2 deg/s): |mean(gyro) - b| above this = turning

# Zero-rate update
ZARU_SIGMA0 = F(0.0005)  # rad/s: noise floor of a ZARU measurement
ZARU_NEFF = F(16)        # effective independent samples in one window (sway is correlated)
ZARU_GATE = F(0.02)      # rad/s: a bigger innovation is slow motion (a lean), not bias

# Turn events (user decision 2026-12-26: >= 45 deg within 4 s, one event per corner)
TURN_ANGLE_DEG = 45.0
TURN_WINDOW_S = 4.0
TURN_REFRACTORY_S = 5.0
TURN_ANGLE = F(TURN_ANGLE_DEG) * F(np.pi / 180)              # same float32 product as mekf.h
TURN_WINDOW = int(TURN_WINDOW_S * FS / BLOCK + 0.5)          # 13 blocks
TURN_REFRACTORY = int(TURN_REFRACTORY_S * FS / BLOCK + 0.5)  # 16 blocks


def qmul(p, q):
    pw, px, py, pz = p
    qw, qx, qy, qz = q
    return np.array([pw * qw - px * qx - py * qy - pz * qz,
                     pw * qx + px * qw + py * qz - pz * qy,
                     pw * qy - px * qz + py * qw + pz * qx,
                     pw * qz + px * qy - py * qx + pz * qw], F)


def qnormalize(q):
    w, x, y, z = q
    return q / np.sqrt(w * w + x * x + y * y + z * z)


def skew(v):
    return np.array([[0, -v[2], v[1]], [v[2], 0, -v[0]], [-v[1], v[0], 0]], F)


def inv3(m):
    """3x3 inverse by cofactors, same formula as mekf.c."""
    a, b, c = m[0]
    d, e, f = m[1]
    g, h, i = m[2]
    A, B, C = e * i - f * h, f * g - d * i, d * h - e * g
    inv_det = F(1) / (a * A + b * B + c * C)
    return np.array([[A, c * h - b * i, b * f - c * e],
                     [B, a * i - c * g, c * d - a * f],
                     [C, b * g - a * h, a * e - b * d]], F) * inv_det


def up_from_q(q):
    """World z (up) in body coordinates: third row of R(q)."""
    w, x, y, z = q
    return np.array([F(2) * (x * z - w * y), F(2) * (y * z + w * x),
                     F(1) - F(2) * (x * x + y * y)], F)


class Mekf:
    def __init__(self, up, bias):
        """Level the body 'up' vector to world z (yaw 0); bias in rad/s."""
        u = np.asarray(up, F)
        w = F(1) + u[2]
        if w < F(1e-6):            # upside down: 180 deg about x
            self.q = np.array([0, 1, 0, 0], F)
        else:                      # shortest rotation taking u to z: [1 + u.z, u x z]
            self.q = qnormalize(np.array([w, u[1], -u[0], 0], F))
        self.b = np.asarray(bias, F).copy()
        self.P = np.diag(np.array([P0_ATT ** 2] * 3 + [P0_BIAS ** 2] * 3, F)).astype(F)

    def up(self):
        return up_from_q(self.q)

    def predict(self, gyro, dt):
        w = np.asarray(gyro, F) - self.b
        t = w * dt                                    # rotation this step (rad)
        t2 = t[0] * t[0] + t[1] * t[1] + t[2] * t[2]
        h = F(0.5) * (F(1) - t2 / F(24))              # sin(|t|/2)/|t|, 2nd order
        dq = np.array([F(1) - t2 / F(8), t[0] * h, t[1] * h, t[2] * h], F)
        self.q = qnormalize(qmul(self.q, dq))
        Fm = np.eye(6, dtype=F)
        Fm[:3, :3] -= skew(t)
        Fm[:3, 3:] = -np.eye(3, dtype=F) * dt
        P = (Fm @ self.P) @ Fm.T
        qa = GYRO_NOISE * GYRO_NOISE * dt
        qb = BIAS_WALK * BIAS_WALK * dt
        for i in range(3):
            P[i, i] += qa
            if P[3 + i, 3 + i] < BIAS_VAR_MAX:
                P[3 + i, 3 + i] += qb
        self.P = P

    def _update(self, H, y, r):
        """Kalman update with 3 measurements, H (3x6), noise variance r on each; Joseph form."""
        PHt = self.P @ H.T
        S = H @ PHt
        for i in range(3):
            S[i, i] += r
        K = PHt @ inv3(S)
        dx = K @ y
        A = np.eye(6, dtype=F) - K @ H
        P = (A @ self.P) @ A.T + (K @ K.T) * r
        self.P = (P + P.T) * F(0.5)
        h = dx[:3] * F(0.5)
        self.q = qnormalize(qmul(self.q, np.array([1, h[0], h[1], h[2]], F)))
        self.b = self.b + dx[3:]

    def update_accel(self, up_meas):
        u = self.up()
        H = np.zeros((3, 6), F)
        H[:, :3] = skew(u)
        self._update(H, np.asarray(up_meas, F) - u, ACC_SIGMA * ACC_SIGMA)

    def zaru(self, gyro_mean, gyro_std):
        """Returns False when the innovation is too large to be bias (not applied)."""
        y = np.asarray(gyro_mean, F) - self.b
        if np.sqrt(y[0] * y[0] + y[1] * y[1] + y[2] * y[2]) > ZARU_GATE:
            return False
        H = np.zeros((3, 6), F)
        H[:, 3:] = np.eye(3, dtype=F)
        s = F(gyro_std)
        self._update(H, y, ZARU_SIGMA0 * ZARU_SIGMA0 + s * s / (F(3) * ZARU_NEFF))
        return True


def accel_gate(acc_norm, g_ref, yaw_rate):
    """True if a block's mean accel can be trusted as gravity (spec 1.2).

    LEARNING EXERCISE (README): this is the rule the spec reserved for you.
    acc_norm: |mean accel| over the block (g); g_ref: |a| measured at lock (g);
    yaw_rate: heading change over the block / its duration (rad/s), i.e. the
    mean rotation rate about the true vertical, bias-corrected.
    Braking/sprinting/bumps change |a|; a steady banked turn keeps |a| near g
    but has a persistent yaw rate. The spec's first idea, |mean(gyro) - b|,
    rejected 64% of gravel blocks in the simulator: pedalling rocks the bike
    about a horizontal axis at ~0.3 rad/s, which a 0.31 s block does not
    average out, while the accel is fine then. Try other rules against
    ml/test_mekf.py (|a| only, |mean gyro|, a chi-square test on the
    innovation, a soft weight instead of a hard gate).
    """
    return abs(acc_norm - g_ref) < ACC_GATE and abs(yaw_rate) < GYRO_GATE


class Nav:
    def __init__(self, odr=FS, gate=True, zaru=True):
        self.dt = F(1.0 / odr)
        self.gate, self.use_zaru = gate, zaru
        self.kf = None                      # None until the stillness lock
        self.g_ref = F(1)
        self.psi = F(0)                     # heading, rad, counter-clockwise from above
        self.blk_a = np.zeros(3, F)
        self.blk_psi = F(0)                 # heading at the start of the block
        self.blk_n = 0
        self.stop_run = 0
        self.prev_hop = None                # (gyro_mean, gyro_std) of the previous hop
        self.hist = []                      # heading per block, for turn events
        self.refractory = 0
        self.n_updates = self.n_gated = self.n_zaru = self.n_zaru_rejected = 0

    @property
    def locked(self):
        return self.kf is not None

    def reset_heading(self):
        self.blk_psi = self.blk_psi - self.psi   # keeps this block's yaw rate right
        self.psi = F(0)
        self.hist = []
        self.refractory = 0

    def sample(self, acc, gyr):
        """One IMU sample (g, rad/s). Returns a turn event: +1 left, -1 right, 0 none."""
        if self.kf is None:
            return 0
        kf = self.kf
        kf.predict(gyr, self.dt)
        u = kf.up()
        w = gyr - kf.b
        self.psi = self.psi + (u[0] * w[0] + u[1] * w[1] + u[2] * w[2]) * self.dt
        self.blk_a = self.blk_a + acc
        self.blk_n += 1
        if self.blk_n < BLOCK:
            return 0
        a = self.blk_a / F(BLOCK)
        yaw_rate = (self.psi - self.blk_psi) / (F(BLOCK) * self.dt)
        self.blk_a = np.zeros(3, F)
        self.blk_psi = self.psi
        self.blk_n = 0
        n = np.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
        if not self.gate or accel_gate(n, self.g_ref, yaw_rate):
            kf.update_accel(a / n)
            self.n_updates += 1
        else:
            self.n_gated += 1
        return self._turn()

    def _turn(self):
        if self.refractory > 0:
            self.refractory -= 1
            if self.refractory > 0:
                return 0
            self.hist = []                  # re-arm: the window restarts here
        self.hist.append(self.psi)
        if len(self.hist) > TURN_WINDOW:
            self.hist.pop(0)
        lo, hi = min(self.hist), max(self.hist)
        event = 1 if self.psi - lo >= TURN_ANGLE else -1 if hi - self.psi >= TURN_ANGLE else 0
        if event:
            self.refractory = TURN_REFRACTORY
        return event

    def hop(self, stopped, gyro_mean, gyro_std, acc_mean):
        """One feature window (ml/features.py) has ended at the current sample."""
        if self.kf is None:
            if stopped:
                n = np.sqrt(acc_mean[0] * acc_mean[0] + acc_mean[1] * acc_mean[1]
                            + acc_mean[2] * acc_mean[2])
                self.kf = Mekf(acc_mean / n, gyro_mean)
                self.g_ref = n
            return
        self.stop_run = self.stop_run + 1 if stopped else 0
        if self.use_zaru and self.stop_run >= 3:
            if self.kf.zaru(*self.prev_hop):
                self.n_zaru += 1
            else:
                self.n_zaru_rejected += 1
        self.prev_hop = (np.asarray(gyro_mean, F), F(gyro_std))
