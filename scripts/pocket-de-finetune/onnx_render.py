#!/usr/bin/env python3
"""#261: render items.py's lab set through a Pocket download with the voice roster's port of the app's PocketEngine
(scripts/voice-roster/render.py Engine: BOS + voice prefill, temperature 0.3, one Euler step, PocketEosGate with
German's rule, frame budget tokens / 3 + 2 s, the 40 ms chunk fade).

The voice, by --voice:
  clip  its reference clip prepared as the app prepares one (make_voice_cache.preprocess) through --encoder cut before
        its speaker projection (build_latents.cut), times the download's speaker_proj.npy: the clip #192's PyTorch
        renders cloned
  apk   the APK's shared latent (assets/pocket-voices/latents.bin, scripts/voice-library/latents.json), sha256 checked: what the
        app speaks with

Layout (#192's, so data-curator's eval_score.py reads it): OUT/<tag>-s<seed>/<voice>_<n>.wav, and per shard
OUT/logs/<tag>-s<seed>.<i>.jsonl (frames, budget, eos frame, no_eos, seconds, peak).
Seeds: each item's numpy seed is crc32("<key>|<seed>").

usage: onnx_render.py --bundle DIR --voice clip|apk --out OUT --tag T --seeds 0,1,2 [--encoder enc.onnx]
       [--threads 4] [--shard i/n]
needs: numpy, onnx, onnxruntime, sentencepiece, soundfile (the exporter venv)
"""
import argparse
import hashlib
import json
import sys
import time
import zlib
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
for d in ("voice-roster", "voice-library", "pocket-bundle"):
    sys.path.insert(0, str(HERE.parent / d))
sys.path.insert(0, str(HERE))
import items as I  # noqa: E402
import render as R  # noqa: E402


def apk_latent(key: str) -> np.ndarray:
    at = json.loads((REPO / "scripts/voice-library/latents.json").read_text())["voices"][key]
    raw = (REPO / "app/src/main/assets/pocket-voices/latents.bin").read_bytes()
    lat = np.frombuffer(raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32).copy()
    if hashlib.sha256(lat.tobytes()).hexdigest() != at["sha256"]:
        raise SystemExit(f"{key}: APK latent sha256 mismatch")
    return lat


def main():
    ap = argparse.ArgumentParser()
    for k in ("bundle", "voice", "out", "tag", "seeds"):
        ap.add_argument("--" + k, required=True)
    ap.add_argument("--encoder")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--shard", default="0/1")
    a = ap.parse_args()
    eng = R.Engine(Path(a.bundle), "de", a.threads)
    if a.voice == "clip":
        import onnx
        from build_latents import cut, run, session
        from make_voice_cache import preprocess
        enc = session(cut(onnx.load(a.encoder)))
        latent = lambda it: run(enc, preprocess(Path(it["prompt"]), {"sample_rate": eng.spec["sample_rate"]}))  # noqa: E731
    elif a.voice == "apk":
        latent = lambda it: apk_latent(it["voice"])  # noqa: E731
    else:
        sys.exit("--voice clip|apk")
    i, n = map(int, a.shard.split("/"))
    todo = [it for k, it in enumerate(I.items()) if k % n == i]
    prompts = {}
    (Path(a.out) / "logs").mkdir(parents=True, exist_ok=True)
    for seed in (int(s) for s in a.seeds.split(",")):
        d = Path(a.out) / f"{a.tag}-s{seed}"
        d.mkdir(parents=True, exist_ok=True)
        with open(Path(a.out) / "logs" / f"{a.tag}-s{seed}.{i}.jsonl", "w", encoding="utf-8") as log:
            for it in todo:
                if it["voice"] not in prompts:
                    prompts[it["voice"]] = eng.prompt(latent(it))
                t0 = time.time()
                pcm, meta = eng.render(prompts[it["voice"]], it["model_text"], zlib.crc32(f"{it['key']}|{seed}".encode()), 0.3)
                R.write_wav(d / f"{it['key']}.wav", pcm)
                log.write(json.dumps({"key": it["key"], "text": it["model_text"], **meta, "no_eos": not meta["stopped_on_eos"],
                                      "seconds": round(len(pcm) / R.SR, 3), "render_s": round(time.time() - t0, 2),
                                      "seed": seed, "voice_source": a.voice}, ensure_ascii=False) + "\n")
        print(a.tag, seed, len(todo), flush=True)
    print("OK onnx_render", a.tag, a.shard)


if __name__ == "__main__":
    main()
