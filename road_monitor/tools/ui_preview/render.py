"""PC preview of the round display: the firmware's src/ui.c on real LVGL 9.5.

    python tools/ui_preview/render.py [--clang PATH]

Builds LVGL from the SDK with host clang (objects cached in build_preview/obj), links it
with src/ui.c and preview_main.c, renders the scenes below and writes round PNGs
(2x, nearest neighbour, so pixels show) to build_preview/out/, plus sheet.png with all
of them. No board, display or flash needed.

The nav images are made the way the phone app makes them: an arrow drawn white on
transparent, cropped and fitted into 80x80; the instruction rendered in a semibold sans
at the largest size from 24 px down that fits 2 lines of 144x32.
"""
import argparse
import concurrent.futures
import os
import pathlib
import subprocess
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = pathlib.Path(__file__).resolve().parents[2]  # road_monitor/
HERE = ROOT / "tools" / "ui_preview"
LVGL = ROOT.parent / "3.4.3" / "modules" / "lib" / "gui" / "lvgl"
BUILD = ROOT / "build_preview"
OUT = BUILD / "out"
ASSETS = BUILD / "assets"
FONT = r"C:\Windows\Fonts\seguisb.ttf"  # stands in for Android's Roboto Medium

CFLAGS = ["-O1", "-std=c11", "-w", "-DLV_CONF_INCLUDE_SIMPLE", "-D_CRT_SECURE_NO_WARNINGS",
          f"-I{HERE}", f"-I{LVGL}"]

# name, locked, heading, cls, have_model, stopped, pothole, ble, potholes, hazard, arrived,
# ride_s, nav, dist, arrow, text (applied in order to one UI, like the firmware's 5 Hz
# updates; arrow/text None = the board keeps the images it has; hazard -1 = none)
SCENES = [
    ("01_boot", 0, 0, -1, 0, 0, 0, "adv", 0, -1, 0, 0, 0, "-", None, None),
    ("02_desk_still", 1, 0, 3, 0, 0, 0, "live", 0, -1, 0, 0, 0, "-", None, None),
    ("03_desk_handheld", 1, 37, 1, 0, 0, 0, "live", 0, -1, 0, 0, 0, "-", None, None),
    ("04_desk_circle", 1, 140, 0, 0, 0, 0, "live", 0, -1, 0, 0, 0, "-", None, None),
    ("05_desk_shake", 1, 200, 2, 0, 0, 0, "live", 0, -1, 0, 0, 0, "-", None, None),
    ("06_rough_pothole", 1, 285, 1, 1, 0, 1, "live", 2, -1, 0, 0, 0, "-", None, None),
    ("07_stopped_no_phone", 1, 290, 1, 1, 1, 0, "adv", 2, -1, 0, 0, 0, "-", None, None),
    ("08_warning_40m", 1, 290, 0, 1, 0, 0, "conn", 2, 40, 0, 0, 0, "-", None, None),
    ("09_nav_480m", 1, 290, 0, 1, 0, 0, "conn", 2, -1, 0, 0, 1, "480_m", "left",
     "Turn left onto Station Road"),
    ("10_nav_250m", 1, 290, 0, 1, 0, 0, "conn", 2, -1, 0, 0, 1, "250_m", None, None),
    ("11_nav_warning_25m", 1, 290, 0, 1, 0, 0, "conn", 2, 25, 0, 0, 1, "200_m", None, None),
    ("12_nav_60m", 1, 290, 1, 1, 0, 0, "conn", 2, -1, 0, 0, 1, "60_m", None, None),
    ("13_nav_km", 1, 290, 0, 1, 0, 0, "conn", 2, -1, 0, 0, 1, "1.2_km", "straight",
     "Continue onto the A6 towards Manchester city centre"),
    ("14_nav_turkish", 1, 290, 2, 1, 0, 0, "conn", 2, -1, 0, 0, 1, "350_m", "right",
     "Sağa dönün: Atatürk Caddesi"),
    ("15_arrived", 1, 300, 0, 1, 0, 0, "conn", 2, -1, 1, 5040, 0, "-", None, None),
]


