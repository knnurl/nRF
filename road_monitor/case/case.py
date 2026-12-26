"""3D-printed case for road_monitor: base, lid, button plate, 2 button caps, tube cradle, fit test.

    pip install cadquery trimesh pillow          (Python 3.10+; a venv is best)
    python case/case.py                          writes case/stl/*.stl, case/step/*.step, case/views.png

Edit MEASURE first: those numbers are typical values, not your parts. Then print fit_test.stl.

Axes (mm): x forward along the tube, y left, z up; z = 0 is the base's underside.
The display sits in front with its pin tab to the rear; the XIAO lies under it, chips
down, USB-C out of the right side, its reset button over a pinhole in the underside. The
battery lies behind, under the two buttons. Four M3x20 screws go up through cradle and
base into heat-set inserts in the lid.

The script checks itself: every part is one watertight solid, no part or component
overlaps another, and the display, plug, switch and reset openings are clear.
"""
import pathlib
import sys

import cadquery as cq

HERE = pathlib.Path(__file__).parent

# ---- MEASURE these on your own parts -------------------------------------------------
DISP_PCB_D = 36.0      # display board, across its round part
DISP_LEN = 38.8        # from the round edge to the end of the pin tab
DISP_TAB_W = 20.0      # width of the pin tab
DISP_GLASS_D = 35.6    # glass
DISP_THICK = 3.4       # glass front to board back, without parts or pins
DISP_BACK = 2.0        # tallest part or solder joint behind the board (wires soldered flat, no header)
BAT_L, BAT_W, BAT_T = 31.0, 20.5, 8.5     # 802030 with its protection board and tape
XIAO_L, XIAO_W, XIAO_T = 21.0, 17.8, 1.2  # board only
XIAO_CHIPS = 3.4       # tallest on the chip side (the USB-C shell)
USB_OUT = 1.6          # USB-C shell beyond the board edge
RESET_X, RESET_Y = -5.6, 3.2              # reset button: from the USB's centre line, from the USB edge
TACT_H = 4.3           # 6x6 mm tactile switch: underside to top of its plunger
SW_L, SW_D, SW_H = 8.7, 3.8, 3.6          # slide switch SS12D00: body length, depth, height

# ---- case ------------------------------------------------------------------------------
FIT = 0.3              # clearance around parts
WALL, FLOOR, TOP = 2.2, 2.4, 2.0
H = 21.0               # base + lid
SEAM = 13.1            # base height; the lid's lip reaches 2 mm below it, over the battery
VIEW_D = 33.4          # display window (32.4 mm active area)
R = 6.0                # vertical corner radius
USB_Z = 5.5            # height of the USB-C centre
PLUG_W, PLUG_H = 13.0, 7.6                # room for the cable's moulding
BOSS_D, INSERT_D, INSERT_DEPTH = 6.5, 4.0, 6.0   # M3 heat-set insert, 4.6 mm OD x 5
SCREW_D, HEAD_D, HEAD_DEPTH = 3.4, 6.4, 2.2      # M3, countersunk or low head
CAP_D, CAP_UP, FLANGE_D, FLANGE_T = 8.6, 0.8, 11.0, 1.0
BTN_Y = 9.0
CRADLE_T, V_W, V_L, V_H, V_DEPTH = 5.0, 24.0, 46.0, 10.8, 6.4  # 2.6 mm is left between straps and groove
STRAP_W, STRAP_H = 14.0, 3.0

HALF_W = DISP_PCB_D / 2 + 0.5                     # inside
XIAO_HALF = XIAO_W / 2 + FIT + 1.2                # to the outside of its fence
IN_L = HALF_W + XIAO_HALF + 0.4 + BAT_L + 0.6
OUT_L, OUT_W = IN_L + 2 * WALL, 2 * (HALF_W + WALL)
CX = IN_L / 2 - HALF_W                            # display and XIAO centre
REAR = -IN_L / 2
BTN_X = (CX - (DISP_LEN - DISP_PCB_D / 2) - 0.5 + REAR) / 2 + 0.8     # clear of the rear screw posts
BOSSES = [(CX + 15.5, 15.5), (CX + 15.5, -15.5), (REAR + 3.2, 15.5), (REAR + 3.2, -15.5)]
IN_TOP = H - TOP
USB_EDGE = -HALF_W + USB_OUT                      # y of the XIAO's USB edge
XIAO_Z = USB_Z + XIAO_CHIPS - 1.6                 # underside of the XIAO board (USB shell 3.2 high)
PLATE_FLOOR = IN_TOP - FLANGE_T - 0.1 - TACT_H    # where the tactile switches stand


