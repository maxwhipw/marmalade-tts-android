#!/usr/bin/env python3
"""The roster's loudness as the app plays it (#233): each cached render through pocketpcm.py (gain,
PocketLimiter, PCM16), measured again (loudness.measure_pcm).

Runs on the heavy-work box next to the render cache, with the roster venv (numpy, scipy, pyloudnorm,
soundfile). The gains are `gains.py solve`'s (--solved, #285: each solved so the pair's output measures at its
target), the ones PocketVoiceGainData.kt holds when `gains.py table` is made from the same file.

A pair with a voice EQ (loudness.json's eq, #237) goes through its high shelf between the gain and the limiter,
as in the app. --voices limits the run to some voices.

Writes OUT (json): per voice x engine the measured LUFS (median of the takes), highest true peak, the
limiter's largest peak cut and how hard it works (`reduction`, the worst take: the share of the take's
samples it turns down by more than 0.1 dB (audibly at all), 1, 3 and 6 dB, its deepest and its mean reduction while it
works, and `lu_cut`, the loudness it takes away: LUFS with the gain alone minus LUFS after the limiter);
per engine, over the pairs the app offers, the LUFS spread, how many pairs pass -1 dBTP (must be 0), the
median peak cut and the reduction's median and worst. The ranking by lu_cut picks the voices to listen
to for squash or pumping (#233).

usage: limited.py --results results.json --loudness loudness.json --solved solved.json --cache CACHE
                  --out limited.json [--all] [--workers 4] [--voices k1,k2]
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


def reduction(trace, lufs_gain_only, lufs_limited):
    """How hard the limiter worked on one take, from each output sample's gain."""
    import numpy as np
    g = np.asarray(trace)
    gr = -20 * np.log10(np.minimum(g, 1.0))          # dB of reduction per sample, 0 where untouched
    # The release creeps back to 1 for ~2 s (it snaps at 1e-9), so "gain < 1" covers almost every sample;
    # 0.1 dB is the floor that counts.
    on = gr > 0
    pct = lambda m: round(100.0 * float(np.mean(m)), 2)
    cut = (lufs_gain_only - lufs_limited) if None not in (lufs_gain_only, lufs_limited) else None
    return {"pct_01db": pct(gr > 0.1), "pct_1db": pct(gr > 1), "pct_3db": pct(gr > 3), "pct_6db": pct(gr > 6),
            "max_db": round(float(gr.max()), 2), "mean_db": round(float(gr[on].mean()), 2) if on.any() else 0.0,
            "lu_cut": round(cut, 2) if cut is not None else None}


def take(job):
    """One render through the app's stage: (key, measurement, the limiter's cut of its true peak in dB, reduction)."""
    import numpy as np
    import soundfile as sf
    key, gain_db, shelf = job
    pcm, sr = sf.read(str(Path(CACHE) / "renders" / f"{key}.wav"), dtype="float64", always_2d=True)
    x = pcm.mean(axis=1)
    lim = pocketpcm.Limiter(sr)
    lim.trace = []
    y = pocketpcm.render(x.tolist(), sr, gain_db, lim, shelf=shelf)
    g = pocketpcm.gain_f32(gain_db)
    if shelf:   # the voice's EQ runs before the limiter (#237)
        x = np.asarray(pocketpcm.Biquad.high_shelf(sr, shelf).process(x.tolist()))
    peak_in = L.true_peak(x, sr) * g   # the true peak the limiter has to bring down
    cut = max(0.0, 20 * math.log10(peak_in / pocketpcm.CEILING)) if peak_in > 0 else 0.0
    m = L.measure_pcm(np.asarray(y), sr)
    unlimited = L.measure_pcm(x * g, sr)["lufs"]
    return key, m, round(cut, 2), reduction(lim.trace, unlimited, m["lufs"])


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
                    "max_peak_cut": max(r["peak_cut"] for r in rs),
                    "reduction": {k: {"median": round(statistics.median(r["reduction"][k] for r in rs), 2),
                                      "max": max(r["reduction"][k] for r in rs)} for k in REDUCTION_KEYS}}
    return out


REDUCTION_KEYS = ("pct_01db", "pct_1db", "pct_3db", "pct_6db", "max_db", "mean_db", "lu_cut")