def compile_one(clang, src, obj):
    if obj.exists() and obj.stat().st_mtime > max(src.stat().st_mtime,
                                                   (HERE / "lv_conf.h").stat().st_mtime):
        return None
    obj.parent.mkdir(parents=True, exist_ok=True)
    r = subprocess.run([clang, *CFLAGS, "-c", str(src), "-o", str(obj)],
                       capture_output=True, text=True)
    return None if r.returncode == 0 else f"{src}:\n{r.stderr}"


def build(clang, defines=(), name="preview"):
    sources = sorted((LVGL / "src").rglob("*.c"))
    objs = [BUILD / "obj" / (str(s.relative_to(LVGL)).replace(os.sep, "_") + ".o")
            for s in sources]
    with concurrent.futures.ThreadPoolExecutor(os.cpu_count()) as ex:
        errors = [e for e in ex.map(lambda p: compile_one(clang, *p), zip(sources, objs)) if e]
    if errors:
        sys.exit("LVGL build failed:\n" + "\n".join(errors[:3]))
    rsp = BUILD / "link.rsp"
    rsp.write_text("\n".join(f'"{o.as_posix()}"' for o in objs))
    exe = BUILD / f"{name}.exe"
    cmd = [clang, *CFLAGS, *(f"-D{d}" for d in defines), f"-I{ROOT / 'src'}", "-Wall",
           "-Wno-unused-function",
           str(ROOT / "src" / "ui.c"), str(ROOT / "src" / "nav_proto.c"),
           str(HERE / "preview_main.c"), f"@{rsp}", "-o", str(exe)]
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode:
        sys.exit("link failed:\n" + r.stderr)
    return exe


