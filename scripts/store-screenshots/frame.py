#!/usr/bin/env python3
"""Frame raw phone captures into the store screenshots (the "S2 amber panorama"
style Max picked in #79): a caption band on top, the cropped screen in a cream-
ringed card, the 3D jar standing in front of the card's lower corner, and sound
waves that run on from one image into the next.

  python3 frame.py --raw out/raw --out out/framed            # every shot in shots.json
  python3 frame.py --raw out/raw --out out/framed --only 03  # one shot (ids or file names)

Input:  <raw>/<capture>.png, full-screen 1080x2400 captures (capture.py writes them).
Output: <out>/<file>.png, 1080x1920 24-bit RGB PNG (Play's 9:16 promotion format;
        Play rejects alpha), plus <out>/strip.webp, the row as one small image.

Each shot is an HTML page rendered by a headless Chromium, then flattened to RGB.
The layout is pure Python (tested in test_frame.py); only render() needs Chromium.
"""
from __future__ import annotations

import argparse
import glob
import html
import json
import math
import os
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass

from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.normpath(os.path.join(HERE, "..", ".."))
SPEC = os.path.join(HERE, "shots.json")
JAR_DIR = os.path.join(HERE, "jar")
FREDOKA = os.path.join(HERE, "fonts", "fredoka_variable.ttf")
MANROPE = os.path.join(REPO, "app", "src", "main", "res", "font", "manrope_variable.ttf")

# Jar renders are 800x960 (the #79 2x renders halved). In those, the glass body is
# 768/1600 of the image width and the base sits at 1562/1920 of its height.
JAR_BODY_FRACTION = 768 / 1600
JAR_BASE_FRACTION = 1562 / 1920
JAR_ASPECT = 1920 / 1600

CAPTION_STATES = ("kept", "approved", "proposed")   # or "pending <reason>", e.g. "pending #373"
SHOT_KEYS = {"id", "file", "capture", "theme", "headline", "subline", "caption", "card", "jar", "note"}
JAR_KEYS = {"face", "side", "base", "nudge"}


class SpecError(ValueError):
    pass


@dataclass(frozen=True)
class Jar:
    face: str
    side: str        # "R" = turned toward the viewer's left, "L" = toward the right
    base: int        # y of the jar's base in the 1080x1920 image
    nudge: int       # px pushed away from the card (so it covers no app content)

    @property
    def render(self) -> str:
        return os.path.join(JAR_DIR, f"{self.face}-{self.side}.png")


@dataclass(frozen=True)
class Shot:
    id: str
    file: str        # output name without .png, e.g. "01-speak"
    capture: str     # raw capture name without .png (a capture.py step)
    theme: str       # "light" | "dark": the app theme capture.py sets
    headline: str
    subline: str
    caption: str     # "kept" | "approved" | "proposed" | "pending ..."
    card: str        # "left" | "right": the screen card's side; the jar takes the other
    jar: Jar
    note: str = ""


@dataclass(frozen=True)
class Spec:
    width: int
    height: int
    crop_top: int        # status bar height in the raw captures
    crop_bottom: int     # gesture strip height
    shots: tuple[Shot, ...]

    def pick(self, only: list[str] | None) -> list[Shot]:
        if not only:
            return list(self.shots)
        wanted = set(only)
        picked = [s for s in self.shots if s.id in wanted or s.file in wanted]
        missing = wanted - {s.id for s in picked} - {s.file for s in picked}
        if missing:
            raise SpecError(f"no shot named {', '.join(sorted(missing))}")
        return picked