def box(x0, x1, y0, y1, z0, z1):
    return cq.Workplane("XY").box(x1 - x0, y1 - y0, z1 - z0, centered=False).translate((x0, y0, z0))


def cyl(x, y, z0, z1, d):
    return cq.Workplane("XY").circle(d / 2).extrude(z1 - z0).translate((x, y, z0))


def slab(length, width, z0, z1, r):
    return cq.Workplane("XY").box(length, width, z1 - z0, centered=(True, True, False)).edges("|Z").fillet(r).translate((0, 0, z0))


def base():
    b = slab(OUT_L, OUT_W, 0, SEAM, R).cut(slab(IN_L, 2 * HALF_W, FLOOR, SEAM, R - WALL))
    inside = slab(OUT_L - 0.4, OUT_W - 0.4, 0, SEAM, R - 0.2)          # keeps posts within the walls
    for x, y in BOSSES:
        b = b.union(cyl(x, y, 0, SEAM, BOSS_D).intersect(inside))
    # XIAO: a ledge under each long edge, a fence beside it, a stop at the far end
    for s in (-1, 1):
        e = CX + s * (XIAO_W / 2 + FIT)
        b = b.union(box(*sorted((e - s * 1.2, e + s * 1.2)), USB_EDGE + 5, USB_EDGE + XIAO_L, FLOOR, XIAO_Z))
        b = b.union(box(*sorted((e, e + s * 1.2)), USB_EDGE + 5, USB_EDGE + XIAO_L, FLOOR, XIAO_Z + XIAO_T + 0.4))
    b = b.union(box(CX - 5, CX + 5, USB_EDGE + XIAO_L + FIT, USB_EDGE + XIAO_L + FIT + 1.4, FLOOR, XIAO_Z + XIAO_T + 0.4))
    # battery: a low rib each side
    for s in (-1, 1):
        y = s * (BAT_W / 2 + FIT)
        b = b.union(box(REAR + 8, REAR + BAT_L - 3, *sorted((y, y + s * 1.2)), FLOOR, FLOOR + 4))
    # slide switch behind the left wall, between two ribs
    for s in (-1, 1):
        x = CX + s * (SW_L / 2 + 0.15)
        b = b.union(box(*sorted((x, x + s * 1.2)), HALF_W - SW_D - 0.5, HALF_W + 0.1, FLOOR, USB_Z + SW_H / 2))
    b = b.union(box(CX - SW_L / 2, CX + SW_L / 2, HALF_W - SW_D, HALF_W + 0.1, FLOOR, USB_Z - SW_H / 2 - 0.1))
    for x, y in BOSSES:
        b = b.cut(cyl(x, y, -1, SEAM + 1, SCREW_D))
    # USB-C: room for the plug's moulding outside, the shell's opening inside
    b = b.cut(cq.Workplane("XZ").center(CX, USB_Z).rect(PLUG_W, PLUG_H).extrude(1.4).edges("|Y").fillet(2.0)
              .translate((0, -HALF_W - WALL + 1.4, 0)))
    b = b.cut(cq.Workplane("XZ").center(CX, USB_Z).rect(9.8, 4.0).extrude(10).edges("|Y").fillet(1.6).translate((0, -HALF_W + 5, 0)))
    # switch: a recess to protect the knob, and its slot
    b = b.cut(box(CX - 5.5, CX + 5.5, HALF_W + 1.2, HALF_W + WALL + 1, USB_Z - 3, USB_Z + 3))
    b = b.cut(box(CX - 2.6, CX + 2.6, HALF_W - 0.1, HALF_W + WALL + 1, USB_Z - 1.1, USB_Z + 1.1))
    b = b.cut(cyl(CX + RESET_X, USB_EDGE + RESET_Y, -1, FLOOR + 1, 2.0))
    return b


