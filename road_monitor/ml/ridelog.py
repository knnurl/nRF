"""Read a road_monitor BLE log into arrays and check it; write synthetic logs.

    python ml/ridelog.py <log> [<log> ...]     lost samples, gaps, rate, markers

Stream format (src/ble_stream.c): each notification starts with "#s<index>" (its first
sample's index), then lines "ax,ay,az,gx,gy,gz" (mg, mdps); "# odr <Hz>" every 10 s;
markers "# <text>" sit before the sample that followed them. Lines may carry a prefix,
such as a phone app's timestamp.
"""
import re
import sys
from dataclasses import dataclass, field

import numpy as np

import features as ft

HEADER = re.compile(r"#s(\d+)\s*$")
ODR = re.compile(r"# odr (\d+\.\d+)\s*$")
SAMPLE = re.compile(r"(-?\d+),(-?\d+),(-?\d+),(-?\d+),(-?\d+),(-?\d+)\s*$")
MARKER = re.compile(r"# (\S.*?)\s*$")
PAYLOAD = 244                       # ATT MTU 247 - 3


@dataclass
class Ride:
    path: str
    idx: np.ndarray                 # stream index of each received sample
    raw: np.ndarray                 # (n, 6) int32, mg and mdps
    markers: list                   # (stream index of the next sample, text)
    odrs: list                      # (stream index, Hz) of each "# odr" line
    gaps: list = field(default_factory=list)   # (index of first lost sample, how many)
    duplicates: int = 0
    packets: int = 0
    junk: int = 0

    @property
    def odr(self):
        return float(np.median([h for _, h in self.odrs])) if self.odrs else ft.FS

    def units(self):
        return ft.to_units(self.raw)

    def chunks(self):
        """(start, end) array positions of runs without lost samples."""
        cut = np.flatnonzero(np.diff(self.idx) != 1) + 1
        b = np.concatenate([[0], cut, [len(self.idx)]])
        return list(zip(b[:-1], b[1:]))

    def pos(self, stream_index):
        """Array position of the first received sample at or after a stream index."""
        return int(np.searchsorted(self.idx, stream_index))

    def labels(self):
        """Label changes as (stream index, name); 10 s repeats of the same label dropped."""
        out, last = [], None
        for i, text in self.markers:
            if text.startswith("label "):
                name = text[6:]
                if name != last:
                    out.append((i, name))
                    last = name
        return out

    def presses(self, text="pothole"):
        return [i for i, t in self.markers if t == text]


def read(path):
    idx, rows, markers, odrs = [], [], [], []
    gaps, dup, packets, junk = [], 0, 0, 0
    start, count, last = None, 0, -1
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.rstrip("\r\n")
        if m := HEADER.search(line):
            start, count = int(m.group(1)), 0
            packets += 1
            if last >= 0 and start > last + 1:
                gaps.append((last + 1, start - last - 1))
        elif start is None:
            continue                            # before the first packet header
        elif m := ODR.search(line):
            odrs.append((start + count, float(m.group(1))))
        elif m := SAMPLE.search(line):
            i = start + count
            count += 1
            if i <= last:
                dup += 1                        # repeated or out of order: keep the first
                continue
            idx.append(i)
            rows.append([int(v) for v in m.groups()])
            last = i
        elif m := MARKER.search(line):
            markers.append((start + count, m.group(1)))
        elif line.strip():
            junk += 1
    if not idx:
        raise ValueError(f"{path}: no road_monitor samples ('#s<index>' headers) found")
    return Ride(str(path), np.array(idx, np.int64), np.array(rows, np.int32), markers, odrs,
                gaps, dup, packets, junk)


def report(r):
    span = int(r.idx[-1] - r.idx[0] + 1)
    lost = sum(k for _, k in r.gaps)
    labels = ", ".join(f"{n} at {(i - r.idx[0]) / r.odr:.1f} s" for i, n in r.labels())
    hz = [h for _, h in r.odrs]
    print(f"{r.path}: {len(r.idx)} samples of {span} ({lost} lost, {lost / span:.2%}) in "
          f"{r.packets} packets; {len(r.gaps)} gaps, largest {max([k for _, k in r.gaps], default=0)}; "
          f"{r.duplicates} duplicates, {r.junk} unparsable lines")
    print(f"  rate {min(hz, default=0):.2f}-{max(hz, default=0):.2f} Hz ({len(hz)} reports, "
          f"{'using ' + format(r.odr, '.2f') if hz else 'none: assuming 208'}), "
          f"{span / r.odr / 60:.1f} min")
    print(f"  labels: {labels or 'none'}; pothole presses {len(r.presses())}; "
          f"other markers {sorted({t for _, t in r.markers if not t.startswith('label ') and t != 'pothole'})}")
    return lost


def write(path, raw, markers=(), odr=208.44, first=0, drop=0.0, seed=0, timestamps=False,
          crlf=False, label_every_s=10.0):
    """Synthetic phone log of raw[first:], packed like ble_stream.c's tx_thread.

    markers: (sample index, text) placed before that sample. Every label_every_s the
    firmware sends "# odr" (at the next packet start) and repeats the current label.
    drop: probability that a whole notification is lost. Returns the lost sample indices.
    """
    rng = np.random.default_rng(seed)
    marks = {}
    for i, t in sorted(markers):
        marks.setdefault(i, []).append(t)
    every = int(round(label_every_s * odr))
    label = "label off"
    entries = []                    # (index, text or None for the sample)
    for k in range(len(raw)):
        if k > 0 and k % every == 0:
            entries.append((k, "\x00odr"))
            entries.append((k, label))
        for t in marks.get(k, ()):
            if t.startswith("label "):
                label = t
            entries.append((k, t))
        entries.append((k, None))
    entries = [e for e in entries if e[0] >= first]

    packets, pkt, odr_pending = [], [], False
    size = 0
    for k, t in entries:
        if t == "\x00odr":
            odr_pending = True
            continue
        line = f"# {t}\n" if t else "{},{},{},{},{},{}\n".format(*raw[k])
        if size and size + len(line) > PAYLOAD:
            packets.append(pkt)
            pkt, size = [], 0
        if not size:
            pkt = [f"#s{k}\n"]
            if odr_pending:
                pkt.append(f"# odr {odr:.2f}\n")
                odr_pending = False
            size = sum(map(len, pkt))
        pkt.append(line)
        size += len(line)
    packets.append(pkt)

    lost, out = [], []
    for p in packets:
        if rng.random() < drop:
            first_idx = int(p[0][2:])
            n = sum(1 for line in p if not line.startswith("#"))
            lost.extend(range(first_idx, first_idx + n))
            continue
        for line in p:
            if timestamps:
                k = int(p[0][2:])
                s = k / odr
                line = f"{int(s // 3600) % 24:02d}:{int(s // 60) % 60:02d}:{s % 60:06.3f} {line}"
            out.append(line.replace("\n", "\r\n") if crlf else line)
    with open(path, "w", newline="") as f:
        f.writelines(out)
    return np.array(lost, np.int64)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    for p in sys.argv[1:]:
        report(read(p))