def load_spec(path: str = SPEC, check_files: bool = True) -> Spec:
    """Read and validate shots.json. Every mistake is a SpecError naming the shot."""
    with open(path, encoding="utf-8") as f:
        raw = json.load(f)
    try:
        width, height = raw["canvas"]
        crop_top, crop_bottom = raw["crop"]["top"], raw["crop"]["bottom"]
        items = raw["shots"]
    except (KeyError, TypeError, ValueError) as e:
        raise SpecError(f"spec needs canvas [w, h], crop {{top, bottom}} and shots: {e}") from e
    shots, ids, files = [], set(), set()
    for n, item in enumerate(items):
        if not isinstance(item, dict) or not isinstance(item.get("jar"), dict):
            raise SpecError(f"shot {n}: must be an object with a jar object")
        where = f"shot {item.get('id', n)}"
        unknown = set(item) - SHOT_KEYS
        if unknown:
            raise SpecError(f"{where}: unknown keys {sorted(unknown)}")
        missing = SHOT_KEYS - {"note"} - set(item)
        if missing:
            raise SpecError(f"{where}: missing {sorted(missing)}")
        j = item["jar"]
        if set(j) != JAR_KEYS:
            raise SpecError(f"{where}: jar needs exactly {sorted(JAR_KEYS)}")
        if not all(isinstance(j[k], int) for k in ("base", "nudge")):
            raise SpecError(f"{where}: jar base and nudge must be whole numbers")
        if not all(isinstance(item[k], str) for k in SHOT_KEYS - {"jar"} if k in item):
            raise SpecError(f"{where}: text fields must be strings")
        shot = Shot(
            id=item["id"], file=item["file"], capture=item["capture"], theme=item["theme"],
            headline=item["headline"], subline=item["subline"], caption=item["caption"],
            card=item["card"], jar=Jar(j["face"], j["side"], j["base"], j["nudge"]),
            note=item.get("note", ""),
        )
        if shot.id in ids or shot.file in files:
            raise SpecError(f"{where}: duplicate id or file name")
        if not shot.file.startswith(shot.id + "-"):
            raise SpecError(f"{where}: file must start with its id (fastlane orders by name)")
        if shot.theme not in ("light", "dark"):
            raise SpecError(f"{where}: theme must be light or dark")
        if shot.card not in ("left", "right"):
            raise SpecError(f"{where}: card must be left or right")
        if shot.jar.side not in ("L", "R"):
            raise SpecError(f"{where}: jar side must be L or R")
        if not (shot.caption in CAPTION_STATES or shot.caption.startswith("pending")):
            raise SpecError(f"{where}: caption must be kept, approved, proposed or pending <reason>")
        if not shot.headline.strip():
            raise SpecError(f"{where}: empty headline")
        if check_files and not os.path.exists(shot.jar.render):
            raise SpecError(f"{where}: no jar render {os.path.relpath(shot.jar.render, HERE)}")
        ids.add(shot.id)
        files.add(shot.file)
        shots.append(shot)
    if not shots:
        raise SpecError("spec has no shots")
    return Spec(int(width), int(height), int(crop_top), int(crop_bottom), tuple(shots))


# ---------------------------------------------------------------- layout (pure)
# The S2 grid from #79 (rounds 2-6): one margin everywhere, the caption band on top
# (under Play's 20% tagline rule), then the card at full height.
MARGIN = 60          # outer margin (sides of the card, bottom)
RING = 10            # cream ring round the card
CARD_TOP = 340       # card top; the caption band is above it
JAR_BODY = 300       # jar body width (01's hero size, on every shot since round 5)


@dataclass(frozen=True)
class Box:
    left: float
    top: float
    width: float
    height: float


def card_box(spec: Spec, shot: Shot) -> Box:
    """The screen card: full height under the caption band, at the capture's aspect."""
    h = spec.height - MARGIN - RING - CARD_TOP
    screen_h = 2400 - spec.crop_top - spec.crop_bottom
    w = round(h * 1080 / screen_h)
    left = MARGIN + RING if shot.card == "left" else spec.width - MARGIN - RING - w
    return Box(left, CARD_TOP, w, w * screen_h / 1080)


def jar_box(spec: Spec, shot: Shot) -> Box:
    """The jar image, so its body is JAR_BODY wide, standing in the gap beside the card,
    stepped 64 px in front of the card edge, then nudged away by the shot's nudge."""
    card = card_box(spec, shot)
    if shot.card == "left":
        gap_l, gap_r = card.left + card.width + RING, spec.width
        cx = (gap_l + gap_r) / 2 - 64 + shot.jar.nudge
    else:
        gap_l, gap_r = 0, card.left - RING
        cx = (gap_l + gap_r) / 2 + 64 - shot.jar.nudge
    w = JAR_BODY / JAR_BODY_FRACTION
    h = w * JAR_ASPECT
    return Box(cx - w / 2, shot.jar.base - h * JAR_BASE_FRACTION, w, h)