def worst_take(reds):
    """A pair's reduction: per number, its worst take."""
    return {k: max((r[k] for r in reds if r[k] is not None), default=None) for k in REDUCTION_KEYS}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--results", required=True)
    ap.add_argument("--loudness", required=True)
    ap.add_argument("--cache", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--solved", required=True, help="gains.py solve's output: the gains to measure")
    ap.add_argument("--all", action="store_true", help="every pair, not just the ones the app offers")
    ap.add_argument("--workers", type=int, default=4)
    ap.add_argument("--voices", help="only these voices (comma-separated), e.g. after one voice's change")
    a = ap.parse_args()
    results = json.loads(Path(a.results).read_text())
    loud = json.loads(Path(a.loudness).read_text())["voices"]
    solved = json.loads(Path(a.solved).read_text())
    if solved["loudness_sha256"] != gains.file_sha256(a.loudness):
        raise SystemExit("limited.py: solved.json was solved from another loudness.json")
    pairs, jobs = [], []
    for p in results["pairs"]:
        m = loud.get(p["voice"], {}).get(p["engine"])
        # The pairs gains.build_table gives a gain (the rest play at 0 dB in the app).
        if not gains.whole(m):
            continue
        if not (p.get("offered") or a.all):
            continue
        if a.voices and p["voice"] not in a.voices.split(","):
            continue
        g = solved["pairs"][p["voice"]][p["engine"]]["gain_db"]
        pairs.append((p, g))
        jobs += [(k, g, m.get("eq")) for k in p["keys"]]
    with Pool(a.workers, initializer=init, initargs=(a.cache,)) as pool:
        got = {k: (ms, cut, red) for k, ms, cut, red in pool.imap_unordered(take, jobs, chunksize=4)}
    rows = []
    for p, g in pairs:
        takes = [got[k] for k in p["keys"]]
        pl = L.pair_loudness([t[0] for t in takes])
        rows.append({"voice": p["voice"], "engine": p["engine"], "offered": bool(p.get("offered")), "gain_db": g,
                     "eq": loud[p["voice"]][p["engine"]].get("eq"),
                     "lufs": pl["lufs"], "true_peak": pl["true_peak"], "peak_cut": max(t[1] for t in takes),
                     "reduction": worst_take([t[2] for t in takes])})
    doc = {"_generated": "by scripts/voice-roster/limited.py (#233)", "target_lufs": solved["target_lufs"],
           "limiter": {"ceiling_dbfs": pocketpcm.CEILING_DBFS, "lookahead_ms": pocketpcm.LOOKAHEAD_MS,
                       "release_ms": pocketpcm.RELEASE_MS},
           "engines": summarise(rows), "pairs": rows}
    Path(a.out).write_text(json.dumps(doc, indent=1))
    print(f"{len(rows)} pairs, {len(jobs)} takes -> {a.out}")
    for eng, s in doc["engines"].items():
        print(f"  {eng:9s} median {s['median_lufs']:6.2f}  range {s['range']:4.1f} LU (p10-p90 {s['p10_p90']:.1f})"
              f"  max TP {s['max_true_peak']:5.2f}  over -1 dBTP: {s['over_ceiling']}"
              f"  peak cut median {s['median_peak_cut']:.1f} max {s['max_peak_cut']:.1f} dB")
        r = s["reduction"]
        print(f"  {'':9s} limiting > 0.1 dB: {r['pct_01db']['median']:.1f}% of samples (worst {r['pct_01db']['max']:.1f}),"
              f" >3 dB {r['pct_3db']['median']:.2f}% (worst {r['pct_3db']['max']:.2f}),"
              f" >6 dB worst {r['pct_6db']['max']:.2f}%, loudness cut median {r['lu_cut']['median']:.2f} LU"
              f" (worst {r['lu_cut']['max']:.2f})")
    worst = sorted((r for r in rows if r["offered"] and r["reduction"]["lu_cut"] is not None),
                   key=lambda r: -r["reduction"]["lu_cut"])[:10]
    print("hardest-limited offered pairs (loudness cut, % of samples > 3 dB, deepest):")
    for r in worst:
        red = r["reduction"]
        print(f"  {r['voice']:14s} {r['engine']:9s} gain {r['gain_db']:5.1f}  cut {red['lu_cut']:.2f} LU"
              f"  >3 dB {red['pct_3db']:.2f}%  max {red['max_db']:.1f} dB")


if __name__ == "__main__":
    main()
