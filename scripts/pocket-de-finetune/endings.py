#!/usr/bin/env python3
"""#261: does a clip end mid-sound? Per WAV, the measure the assistant used on #192's lab clips Max heard cut off
(0_A -26 dB, 3_A -14 dB), and data-curator's endings192.py uses:

  last50_db   RMS of the last 50 ms against the RMS of the whole clip, dB
  speech_end  end of the last 20 ms frame within 35 dB of the clip's loudest frame
  tail_s      clip length - speech_end

A clip "ends loud" when last50_db > -30 dB (the two cut-off clips were -26 and -14). Prints one summary row per
directory (median and worst last50_db, clips ending loud, median tail) and the loud clips; --json writes every
clip's numbers. Directories are read flat (*.wav).

usage: endings.py DIR [DIR ...] [--json out.json]   (numpy; soundfile for non-16-bit WAVs)
"""
import json
import sys
import wave
from pathlib import Path

import numpy as np

FRAME_S, LOUD_DB, LAST_S, LOUD_END_DB = 0.02, 35.0, 0.05, -30.0


def read(p: Path):
    """(mono float64 samples, rate): soundfile when installed, else the standard library for 16-bit PCM (the phone's
    WAVs; the hub has no soundfile)."""
    try:
        import soundfile as sf
    except ImportError:
        with wave.open(str(p)) as f:
            if f.getsampwidth() != 2:
                raise SystemExit(f"{p}: not 16-bit PCM, and soundfile isn't installed")
            x = np.frombuffer(f.readframes(f.getnframes()), "<i2").astype(np.float64) / 32768
            return x.reshape(-1, f.getnchannels()).mean(axis=1), f.getframerate()
    w, sr = sf.read(p, dtype="float64", always_2d=True)
    return w.mean(axis=1), sr


def clip_stats(p: Path) -> dict:
    w, sr = read(p)
    f = int(FRAME_S * sr)
    n = len(w) // f
    db = 20 * np.log10(np.sqrt((w[: n * f].reshape(n, f) ** 2).mean(1)) + 1e-9)
    loud = np.flatnonzero(db > db.max() - LOUD_DB)
    speech_end = (loud[-1] + 1) * FRAME_S
    rms = lambda x: np.sqrt((x ** 2).mean()) + 1e-12  # noqa: E731
    return {"file": p.name, "dur": round(len(w) / sr, 3), "speech_end": round(float(speech_end), 3),
            "tail_s": round(float(len(w) / sr - speech_end), 3),
            "last50_db": round(float(20 * np.log10(rms(w[-int(LAST_S * sr):]) / rms(w))), 1)}


def summary(rows: list[dict]) -> dict:
    l50 = [r["last50_db"] for r in rows]
    return {"clips": len(rows), "last50_db_median": round(float(np.median(l50)), 1), "last50_db_worst": max(l50),
            "loud_end": sum(x > LOUD_END_DB for x in l50), "tail_s_median": round(float(np.median([r["tail_s"] for r in rows])), 3)}


def main():
    args = sys.argv[1:]
    out = None
    if "--json" in args:
        i = args.index("--json")
        out = Path(args[i + 1])
        del args[i:i + 2]
    res = {}
    print("| clips | last 50 ms, median dB | worst dB | ending loud (> -30 dB) | tail, median s | dir |")
    print("|---|---|---|---|---|---|")
    for d in map(Path, args):
        rows = [clip_stats(p) for p in sorted(d.glob("*.wav"))]
        if not rows:
            continue
        s = summary(rows)
        res[str(d)] = {"summary": s, "clips": rows}
        print(f"| {s['clips']} | {s['last50_db_median']} | {s['last50_db_worst']} | {s['loud_end']} | {s['tail_s_median']} | {d} |")
    for d, r in res.items():
        for c in r["clips"]:
            if c["last50_db"] > LOUD_END_DB:
                print(f"LOUD END {d}/{c['file']}: last 50 ms {c['last50_db']} dB, tail {c['tail_s']} s")
    if out:
        out.write_text(json.dumps(res, indent=1) + "\n")


if __name__ == "__main__":
    main()