def fit_mask(mask, size):
    """The app's toAlphaMask for a light icon on transparent: crop, fit, centre."""
    ys, xs = np.nonzero(mask > 16)
    crop = mask[ys.min():ys.max() + 1, xs.min():xs.max() + 1]
    h, w = crop.shape
    k = min(size[0] / w, size[1] / h)
    img = Image.fromarray(crop).resize((max(1, round(w * k)), max(1, round(h * k))),
                                       Image.BOX if k < 1 else Image.BILINEAR)
    out = Image.new("L", size, 0)
    out.paste(img, ((size[0] - img.width) // 2, (size[1] - img.height) // 2))
    return np.asarray(out)


def arrow(kind):
    """A Maps-style turn arrow, white on transparent, 90x90 at 4x supersampling."""
    s = 4
    im = Image.new("L", (90 * s, 90 * s), 0)
    d = ImageDraw.Draw(im)
    w = 14 * s
    if kind == "straight":
        d.rectangle([45 * s - w // 2, 34 * s, 45 * s + w // 2, 82 * s], fill=255)
        d.polygon([(45 * s, 6 * s), (22 * s, 38 * s), (68 * s, 38 * s)], fill=255)
    else:
        d.rectangle([56 * s - w // 2, 40 * s, 56 * s + w // 2, 82 * s], fill=255)
        d.pieslice([30 * s, 26 * s, 56 * s + w // 2, 54 * s + w], 180, 270, fill=255)
        d.rectangle([34 * s, 26 * s, 56 * s + w // 2, 26 * s + w], fill=255)
        d.polygon([(8 * s, 26 * s + w // 2), (36 * s, 6 * s), (36 * s, 46 * s + w // 2 - 6 * s)],
                  fill=255)
        im = im.crop((0, 0, 90 * s, 90 * s))
        if kind == "right":
            im = im.transpose(Image.FLIP_LEFT_RIGHT)
    im = im.resize((90, 90), Image.LANCZOS)
    return fit_mask(np.asarray(im), (80, 80))


def wrap(draw, text, font, width):
    lines, cur = [], ""
    for word in text.split():
        trial = f"{cur} {word}".strip()
        if draw.textlength(trial, font=font) <= width or not cur:
            cur = trial
        else:
            lines.append(cur)
            cur = word
    return lines + [cur] if cur else lines


def text_image(text, w=144, h=32):
    """The app's TextRender: largest size 24..12 px that fits 2 lines, centred."""
    probe = ImageDraw.Draw(Image.new("L", (1, 1)))
    for size in range(24, 11, -1):
        font = ImageFont.truetype(FONT, size)
        lines = wrap(probe, text, font, w)
        line_h = round(size * 1.17)
        if len(lines) <= 2 and line_h * len(lines) <= h:
            break
    else:
        lines = lines[:2]
        while probe.textlength(lines[1] + "…", font=font) > w and len(lines[1]) > 1:
            lines[1] = lines[1][:-1]
        lines[1] += "…"
    im = Image.new("L", (w, h), 0)
    d = ImageDraw.Draw(im)
    top = (h - line_h * len(lines)) // 2
    for i, line in enumerate(lines):
        d.text((w / 2, top + i * line_h + line_h / 2), line, fill=255, font=font, anchor="mm")
    return np.asarray(im)


def write_a8(path, a):
    path.write_bytes(bytes([a.shape[1], a.shape[0]]) + a.astype(np.uint8).tobytes())


def to_png(raw, path):
    v = np.frombuffer(raw.read_bytes(), dtype="<u2").reshape(240, 240).astype(np.uint32)
    rgb = np.stack([((v >> 11) & 31) * 255 // 31, ((v >> 5) & 63) * 255 // 63,
                    (v & 31) * 255 // 31], axis=-1).astype(np.uint8)
    yy, xx = np.mgrid[0:240, 0:240]
    outside = (xx - 119.5) ** 2 + (yy - 119.5) ** 2 > 120 ** 2
    rgb[outside] = (58, 58, 64)  # bezel: the round glass hides these pixels
    img = Image.fromarray(rgb).resize((480, 480), Image.NEAREST)
    img.save(path)
    return img


def main(clang, defines, name):
    global OUT
    if name != "preview":
        OUT = OUT / name
    for d in (OUT, ASSETS):
        d.mkdir(parents=True, exist_ok=True)
    exe = build(clang, defines, name)
    lines = []
    for sc in SCENES:
        name, *vals, kind, text = sc
        a = t = "-"
        if kind:
            a = ASSETS / f"{name}_arrow.a8"
            write_a8(a, arrow(kind))
        if text:
            t = ASSETS / f"{name}_text.a8"
            write_a8(t, text_image(text))
        lines.append(" ".join(map(str, [name, *vals, a, t])))
    scenes = BUILD / "scenes.txt"
    scenes.write_text("\n".join(lines) + "\n")
    r = subprocess.run([str(exe), str(scenes), str(OUT)], capture_output=True, text=True)
    if r.returncode:
        sys.exit("preview failed:\n" + r.stdout + r.stderr)
    if r.stdout.count("\n") != len(SCENES) or "[Warn]" in r.stdout:
        print(r.stdout)
    imgs = [(sc[0], to_png(OUT / f"{sc[0]}.rgb565", OUT / f"{sc[0]}.png")) for sc in SCENES]
    cols = 5
    rows = (len(imgs) + cols - 1) // cols
    sheet = Image.new("RGB", (cols * 500, rows * 530), (32, 32, 36))
    d = ImageDraw.Draw(sheet)
    font = ImageFont.truetype(FONT, 22)
    for i, (name, img) in enumerate(imgs):
        x, y = (i % cols) * 500 + 10, (i // cols) * 530 + 10
        sheet.paste(img, (x, y + 30))
        d.text((x, y), name, fill=(220, 220, 220), font=font)
    sheet.save(OUT / "sheet.png")
    print(f"{len(imgs)} scenes -> {OUT / 'sheet.png'}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--clang", default=r"C:\Program Files\LLVM\bin\clang.exe")
    ap.add_argument("-D", dest="defines", action="append", default=[],
                    help="a define for ui.c, e.g. -D UI_STATUS=3 (design options)")
    ap.add_argument("--name", default="preview",
                    help="output subfolder under build_preview/out for this variant")
    args = ap.parse_args()
    main(args.clang, args.defines, args.name)