def lid():
    b = slab(OUT_L, OUT_W, SEAM, H, R).faces(">Z").edges().chamfer(1.2)
    b = b.cut(slab(IN_L, 2 * HALF_W, SEAM, IN_TOP, R - WALL))
    # lip into the base
    lip = slab(IN_L - 0.4, 2 * HALF_W - 0.4, SEAM - 2, SEAM + 0.5, R - WALL - 0.2).cut(
        slab(IN_L - 2.6, 2 * HALF_W - 2.6, SEAM - 2, SEAM + 0.5, max(R - WALL - 1.3, 0.5)))
    lip = lip.union(slab(IN_L + 0.4, 2 * HALF_W + 0.4, SEAM, SEAM + 0.5, R - WALL + 0.2).cut(
        slab(IN_L - 2.6, 2 * HALF_W - 2.6, SEAM, SEAM + 0.5, max(R - WALL - 1.3, 0.5))))
    for x, y in BOSSES:
        lip = lip.cut(cyl(x, y, SEAM - 3, SEAM, BOSS_D + 0.6))
    lip = lip.cut(box(CX - 6, CX + 6, HALF_W - SW_D - 1, HALF_W, SEAM - 3, SEAM))           # over the switch
    b = b.union(lip)
    inside = slab(OUT_L - 0.4, OUT_W - 0.4, SEAM, H - 0.5, R - 0.2)
    # a ring that centres the display, open towards its pin tab
    ring = cyl(CX, 0, IN_TOP - 2.6, IN_TOP, DISP_PCB_D + 2 * FIT + 2.4).cut(cyl(CX, 0, 0, H, DISP_PCB_D + 2 * FIT))
    ring = ring.cut(box(CX - 30, CX, -DISP_TAB_W / 2 - 1, DISP_TAB_W / 2 + 1, 0, H)).intersect(inside)
    b = b.union(ring)
    for x, y in BOSSES:
        b = b.union(cyl(x, y, SEAM, IN_TOP + 0.1, BOSS_D).intersect(inside))
    # button plate: a screw post between the buttons and a stop at each end
    top = PLATE_FLOOR + 2.0
    b = b.union(cyl(BTN_X, 0, top, IN_TOP + 0.1, 5.0))
    for s in (-1, 1):
        b = b.union(box(BTN_X - 3, BTN_X + 3, *sorted((s * (BTN_Y + 5.9), s * (BTN_Y + 7.1))), top, IN_TOP + 0.1))
    b = b.cut(cyl(BTN_X, 0, top - 1, IN_TOP - 0.2, 1.7))                                     # M2 self-tapping
    for x, y in BOSSES:
        b = b.cut(cyl(x, y, SEAM - 3, SEAM + INSERT_DEPTH, INSERT_D))
    b = b.cut(cyl(CX, 0, IN_TOP - 1, H + 1, VIEW_D))
    b = b.cut(cq.Workplane("XY").circle(VIEW_D / 2).workplane(offset=1.2).circle(VIEW_D / 2 + 1.2).loft().translate((CX, 0, H - 1.2)))
    for y in (-BTN_Y, BTN_Y):
        b = b.cut(cyl(BTN_X, y, IN_TOP - 1, H + 1, CAP_D + 0.5))
    return b


def button_plate():
    b = box(BTN_X - 4.4, BTN_X + 4.4, -BTN_Y - 7.1, BTN_Y + 7.1, PLATE_FLOOR - 1.2, PLATE_FLOOR + 2.0).edges("|Z").fillet(1.0)
    for y in (-BTN_Y, BTN_Y):
        b = b.cut(box(BTN_X - 3.1, BTN_X + 3.1, y - 3.1, y + 3.1, PLATE_FLOOR, H))
        for s in (-1, 1):                                                                    # legs and wires
            b = b.cut(box(BTN_X - 2.8, BTN_X + 2.8, *sorted((y + s * 2.3, y + s * 3.9)), 0, H))
    return b.cut(cyl(BTN_X, 0, 0, H, 2.3))