def wave_path(x0: float, x1: float, y: float, amp: float, period: float, phase: float = 0.0) -> str:
    """A smooth sine from x0 to x1 as an SVG path (quadratic segments through midpoints)."""
    pts, step, x = [], period / 8, x0
    while x <= x1 + step:
        pts.append((x, y + amp * math.sin(2 * math.pi * (x - phase) / period)))
        x += step
    d = f"M{pts[0][0]:.1f},{pts[0][1]:.1f}"
    for (xa, ya), (xb, yb) in zip(pts, pts[1:]):
        d += f" Q{xa:.1f},{ya:.1f} {(xa + xb) / 2:.1f},{(ya + yb) / 2:.1f}"
    return d


WAVES = [  # y, amplitude, period, phase, colour, stroke width, opacity
    (1250, 150, 2400, 0, "#FFEDD5", 70, .14),
    (1400, 110, 1700, 500, "#FED7AA", 26, .32),
    (1560, 180, 3100, 900, "#FFF7ED", 12, .50),
    (520, 80, 2000, 300, "#FFEDD5", 18, .14),
]


def page(spec: Spec, index: int, count: int, shot: Shot, screen_png: str) -> str:
    """The HTML for shot number `index` of `count` (the panorama's offset)."""
    W, H = spec.width, spec.height
    total = W * count
    waves = "".join(
        f'<path d="{wave_path(-200, total + 200, y, a, p, ph)}" fill="none" stroke="{c}" '
        f'stroke-width="{sw}" stroke-linecap="round" opacity="{o}"/>'
        for (y, a, p, ph, c, sw, o) in WAVES)
    svg = (f'<svg width="{total}" height="{H}" viewBox="0 0 {total} {H}" '
           f'style="position:absolute;left:{-index * W}px;top:0">{waves}</svg>')
    i = index
    css = f"""
@font-face {{ font-family: Fredoka; src: url(file://{FREDOKA}); font-weight: 300 700; }}
@font-face {{ font-family: Manrope; src: url(file://{MANROPE}); font-weight: 200 800; }}
* {{ margin: 0; padding: 0; box-sizing: border-box; }}
html, body {{ width: {W}px; height: {H}px; overflow: hidden; }}
body {{ position: relative; -webkit-font-smoothing: antialiased;
  background: linear-gradient(100deg, #FB923C {-30 - i * 100}%, #F97316 {60 - i * 100}%, #EA580C {200 - i * 100}%, #C2410C {700 - i * 100}%);
  background-size: {W}px {H}px; }}
img {{ position: absolute; display: block; }}
.cap {{ position: absolute; left: {MARGIN}px; right: {MARGIN}px; top: 0; height: {CARD_TOP - 2 * RING}px;
  text-align: center; display: flex; flex-direction: column; justify-content: center; }}
.cap h1 {{ font: 600 74px/1.06 Fredoka; letter-spacing: -0.5px; color: #FFFFFF; text-shadow: 0 3px 14px rgba(124,45,18,.30); }}
.cap p {{ font: 600 36px/1.3 Manrope; margin-top: 16px; color: #FFF1E2; text-wrap: balance; }}
.scr {{ border-radius: 46px; box-shadow: 0 0 0 {RING}px #FFF7ED, 0 50px 100px rgba(67,20,7,.45); }}
.jar {{ filter: drop-shadow(0 20px 30px rgba(67,20,7,.30)); }}
"""
    card, jar = card_box(spec, shot), jar_box(spec, shot)
    cap = f'<div class="cap"><h1>{html.escape(shot.headline)}</h1><p>{html.escape(shot.subline)}</p></div>'
    scr = (f'<img class="scr" src="file://{screen_png}" style="left:{card.left:.0f}px;top:{card.top:.0f}px;'
           f'width:{card.width:.0f}px;height:{card.height:.0f}px">')
    jr = (f'<img class="jar" src="file://{shot.jar.render}" style="left:{jar.left:.0f}px;top:{jar.top:.0f}px;'
          f'width:{jar.width:.0f}px;height:{jar.height:.0f}px">')
    return f"<!doctype html><meta charset=utf-8><style>{css}</style><body>{svg}{cap}{scr}{jr}</body>"


def crop_screen(src: str, dst: str, spec: Spec) -> str:
    """Cut the status bar and gesture strip off a 1080x2400 capture."""
    im = Image.open(src).convert("RGB")
    if im.size != (1080, 2400):
        raise SpecError(f"{src}: capture is {im.size[0]}x{im.size[1]}, expected 1080x2400")
    im.crop((0, spec.crop_top, im.width, im.height - spec.crop_bottom)).save(dst)
    return dst


