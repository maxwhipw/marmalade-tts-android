#!/usr/bin/env python3
"""Same-words clones (#231), heavy-work box side: transcribe, render, score, export.

Reads same_words.py's plan. Every step is cached in the roster's shared cache (keep it):
  transcribe  each original's words (unless the dataset gave them): Whisper large-v3, plus Kana
              Whisper's reading for Japanese -> CACHE/scores/<model>/ref-<sha>.json, with
              faster-whisper's mean log-prob and no-speech probability (the unintelligible bar).
              Writes OUT/transcripts.json to hand-check before rendering.
  render      the clone reading those words, through render.py's PocketEngine port at the plan's
              temperature (0.3) and seed, on the voice's lab engine -> CACHE/renders/<key>.wav+json
              (cache.render_key: same voice, engine, text, seed, temperature = same file).
  score       the clone's ASR (same models), ECAPA embeddings of the clone, the original and, when
              the original is held out, the reference clip -> CACHE/scores/...
  transcripts OUT/transcripts.json from the cache (one process, after the transcribe shards).
  export      OUT/same-words.json (the lab's format) and OUT/same-words/<voice>.{original,clone}.opus.

usage: same_words_remote.py PLAN CACHE OUT --steps transcribe,transcripts,render,score,export
       [--bundles DIR --latents latents.bin] [--threads 6] [--shard i/n]
needs: the roster's venv (requirements.lock); ffmpeg with libopus for export
"""
import argparse
import hashlib
import json
import statistics
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import metrics  # noqa: E402
import same_words as SW  # noqa: E402

TRIM_DB = -40.0      # speech edges: 20 ms frames within 40 dB of the loudest frame


def local(path):
    return Path(path.split(":", 1)[1] if ":" in path else path).expanduser()


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def original_key(e, check=True):
    """The original's cache name (ref-<sha>), checking its file against the plan's sha256."""
    o = e["original"]
    got = sha256(local(o["path"]))
    if check and o.get("sha256") and got != o["sha256"]:
        raise SystemExit(f"{e['key']}: {o['path']} sha256 {got} != {o['sha256']}")
    o["sha256"] = got
    return cache.ref_key(got)


def load(root, model, key):
    p = Path(root) / "scores" / model / f"{key}.json"
    return json.loads(p.read_text()) if p.is_file() else None


def save(root, model, key, obj):
    cache.write_atomic(Path(root) / "scores" / model / f"{key}.json", json.dumps(obj, ensure_ascii=False))