def cap(mark, y):
    """A: a dot to feel, B: a bar."""
    b = cyl(BTN_X, y, IN_TOP - FLANGE_T, IN_TOP, FLANGE_D).union(cyl(BTN_X, y, IN_TOP - FLANGE_T, H + CAP_UP, CAP_D))
    b = b.faces(">Z").edges().chamfer(0.5)
    top = H + CAP_UP
    cutter = cyl(BTN_X, y, top - 0.6, top + 1, 2.6) if mark == "A" else box(BTN_X - 2.8, BTN_X + 2.8, y - 0.7, y + 0.7, top - 0.6, top + 1)
    return b.cut(cutter)


def cradle():
    b = slab(OUT_L, OUT_W, -CRADLE_T, 0, R).faces("<Z").edges().chamfer(1.0)
    block = cq.Workplane("XY").box(V_L, V_W, V_H, centered=(True, True, False)).edges("|Z").fillet(2).translate((0, 0, -CRADLE_T - V_H))
    z = -CRADLE_T - V_H                                      # 120 degree groove: tubes of ~25 to 60 mm
    half = V_DEPTH * 3 ** 0.5
    groove = (cq.Workplane("YZ").polyline([(-half, z), (0, z + V_DEPTH), (half, z), (half, z - 1), (-half, z - 1)]).close()
              .extrude(V_L + 2).translate((-V_L / 2 - 1, 0, 0)))
    b = b.union(block.cut(groove))
    for x in (-V_L / 2 + 3 + STRAP_W / 2, V_L / 2 - 3 - STRAP_W / 2):
        b = b.cut(box(x - STRAP_W / 2, x + STRAP_W / 2, -OUT_W, OUT_W, -CRADLE_T - STRAP_H + 1.2, -CRADLE_T + 1.2))
    for x, y in BOSSES:
        b = b.cut(cyl(x, y, -CRADLE_T - 1, 1, SCREW_D)).cut(cyl(x, y, -CRADLE_T - 1, -CRADLE_T + HEAD_DEPTH, HEAD_D))
    return b.cut(cyl(CX + RESET_X, USB_EDGE + RESET_Y, -CRADLE_T - V_H - 1, 1, 3.0))


def fit_test():
    """One flat print to check every opening: window and ring, XIAO, plug, switch, button hole, insert."""
    b = slab(78, 46, 0, 2.0, 4).cut(cyl(-17, 0, -1, 3, VIEW_D))
    ring = cyl(-17, 0, 2, 4.6, DISP_PCB_D + 2 * FIT + 2.4).cut(cyl(-17, 0, 0, 9, DISP_PCB_D + 2 * FIT))
    b = b.union(ring.cut(box(-17, 20, -DISP_TAB_W / 2 - 1, DISP_TAB_W / 2 + 1, 2, 9)))
    x0, y0 = 8.0, -20.0
    b = b.union(box(x0 - 1.5, x0 + XIAO_L + 2 * FIT + 1.5, y0 - 1.5, y0 + XIAO_W + 2 * FIT + 1.5, 2, 4)
                .cut(box(x0, x0 + XIAO_L + 2 * FIT, y0, y0 + XIAO_W + 2 * FIT, 1.9, 9)).cut(box(x0 + 15, 40, y0 + 4, y0 + XIAO_W - 3.4, 2, 9)))
    b = b.cut(cyl(14, 11, -1, 3, CAP_D + 0.5)).cut(box(20.5, 25.7, 9.9, 12.1, -1, 3))
    b = b.cut(cq.Workplane("XY").center(33, 11).rect(4.0, 9.8).extrude(4).edges("|Z").fillet(1.6).translate((0, 0, -1)))
    return b.union(cyl(8, 4.5, 0, 7, BOSS_D)).cut(cyl(8, 4.5, 1, 8, INSERT_D))


