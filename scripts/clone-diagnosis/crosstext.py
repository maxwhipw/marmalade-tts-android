#!/usr/bin/env python3
"""Same text, same voices, different Pocket models (#239). Heavy-work box only.

The roster (#225) has every model read its own language, so a weak clone on Spanish could be the
Spanish model or Spanish speech. Here every Latin-script model reads the SAME Spanish sentences
(the roster's Spanish model text), and en/es/pt also read the same English sentences, from the same
voices, at the app's temperature 0.3, seed 1, through the roster's PocketEngine port (render.py).
Only the model changes, so a difference in how well the clone keeps the voice is the model's.

steps (each writes under OUT, and skips work already there):
  render   OUT/renders/<engine>.<text>.<voice>.<sentence>.wav (+ .json: frames, EOS)
  prefill  OUT/prefill.json: after BOS + voice prefill, every layer's attention values (V) over the
           voice frames, per language (all nine, text plays no part), summarised like weights.py
           (fisher, contrast, mean_cos, eff_rank): where in the network voices merge, if they do
  score    OUT/emb/<ecapa|wavlm>.json: speaker embedding of every render and every voice's clip

usage: crosstext.py VOICES_JSON SENTENCES_JSON OUT --bundles DIR --latents latents.bin
                    --steps render,prefill,score [--threads 6] [--shard i/n]
VOICES_JSON: [{key, gender, group, latent: {offset, frames} | null, clip: {path, sha256}}]
DIR: unpacked v35 downloads (pocket-tts-<lang>/) and encoder/ (v34 English, for clip-only voices).
needs: the roster venv (numpy, onnx, onnxruntime, sentencepiece, torch, speechbrain, transformers)
"""
import argparse
import json
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "voice-roster"))
sys.path.insert(0, str(HERE.parent / "voice-library"))
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))
import cache  # noqa: E402
from render import Engine, Voices, write_wav, SR  # noqa: E402
from weights import space_stats  # noqa: E402

SEED, TEMPERATURE = 1, 0.3
# (engine, text language): Spanish text on every Latin-script model; English text on en, es, pt.
RUNS = [(e, "es") for e in ["es", "pt", "en", "fr", "it", "de", "nl"]] + [(e, "en") for e in ["es", "pt", "en"]]
PREFILL_LANGS = ["en", "fr", "ja", "it", "de", "nl", "hi", "es", "pt"]


def latent_of(voices, v):
    if v.get("latent"):
        return voices.apk(v)
    return voices.encode(v)


def render_step(vlist, sentences, out, bundles, voices, threads, shard):
    i, n = shard
    runs = [r for k, r in enumerate(RUNS) if k % n == i]
    lat = {}
    for eng_lang, text_lang in runs:
        eng = Engine(bundles / f"pocket-tts-{eng_lang}", eng_lang, threads)
        t0, done = time.time(), 0
        for v in vlist:
            names = [out / "renders" / f"{eng_lang}.{text_lang}.{v['key']}.{s['id']}.wav" for s in sentences[text_lang]]
            if all(p.is_file() for p in names):
                continue
            if v["key"] not in lat:
                lat[v["key"]] = latent_of(voices, v)
            prompt = eng.prompt(lat[v["key"]])
            for s, p in zip(sentences[text_lang], names):
                if p.is_file():
                    continue
                pcm, meta = eng.render(prompt, s["model"], SEED, TEMPERATURE)
                meta.update(voice=v["key"], engine=eng_lang, text=text_lang, sentence=s["id"],
                            seconds=round(len(pcm) / SR, 2))
                write_wav(p, pcm)
                cache.write_atomic(p.with_suffix(".json"), json.dumps(meta, ensure_ascii=False))
                done += 1
        print(f"{eng_lang}/{text_lang}: {done} renders in {time.time() - t0:.0f} s", flush=True)


def prefill_step(vlist, out, bundles, voices, threads):
    path = out / "prefill.json"
    res = json.loads(path.read_text()) if path.is_file() else {}
    lat = {v["key"]: latent_of(voices, v) for v in vlist}
    for lang in PREFILL_LANGS:
        if lang in res:
            continue
        eng = Engine(bundles / f"pocket-tts-{lang}", lang, threads)
        caches = [e for e in eng.fm if eng._cache(e)]
        per_layer = [[] for _ in caches]
        for v in vlist:
            st, rows = eng.prompt(lat[v["key"]])
            for li, e in enumerate(caches):
                c = st[e["input_name"]]                       # [2 (k, v), 1, length, heads, dim]
                per_layer[li].append(c[1, 0, 1:rows].reshape(rows - 1, -1).astype(np.float64))
        res[lang] = [space_stats(x) for x in per_layer]
        print(lang, " ".join(f"L{k}:{s['contrast']:.3f}/{s['mean_cos']:.3f}" for k, s in enumerate(res[lang])), flush=True)
        cache.write_atomic(path, json.dumps(res, indent=1))


def score_step(vlist, out, threads):
    from render import local_path
    from score import Ecapa, WavLM, load16k
    items = [(f"clip.{v['key']}", local_path(v["clip"]["path"])) for v in vlist]
    items += [(p.stem, p) for p in sorted((out / "renders").glob("*.wav"))]
    for name, make in [("ecapa", Ecapa), ("wavlm", WavLM)]:
        path = out / "emb" / f"{name}.json"
        have = json.loads(path.read_text()) if path.is_file() else {}
        todo = [it for it in items if it[0] not in have]
        print(f"{name}: {len(todo)} of {len(items)} to embed", flush=True)
        if not todo:
            continue
        m = make(threads)
        for k, (key, p) in enumerate(todo, 1):
            have[key] = [round(float(x), 6) for x in m(load16k(p))]
            if k % 200 == 0:
                cache.write_atomic(path, json.dumps(have))
        cache.write_atomic(path, json.dumps(have))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("voices")
    ap.add_argument("sentences")
    ap.add_argument("out")
    ap.add_argument("--bundles", required=True)
    ap.add_argument("--latents", required=True)
    ap.add_argument("--steps", default="render,prefill,score")
    ap.add_argument("--threads", type=int, default=6)
    ap.add_argument("--shard", default="0/1")
    a = ap.parse_args()
    vlist = json.loads(Path(a.voices).read_text())
    sentences = json.loads(Path(a.sentences).read_text())["languages"]
    out, bundles = Path(a.out), Path(a.bundles)
    voices = Voices(a.latents, bundles / "encoder")
    shard = tuple(map(int, a.shard.split("/")))
    for step in a.steps.split(","):
        if step == "render":
            render_step(vlist, sentences, out, bundles, voices, a.threads, shard)
        elif step == "prefill":
            prefill_step(vlist, out, bundles, voices, a.threads)
        elif step == "score":
            score_step(vlist, out, a.threads)


if __name__ == "__main__":
    main()
