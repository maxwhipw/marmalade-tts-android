#!/usr/bin/env python3
"""Same-words clones (#231), heavy-work box side: transcribe, render, export. No scores (Max,
2026-11-18: his ears judge the clones), only what the audio needs.

Reads same_words.py's plan. Every step is cached in the roster's shared cache (keep it):
  transcribe  each original's words unless the dataset gave them: Whisper large-v3 (Nemotron for
              Hindi) -> CACHE/scores/<model>/ref-<sha>.json, with faster-whisper's mean log-prob and
              no-speech probability (the unintelligible bar, same_words.resolve_text).
  transcripts OUT/transcripts.json from the cache, to hand-check before rendering (one process).
  render      the clone reading those words, through render.py's PocketEngine port at each of the
              voice's temperatures (0.3; the Spanish/Portuguese natives 0.3/0.5/0.7/1.0) and the
              plan's seed, on the voice's lab engine -> CACHE/renders/<key>.wav+json
              (cache.render_key: same voice, engine, text, seed, temperature = same file).
              Each new main clone is then verified (below).
  verify      #247: does each side say the card's words? ASR (same_words.verify_models: Whisper large-v3,
              plus Nemotron for Hindi) on the main clone and, for held-out pairs and excerpts (#250), the
              original the card plays ->
              CACHE/scores/<model>/<key>.json; the error vs the card text and a flag land in the export.
              The step on its own checks the held-out pairs; render checks what it just rendered.
  export      OUT/same-words.json (the lab's format, with each checked pair's "verify") and
              OUT/same-words/<voice>.{original,clone}.opus, every one at -14 LUFS (normalise; #247), 64 kbit/s
              (#252), an app voice's clone through its EQ as the app plays it (#252: Thorsten's shelf)
              -> CACHE/opus/<key>.n14.o64[.eq<hash>].opus. An original with an excerpt (#250) plays the excerpt, cut once
              into CACHE/decoded/<ref key>-x<hash>.wav. Extra pairs (#251, plan keys "<voice>~pairN") are
              transcribed, rendered and verified like held-out pairs and land in their voice's row as
              "pairs" (<voice>.pairN.{original,clone}.opus). Other clones of a voice (#252: plan keys
              "<voice>~refN", from an alternative reference clip, and "<voice>~push", pushed from the average
              voice) read the card's words and land in its row as "alts" (<voice>.refN.{reference,clone}.opus,
              <voice>.push.clone.opus).

usage: same_words_remote.py PLAN CACHE OUT --steps transcribe,transcripts,render,verify,export
       [--bundles DIR --latents latents.bin] [--threads 6] [--shard i/n]
needs: the roster's venv (requirements.lock); ffmpeg with libopus (export, webm originals)
"""
import argparse
import hashlib
import json
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import pocketpcm  # noqa: E402
import same_words as SW  # noqa: E402


def local(path):
    return Path(path.split(":", 1)[1] if ":" in path else path).expanduser()


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def original_key(e):
    """The original's cache name (ref-<sha>), checking its file against the plan's sha256."""
    o = e["original"]
    got = sha256(local(o["path"]))
    if o.get("sha256") and got != o["sha256"]:
        raise SystemExit(f"{e['key']}: {o['path']} sha256 {got} != {o['sha256']}")
    o["sha256"] = got
    return cache.ref_key(got)


def readable(root, e):
    """The original as a file soundfile reads: wav/flac as is, anything else (data-curator's held-out
    webm) decoded once by ffmpeg to CACHE/decoded/<ref key>.wav (mono, its own rate)."""
    return readable_path(root, e["original"]["path"], e["original"]["sha256"])


def readable_path(root, path, sha=None):
    p = local(path)
    if p.suffix.lower() in (".wav", ".flac"):
        return p
    d = Path(root) / "decoded" / f"{cache.ref_key(sha or sha256(p))}.wav"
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


