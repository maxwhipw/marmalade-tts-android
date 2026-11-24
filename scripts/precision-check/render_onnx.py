#!/usr/bin/env python3
"""#257: render voices x sentences x seeds through one bundle variant with the voice roster's port of the
app's PocketEngine (scripts/voice-roster/render.py Engine: BOS + voice prefill, text, temperature 0.3,
one Euler step, PocketEosGate, chunk fade), voices from the APK's latents.bin x the bundle's projection.

A voice with no APK latent (withheld, e.g. ritsu) is its clip through `--encoder` cut before its projection
(build_latents.cut, as the roster does for clip voices). `--latents-npz` overrides voices with given latents
(e.g. fresh PyTorch encodes).

Layout (data-curator #154's, so its eval_score.py scores it): OUT/<tag>-s<seed>/voices/<voice>_<n>.wav,
plus OUT/<tag>-s<seed>/voices_gen.jsonl. Sentences: a TSV with a `text` column (row n = sentence n);
text is made model-ready by `--text` (a python file with model_text(str), e.g. data-curator gen.py's rule).

usage: render_onnx.py --bundle DIR --tag T --out OUT --latents latents.bin --latents-json latents.json
       --voices k1,k2 --clips voice=path,... --sentences render.tsv|DIR --seeds 0,1,2 [--encoder enc.onnx]
       [--latents-npz f.npz] [--threads 4] [--shard i/n] [--text textmod.py]
"""
import argparse
import csv
import hashlib
import importlib.util
import json
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "voice-roster"))
sys.path.insert(0, str(HERE.parent / "voice-library"))
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))
import render as R  # noqa: E402

LANG_OF = {"japanese": "ja", "hindi": "hi", "english": "en", "german": "de", "french": "fr", "spanish": "es",
           "italian": "it", "portuguese": "pt", "dutch": "nl"}


def load_text(path):
    if not path:
        return lambda t: t
    spec = importlib.util.spec_from_file_location("textmod", path)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m.model_text


def clip_latent(encoder, clip, sample_rate=24000):
    import onnx
    from build_latents import cut, run, session
    from make_voice_cache import preprocess
    sess = session(cut(onnx.load(str(encoder))))
    return run(sess, preprocess(Path(clip), {"sample_rate": sample_rate}))


def main():
    ap = argparse.ArgumentParser()
    for k in ("bundle", "tag", "out", "latents", "latents_json", "voices", "sentences", "seeds"):
        ap.add_argument("--" + k.replace("_", "-"), required=True)
    ap.add_argument("--clips", default="")
    ap.add_argument("--encoder")
    ap.add_argument("--latents-npz")
    ap.add_argument("--text")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--shard", default="0/1")
    ap.add_argument("--temperature", type=float, default=0.3)
    a = ap.parse_args()
    model_text = load_text(a.text)
    bundle = Path(a.bundle)
    spec = json.loads((bundle / "bundle.json").read_text())
    eng = R.Engine(bundle, LANG_OF[spec["language"].split("_")[0]], a.threads)   # english_2026-09 -> en
    def sentences_for(v):
        """--sentences is one TSV for every voice, or a directory of <voice>.tsv (per-voice words)."""
        p = Path(a.sentences)
        p = p / f"{v}.tsv" if p.is_dir() else p
        return [r["text"] for r in csv.DictReader(open(p, encoding="utf-8"), delimiter="\t")]
    index = json.loads(Path(a.latents_json).read_text())["voices"]
    raw = Path(a.latents).read_bytes()
    clips = dict(kv.split("=", 1) for kv in a.clips.split(",") if kv)
    fresh = dict(np.load(a.latents_npz)) if a.latents_npz else {}
    i, n = map(int, a.shard.split("/"))
    voices = [v for k, v in enumerate(a.voices.split(",")) if k % n == i]
    seeds = [int(s) for s in a.seeds.split(",")]
    for v in voices:
        if v in fresh:
            lat, src = fresh[v].astype(np.float32), "npz"
        elif v in index:
            at = index[v]
            lat = np.frombuffer(raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32).copy()
            if hashlib.sha256(lat.tobytes()).hexdigest() != at["sha256"]:
                raise SystemExit(f"{v}: latent sha mismatch")
            src = "apk"
        else:
            lat, src = clip_latent(a.encoder, clips[v], spec["sample_rate"]), "clip+encoder"
        prompt = eng.prompt(lat)
        for seed in seeds:
            d = Path(a.out) / f"{a.tag}-s{seed}" / "voices"
            d.mkdir(parents=True, exist_ok=True)
            log = open(d.parent / f"voices_gen.{v}.jsonl", "w", encoding="utf-8")
            for k, s in enumerate(sentences_for(v)):
                t0 = time.time()
                text = model_text(s)
                pcm, meta = eng.render(prompt, text, seed, a.temperature)
                R.write_wav(d / f"{v}_{k}.wav", pcm)
                meta.update(key=f"{v}_{k}", voice=v, text=text, seed=seed, voice_source=src,
                            seconds=round(len(pcm) / R.SR, 2), render_s=round(time.time() - t0, 2),
                            no_eos=not meta["stopped_on_eos"])
                log.write(json.dumps(meta, ensure_ascii=False) + "\n")
            log.close()
            print(a.tag, v, seed, src, flush=True)
    print("OK render", a.tag, a.shard)


if __name__ == "__main__":
    main()
