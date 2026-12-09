#!/usr/bin/env python3
"""#383 round 2: for each voice Max marked Problem in the final 2.0.0 pass, what changed since the take he rated,
and the options that need no fine-tune. Heavy-work box only; reads final200.py's plan and transcripts.

Per voice, everything as final200 renders it (release latents x v35 downloads, the clip's own words in the app's
chunks, seed 1, then the app's gain/EQ/limiter) except the one thing named:
  diagnosis (to listen, no pick)
    then      the take he rated in the native voices lab (the roster cache's render: the same engine, latent, seed
              and temperature, the lab's own text in one request), at the lab's level (-20 LUFS, plain gain)
    then-ft   Matsukaze only: the same words on the shipped Japanese fine-tune (his "great" was on the base engine)
    then-app  that take through the app's output stage (gain, EQ, limiter): what the level change alone does
    words     the clip's own words in one request, app stage (only where they differ from the lab's text)
  options (pick)
    t0.3 t0.5 t0.7 t1.0   temperature (the locked one = the current clone)
    seed2 seed3           the locked temperature, another random take (the app samples afresh every time)
    base-ja               Matsukaze: the base Japanese engine (2.0.0 ships one Japanese engine for all four)
    cut-t0.3 cut-t0.5     Greggy: his clip cut to start at "There", a latent made from it the shipped way
Each app-stage render also gets the limiter's work (limited.reduction) and a Whisper check of its words.

usage: final200_r2.py PLAN TRANSCRIPTS OUT --bundles DIR --latents latents.bin --cache ROSTER_CACHE --lab-text JSON
       --final200 DIR [--threads 8]
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import final200 as F  # noqa: E402

TEMPS = (0.3, 0.5, 0.7, 1.0)
FIRST = ["estelle", "chujus", "manahen", "yesid", "matsukaze", "midlands_bedfordshire_dialect", "rita"]
HELD = ["greggy", "ssa150803", "ronnie", "pim"]        # held out of 2.0.0 whatever round 2 shows (Max, 2026-12-09)
# The takes he rated (roster cache keys, seed 1, the lab's text in one request), by temperature. Found by text match
# in the cache; rendered 11-18 (0.3) and 11-21 (the level sweep), before his 11-21/22 ratings and 11-23 level picks.
THEN = {
    "chujus": {0.3: "2605a2b50e6fd8e3a1b6"}, "estelle": {0.3: "2f1dd3948b41ff0d8a7e"},
    "greggy": {0.5: "b1375102d3d79c7619a4"}, "manahen": {0.3: "ad9ec392ab786a8cd3a0"},
    "matsukaze": {0.3: "2c6bc3e2950ef4137fc9"}, "midlands_bedfordshire_dialect": {0.3: "2d4e101a59ebee6291fe"},
    "pim": {0.3: "385fed70d4abf52fe944"}, "rita": {0.3: "aef527b99031a1d020f7"},
    "ronnie": {0.3: "453d94eca0fa1b7b4a31"}, "ssa150803": {0.3: "d0c09579505d8637bb90"},
    "yesid": {0.5: "0ac5a1424624a643add5"},
}
MATSUKAZE_FT = "c3ce282e549f8bd5c719"   # the same words at 0.3 on the fine-tune (the 11-23 re-render)
GREGGY_CUT_S = 0.80                      # in the 0.46-1.04 s silence before "There" (Whisper + energy, 2026-12-09)
LAB_LUFS = -20.0


def app_stage(raw, sr, gain_db, shelf):
    """The app's output stage with the limiter's work measured (as limited.py measures it)."""
    import loudness
    import limited
    import pocketpcm
    lim = pocketpcm.Limiter(sr)
    lim.trace = []
    y = np.asarray(pocketpcm.render(raw.tolist(), sr, gain_db, lim, shelf=shelf), np.float32)
    x = np.asarray(raw, np.float64) * pocketpcm.gain_f32(gain_db)
    if shelf:
        x = np.asarray(pocketpcm.Biquad.high_shelf(sr, shelf).process(x.tolist()))
    m, unlimited = loudness.measure_pcm(y, sr), loudness.measure_pcm(x, sr)["lufs"]
    red = limited.reduction(lim.trace, unlimited, m["lufs"])
    return y, {"lufs": round(m["lufs"], 2), "true_peak": round(m["true_peak"], 2),
               **{k: red[k] for k in ("pct_1db", "pct_3db", "max_db", "lu_cut")}}


def lab_level(raw, sr):
    """The native voices lab's level: plain gain to -20 LUFS, the limiter only where a peak would pass its ceiling."""
    import loudness
    import pocketpcm
    m = loudness.measure_pcm(raw, sr)
    g = LAB_LUFS - m["lufs"]
    if m["true_peak"] + g > pocketpcm.CEILING_DBFS:
        return np.asarray(pocketpcm.render(raw.tolist(), sr, g), np.float32), {"lufs": LAB_LUFS, "limited": True}
    return (raw * 10 ** (g / 20)).astype(np.float32), {"lufs": LAB_LUFS, "limited": False}