class Asr:
    """Whisper large-v3 with faster-whisper's confidence; Nemotron as score.py runs it."""

    def __init__(self, threads):
        self.threads, self.m = threads, {}

    def __call__(self, name, path, lang):
        import score
        pcm = score.load16k(path)                       # numpy in: faster-whisper's own decoder clashes with PyAV there
        if name not in self.m:
            self.m[name] = {"whisper": score.Whisper, "nemotron": score.Nemotron}[name](self.threads)
        m = self.m[name]
        if name != "whisper":
            return {"text": m(pcm, lang), "lang": lang}
        segs, _ = m.m.transcribe(pcm, language=lang, beam_size=5, condition_on_previous_text=False, vad_filter=False)
        segs = list(segs)
        words = sum(max(1, len(s.text.split())) for s in segs) or 1
        lp = sum(s.avg_logprob * max(1, len(s.text.split())) for s in segs) / words if segs else None
        return {"text": " ".join(s.text.strip() for s in segs).strip(), "lang": lang,
                "avg_logprob": None if lp is None else round(lp, 3),
                "no_speech_prob": round(max((s.no_speech_prob for s in segs), default=1.0), 3)}


FADE_S = 0.01                       # excerpt joins: 10 ms fades, so a cut never clicks


def cut_excerpt(src, dst, x):
    """src -> dst: the spans same_words.excerpt_spans keeps, joined with short fades (mono float wav)."""
    import numpy as np
    import soundfile as sf
    pcm, sr = sf.read(str(src), dtype="float64", always_2d=True)
    pcm = pcm.mean(axis=1)
    n = int(FADE_S * sr)
    spans = SW.excerpt_spans(x)
    parts = []
    for i, (a, b) in enumerate(spans):
        seg = pcm[int(round(a * sr)):int(round(b * sr))].copy()
        if i > 0:
            seg[:n] *= np.linspace(0.0, 1.0, n)
        seg[-n:] *= np.linspace(1.0, 0.0, n)
        parts.append(seg)
    sf.write(str(dst), np.concatenate(parts), sr, subtype="FLOAT")


def shown_original(root, e):
    """The original as the card plays it: the clip (readable()), or its excerpt (#250)."""
    src = readable(root, e)
    x = e["original"].get("excerpt")
    if not x:
        return src
    okey = cache.ref_key(e["original"]["sha256"] or sha256(local(e["original"]["path"])))
    d = Path(root) / "decoded" / f"{SW.excerpt_key(okey, x)}.wav"
    if not d.is_file():
        d.parent.mkdir(parents=True, exist_ok=True)
        tmp = d.with_name(d.name + ".part.wav")
        cut_excerpt(src, tmp, x)
        tmp.replace(d)
    return d


def checks_original(e):
    """Is the card's original worth an ASR check? A held-out take or an excerpt (#250: did the cut land
    between the right sentences?); a whole same-clip original's text is its own ASR."""
    return bool(e["original"]["held_out"] or e["original"].get("excerpt"))


# -- lab level (#247) --------------------------------------------------------------------------------
# Max compares the pair at equal volume and at the level the app plays: every original and clone goes to
# gains.TARGET_LUFS, and where that gain would push the true peak over the app's limiter ceiling
# (-1.5 dBFS), through pocketpcm's exact port of PocketLimiter, as the app does.
LAB_LUFS = -14.0                    # = gains.TARGET_LUFS (test_same_words checks)
LAB_LEVEL = "n14"                   # in the opus cache name: the raw-level opus files are never reused
# #252: 32 kbit/s (the roster's export.OPUS_KBPS) dulled the highs: libopus codes speech at 32 and 48k in its
# SILK/hybrid modes, which took ~2.7 dB off everything above 3 kHz on Thorsten's clone. 64k kept them within
# 0.2 dB (96k the same). One rate for the whole native voices lab; it is in the opus cache name too.
LAB_KBPS = 64


def shelf_for(plan, e):
    """The app's high shelf for this clone (#237: PocketVoiceEq, pocketpcm.VOICE_EQ via the plan's voice_eq), or
    None. App voices only: the app plays them through it (#252: the lab played Thorsten without it)."""
    if e["group"] != "app":
        return None
    sh = plan.get("voice_eq", {}).get(e["engine"], {}).get(e["voice"]["key"])
    return tuple(sh) if sh else None


