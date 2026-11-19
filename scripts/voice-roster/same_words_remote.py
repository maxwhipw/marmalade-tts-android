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
  score       the clone's ASR (same models), ECAPA embeddings and median f0 (YIN) of the clone, the
              original and, when the original is held out, the reference clip -> CACHE/scores/...
              The Spanish-native voices are cloned at 0.3, 0.5, 0.7 and 1.0 (plan "temperatures").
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


def readable(root, e):
    """The original as a file soundfile reads: wav/flac as is, anything else (data-curator's held-out
    webm) decoded once by ffmpeg to CACHE/decoded/<ref key>.wav (mono, its own rate)."""
    import subprocess
    p = local(e["original"]["path"])
    if p.suffix.lower() in (".wav", ".flac"):
        return p
    d = Path(root) / "decoded" / f"{cache.ref_key(e['original']['sha256'] or sha256(p))}.wav"
    if not d.is_file():
        d.parent.mkdir(parents=True, exist_ok=True)
        tmp = d.with_name(d.name + ".part.wav")
        subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(p), "-ac", "1", str(tmp)], check=True)
        tmp.replace(d)
    return d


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
            r = asr_cached(root, asr, m, okey, readable(root, e), e["lang"])
            print("transcribe", e["key"], m, repr(r["text"][:70]), flush=True)


def step_transcripts(plan, root, out):
    """OUT/transcripts.json: every original's words, source and ASR confidence, to hand-check."""
    cache.write_atomic(Path(out) / "transcripts.json", json.dumps(transcripts(plan, root), ensure_ascii=False, indent=1))


def temps(plan, e):
    return e.get("temperatures") or [plan["temperature"]]


def render_key(plan, e, text, temperature):
    ident = cache.voice_identity(e["voice"], plan["encoder"]["sha256"])
    eng = {x["id"]: x for x in plan["engines"]}[e["engine"]]
    return cache.render_key(ident, eng["sha256"], SW.model_text(text, e["engine"]), plan["seed"], temperature)


def clones(plan, root, tr, only_rendered=True):
    """(entry, transcript, temperature, render key) for every clone the plan wants."""
    out = []
    for e in live(plan):
        t = tr[e["key"]]
        if t["skip"] or not t["text"]:
            continue
        for temp in temps(plan, e):
            k = render_key(plan, e, t["text"], temp)
            if not only_rendered or cache.rendered(root, k):
                out.append((e, t, temp, k))
    return out


def step_render(plan, root, bundles, latents_bin, threads, shard):
    import render
    tr = transcripts(plan, root)
    engines = {x["id"]: x for x in plan["engines"]}
    jobs = [j for j in clones(plan, root, tr, only_rendered=False) if not cache.rendered(root, j[3])]
    jobs = sorted(mine(jobs, shard), key=lambda j: (j[0]["engine"], j[0]["key"]))
    print(f"render: {len(jobs)} to render", flush=True)
    voices = render.Voices(latents_bin, Path(bundles) / "encoder")
    eng_id, eng, prompt = None, None, (None, None)
    for e, t, temp, k in jobs:
        if e["engine"] != eng_id:
            x = engines[e["engine"]]
            eng_id, eng, prompt = x["id"], render.Engine(Path(bundles) / x["engine"], x["lang"], threads), (None, None)
        if prompt[0] != e["key"]:
            v = dict(e["voice"])
            if v.get("clip"):
                v["clip"] = {**v["clip"], "path": str(local(v["clip"]["path"]))}
            prompt = (e["key"], eng.prompt(voices.latent(v)))
        t0 = time.time()
        pcm, meta = eng.render(prompt[1], t["model_text"], plan["seed"], temp)
        secs = len(pcm) / render.SR
        meta.update(key=k, voice=e["key"], engine=eng_id, sentence="same-words", text=t["model_text"],
                    seconds=round(secs, 2), render_s=round(time.time() - t0, 2), seed=plan["seed"],
                    temperature=temp, renderer=cache.RENDERER_VERSION,
                    voice_source="latent" if e["voice"].get("latent") else "clip+encoder")
        render.write_wav(Path(root) / "renders" / f"{k}.wav", pcm)
        cache.write_atomic(Path(root) / "renders" / f"{k}.json", json.dumps(meta, ensure_ascii=False))
        print("render", eng_id, e["key"], temp, meta["seconds"], "s", "" if meta["stopped_on_eos"] else "NO-EOS", flush=True)