def main():
    import soundfile as sf
    import render as R
    import score
    import metrics
    ap = argparse.ArgumentParser()
    for a in ("plan", "transcripts", "out"):
        ap.add_argument(a)
    for a in ("--bundles", "--latents", "--cache", "--lab-text", "--final200"):
        ap.add_argument(a, required=True)
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--extra", action="store_true", help="round 2b only (see extra())")
    a = ap.parse_args()
    if a.extra:
        return extra(a)
    plan = {v["row"]: v for v in json.loads(Path(a.plan).read_text())["voices"]}
    texts = json.loads(Path(a.transcripts).read_text())
    lab_text = json.loads(Path(a.lab_text).read_text())
    out, bundles, cache = Path(a.out), Path(a.bundles), Path(a.cache)
    out.mkdir(parents=True, exist_ok=True)
    voices = R.Voices(a.latents, bundles / "encoder")
    whisper = score.Whisper(a.threads)
    engines = {}

    def engine(edir, lang):
        if edir not in engines:
            engines.clear()                       # one engine in memory at a time
            engines[edir] = R.Engine(bundles / edir, lang, a.threads)
        return engines[edir]

    def asr(y, lang, text):
        segs, _ = whisper.m.transcribe(_to16k(y),
                                       language=lang, beam_size=5, condition_on_previous_text=False, vad_filter=False)
        heard = " ".join(s.text.strip() for s in segs).strip()
        m = "cer" if lang == "ja" else "wer"
        return {"heard": heard, m: round((metrics.cer if m == "cer" else metrics.wer)(text, heard, lang), 3)}

    def save(stem, y, sr=R.SR):
        sf.write(str(out / "wav.tmp.wav"), y, sr, subtype="PCM_16")
        F.opus(out / "wav.tmp.wav", out / f"{stem}.opus")
        return f"{stem}.opus"

    def chunked(eng, latent, text, lang, temp, seed):
        prompt, pieces, eos = eng.prompt(latent), [], True
        for c in F.chunks(text, lang):
            pcm, meta = eng.render(prompt, F.model_text(c, lang), seed, temp)
            pieces.append(pcm)
            eos = eos and meta["stopped_on_eos"]
        return np.concatenate(pieces), eos

    results = {}
    for k in FIRST + HELD:
        v = plan[k]
        lang, locked, gain, shelf = v["lang"], v["temperature"], v["gain_db"], v["eq"]
        text = v["text"] or texts[k]["text"]
        latent = voices.apk({"latent": v["latent"]})
        r = {"held": k in HELD, "locked": locked, "text": text, "diagnosis": [], "options": []}
        # -- diagnosis
        tt, tkey = next(iter(THEN[k].items()))
        meta = json.loads((cache / "renders" / f"{tkey}.json").read_text())
        raw, sr = sf.read(str(cache / "renders" / f"{tkey}.wav"), dtype="float32")
        assert meta["voice"] == k and meta["seed"] == 1 and meta["temperature"] == tt, meta
        y, lv = lab_level(raw, sr)
        r["diagnosis"].append({"id": "then", "file": save(f"{k}.then", y, sr), "temperature": tt, "text": meta["text"],
                               **lv})
        then_raw = raw
        if k == "matsukaze":
            raw_ft, _ = sf.read(str(cache / "renders" / f"{MATSUKAZE_FT}.wav"), dtype="float32")
            y, lv = lab_level(raw_ft, sr)
            r["diagnosis"].append({"id": "then-ft", "file": save(f"{k}.then-ft", y, sr), "temperature": tt, **lv})
            then_raw = raw_ft
        y, st = app_stage(then_raw, sr, gain, shelf)
        r["diagnosis"].append({"id": "then-app", "file": save(f"{k}.then-app", y, sr), "temperature": tt, **st})
        eng = engine(v["engine_dir"], lang)
        # the port reproduces the cached take sample for sample (same engine, latent, text, seed, temperature)
        if k != "matsukaze":
            rep, _ = eng.render(eng.prompt(latent), meta["text"], 1, tt)
            r["reproduces_then"] = bool(len(rep) == len(raw) and np.max(np.abs(rep - raw)) < 1e-4)
        if " ".join(F.model_text(text, lang).split()) != " ".join(meta["text"].split()):
            pcm, m1 = eng.render(eng.prompt(latent), F.model_text(text, lang), 1, locked)
            y, st = app_stage(pcm, R.SR, gain, shelf)
            r["diagnosis"].append({"id": "words", "file": save(f"{k}.words", y), "temperature": locked,
                                   "stopped_on_eos": m1["stopped_on_eos"], **st})
        # -- options
        jobs = [(f"t{t}", t, 1) for t in TEMPS] + [("seed2", locked, 2), ("seed3", locked, 3)]
        for oid, t, seed in jobs:
            pcm, eos = chunked(eng, latent, text, lang, t, seed)
            y, st = app_stage(pcm, R.SR, gain, shelf)
            o = {"id": oid, "temperature": t, "seed": seed, "current": oid == f"t{locked}",
                 "file": save(f"{k}.{oid}", y), "stopped_on_eos": eos, "seconds": round(len(y) / R.SR, 2), **st,
                 "asr": asr(y, lang, text)}
            if o["current"]:   # must be final200's clone, sample for sample
                cur, _ = sf.read(str(Path(a.final200) / "wav" / f"{k}.clone.wav"), dtype="float32")
                o["equals_final200"] = bool(len(cur) == len(y) and np.max(np.abs(cur - y)) < 2 / 32768)
            r["options"].append(o)
        if k == "matsukaze":
            base = engine("pocket-tts-ja-base", lang)
            pcm, eos = chunked(base, latent, text, lang, locked, 1)
            y, st = app_stage(pcm, R.SR, gain, shelf)
            r["options"].append({"id": "base-ja", "temperature": locked, "seed": 1, "file": save(f"{k}.base-ja", y),
                                 "stopped_on_eos": eos, "seconds": round(len(y) / R.SR, 2), **st,
                                 "asr": asr(y, lang, text)})
        if k == "greggy":
            clip, csr = sf.read(str(F.local(v["clip"]["path"])), dtype="float32")
            cut = clip[int(GREGGY_CUT_S * csr):].copy()
            fade = int(0.01 * csr)
            cut[:fade] *= np.linspace(0, 1, fade, dtype=np.float32)
            cpath = out / "greggy-cut.wav"
            sf.write(str(cpath), cut, csr, subtype="PCM_16")
            csha = hashlib.sha256(cpath.read_bytes()).hexdigest()
            clat = voices.encode({"key": "greggy-cut", "clip": {"path": str(cpath), "sha256": csha}})
            ctext = text.split(".", 1)[1].strip() if text.lower().startswith("cloning.") else text
            r["cut"] = {"sha256": csha, "seconds": round(len(cut) / csr, 2), "from_s": GREGGY_CUT_S, "text": ctext,
                        "original": save("greggy.cut-original", lab_level(cut.astype(np.float64), csr)[0], csr)}
            for t in (0.3, 0.5):
                pcm, eos = chunked(eng, clat, ctext, lang, t, 1)
                y, st = app_stage(pcm, R.SR, gain, shelf)
                r["options"].append({"id": f"cut-t{t}", "temperature": t, "seed": 1, "file": save(f"greggy.cut-t{t}", y),
                                     "stopped_on_eos": eos, "seconds": round(len(y) / R.SR, 2), **st,
                                     "asr": asr(y, lang, ctext)})
        results[k] = r
        print(k, "reproduces_then", r.get("reproduces_then"), "| current==final200",
              [o.get("equals_final200") for o in r["options"] if o.get("current")],
              "| limiter (then-app, current):", r["diagnosis"][-1 if r["diagnosis"][-1]["id"] == "then-app" else -2].get("lu_cut"),
              [o["lu_cut"] for o in r["options"] if o.get("current")], flush=True)
    (out / "wav.tmp.wav").unlink(missing_ok=True)
    (out / "results.json").write_text(json.dumps(results, ensure_ascii=False, indent=1))


