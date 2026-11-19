#!/usr/bin/env python3
"""The roster's loudness as the app plays it (#233): each cached render through pocketpcm.py (gain,
PocketLimiter, PCM16), measured again (loudness.measure_pcm).

Runs on the heavy-work box next to the render cache, with the roster venv (numpy, scipy, pyloudnorm,
soundfile). Gains follow gains.py's rule from loudness.json (the renders' level before any gain), at
gains.TARGET_LUFS unless --target says otherwise; that is what PocketVoiceGainData.kt holds.

Writes OUT (json): per voice x engine the measured LUFS (median of the takes), highest true peak and the
limiter's largest peak cut; per engine, over the pairs the app offers, the LUFS spread, how many pairs
pass -1 dBTP (must be 0) and the median peak cut.

usage: limited.py --results results.json --loudness loudness.json --cache CACHE --out limited.json
                  [--target -16] [--all] [--workers 4]
"""
import argparse
import json
import math
import statistics
import sys
from multiprocessing import Pool
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gains  # noqa: E402
import loudness as L  # noqa: E402
import pocketpcm  # noqa: E402

CACHE = None


def take(job):
    """One render through the app's stage: (key, measurement, the limiter's cut of its true peak in dB)."""
    import numpy as np
    import soundfile as sf
    key, gain_db = job
    pcm, sr = sf.read(str(Path(CACHE) / "renders" / f"{key}.wav"), dtype="float64", always_2d=True)
    x = pcm.mean(axis=1)
    y = pocketpcm.render(x.tolist(), sr, gain_db)
    peak_in = L.true_peak(x, sr) * pocketpcm.gain_f32(gain_db)   # the true peak the limiter has to bring down
    cut = max(0.0, 20 * math.log10(peak_in / pocketpcm.CEILING)) if peak_in > 0 else 0.0
    return key, L.measure_pcm(np.asarray(y), sr), round(cut, 2)


def init(cache):
    global CACHE
    CACHE = cache


def summarise(rows):
    """Per engine, over offered pairs: LUFS spread, pairs over the ceiling, median peak cut."""
    out = {}
    for eng in sorted({r["engine"] for r in rows}):
        rs = [r for r in rows if r["engine"] == eng and r["offered"] and r["lufs"] is not None]
        if not rs:
            continue
        xs = sorted(r["lufs"] for r in rs)
        lo, hi = min(rs, key=lambda r: r["lufs"]), max(rs, key=lambda r: r["lufs"])
        out[eng] = {"pairs": len(rs), "median_lufs": round(statistics.median(xs), 2),
                    "min": [lo["voice"], lo["lufs"]], "max": [hi["voice"], hi["lufs"]],
                    "range": round(xs[-1] - xs[0], 2),
                    "p10_p90": round(L._pct(xs, 0.9) - L._pct(xs, 0.1), 2),
                    "max_true_peak": max(r["true_peak"] for r in rs),
                    "over_ceiling": sum(1 for r in rs if r["true_peak"] > L.CEILING_DBTP),
                    "median_peak_cut": round(statistics.median(r["peak_cut"] for r in rs), 2),
                    "max_peak_cut": max(r["peak_cut"] for r in rs)}
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--results", required=True)
    ap.add_argument("--loudness", required=True)
    ap.add_argument("--cache", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--target", type=float, default=gains.TARGET_LUFS)
    ap.add_argument("--all", action="store_true", help="every pair, not just the ones the app offers")
    ap.add_argument("--workers", type=int, default=4)
    a = ap.parse_args()
    results = json.loads(Path(a.results).read_text())
    loud = json.loads(Path(a.loudness).read_text())["voices"]
    pairs, jobs = [], []
    for p in results["pairs"]:
        m = loud.get(p["voice"], {}).get(p["engine"])
        # The pairs gains.build_table gives a gain (the rest play at 0 dB in the app).
        if not m or m.get("lufs") is None or m.get("true_peak") is None or m.get("measured") != m.get("of"):
            continue
        if not (p.get("offered") or a.all):
            continue
        g = gains.gain_db(m["lufs"], target=a.target)
        pairs.append((p, g))
        jobs += [(k, g) for k in p["keys"]]
    with Pool(a.workers, initializer=init, initargs=(a.cache,)) as pool:
        got = {k: (ms, cut) for k, ms, cut in pool.imap_unordered(take, jobs, chunksize=4)}
    rows = []
    for p, g in pairs:
        takes = [got[k] for k in p["keys"]]
        pl = L.pair_loudness([t[0] for t in takes])
        rows.append({"voice": p["voice"], "engine": p["engine"], "offered": bool(p.get("offered")), "gain_db": g,
                     "lufs": pl["lufs"], "true_peak": pl["true_peak"], "peak_cut": max(t[1] for t in takes)})
    doc = {"_generated": "by scripts/voice-roster/limited.py (#233)", "target_lufs": a.target,
           "limiter": {"ceiling_dbfs": pocketpcm.CEILING_DBFS, "lookahead_ms": pocketpcm.LOOKAHEAD_MS,
                       "release_ms": pocketpcm.RELEASE_MS},
           "engines": summarise(rows), "pairs": rows}
    Path(a.out).write_text(json.dumps(doc, indent=1))
    print(f"{len(rows)} pairs, {len(jobs)} takes -> {a.out}")
    for eng, s in doc["engines"].items():
        print(f"  {eng:9s} median {s['median_lufs']:6.2f}  range {s['range']:4.1f} LU (p10-p90 {s['p10_p90']:.1f})"
              f"  max TP {s['max_true_peak']:5.2f}  over -1 dBTP: {s['over_ceiling']}"
              f"  peak cut median {s['median_peak_cut']:.1f} max {s['max_peak_cut']:.1f} dB")


if __name__ == "__main__":
    main()