def lab_name(ck, shelf=None):
    """A lab file's opus cache name: level, rate and the shelf, if any, all in it."""
    return f"{ck}.{LAB_LEVEL}.o{LAB_KBPS}" + (f".eq{cache.digest(list(shelf), 8)}" if shelf else "") + ".opus"


def normalise(src, dst, shelf=None):
    """src -> dst (mono PCM16 wav at src's rate) at LAB_LUFS; returns the gain in dB. With a shelf (an app voice's
    EQ), as the app plays it: gain, shelf, limiter, measured through the shelf as gains.py measures it."""
    import numpy as np
    import soundfile as sf
    import loudness
    pcm, sr = sf.read(str(src), dtype="float64", always_2d=True)
    pcm = pcm.mean(axis=1)
    heard = pcm if shelf is None else np.asarray(pocketpcm.Biquad.high_shelf(sr, shelf).process(pcm.tolist()))
    m = loudness.measure_pcm(heard, sr)
    gain = 0.0 if m["lufs"] is None else LAB_LUFS - m["lufs"]      # None: silence, left as is
    if m["true_peak"] is not None and m["true_peak"] + gain > pocketpcm.CEILING_DBFS:
        out = np.asarray(pocketpcm.render(pcm.tolist(), sr, gain, shelf=shelf))
    else:
        out = heard * 10 ** (gain / 20)
    sf.write(str(dst), out, sr, subtype="PCM_16")
    return gain


# -- steps -------------------------------------------------------------------------------------------

def mine(items, shard):
    i, n = shard
    return [x for k, x in enumerate(items) if k % n == i]


def live(plan):
    return [e for e in plan["voices"] if not e["skipped"] and e["original"]]


def transcripts(plan, root):
    """{voice: {"okey", "text", "text_source", "skip", "asr", "warnings", "model_text"}} from the cache."""
    out = {}
    for e in plan["voices"]:
        if e["skipped"] or not e["original"]:
            out[e["key"]] = {"skip": e["skipped"] or "no original"}
            continue
        okey = original_key(e)
        asr = {m: r for m in ("whisper", "nemotron") if (r := load(root, m, okey))}
        text, source, skip = SW.resolve_text(e, asr)
        out[e["key"]] = {"okey": okey, "akey": SW.excerpt_key(okey, e["original"].get("excerpt")), "text": text, "text_source": source, "skip": skip, "asr": asr,
                         "warnings": SW.warnings_for(text) if text else [],
                         "model_text": SW.model_text(text, e["engine"]) if text else None}
    return out


def step_transcribe(plan, root, threads, shard):
    asr = Asr(threads)
    todo = [e for e in mine(live(plan), shard) if not e["original"].get("text")]
    print(f"transcribe: {len(todo)} originals", flush=True)
    for e in todo:
        okey = original_key(e)
        for m in SW.asr_models(e["lang"]):
            r = load(root, m, okey)
            if r is None or (m == "whisper" and "avg_logprob" not in r):
                r = asr(m, readable(root, e), e["lang"])
                save(root, m, okey, r)
            print("transcribe", e["key"], m, repr(r["text"][:70]), flush=True)


def step_transcripts(plan, root, out):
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


def pushed(latents_bin, latent, spec):
    """#252: the latent pushed from the average voice, #242's push (scripts/clone-diagnosis/push.py)."""
    sys.path.insert(0, str(HERE.parent / "clone-diagnosis"))
    import push
    if sha256(latents_bin) != spec["latents_sha256"]:
        raise SystemExit(f"{latents_bin} is not the latents.bin the plan's average voice is from")
    return push.push(latent, push.average_voice(latents_bin, spec["index"]), spec["alpha"])