def step_score(plan, root, threads, shard):
    import score
    tr = transcripts(plan, root)
    asr, ecapa = Asr(threads), None
    for e, t, temp, k in mine(clones(plan, root, tr), shard):
        wav = Path(root) / "renders" / f"{k}.wav"
        for m in SW.asr_models(e["lang"]):
            if m == "whisper" and e["lang"] == "ja":
                continue                     # Japanese clones are scored on their kana reading
            if load(root, m, k) is None:
                save(root, m, k, asr(m, wav, e["lang"]))
        items = [(k, wav), (t["okey"], readable(root, e))]
        if e["original"]["held_out"] and e["voice"].get("clip"):
            items.append((cache.ref_key(e["voice"]["clip"]["sha256"]), local(e["voice"]["clip"]["path"])))
        for key, path in items:
            if load(root, "ecapa", key) is None:
                ecapa = ecapa or score.Ecapa(threads)
                save(root, "ecapa", key, {"embedding": [round(float(x), 6) for x in ecapa(score.load16k(path))]})
            if load(root, "f0", key) is None:
                save(root, "f0", key, f0_stats(score.load16k(path)))
        print("score", e["key"], temp, flush=True)


def f0_track(pcm, sr=16000, fmin=60.0, fmax=500.0, frame=0.04, hop=0.01, threshold=0.15, floor_db=-30.0):
    """YIN (de Cheveigne & Kawahara 2002) f0 per 10 ms frame in Hz; unvoiced or quiet frames dropped."""
    w, h = int(frame * sr), int(hop * sr)
    tmin, tmax = int(sr / fmax), int(sr / fmin)
    pcm = np.asarray(pcm, np.float64)
    if len(pcm) < w + tmax + 1:
        return np.zeros(0)
    starts = np.arange(0, len(pcm) - w - tmax, h)
    seg = pcm[starts[:, None] + np.arange(w + tmax)[None]]
    rms = np.sqrt(np.mean(seg[:, :w] ** 2, axis=1)) + 1e-12
    loud = 20 * np.log10(rms / rms.max()) > floor_db
    d = np.empty((len(starts), tmax + 1))
    d[:, 0] = 0
    for tau in range(1, tmax + 1):
        d[:, tau] = np.sum((seg[:, :w] - seg[:, tau:tau + w]) ** 2, axis=1)
    cmnd = d[:, 1:] * np.arange(1, tmax + 1) / np.maximum(np.cumsum(d[:, 1:], axis=1), 1e-12)
    f0 = []
    for i in np.nonzero(loud)[0]:
        c = cmnd[i]
        below = np.nonzero(c[tmin - 1:] < threshold)[0]
        if not below.size:
            continue
        j = below[0] + tmin - 1
        while j + 1 < len(c) and c[j + 1] < c[j]:
            j += 1
        if 0 < j < len(c) - 1:                       # parabolic interpolation around the dip
            a, b, z = c[j - 1], c[j], c[j + 1]
            j = j + 0.5 * (a - z) / max(a - 2 * b + z, 1e-12)
        f0.append(sr / (j + 1))
    return np.asarray(f0)


def f0_stats(pcm16k):
    f = f0_track(pcm16k)
    return {"median_hz": round(float(np.median(f)), 1) if f.size else None, "voiced_frames": int(f.size)}