def speech_seconds(pcm, sr, floor_db=TRIM_DB):
    """Seconds from the first to the last 20 ms frame within floor_db of the loudest frame."""
    n = max(1, sr // 50)
    frames = len(pcm) // n
    if frames == 0:
        return len(pcm) / sr
    rms = np.sqrt(np.mean(pcm[: frames * n].reshape(frames, n).astype(np.float64) ** 2, axis=1)) + 1e-12
    on = np.nonzero(20 * np.log10(rms / rms.max()) > floor_db)[0]
    return float((on[-1] - on[0] + 1) * n / sr)


def text_error(lang, text, reading, hyp):
    """(error, metric) of a transcript against what was read: Kana-CER on the reading for Japanese, else WER."""
    if lang == "ja":
        return (metrics.kana_cer(reading, hyp), "kana-cer") if reading else (None, None)
    return metrics.wer(text, hyp, lang), "wer"


# -- models ------------------------------------------------------------------------------------------

class Asr:
    """Whisper large-v3 with faster-whisper's confidence, Kana Whisper and Nemotron as score.py runs them."""

    def __init__(self, threads):
        self.threads, self.m = threads, {}

    def get(self, name):
        import score
        if name not in self.m:
            self.m[name] = {"whisper": score.Whisper, "kana": score.Kana, "nemotron": score.Nemotron}[name](self.threads)
        return self.m[name]

    def __call__(self, name, path, lang):
        import score
        pcm = score.load16k(path)
        m = self.get(name)
        if name != "whisper":
            return {"text": m(pcm, lang), "lang": lang}
        segs, _ = m.m.transcribe(pcm, language=lang, beam_size=5, condition_on_previous_text=False, vad_filter=False)
        segs = list(segs)
        words = sum(max(1, len(s.text.split())) for s in segs) or 1
        lp = sum(s.avg_logprob * max(1, len(s.text.split())) for s in segs) / words if segs else None
        return {"text": " ".join(s.text.strip() for s in segs).strip(), "lang": lang,
                "avg_logprob": None if lp is None else round(lp, 3),
                "no_speech_prob": round(max((s.no_speech_prob for s in segs), default=1.0), 3)}


def asr_cached(root, asr, name, key, path, lang):
    r = load(root, name, key)
    if r is None or (name == "whisper" and "avg_logprob" not in r):
        r = asr(name, path, lang)
        save(root, name, key, r)
    return r


# -- steps -------------------------------------------------------------------------------------------

def mine(entries, shard):
    i, n = shard
    return [e for k, e in enumerate(entries) if k % n == i]


def live(plan):
    return [e for e in plan["voices"] if not e["skipped"] and e["original"]]


def transcripts(plan, root):
    """{voice: {"okey", "text", "text_source", "reading", "skip", "asr"}} from what is cached."""
    out = {}
    for e in plan["voices"]:
        if e["skipped"] or not e["original"]:
            out[e["key"]] = {"skip": e["skipped"] or "no original"}
            continue
        okey = original_key(e)
        asr = {m: load(root, m, okey) for m in ("whisper", "kana", "nemotron")}
        asr = {m: r for m, r in asr.items() if r}
        text, source, reading, skip = SW.resolve_text(e, asr)
        out[e["key"]] = {"okey": okey, "text": text, "text_source": source, "reading": reading, "skip": skip,
                         "asr": asr, "warnings": SW.warnings_for(text) if text else [],
                         "model_text": SW.model_text(text, e["engine"]) if text else None}
    return out


def step_transcribe(plan, root, out, threads, shard):
    asr = Asr(threads)
    todo = mine(live(plan), shard)
    print(f"transcribe: {len(todo)} originals", flush=True)
    for e in todo:
        o, okey = e["original"], original_key(e)
        models = SW.asr_models(e["lang"])
        if o.get("text") and not (e["lang"] == "ja" and not o.get("reading")):
            models = [m for m in models if m == "kana"] if e["lang"] == "ja" else []
        for m in models:
            r = asr_cached(root, asr, m, okey, local(o["path"]), e["lang"])
            print("transcribe", e["key"], m, repr(r["text"][:70]), flush=True)


def step_transcripts(plan, root, out):
    """OUT/transcripts.json: every original's words, source and ASR confidence, to hand-check."""
    cache.write_atomic(Path(out) / "transcripts.json", json.dumps(transcripts(plan, root), ensure_ascii=False, indent=1))


def render_key(plan, e, text):
    ident = cache.voice_identity(e["voice"], plan["encoder"]["sha256"])
    eng = {x["id"]: x for x in plan["engines"]}[e["engine"]]
    return cache.render_key(ident, eng["sha256"], SW.model_text(text, e["engine"]), plan["seed"], plan["temperature"])


def step_render(plan, root, bundles, latents_bin, threads, shard):
    import render
    tr = transcripts(plan, root)
    engines = {x["id"]: x for x in plan["engines"]}
    jobs = []
    for e in live(plan):
        t = tr[e["key"]]
        if t["skip"] or not t["text"]:
            continue
        k = render_key(plan, e, t["text"])
        if not cache.rendered(root, k):
            jobs.append((e, t, k))
    jobs = sorted(mine(jobs, shard), key=lambda j: j[0]["engine"])
    print(f"render: {len(jobs)} to render", flush=True)
    voices = render.Voices(latents_bin, Path(bundles) / "encoder")
    eng_id, eng = None, None
    for e, t, k in jobs:
        if e["engine"] != eng_id:
            x = engines[e["engine"]]
            eng_id, eng = x["id"], render.Engine(Path(bundles) / x["engine"], x["lang"], threads)
        v = dict(e["voice"])
        if v.get("clip"):
            v["clip"] = {**v["clip"], "path": str(local(v["clip"]["path"]))}
        t0 = time.time()
        pcm, meta = eng.render(eng.prompt(voices.latent(v)), t["model_text"], plan["seed"], plan["temperature"])
        secs = len(pcm) / render.SR
        meta.update(key=k, voice=e["key"], engine=eng_id, sentence="same-words", text=t["model_text"],
                    seconds=round(secs, 2), render_s=round(time.time() - t0, 2), seed=plan["seed"],
                    temperature=plan["temperature"], renderer=cache.RENDERER_VERSION,
                    voice_source="latent" if v.get("latent") else "clip+encoder")
        render.write_wav(Path(root) / "renders" / f"{k}.wav", pcm)
        cache.write_atomic(Path(root) / "renders" / f"{k}.json", json.dumps(meta, ensure_ascii=False))
        print("render", eng_id, e["key"], meta["seconds"], "s", "" if meta["stopped_on_eos"] else "NO-EOS", flush=True)


def step_score(plan, root, threads, shard):
    import score
    tr = transcripts(plan, root)
    asr, ecapa = Asr(threads), None
    for e in mine(live(plan), shard):
        t = tr[e["key"]]
        if t["skip"] or not t["text"]:
            continue
        k = render_key(plan, e, t["text"])
        if not cache.rendered(root, k):
            continue
        wav = Path(root) / "renders" / f"{k}.wav"
        for m in SW.asr_models(e["lang"]):
            if m == "whisper" and e["lang"] == "ja":
                continue                     # Japanese clones are scored on their kana reading
            if load(root, m, k) is None:
                save(root, m, k, asr(m, wav, e["lang"]))
        items = [(k, wav), (t["okey"], local(e["original"]["path"]))]
        if e["original"]["held_out"] and e["voice"].get("clip"):
            items.append((cache.ref_key(e["voice"]["clip"]["sha256"]), local(e["voice"]["clip"]["path"])))
        for key, path in items:
            if load(root, "ecapa", key) is None:
                ecapa = ecapa or score.Ecapa(threads)
                save(root, "ecapa", key, {"embedding": [round(float(x), 6) for x in ecapa(score.load16k(path))]})
        print("score", e["key"], flush=True)


def cos(root, a, b):
    ea, eb = load(root, "ecapa", a), load(root, "ecapa", b)
    if not ea or not eb:
        return None
    return round(float(np.dot(ea["embedding"], eb["embedding"])), 4)


def step_export(plan, root, out, audio=True):
    import export
    import soundfile as sf
    tr = transcripts(plan, root)
    engines = {x["id"]: x for x in plan["engines"]}
    res, adir = {}, Path(out) / "same-words"
    adir.mkdir(parents=True, exist_ok=True)
    for e in plan["voices"]:
        t, o = tr[e["key"]], e["original"]
        row = {"name": e["name"], "group": e["group"], "text": t.get("text"), "lang": e["lang"],
               "native": e["native"], "skipped": t.get("skip")}
        if o:
            row["original"] = {"file": None, "held_out": bool(o["held_out"]), "source": o.get("source"),
                               "utterance": o.get("utterance"), "text_source": t.get("text_source")}
            if o.get("same_clip_reason"):
                row["original"]["same_clip_reason"] = o["same_clip_reason"]
            if t.get("reading"):
                row["reading"] = t["reading"]
        k = render_key(plan, e, t["text"]) if t.get("text") and not t.get("skip") else None
        if k and cache.rendered(root, k) and not row["skipped"]:
            meta = json.loads((Path(root) / "renders" / f"{k}.json").read_text())
            opath = local(o["path"])
            pc, sr_c = sf.read(str(Path(root) / "renders" / f"{k}.wav"), dtype="float32")
            po, sr_o = sf.read(str(opath), dtype="float32", always_2d=True)
            dur_c, dur_o = speech_seconds(pc, sr_c), speech_seconds(po.mean(axis=1), sr_o)
            hyp_model = "kana" if e["lang"] == "ja" else (SW.asr_models(e["lang"]) or [None])[0]
            hyp = load(root, hyp_model, k) if hyp_model else None
            err, metric = text_error(e["lang"], t["text"], t.get("reading"), hyp["text"]) if hyp else (None, None)
            row["clone"] = {"file": None, "engine": e["engine"], "engine_label": e["engine_label"],
                            "engine_native": e["engine_native"], "temperature": plan["temperature"],
                            "seed": plan["seed"], "model_text": meta["text"], "stopped_on_eos": meta["stopped_on_eos"],
                            "transcript": hyp["text"] if hyp else None}
            row["scores"] = {"ecapa": cos(root, k, t["okey"]), "wer": None if err is None else round(err, 3),
                             "wer_metric": metric, "duration_ratio": round(dur_c / dur_o, 3) if dur_o else None,
                             "clone_seconds": round(dur_c, 2), "original_seconds": round(dur_o, 2)}
            if o["held_out"] and e["voice"].get("clip"):
                # Two real recordings of the speaker: the bar a clone's similarity can be read against.
                row["scores"]["ecapa_reference_vs_original"] = cos(root, cache.ref_key(e["voice"]["clip"]["sha256"]), t["okey"])
            if audio:
                for kind, src, ck in (("original", opath, t["okey"]), ("clone", Path(root) / "renders" / f"{k}.wav", k)):
                    c = Path(root) / "opus" / f"{ck}.opus"
                    export.encode_opus(src, c)
                    dst = adir / f"{e['key']}.{kind}.opus"
                    dst.write_bytes(c.read_bytes())
                    (row["original"] if kind == "original" else row["clone"])["file"] = f"same-words/{dst.name}"
        elif not row["skipped"]:
            row["skipped"] = "not rendered yet"
        res[e["key"]] = row
    summary = summarise(res)
    doc = {"_generated": "scripts/voice-roster/same_words_remote.py (#231)", "repo_commit": plan["repo_commit"],
           "temperature": plan["temperature"], "seed": plan["seed"], "summary": summary,
           "engines": {i: x["label"] for i, x in engines.items()}, "voices": res}
    cache.write_atomic(Path(out) / "same-words.json", json.dumps(doc, ensure_ascii=False, indent=1))
    print(json.dumps(summary, indent=1))


def summarise(res):
    """Counts (held out / same clip / skipped) and the median ECAPA and WER per group."""
    out = {}
    for group in ("app", "donor", "character", "all"):
        rows = [r for r in res.values() if group in ("all", r["group"])]
        done = [r for r in rows if not r["skipped"] and r.get("scores")]
        s = {"voices": len(rows), "skipped": len(rows) - len(done)}
        for kind, held in (("held_out", True), ("same_clip", False)):
            sub = [r for r in done if r["original"]["held_out"] is held]
            ec = [r["scores"]["ecapa"] for r in sub if r["scores"]["ecapa"] is not None]
            we = [r["scores"]["wer"] for r in sub if r["scores"]["wer"] is not None and r["scores"]["wer_metric"] == "wer"]
            kc = [r["scores"]["wer"] for r in sub if r["scores"]["wer_metric"] == "kana-cer"]
            dr = [r["scores"]["duration_ratio"] for r in sub if r["scores"]["duration_ratio"]]
            s[kind] = {"n": len(sub), "median_ecapa": med(ec), "median_wer": med(we), "median_kana_cer": med(kc),
                       "median_duration_ratio": med(dr)}
        out[group] = s
    return out


def med(xs):
    return round(statistics.median(xs), 3) if xs else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("plan")
    ap.add_argument("cache")
    ap.add_argument("out")
    ap.add_argument("--steps", default="transcribe,transcripts,render,score,export")
    ap.add_argument("--bundles")
    ap.add_argument("--latents")
    ap.add_argument("--threads", type=int, default=6)
    ap.add_argument("--shard", default="0/1")
    ap.add_argument("--no-audio", action="store_true")
    a = ap.parse_args()
    plan = json.loads(Path(a.plan).read_text())
    root, shard = Path(a.cache), tuple(map(int, a.shard.split("/")))
    for step in a.steps.split(","):
        if step == "transcribe":
            step_transcribe(plan, root, a.out, a.threads, shard)
        elif step == "transcripts":
            step_transcripts(plan, root, a.out)
        elif step == "render":
            step_render(plan, root, a.bundles, a.latents, a.threads, shard)
        elif step == "score":
            step_score(plan, root, a.threads, shard)
        elif step == "export":
            step_export(plan, root, a.out, not a.no_audio)
        else:
            raise SystemExit(f"unknown step {step}")


if __name__ == "__main__":
    main()