def components():
    """Stand-ins at their nominal size, for the overlap checks."""
    c = {}
    d = cyl(CX, 0, IN_TOP - 1.6, IN_TOP, DISP_GLASS_D).union(cyl(CX, 0, IN_TOP - DISP_THICK, IN_TOP - 1.6, DISP_PCB_D))
    d = d.union(box(CX - (DISP_LEN - DISP_PCB_D / 2), CX, -DISP_TAB_W / 2, DISP_TAB_W / 2, IN_TOP - DISP_THICK, IN_TOP - 1.6))
    c["display"] = d.union(box(CX - (DISP_LEN - DISP_PCB_D / 2), CX + 10, -9, 9, IN_TOP - DISP_THICK - DISP_BACK, IN_TOP - DISP_THICK))
    x = box(CX - XIAO_W / 2, CX + XIAO_W / 2, USB_EDGE, USB_EDGE + XIAO_L, XIAO_Z, XIAO_Z + XIAO_T)
    x = x.union(box(CX - 4.5, CX + 4.5, USB_EDGE - USB_OUT, USB_EDGE + 5.7, XIAO_Z - 3.2, XIAO_Z))
    c["xiao"] = x.union(box(CX - 7, CX + 7, USB_EDGE + 6, USB_EDGE + XIAO_L - 3, XIAO_Z - 2, XIAO_Z))
    c["wires"] = box(CX - 8, CX + 8, USB_EDGE + 1, USB_EDGE + XIAO_L - 1, XIAO_Z + XIAO_T, XIAO_Z + XIAO_T + 2.5)
    c["battery"] = box(REAR + 0.3, REAR + 0.3 + BAT_L, -BAT_W / 2, BAT_W / 2, FLOOR, FLOOR + BAT_T)
    c["switch"] = box(CX - SW_L / 2, CX + SW_L / 2, HALF_W - SW_D, HALF_W, USB_Z - SW_H / 2, USB_Z + SW_H / 2).union(
        box(CX - 2, CX + 0, HALF_W, HALF_W + 3, USB_Z - 0.9, USB_Z + 0.9))
    for n, y in (("tact_A", BTN_Y), ("tact_B", -BTN_Y)):
        c[n] = box(BTN_X - 3, BTN_X + 3, y - 3, y + 3, PLATE_FLOOR, PLATE_FLOOR + 3.5).union(cyl(BTN_X, y, PLATE_FLOOR, PLATE_FLOOR + TACT_H, 3.4))
    c["screws"] = None
    for px, py in BOSSES:                                    # M3x20 from the head's seat in the cradle
        s = cyl(px, py, -CRADLE_T + HEAD_DEPTH, -CRADLE_T + HEAD_DEPTH + 20, 3.0).union(cyl(px, py, -CRADLE_T, -CRADLE_T + HEAD_DEPTH, 5.8))
        c["screws"] = s if c["screws"] is None else c["screws"].union(s)
    c["usb_plug"] = box(CX - 6.2, CX + 6.2, -HALF_W - WALL - 15, -HALF_W - 1.0, USB_Z - 3.5, USB_Z + 3.5).edges("|Y").fillet(2.0)
    c["reset_pin"] = cyl(CX + RESET_X, USB_EDGE + RESET_Y, -CRADLE_T - 30, FLOOR + 0.5, 1.5)
    c["view"] = cyl(CX, 0, IN_TOP, H + 5, 32.4)
    return c


def volume(a):
    return sum(s.Volume() for s in a.solids().vals())


