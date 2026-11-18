"""Loudness of the voice roster's renders (#225, for #228's loudness normalization).

measure(): one take's integrated loudness (ITU-R BS.1770-4 with gating, via pyloudnorm) in LUFS,
its true peak in dBTP (oversampled to at least 192 kHz, as BS.1770-4 Annex 2 advises for low rates)
and its sample peak in dBFS. score.py caches it per render as CACHE/scores/loudness/<key>.json.

summarise(): the per-engine spread across voices, from export.py's pairs (each pair's LUFS is the
median of its 3 takes, its true peak the highest). Pure stdlib, tested in test_loudness.py.
"""
import math
import statistics

TRUE_PEAK_RATE = 192_000
CEILING_DBTP = -1.0          # #228's no-clipping bar


def db(x):
    return round(20 * math.log10(x), 2) if x > 0 else None


def true_peak(pcm, sr):
    """Highest absolute value of the signal oversampled to >= 192 kHz (linear)."""
    import numpy as np
    from scipy.signal import resample_poly
    up = max(1, math.ceil(TRUE_PEAK_RATE / sr))
    x = resample_poly(np.asarray(pcm, np.float64), up, 1) if up > 1 else np.asarray(pcm, np.float64)
    return float(max(np.max(np.abs(x)), np.max(np.abs(pcm))))


def measure_pcm(pcm, sr):
    import numpy as np
    import pyloudnorm
    lufs = pyloudnorm.Meter(sr).integrated_loudness(np.asarray(pcm, np.float64))
    return {"lufs": round(float(lufs), 2) if math.isfinite(lufs) else None,   # None: all blocks gated (silence)
            "true_peak": db(true_peak(pcm, sr)), "sample_peak": db(float(np.max(np.abs(pcm)))), "sr": sr}


def measure(path):
    import soundfile as sf
    pcm, sr = sf.read(str(path), dtype="float32", always_2d=True)
    return measure_pcm(pcm.mean(axis=1), sr)


def pair_loudness(takes):
    """A pair's numbers from its takes' measurements: median LUFS of the measurable takes, highest true peak."""
    lufs = [t["lufs"] for t in takes if t and t.get("lufs") is not None]
    tps = [t["true_peak"] for t in takes if t and t.get("true_peak") is not None]
    return {"lufs": round(statistics.median(lufs), 2) if lufs else None,
            "true_peak": max(tps) if tps else None, "measured": len(lufs), "of": len(takes)}


def _pct(xs, q):
    """Linear-interpolated percentile of a sorted list."""
    k = (len(xs) - 1) * q
    lo, hi = math.floor(k), math.ceil(k)
    return xs[lo] + (xs[hi] - xs[lo]) * (k - lo)


def spread(rows):
    """Spread across voices of [(voice, lufs, true_peak)] rows with a LUFS value."""
    rows = sorted((r for r in rows if r[1] is not None), key=lambda r: r[1])
    if not rows:
        return None
    xs = [r[1] for r in rows]
    tp = max((r for r in rows if r[2] is not None), key=lambda r: r[2], default=None)
    return {"voices": len(rows), "median": round(statistics.median(xs), 2),
            "p10": round(_pct(xs, 0.1), 2), "p90": round(_pct(xs, 0.9), 2),
            "min": {"voice": rows[0][0], "lufs": xs[0]}, "max": {"voice": rows[-1][0], "lufs": xs[-1]},
            "range": round(xs[-1] - xs[0], 2),
            "max_true_peak": {"voice": tp[0], "dbtp": tp[2]} if tp else None,
            "over_ceiling": sum(1 for r in rows if r[2] is not None and r[2] > CEILING_DBTP)}


def summarise(pairs, engines):
    """loudness.json: per voice x engine, and per engine the spread across all voices and across those
    the app offers there today. pairs: export.py rows with 'voice', 'engine', 'offered', 'loudness'."""
    voices, per_engine = {}, {}
    for p in pairs:
        ld = p.get("loudness")
        if not ld:
            continue
        voices.setdefault(p["voice"], {})[p["engine"]] = {**ld, "offered": p.get("offered")}
    for e in engines:
        rows = [(p["voice"], p["loudness"]["lufs"], p["loudness"]["true_peak"], p.get("offered"))
                for p in pairs if p["engine"] == e and p.get("loudness")]
        per_engine[e] = {"all": spread([r[:3] for r in rows]), "offered": spread([r[:3] for r in rows if r[3]])}
    return {"engines": per_engine, "voices": voices}
