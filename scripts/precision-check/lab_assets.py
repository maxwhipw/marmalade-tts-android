#!/usr/bin/env python3
"""#257: collect a listening lab's audio for one engine from a render dir: per voice the reference clip,
and per chosen sentence the real reading, each condition's seed-0 take (raw WAV, as data-curator's lab
plays them), and the shipped take + real reading "as the native voices lab plays them" (plain gain to
-20 LUFS, Opus 64 kbps; a file whose peak would pass -1.5 dBFS after gain is noted, not limited).

usage: lab_assets.py <render dir> <out dir> <engine> <voices> <sentence indexes|auto> <real-key map json> <conds>
  real-key map: {"<voice>": {"<n>": "<script id>"}}; conds: comma list of condition names (<cond>-s0 dirs)
Writes <out>/<engine>/... and <out>/<engine>/manifest.json.
"""
import json
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np
import pyloudnorm
import soundfile as sf

d, out, eng = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
voices = sys.argv[4].split(",")
realmap, conds = json.loads(Path(sys.argv[6]).read_text()), sys.argv[7].split(",")


def indexes(v):
    """Fixed list, or "auto": the voice's first two sentences with a real reading, topped up from 0, 1."""
    if sys.argv[5] != "auto":
        return [int(x) for x in sys.argv[5].split(",")]
    got = sorted(int(n) for n in realmap.get(v, {}))[:2]
    return got + [n for n in (0, 1) if n not in got][: 2 - len(got)]

o = out / eng
o.mkdir(parents=True, exist_ok=True)
man = {"engine": eng, "voices": {}}


def level(src, dst):
    pcm, sr = sf.read(str(src), dtype="float64", always_2d=True)
    pcm = pcm.mean(1)
    gain = -20.0 - pyloudnorm.Meter(sr).integrated_loudness(pcm)
    y = pcm * 10 ** (gain / 20)
    peak = 20 * np.log10(np.abs(y).max() + 1e-12)
    tmp = dst.with_suffix(".tmp.wav")
    sf.write(str(tmp), np.clip(y, -1, 1), sr, subtype="PCM_16")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", str(tmp), "-c:a", "libopus", "-b:a", "64k",
                    str(dst)], check=True)
    tmp.unlink()
    return {"gain_db": round(gain, 1), "peak_after_gain_dbfs": round(float(peak), 1), "over_ceiling": bool(peak > -1.5)}


for v in voices:
    e = {"ref": f"{v}/ref.wav", "sentences": {}}
    (o / v).mkdir(exist_ok=True)
    shutil.copy2(d / "real" / f"{v}_ref.wav", o / v / "ref.wav")
    for n in indexes(v):
        s = {}
        sid = realmap.get(v, {}).get(str(n))
        if sid:
            shutil.copy2(d / "real" / f"{v}__{sid}.wav", o / v / f"s{n}-real.wav")
            s["real"] = f"{v}/s{n}-real.wav"
            s["real_lab"] = f"{v}/s{n}-real-lab.opus"
            s["real_lab_level"] = level(o / v / f"s{n}-real.wav", o / v / f"s{n}-real-lab.opus")
        for c in conds:
            src = d / f"{c}-s0" / "voices" / f"{v}_{n}.wav"
            if src.exists():
                shutil.copy2(src, o / v / f"s{n}-{c}.wav")
                s[c] = f"{v}/s{n}-{c}.wav"
        if "current" in s:
            s["current_lab"] = f"{v}/s{n}-current-lab.opus"
            s["current_lab_level"] = level(o / v / f"s{n}-current.wav", o / v / f"s{n}-current-lab.opus")
        e["sentences"][str(n)] = s
    man["voices"][v] = e
(o / "manifest.json").write_text(json.dumps(man, indent=1, ensure_ascii=False) + "\n")
print("OK lab_assets", eng, len(voices))