GENTLE_MAX_CUT = 0.5   # LU the limiter may take off in the "gentler level" option
GENTLE_FROM = 1.0      # offered where the current clone's limiter takes off more than this


def gentle_gain(raw, sr, gain_db, shelf):
    """The highest gain (0.1 dB steps below the app's) at which the limiter takes off at most GENTLE_MAX_CUT LU."""
    lo, hi = gain_db - 15.0, gain_db           # cut(lo) is ~0; bisect on the limiter's loudness cut
    for _ in range(8):
        mid = round((lo + hi) / 2, 1)
        if app_stage(raw, sr, mid, shelf)[1]["lu_cut"] <= GENTLE_MAX_CUT:
            lo = mid
        else:
            hi = mid
    return lo


def extra(a):
    """Round 2b: the earlier take through the app's stage matched to the lab's loudness (so only the limiting differs),
    and the current clone at a gentler level where the limiter works hard. Adds to OUT/results.json."""
    import soundfile as sf
    import loudness
    import render as R
    plan = {v["row"]: v for v in json.loads(Path(a.plan).read_text())["voices"]}
    texts = json.loads(Path(a.transcripts).read_text())
    out, bundles, cache = Path(a.out), Path(a.bundles), Path(a.cache)
    res = json.loads((out / "results.json").read_text())
    voices = R.Voices(a.latents, bundles / "encoder")
    eng, edir = None, None
    for k, r in res.items():
        v = plan[k]
        lang, locked, gain, shelf = v["lang"], v["temperature"], v["gain_db"], v["eq"]
        tkey = MATSUKAZE_FT if k == "matsukaze" else next(iter(THEN[k].values()))
        raw, sr = sf.read(str(cache / "renders" / f"{tkey}.wav"), dtype="float32")
        y, st = app_stage(raw, sr, gain, shelf)
        y = (y * 10 ** ((LAB_LUFS - loudness.measure_pcm(y, sr)["lufs"]) / 20)).astype(np.float32)
        sf.write(str(out / "wav.tmp.wav"), y, sr, subtype="PCM_16")
        F.opus(out / "wav.tmp.wav", out / f"{k}.then-app20.opus")
        r["diagnosis"] = [d for d in r["diagnosis"] if d["id"] != "then-app20"]
        r["diagnosis"].insert(next(i for i, d in enumerate(r["diagnosis"]) if d["id"] == "then-app") + 1,
                              {"id": "then-app20", "file": f"{k}.then-app20.opus", "lufs": LAB_LUFS,
                               **{x: st[x] for x in ("pct_1db", "pct_3db", "max_db", "lu_cut")}})
        cur = next(o for o in r["options"] if o.get("current"))
        r["options"] = [o for o in r["options"] if o["id"] != "gentle"]
        if cur["lu_cut"] <= GENTLE_FROM:
            continue
        if edir != v["engine_dir"]:
            eng, edir = R.Engine(bundles / v["engine_dir"], lang, a.threads), v["engine_dir"]
        latent = voices.apk({"latent": v["latent"]})
        prompt, pieces = eng.prompt(latent), []
        for c in F.chunks(v["text"] or texts[k]["text"], lang):
            pieces.append(eng.render(prompt, F.model_text(c, lang), 1, locked)[0])
        pcm = np.concatenate(pieces)
        g = gentle_gain(pcm, R.SR, gain, shelf)
        y, st = app_stage(pcm, R.SR, g, shelf)
        sf.write(str(out / "wav.tmp.wav"), y, R.SR, subtype="PCM_16")
        F.opus(out / "wav.tmp.wav", out / f"{k}.gentle.opus")
        r["options"].insert(r["options"].index(cur) + 1, {
            "id": "gentle", "temperature": locked, "seed": 1, "file": f"{k}.gentle.opus", "gain_db": g,
            "app_gain_db": gain, "stopped_on_eos": cur["stopped_on_eos"], "seconds": cur["seconds"], **st})
        print(k, "gentle gain", g, "vs", gain, "->", st, flush=True)
    (out / "wav.tmp.wav").unlink(missing_ok=True)
    (out / "results.json").write_text(json.dumps(res, ensure_ascii=False, indent=1))


def _to16k(y):
    from scipy.signal import resample_poly
    return resample_poly(np.asarray(y, np.float32), 2, 3).astype(np.float32)   # 24 kHz -> 16 kHz


if __name__ == "__main__":
    main()
