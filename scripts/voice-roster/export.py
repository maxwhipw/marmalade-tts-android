#!/usr/bin/env python3
"""Collect the voice roster's cached renders and scores into results.json, and encode the lab audio (#225).

Runs where the cache is (the heavy-work box); light apart from the Opus encoding. For every pair
(voice x engine) of plan.json:
  - each take's transcript and its error against the sentence (WER; Kana-CER for Japanese; Hindi
    also CER), the best of the sentence's references;
  - speaker similarity of each take to the voice's original clip (ECAPA and WavLM, cosine), the
    same against the other voices' clips of the same gender (the impostors), averaged over the
    three takes: the margin over the nearest impostor and the own clip's rank among them;
  - the baseline: the same voice on its own language's engine (or, for a voice whose language has
    no engine, its best engine), and the gap from it;
  - end-of-speech flags: no EOS (ran to the frame budget), near silent, far longer or shorter
    than the sentence's median on that engine;
  - loudness: each take's integrated LUFS and true peak; the pair's median LUFS and highest true peak. A pair with a
    voice EQ (the plan's voice_eq, pocketpcm.VOICE_EQ, #237) is measured through it, as the app plays it.
Writes OUT/results.json, OUT/loudness.json (per voice x engine, and the spread across voices per
engine; loudness.py) and OUT/audio/<key>.opus (renders) and OUT/audio/ref-<sha>.opus (original
clips), encoded once into CACHE/opus/ and copied from there.

usage: export.py PLAN CACHE OUT [--no-audio]
needs: numpy; ffmpeg with libopus for the audio
"""
import argparse
import json
import shutil
import statistics
import subprocess
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import loudness  # noqa: E402
import pocketpcm  # noqa: E402
import metrics  # noqa: E402
from render import local_path  # noqa: E402

SPEAKER_MODELS = ("ecapa", "wavlm")
NEAR_SILENT_DBFS = -30.0
OPUS_KBPS = 32


def load_score(root, model, key):
    p = root / "scores" / model / f"{key}.json"
    return json.loads(p.read_text()) if p.is_file() else None


def encode_opus(src, dst, kbps=OPUS_KBPS):
    if dst.is_file():
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_name(dst.name + ".part.opus")
    subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(src), "-ac", "1",
                    "-c:a", "libopus", "-b:a", f"{kbps}k", str(tmp)], check=True)
    tmp.replace(dst)


def shelved_loudness(wav, shelf):
    """A render's loudness through the voice's high shelf (pocketpcm's port of the app's PocketBiquad)."""
    import soundfile as sf
    pcm, sr = sf.read(str(wav), dtype="float64", always_2d=True)
    return loudness.measure_pcm(np.asarray(pocketpcm.Biquad.high_shelf(sr, shelf).process(pcm.mean(axis=1).tolist())), sr)


