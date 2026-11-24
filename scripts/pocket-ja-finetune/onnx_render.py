#!/usr/bin/env python3
"""#258: render items.py sets through a Pocket download with the voice roster's port of the app's PocketEngine
(scripts/voice-roster/render.py Engine: BOS + voice prefill, temperature 0.3, one Euler step, PocketEosGate with
Japanese's end on the first crossing, frame budget tokens / 3 + 2 s, chunk fade). Each voice is its clip prepared
as the app prepares a reference (make_voice_cache.preprocess) through --encoder cut before its speaker projection
(build_latents.cut), times the download's speaker_proj.npy: the same clip data-curator's renders cloned.
Text: data-curator gen.py's model_text (takuma104 normalize + a final stop; textja.py, JA_TRAIN set).

Layout (data-curator #154's, so its asr.py / score.py / eval_score.py read it):
  OUT/<tag>/<subdir>/<key>.wav and OUT/<tag>/<subdir>_gen.s<shard>.jsonl   (subdir: --subdir, else the set name)
Log rows carry key, frames, budget, no_eos (reached the budget without an EOS), silent, seconds.

usage: onnx_render.py --bundle DIR --encoder enc.onnx --out OUT --tag T --sets lab2,gaijin [--subdir voices]
       --seed 0 [--threads 4] [--shard i/n]
needs: numpy, onnx, onnxruntime, sentencepiece (the exporter venv)
"""
import argparse
import json
import os
import sys
import time
from pathlib import Path


HERE = Path(__file__).resolve().parent
for d in ("voice-roster", "voice-library", "pocket-bundle", "precision-check"):
    sys.path.insert(0, str(HERE.parent / d))
sys.path.insert(0, str(HERE))
import items as I  # noqa: E402
import render as R  # noqa: E402
from textja import model_text  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    for k in ("bundle", "encoder", "out", "tag", "sets"):
        ap.add_argument("--" + k, required=True)
    ap.add_argument("--subdir")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--shard", default="0/1")
    a = ap.parse_args()
    if "JA_TRAIN" not in os.environ:
        sys.exit("set JA_TRAIN to data-curator's ja_train/ (textja.py)")
    import onnx
    from build_latents import cut, run, session
    from make_voice_cache import preprocess
    eng = R.Engine(Path(a.bundle), "ja", a.threads)
    enc = session(cut(onnx.load(a.encoder)))
    prompts = {}
    i, n = map(int, a.shard.split("/"))
    for s in a.sets.split(","):
        sub = a.subdir or s
        d = Path(a.out) / a.tag / sub
        d.mkdir(parents=True, exist_ok=True)
        todo = [it for k, it in enumerate(I.items(s)) if k % n == i]
        with open(d.parent / f"{sub}_gen.{s}.s{i}.jsonl", "w", encoding="utf-8") as log:
            for it in todo:
                if it["prompt"] not in prompts:
                    lat = run(enc, preprocess(Path(it["prompt"]), {"sample_rate": eng.spec["sample_rate"]}))
                    prompts[it["prompt"]] = eng.prompt(lat)
                t0 = time.time()
                text = model_text(it["text"])
                pcm, meta = eng.render(prompts[it["prompt"]], text, a.seed, 0.3)
                R.write_wav(d / f"{it['key']}.wav", pcm)
                log.write(json.dumps({"key": it["key"], "text": text, "tokens": meta["tokens"], "frames": meta["frames"],
                                      "budget": meta["budget"], "eos_frame": meta["eos_frame"],
                                      "no_eos": not meta["stopped_on_eos"], "silent": len(pcm) < 0.1 * R.SR,
                                      "seconds": round(len(pcm) / R.SR, 3), "render_s": round(time.time() - t0, 2),
                                      "seed": a.seed}, ensure_ascii=False) + "\n")
        print(a.tag, s, len(todo), flush=True)
    print("OK onnx_render", a.tag, a.shard)


if __name__ == "__main__":
    main()