def main():
    parts = {"base": base(), "lid": lid(), "button_plate": button_plate(), "cap_A": cap("A", BTN_Y),
             "cap_B": cap("B", -BTN_Y), "cradle": cradle()}
    comp = components()
    problems = []
    everything = {**parts, **comp}
    names = list(everything)
    for i, a in enumerate(names):
        for b in names[i + 1:]:
            v = volume(everything[a].intersect(everything[b]))
            if v > 0.05:
                problems.append(f"{a} overlaps {b}: {v:.2f} mm3")
    # how each part lies on the printer: (rotation about x, name)
    flip = {"lid": 180, "cradle": 180}
    prints = {**parts, "fit_test": fit_test()}
    for d in ("stl", "step"):
        (HERE / d).mkdir(exist_ok=True)
    import trimesh
    print(f"outside {OUT_L:.1f} x {OUT_W:.1f} x {H:.1f} mm, with cradle {H + CRADLE_T + V_H:.1f} mm high")
    for n, p in prints.items():
        q = p.rotate((0, 0, 0), (1, 0, 0), flip.get(n, 0))
        bb = q.val().BoundingBox()
        q = q.translate((-(bb.xmin + bb.xmax) / 2, -(bb.ymin + bb.ymax) / 2, -bb.zmin))
        cq.exporters.export(q, str(HERE / "stl" / f"{n}.stl"), tolerance=0.03, angularTolerance=0.15)
        cq.exporters.export(p, str(HERE / "step" / f"{n}.step"))
        m = trimesh.load(HERE / "stl" / f"{n}.stl")
        solids = len(p.solids().vals())
        print(f"  {n:13} {bb.xlen:5.1f} x {bb.ylen:5.1f} x {bb.zlen:5.1f} mm, {volume(p) / 1000:5.1f} cm3, "
              f"{solids} solid, watertight {m.is_watertight}")
        if solids != 1 or not m.is_watertight:
            problems.append(f"{n}: {solids} solids, watertight {m.is_watertight}")
    asm = cq.Assembly()
    for n, p in parts.items():
        asm.add(p, name=n)
    asm.export(str(HERE / "step" / "assembly.step"))
    views(parts, comp)
    print("\n".join("PROBLEM " + p for p in problems) if problems else "checks passed: no overlaps, all parts printable solids")
    return not problems


def draw(items, colour, elev, azim, size=760):
    """Orthographic depth-buffer picture of {name: solid}, with outlines."""
    import numpy as np
    e, a = np.radians(elev), np.radians(azim)
    toward = np.array([np.cos(e) * np.cos(a), np.cos(e) * np.sin(a), np.sin(e)])
    right = np.array([-np.sin(a), np.cos(a), 0.0])
    up = np.cross(toward, right)
    tris, cols = [], []
    for n, p in items.items():
        for solid in p.solids().vals():
            v, t = solid.tessellate(0.08, 0.2)
            tris.append(np.array([q.toTuple() for q in v])[np.array(t)])
            cols.append(np.repeat(np.array([colour[n]]), len(t), 0))
    tris, cols = np.concatenate(tris), np.concatenate(cols)
    nrm = np.cross(tris[:, 1] - tris[:, 0], tris[:, 2] - tris[:, 0])
    nrm /= np.maximum(np.linalg.norm(nrm, axis=1, keepdims=True), 1e-9)
    light = 0.4 * toward + 0.75 * up - 0.45 * right
    shade = 0.45 + 0.55 * np.clip(nrm @ (light / np.linalg.norm(light)), 0, 1)
    xy = np.stack([tris @ right, -(tris @ up)], -1)
    lo, hi = xy.reshape(-1, 2).min(0), xy.reshape(-1, 2).max(0)
    k = (size - 40) / (hi - lo).max()
    xy = (xy - (lo + hi) / 2) * k + size / 2
    z = tris @ toward
    depth = np.full((size, size), -1e9)
    face = np.full((size, size), -1)
    for f in np.flatnonzero(nrm @ toward > 1e-6):
        (ax, ay), (bx, by), (cx, cy) = xy[f]
        x0, x1 = int(max(min(ax, bx, cx), 0)), int(min(max(ax, bx, cx) + 1, size - 1))
        y0, y1 = int(max(min(ay, by, cy), 0)), int(min(max(ay, by, cy) + 1, size - 1))
        den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if abs(den) < 1e-9 or x1 < x0 or y1 < y0:
            continue
        X, Y = np.meshgrid(np.arange(x0, x1 + 1), np.arange(y0, y1 + 1))
        u = ((by - cy) * (X - cx) + (cx - bx) * (Y - cy)) / den
        v = ((cy - ay) * (X - cx) + (ax - cx) * (Y - cy)) / den
        d = u * z[f, 0] + v * z[f, 1] + (1 - u - v) * z[f, 2]
        hit = (u >= -1e-6) & (v >= -1e-6) & (u + v <= 1 + 1e-6) & (d > depth[y0:y1 + 1, x0:x1 + 1])
        depth[y0:y1 + 1, x0:x1 + 1][hit] = d[hit]
        face[y0:y1 + 1, x0:x1 + 1][hit] = f
    img = np.where(face[..., None] >= 0, np.clip(cols[face] * shade[face][..., None] * 1.3, 0, 1), 1.0)
    line = np.zeros((size, size), bool)                      # outline where depth or direction jumps
    N = np.where(face[..., None] >= 0, nrm[face], 0)
    for ax in (0, 1):
        jump = np.abs(np.diff(depth, axis=ax)) > 1.0
        bend = (np.take(N, range(size - 1), ax) * np.take(N, range(1, size), ax)).sum(-1) < 0.8
        line[(slice(0, size - 1), slice(None)) if ax == 0 else (slice(None), slice(0, size - 1))] |= jump | bend
    img[line & (face >= 0)] *= 0.35
    return (img * 255).astype("uint8")