def same_gender(v, others):
    g = v.get("gender")
    pool = [o for o in others if o["key"] != v["key"] and o.get("clip")]
    if g in ("female", "male"):
        pool = [o for o in pool if o.get("gender") == g]
    return pool


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("plan")
    ap.add_argument("cache")
    ap.add_argument("out")
    ap.add_argument("--no-audio", action="store_true")
    a = ap.parse_args()
    plan = json.loads(Path(a.plan).read_text())
    root, out = Path(a.cache), Path(a.out)
    engines = {e["id"]: e for e in plan["engines"]}
    voices = {v["key"]: v for v in plan["voices"]}
    sentences = {(lang, s["id"]): s for lang, ss in plan["sentences"].items() for s in ss}

    # Embeddings of every original clip, per model.
    ref_emb = {m: {} for m in SPEAKER_MODELS}
    for v in voices.values():
        if v.get("clip"):
            for m in SPEAKER_MODELS:
                s = load_score(root, m, cache.ref_key(v["clip"]["sha256"]))
                if s:
                    ref_emb[m][v["key"]] = np.asarray(s["embedding"], np.float32)

    # Per take.
    takes, models_used = {}, set()
    for j in plan["jobs"]:
        meta_p = root / "renders" / f"{j['key']}.json"
        if not meta_p.is_file():
            continue
        meta = json.loads(meta_p.read_text())
        lang = engines[j["engine"]]["lang"]
        t = {k: meta[k] for k in ("seconds", "frames", "budget", "eos_frame", "stopped_on_eos", "rejected_crossings",
                                  "peak_dbfs", "rtf", "voice_source", "temperature")}
        asr = {"ja": "kana", "hi": "nemotron"}.get(lang, "whisper")
        s = load_score(root, asr, j["key"])
        if s:
            models_used.add(asr)
            err, metric, best, c = metrics.text_error(sentences[(lang, j["sentence"])], s["text"], lang)
            t.update(asr=s["text"], asr_model=asr, err=round(err, 4), metric=metric, ref=best, cer=round(c, 4))
        ld = load_score(root, "loudness", j["key"])
        if ld:
            models_used.add("loudness")
            shelf = plan.get("voice_eq", {}).get(j["engine"], {}).get(j["voice"])
            if shelf:
                # The app plays this voice through its high shelf (#237): measure it that way, so the gain table
                # (gains.py) holds it at the target with the shelf on.
                ld = shelved_loudness(root / "renders" / f"{j['key']}.wav", shelf)
            t.update(lufs=ld["lufs"], true_peak=ld["true_peak"], eq=shelf)
        for m in SPEAKER_MODELS:
            e = load_score(root, m, j["key"])
            if e:
                models_used.add(m)
                t[f"emb_{m}"] = np.asarray(e["embedding"], np.float32)
        takes[j["key"]] = t

    # Median take length per engine x sentence, for the long/short flags.
    lengths = {}
    for j in plan["jobs"]:
        if j["key"] in takes:
            lengths.setdefault((j["engine"], j["sentence"]), []).append(takes[j["key"]]["seconds"])
    median = {k: statistics.median(v) for k, v in lengths.items()}

    # Per pair.
    pairs = {}
    for j in plan["jobs"]:
        pairs.setdefault((j["voice"], j["engine"]), []).append(j)
    rows = []
    for (vk, eid), jobs in pairs.items():
        v = voices[vk]
        tk = [(j, takes[j["key"]]) for j in jobs if j["key"] in takes]
        flags = set()
        for j, t in tk:
            f = []
            if not t["stopped_on_eos"]:
                f.append("no-eos")
            if t["peak_dbfs"] < NEAR_SILENT_DBFS:
                f.append("near-silent")
            f += metrics.length_flags(t["seconds"], median.get((eid, j["sentence"])))
            t["flags"] = f
            flags.update(f)
        row = {"voice": vk, "engine": eid, "keys": [j["key"] for j in jobs], "done": len(tk), "of": len(jobs),
               "offered": v.get("offered", {}).get(eid), "flags": sorted(flags)}
        errs = [t["err"] for _, t in tk if "err" in t]
        if errs and len(errs) == len(tk):
            row["err"] = round(float(np.mean(errs)), 4)
            row["cer"] = round(float(np.mean([t["cer"] for _, t in tk])), 4)
            row["metric"] = tk[0][1]["metric"]
        row["rtf"] = round(float(np.mean([t["rtf"] for _, t in tk])), 3) if tk else None
        if tk and all("lufs" in t for _, t in tk):
            row["loudness"] = loudness.pair_loudness([t for _, t in tk])
            if tk[0][1].get("eq"):
                row["loudness"]["eq"] = tk[0][1]["eq"]
            temps = {t["temperature"] for _, t in tk}
            if len(temps) == 1:   # what gains.py checks against the app's lock (#284)
                row["loudness"]["temperature"] = temps.pop()
        imps = same_gender(v, voices.values())
        for m in SPEAKER_MODELS:
            own = ref_emb[m].get(vk)
            embs = [t.get(f"emb_{m}") for _, t in tk]
            if own is None or not embs or any(e is None for e in embs):
                continue
            E = np.stack(embs)
            imp = [ref_emb[m][o["key"]] for o in imps if o["key"] in ref_emb[m]]
            idn = metrics.identity(E @ own, (E @ np.stack(imp).T) if imp else None)
            row[m] = {k: (round(x, 4) if isinstance(x, float) else x) for k, x in idn.items()}
        rows.append(row)

    # Baselines: the voice on its own language's engine, else its best engine (by ECAPA similarity).
    by = {(r["voice"], r["engine"]): r for r in rows}
    for r in rows:
        v = voices[r["voice"]]
        home = v.get("language") if v.get("language") in engines else None
        for m in SPEAKER_MODELS:
            if m not in r:
                continue
            if home and m in by.get((r["voice"], home), {}):
                base, kind = by[(r["voice"], home)][m]["sim"], "own-language"
            else:
                cands = [by[(r["voice"], e)][m]["sim"] for e in engines if m in by.get((r["voice"], e), {})]
                base, kind = (max(cands), "best-engine") if cands else (None, None)
            r[m]["baseline"] = base
            r[m]["baseline_kind"] = kind
            r[m]["gap"] = round(r[m]["sim"] - base, 4) if base is not None else None

    # Takes for the page: no embeddings.
    take_rows = {k: {kk: vv for kk, vv in t.items() if not kk.startswith("emb_")} for k, t in takes.items()}
    route = root / "route-check.json"
    res = {
        "_generated": "by scripts/voice-roster/export.py",
        "plan": {k: plan[k] for k in ("repo_commit", "library_commit", "app_library_commit", "temperature", "seed",
                                      "renderer", "encoder", "latents")},
        "engines": plan["engines"], "voices": plan["voices"], "sentences": plan["sentences"],
        "models": sorted(models_used), "route_check": json.loads(route.read_text()) if route.is_file() else None,
        "takes": take_rows, "pairs": rows,
    }
    cache.write_atomic(out / "results.json", json.dumps(res, ensure_ascii=False, separators=(",", ":")))
    print(f"{len(take_rows)} takes, {len(rows)} pairs -> {out / 'results.json'}")
    if "loudness" in models_used:
        ld = {"_generated": "by scripts/voice-roster/export.py (#225), for #228",
              "_note": ("Integrated loudness (ITU-R BS.1770-4, gated; pyloudnorm) in LUFS and true peak in dBTP "
                        "(oversampled to >= 192 kHz) of the desktop renders, before the app's output gain (#228; "
                        "gains.py derives it from these numbers) and its watermark. Per "
                        "voice x engine: lufs = median of its 3 sentences, true_peak = the highest. Per engine: "
                        "the spread across voices, all of them and those the app offers there today; temperature is "
                        "a voice's without a lock, each pair's own is its `temperature` (the voice's lock, #284); "
                        f"over_ceiling counts voices whose true peak is above {loudness.CEILING_DBTP} dBTP."),
              "temperature": plan["temperature"], "seed": plan["seed"], "renderer": plan["renderer"],
              "repo_commit": plan["repo_commit"], **loudness.summarise(rows, list(engines))}
        cache.write_atomic(out / "loudness.json", json.dumps(ld, ensure_ascii=False, indent=1))
        print(f"loudness of {len(ld['voices'])} voices -> {out / 'loudness.json'}")
    if a.no_audio:
        return
    n = 0
    for k in takes:
        src = root / "opus" / f"{k}.opus"
        encode_opus(root / "renders" / f"{k}.wav", src)
        dst = out / "audio" / f"{k}.opus"
        if not dst.is_file():
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            n += 1
    for v in voices.values():
        if v.get("clip"):
            rk = cache.ref_key(v["clip"]["sha256"])
            src = root / "opus" / f"{rk}.opus"
            encode_opus(local_path(v["clip"]["path"]), src)
            dst = out / "audio" / f"{rk}.opus"
            if not dst.is_file():
                shutil.copy2(src, dst)
                n += 1
    print(f"{n} new audio files in {out / 'audio'}")


if __name__ == "__main__":
    main()