def semitones(a, b):
    return round(12 * float(np.log2(a / b)), 2) if a and b else None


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
    rendered = {}
    for e, t, temp, k in clones(plan, root, tr):
        rendered.setdefault(e["key"], {})[temp] = k

    def put(src, ck, name):
        if not audio:
            return None
        c = Path(root) / "opus" / f"{ck}.opus"
        export.encode_opus(src, c)
        (adir / name).write_bytes(c.read_bytes())
        return f"same-words/{name}"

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
        ks = rendered.get(e["key"], {})
        if row["skipped"] or plan["temperature"] not in ks:
            row["skipped"] = row["skipped"] or "not rendered yet"
            res[e["key"]] = row
            continue
        opath = local(o["path"])
        po, sr_o = sf.read(str(readable(root, e)), dtype="float32", always_2d=True)
        dur_o = speech_seconds(po.mean(axis=1), sr_o)
        f0_o = (load(root, "f0", t["okey"]) or {}).get("median_hz")
        row["original"]["file"] = put(opath, t["okey"], f"{e['key']}.original.opus")
        row["original"]["f0_median_hz"] = f0_o
        out_clones = []
        for temp in temps(plan, e):
            k = ks.get(temp)
            if not k:
                continue
            meta = json.loads((Path(root) / "renders" / f"{k}.json").read_text())
            pc, sr_c = sf.read(str(Path(root) / "renders" / f"{k}.wav"), dtype="float32")
            dur_c = speech_seconds(pc, sr_c)
            hyp_model = "kana" if e["lang"] == "ja" else (SW.asr_models(e["lang"]) or [None])[0]
            hyp = load(root, hyp_model, k) if hyp_model else None
            err, metric = text_error(e["lang"], t["text"], t.get("reading"), hyp["text"]) if hyp else (None, None)
            f0_c = (load(root, "f0", k) or {}).get("median_hz")
            sc = {"ecapa": cos(root, k, t["okey"]), "wer": None if err is None else round(err, 3), "wer_metric": metric,
                  "duration_ratio": round(dur_c / dur_o, 3) if dur_o else None,
                  "clone_seconds": round(dur_c, 2), "original_seconds": round(dur_o, 2),
                  "f0_median_hz": f0_c, "f0_shift_semitones": semitones(f0_c, f0_o)}
            if o["held_out"] and e["voice"].get("clip"):
                # Two real recordings of the speaker: the bar a clone's similarity can be read against.
                sc["ecapa_reference_vs_original"] = cos(root, cache.ref_key(e["voice"]["clip"]["sha256"]), t["okey"])
            name = f"{e['key']}.clone.opus" if temp == plan["temperature"] else f"{e['key']}.clone-t{temp}.opus"
            out_clones.append({"temperature": temp, "file": put(Path(root) / "renders" / f"{k}.wav", k, name),
                               "engine": e["engine"], "engine_label": e["engine_label"],
                               "engine_native": e["engine_native"], "seed": plan["seed"], "model_text": meta["text"],
                               "stopped_on_eos": meta["stopped_on_eos"], "transcript": hyp["text"] if hyp else None,
                               "scores": sc})
        main = next(c for c in out_clones if c["temperature"] == plan["temperature"])
        row["clone"] = {x: y for x, y in main.items() if x != "scores"}
        row["scores"] = main["scores"]
        if len(temps(plan, e)) > 1:
            row["sets"] = e["sets"]
            row["clones"] = out_clones
        res[e["key"]] = row
    summary = summarise(res)
    doc = {"_generated": "scripts/voice-roster/same_words_remote.py (#231)", "repo_commit": plan["repo_commit"],
           "temperature": plan["temperature"], "seed": plan["seed"], "summary": summary,
           "engines": {i: x["label"] for i, x in engines.items()}, "voices": res}
    cache.write_atomic(Path(out) / "same-words.json", json.dumps(doc, ensure_ascii=False, indent=1))
    print(json.dumps(summary, indent=1))


def summarise(res):
    """Counts (held out / same clip / skipped) and median ECAPA, WER, pace and f0 shift per group, and
    per temperature for the swept voices (the Spanish-native set)."""
    def stats(rows):
        def col(name, metric=None):
            return [r[name] for r in rows if r.get(name) is not None and (metric is None or r["wer_metric"] == metric)]
        return {"n": len(rows), "median_ecapa": med(col("ecapa")), "median_wer": med(col("wer", "wer")),
                "median_kana_cer": med(col("wer", "kana-cer")), "median_duration_ratio": med(col("duration_ratio")),
                "median_f0_shift_semitones": med(col("f0_shift_semitones"))}
    out = {}
    for group in ("app", "donor", "character", "all"):
        rows = [r for r in res.values() if group in ("all", r["group"])]
        done = [r for r in rows if not r["skipped"] and r.get("scores")]
        s = {"voices": len(rows), "skipped": len(rows) - len(done)}
        for kind, held in (("held_out", True), ("same_clip", False)):
            s[kind] = stats([r["scores"] for r in done if r["original"]["held_out"] is held])
        out[group] = s
    swept = [r for r in res.values() if r.get("clones")]
    if swept:
        ts = sorted({c["temperature"] for r in swept for c in r["clones"]})
        out["spanish_sweep"] = {str(t): stats([c["scores"] for r in swept for c in r["clones"] if c["temperature"] == t])
                                for t in ts}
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