def step_render(plan, root, bundles, latents_bin, threads, shard):
    import render
    tr = transcripts(plan, root)
    engines = {x["id"]: x for x in plan["engines"]}
    jobs = [j for j in clones(plan, root, tr, only_rendered=False) if not cache.rendered(root, j[3])]
    jobs = sorted(mine(jobs, shard), key=lambda j: (j[0]["engine"], j[0].get("pair_of") or j[0]["key"], j[0]["key"]))
    print(f"render: {len(jobs)} to render", flush=True)
    voices = render.Voices(latents_bin, Path(bundles) / "encoder")
    eng_id, eng, prompt = None, None, (None, None)
    for e, t, temp, k in jobs:
        if e["engine"] != eng_id:
            x = engines[e["engine"]]
            eng_id, eng, prompt = x["id"], render.Engine(Path(bundles) / x["engine"], x["lang"], threads), (None, None)
        who = e.get("pair_of") or e["key"]          # an extra pair (#251) is the same voice as its card
        if prompt[0] != who:
            v = dict(e["voice"])
            if v.get("clip"):
                v["clip"] = {**v["clip"], "path": str(local(v["clip"]["path"]))}
            lat = voices.latent(v)
            prompt = (who, eng.prompt(pushed(latents_bin, lat, v["push"]) if v.get("push") else lat))
        t0 = time.time()
        pcm, meta = eng.render(prompt[1], t["model_text"], plan["seed"], temp)
        secs = len(pcm) / render.SR
        meta.update(key=k, voice=e["key"], engine=eng_id, sentence="same-words", text=t["model_text"],
                    seconds=round(secs, 2), render_s=round(time.time() - t0, 2), seed=plan["seed"],
                    temperature=temp, renderer=cache.RENDERER_VERSION,
                    voice_source=("latent" if e["voice"].get("latent") else "clip+encoder")
                    + (f" pushed x{e['voice']['push']['alpha']}" if e["voice"].get("push") else ""))
        render.write_wav(Path(root) / "renders" / f"{k}.wav", pcm)
        cache.write_atomic(Path(root) / "renders" / f"{k}.json", json.dumps(meta, ensure_ascii=False))
        print("render", eng_id, e["key"], temp, meta["seconds"], "s", "" if meta["stopped_on_eos"] else "NO-EOS", flush=True)
    # #247: every new main clone is checked as it lands (and its held-out original, once).
    fresh = {e["key"]: e for e, _, temp, _ in jobs if temp == plan["temperature"]}
    if fresh:
        run_verify(plan, root, tr, list(fresh.values()), threads)


def verify_jobs(plan, root, tr, entries):
    """(entry, audio path or None, cache key) to check: each entry's main clone (temperature 0.3) if it is
    rendered, and its original when that is a different recording (held out) or an excerpt (#250). A whole
    same-clip original's text is its own ASR, so checking it proves nothing. path None = the original
    (decoded or cut on demand).
    A recut's clone is checked like any clone (#249); its original is the same clip."""
    jobs = []
    for e in entries:
        t = tr[e["key"]]
        if t.get("skip") or not t.get("text"):
            continue
        k = render_key(plan, e, t["text"], plan["temperature"])
        if not cache.rendered(root, k):
            continue
        jobs.append((e, Path(root) / "renders" / f"{k}.wav", k))
        if checks_original(e):
            jobs.append((e, None, t["akey"]))
    return jobs


def run_verify(plan, root, tr, entries, threads):
    """ASR (same_words.verify_models) on every verify job, cached per model and audio key."""
    asr = Asr(threads)
    jobs = verify_jobs(plan, root, tr, entries)
    print(f"verify: {len(jobs)} recordings", flush=True)
    for e, path, key in jobs:
        for m in SW.verify_models(e["lang"]):
            r = load(root, m, key)
            if r is None:
                r = asr(m, path or shown_original(root, e), e["lang"])
                save(root, m, key, r)
            print("verify", e["key"], "clone" if path else "original", m, repr(r["text"][:70]), flush=True)


def verify_result(plan, root, e, t):
    """The card's verify block from the cache (no ASR here), or None if the clone wasn't checked."""
    if t.get("skip") or not t.get("text"):
        return None
    k = render_key(plan, e, t["text"], plan["temperature"])
    side = lambda key: SW.verify_side(t["text"], {m: load(root, m, key) for m in SW.verify_models(e["lang"])}, e["lang"])
    clone = side(k)
    if clone is None:
        return None
    original = side(t["akey"]) if checks_original(e) else None
    return {"clone": clone, "original": original, "flag": SW.verify_flag(clone, original, e["engine_native"])}