def flatten(src: str, dst: str, size: tuple[int, int]) -> Image.Image:
    """Chromium's screenshot -> 24-bit RGB PNG (no alpha), checked for size."""
    im = Image.open(src).convert("RGB")
    if im.size != size:
        raise RuntimeError(f"rendered {im.size}, expected {size}")
    im.save(dst, optimize=True)
    return im


# ---------------------------------------------------------------- rendering
def find_chrome() -> str:
    """$CHROME, else the newest Playwright headless shell, else a chromium on PATH."""
    if os.environ.get("CHROME"):
        return os.environ["CHROME"]
    shells = sorted(glob.glob(os.path.expanduser(
        "~/.cache/ms-playwright/chromium_headless_shell-*/chrome-headless-shell-linux64/chrome-headless-shell")),
        key=lambda p: int(p.split("chromium_headless_shell-")[1].split("/")[0]))
    if shells:
        return shells[-1]
    for name in ("chromium", "chromium-browser", "google-chrome"):
        if shutil.which(name):
            return shutil.which(name)
    raise SystemExit("no headless Chromium: set $CHROME (see README.md, Prerequisites)")


def render(html_text: str, out_png: str, size: tuple[int, int], chrome: str, work: str) -> Image.Image:
    page_file = os.path.join(work, os.path.basename(out_png) + ".html")
    with open(page_file, "w", encoding="utf-8") as f:
        f.write(html_text)
    tmp = os.path.join(work, os.path.basename(out_png) + ".raw.png")
    subprocess.run([chrome, "--headless", "--no-sandbox",  # local, self-written HTML only
                    "--hide-scrollbars", "--force-device-scale-factor=1",
                    f"--window-size={size[0]},{size[1]}", "--allow-file-access-from-files",
                    "--virtual-time-budget=3000", f"--screenshot={tmp}", "file://" + page_file],
                   check=True, capture_output=True)
    return flatten(tmp, out_png, size)


def frame(spec: Spec, raw_dir: str, out_dir: str, only: list[str] | None = None) -> list[str]:
    chrome = find_chrome()
    os.makedirs(out_dir, exist_ok=True)
    shots = spec.pick(only)
    missing = [s.capture for s in shots if not os.path.exists(os.path.join(raw_dir, s.capture + ".png"))]
    if missing:
        raise SystemExit(f"missing captures in {raw_dir}: {', '.join(missing)}")
    written = []
    with tempfile.TemporaryDirectory(prefix="store-shots-") as work:
        for shot in shots:
            index = spec.shots.index(shot)
            screen = crop_screen(os.path.join(raw_dir, shot.capture + ".png"),
                                 os.path.join(work, shot.capture + "-crop.png"), spec)
            out = os.path.join(out_dir, shot.file + ".png")
            render(page(spec, index, len(spec.shots), shot, screen), out, (spec.width, spec.height), chrome, work)
            written.append(out)
            print(f"framed {shot.file}  [{shot.caption}]")
    write_strip(spec, out_dir)
    return written


def write_strip(spec: Spec, out_dir: str) -> None:
    """The whole row as one small image (for the lab), from whatever is framed."""
    files = [os.path.join(out_dir, s.file + ".png") for s in spec.shots]
    files = [f for f in files if os.path.exists(f)]
    if not files:
        return
    tw, th = 270, 480
    strip = Image.new("RGB", (tw * len(files), th))
    for k, f in enumerate(files):
        strip.paste(Image.open(f).convert("RGB").resize((tw, th), Image.LANCZOS), (tw * k, 0))
    strip.save(os.path.join(out_dir, "strip.webp"), quality=86)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--spec", default=SPEC)
    ap.add_argument("--raw", default=os.path.join(HERE, "out", "raw"))
    ap.add_argument("--out", default=os.path.join(HERE, "out", "framed"))
    ap.add_argument("--only", nargs="*", help="shot ids or file names")
    ap.add_argument("--check", action="store_true", help="validate the spec and exit")
    a = ap.parse_args(argv)
    try:
        spec = load_spec(a.spec)
        if a.check:
            for s in spec.pick(a.only):
                print(f"{s.file:14} {s.theme:5} card {s.card:5} jar {s.jar.face}-{s.jar.side}  [{s.caption}]  {s.headline}")
            return 0
        frame(spec, a.raw, a.out, a.only)
    except SpecError as e:
        print(f"shots.json: {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