def views(parts, comp):
    from PIL import Image, ImageDraw, ImageFont
    dark, mid, light = (0.30, 0.33, 0.38), (0.50, 0.55, 0.62), (0.95, 0.68, 0.22)
    colour = {"base": dark, "lid": mid, "button_plate": (0.62, 0.67, 0.73), "cap_A": light, "cap_B": light, "cradle": (0.42, 0.46, 0.52),
              "display": (0.12, 0.42, 0.75), "xiao": (0.12, 0.58, 0.38), "battery": (0.78, 0.78, 0.82), "switch": (0.75, 0.32, 0.3),
              "tact_A": (0.6, 0.6, 0.6), "tact_B": (0.6, 0.6, 0.6), "fit_test": mid}
    half = box(-100, 100, 0, 100, -60, 60)
    lift = {"cradle": -24, "base": 0, "xiao": 16, "battery": 16, "switch": 16, "button_plate": 30, "tact_A": 36, "tact_B": 36,
            "display": 34, "cap_A": 46, "cap_B": 46, "lid": 60}
    every = {**parts, **{k: comp[k] for k in ("display", "xiao", "battery", "switch", "tact_A", "tact_B")}}
    scenes = [("Assembled (USB-C on the right side)", {**parts, "display": comp["display"], "switch": comp["switch"]}, 35, -125),
              ("Left side: power switch", {**parts, "display": comp["display"], "switch": comp["switch"]}, 30, 60),
              ("Underneath: tube groove, strap channels, reset pinhole", {n: parts[n] for n in ("base", "lid", "cradle")}, -35, -60),
              ("Cut along the middle", {n: p.intersect(half) for n, p in every.items() if n != "tact_B" and n != "cap_B"}, 6, -90),
              ("Exploded", {n: p.translate((0, 0, lift[n])) for n, p in every.items()}, 20, -125),
              ("Fit test: print this first", {"fit_test": fit_test()}, 45, -110)]
    S = 760
    sheet = Image.new("RGB", (3 * S, 2 * (S + 40)), "white")
    d = ImageDraw.Draw(sheet)
    try:
        font = ImageFont.truetype("segoeui.ttf", 26)
    except OSError:
        font = ImageFont.load_default()
    for i, (title, items, elev, azim) in enumerate(scenes):
        x, y = i % 3 * S, i // 3 * (S + 40)
        sheet.paste(Image.fromarray(draw({n: p for n, p in items.items() if p.solids().vals()}, colour, elev, azim, S)), (x, y + 40))
        d.text((x + S / 2, y + 24), title, fill="black", font=font, anchor="mm")
    sheet.save(HERE / "views.png")


if __name__ == "__main__":
    sys.exit(0 if main() else 1)