def step_verify(plan, root, threads, shard):
    """The held-out pairs (#247: Max narrowed the check to them; same-clip pairs are left alone; #251's extra
    pairs are held out too), and the recut clones (#249: a cleaned clip's clone should still say the card's
    words), and excerpts (#250)."""
    tr = transcripts(plan, root)
    todo = [e for e in live(plan) if checks_original(e) or e.get("recut_of")]
    run_verify(plan, root, tr, mine(todo, shard), threads)


def step_export(plan, root, out, audio=True):
    import export
    tr = transcripts(plan, root)
    adir = Path(out) / "same-words"
    adir.mkdir(parents=True, exist_ok=True)
    rendered = {}
    for e, t, temp, k in clones(plan, root, tr):
        rendered.setdefault(e["key"], {})[temp] = k

    def put(src, ck, name, shelf=None):
        """Lab audio at the app's playback level (#247), through the voice's shelf if the app has one (#252):
        a new opus cache name, the render cache stays raw."""
        if not audio:
            return None
        c = Path(root) / "opus" / lab_name(ck, shelf)
        if not c.is_file():
            tmp = c.with_name(c.name + ".part.wav")
            c.parent.mkdir(parents=True, exist_ok=True)
            normalise(src(), tmp, shelf)
            export.encode_opus(tmp, c, LAB_KBPS)
            tmp.unlink()
        (adir / name).write_bytes(c.read_bytes())
        return f"same-words/{name}"

    def row_for(e):
        t, o = tr[e["key"]], e["original"]
        name = e["key"].replace("~", ".")
        row = {"name": e["name"], "group": e["group"], "text": t.get("text"), "lang": e["lang"],
               "native": e["native"], "skipped": t.get("skip"), "scores": None}
        if e.get("candidate"):
            row.update(candidate=True, language=e.get("language"), gender=e.get("gender"), record=e.get("record"))
        if o:
            row["original"] = {"file": None, "held_out": bool(o["held_out"]), "source": o.get("source"),
                               "utterance": o.get("utterance"), "text_source": t.get("text_source")}
            if o.get("same_clip_reason"):
                row["original"]["same_clip_reason"] = o["same_clip_reason"]
            if o.get("excerpt"):
                row["original"]["excerpt"] = o["excerpt"].get("note") or "an excerpt of the clip"
        ks = rendered.get(e["key"], {})
        if row["skipped"] or plan["temperature"] not in ks:
            row["skipped"] = row["skipped"] or "not rendered yet"
            return row
        if not e.get("alt_of"):         # #252: another clone of a card plays against the card's own original
            row["original"]["file"] = put(lambda: shown_original(root, e), t["akey"], f"{name}.original.opus")
        out_clones = []
        shelf = shelf_for(plan, e)
        for temp in temps(plan, e):
            if temp not in ks:
                continue
            k = ks[temp]
            meta = json.loads((Path(root) / "renders" / f"{k}.json").read_text())
            fname = f"{name}.clone.opus" if temp == plan["temperature"] else f"{name}.clone-t{temp}.opus"
            out_clones.append({"temperature": temp, "file": put(lambda: Path(root) / "renders" / f"{k}.wav", k, fname, shelf),
                               "eq": list(shelf) if shelf else None, "engine": e["engine"], "engine_label": e["engine_label"],
                               "engine_native": e["engine_native"], "seed": plan["seed"], "model_text": meta["text"],
                               "stopped_on_eos": meta["stopped_on_eos"], "scores": None})
        row["clone"] = next(c for c in out_clones if c["temperature"] == plan["temperature"])
        if v := verify_result(plan, root, e, t):
            row["verify"] = v
        if len(temps(plan, e)) > 1:
            row["sets"] = e["sets"]
            row["clones"] = out_clones
        return row

    res = {}
    for e in plan["voices"]:
        row = row_for(e)
        if e.get("pair_of"):
            # #251: another recording of the speaker and the usual voice's clone reading its words.
            base = res.get(e["pair_of"])
            if base is not None:
                base.setdefault("pairs", []).append({"n": e["pair"], "text": row["text"], "original": row.get("original"),
                                                     "clone": row.get("clone"), "skipped": row["skipped"],
                                                     "verify": row.get("verify")})
            continue
        if e.get("alt_of"):
            # #252: the voice cloned another way (an alternative reference clip, or pushed), reading the card's words.
            base = res.get(e["alt_of"])
            if base is not None:
                alt = {k: v for k, v in e["alt"].items() if k != "clip"}
                alt.update(skipped=row["skipped"], clone=row.get("clone"), verify=row.get("verify"))
                if e["alt"]["kind"] == "ref":
                    c = e["alt"]["clip"]
                    alt["reference"] = {"file": None if row["skipped"] else put(
                        lambda: readable_path(root, c["path"], c["sha256"]), cache.ref_key(c["sha256"]),
                        f"{e['key'].replace('~', '.')}.reference.opus"),
                        "utterance": c.get("utterance"), "duration_s": c.get("duration_s"), "text": c.get("text")}
                base.setdefault("alts", []).append(alt)
            continue
        if e.get("recut_of"):
            base = res.get(e["recut_of"])
            if base is not None:
                base["recut"] = {"file": (row.get("original") or {}).get("file"), "note": e.get("recut_note"),
                                 "text": row["text"], "text_source": (row.get("original") or {}).get("text_source"),
                                 "clone": row.get("clone"), "skipped": row["skipped"], "scores": None,
                                 "verify": row.get("verify")}
            continue
        res[e["key"]] = row
    summary = summarise(res)
    doc = {"_generated": "scripts/voice-roster/same_words_remote.py (#231)", "repo_commit": plan["repo_commit"],
           "level": {"lufs": LAB_LUFS, "ceiling_dbfs": pocketpcm.CEILING_DBFS, "opus_kbps": LAB_KBPS,
                     "note": "every original and clone normalised to the app's playback level, limited by its limiter port; "
                             "an app voice's clone through its EQ (eq: [Hz, dB, slope]) as the app plays it"},
           "temperature": plan["temperature"], "seed": plan["seed"], "summary": summary,
           "engines": {x["id"]: x["label"] for x in plan["engines"]}, "voices": res}
    cache.write_atomic(Path(out) / "same-words.json", json.dumps(doc, ensure_ascii=False, indent=1))
    print(json.dumps(summary, indent=1))


def summarise(res):
    """Counts per group: voices, held out, same clip, skipped, renders (no scores)."""
    out = {}
    for group in ("app", "donor", "character", "candidate", "all"):
        rows = [r for r in res.values() if group in ("all", r["group"])]
        done = [r for r in rows if not r["skipped"]]
        out[group] = {"voices": len(rows), "held_out": sum(r["original"]["held_out"] for r in done),
                      "same_clip": sum(not r["original"]["held_out"] for r in done), "skipped": len(rows) - len(done),
                      "renders": sum(len(r.get("clones") or [1]) + bool((r.get("recut") or {}).get("clone"))
                                     + SW.rendered_pairs(r) + SW.rendered_alts(r) for r in done),
                      "extra_pairs": sum(SW.rendered_pairs(r) for r in done),
                      "other_clones": sum(SW.rendered_alts(r) for r in done),
                      "verified": sum("verify" in r for r in done),
                      "asr_flags": sum(bool((r.get("verify") or {}).get("flag")) for r in done)}
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("plan")
    ap.add_argument("cache")
    ap.add_argument("out")
    ap.add_argument("--steps", default="transcribe,transcripts,render,export")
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
            step_transcribe(plan, root, a.threads, shard)
        elif step == "transcripts":
            step_transcripts(plan, root, a.out)
        elif step == "render":
            step_render(plan, root, a.bundles, a.latents, a.threads, shard)
        elif step == "verify":
            step_verify(plan, root, a.threads, shard)
        elif step == "export":
            step_export(plan, root, a.out, not a.no_audio)
        else:
            raise SystemExit(f"unknown step {step}")


if __name__ == "__main__":
    main()
