#!/usr/bin/env python3
"""#258: render items.py sets with data-curator #154's PyTorch pipeline (its gen.py, read in place: temperature
0.3, one LSD step, cfg 1, EOS -4, 5 frames after EOS, budget tokens / 3 + 2 s, batch 32, seed set once per set,
deterministic batch order) on a given pocket-tts safetensors: the takuma104 base, or ckpt_to_safetensors.py's
export of a checkpoint. One gen.generate call per set, as lab2_gen.py and eval_gen.py make them, so seed 0 of
`lab2` with the 1,250 export reproduces data-curator's renders/lab2/raw/1250.

The model config is data-curator's japanese_6l.yaml with weights_path pointed at --weights; the trainer args are
the fine-tune run's args.yaml (runs/full) with model_config and run_dir pointed into --work (gen.load writes a temp
yaml there).

Layout as onnx_render.py: OUT/<tag>/<subdir>/<key>.wav and OUT/<tag>/<subdir>_gen.<set>.jsonl.
Run with data-curator's venv, PYTHONPATH=<its pocket-tts checkout>:<its scripts dir>, PYTHONDONTWRITEBYTECODE=1,
HF_HUB_OFFLINE=1 (and its ROCm settings for the GPU; RENDER_DEVICE=cpu for the CPU).
usage: pt_render.py --weights W.safetensors --work DIR --out OUT --tag T --sets lab2,gaijin [--subdir voices]
       --seeds 0,1,2   (tag gets -s<seed> when more than one seed)
"""
import argparse
import json
import os
import sys
from pathlib import Path

import torch
import yaml

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gen  # noqa: E402  data-curator's gen.py (on PYTHONPATH)
import items as I  # noqa: E402

DC = Path.home() / "coding/scratch/c154-japanese"


def main():
    ap = argparse.ArgumentParser()
    for k in ("weights", "work", "out", "tag", "sets", "seeds"):
        ap.add_argument("--" + k, required=True)
    ap.add_argument("--subdir")
    a = ap.parse_args()
    work = Path(a.work)
    work.mkdir(parents=True, exist_ok=True)
    mcfg = yaml.safe_load(open(DC / "configs/japanese_6l.yaml"))
    mcfg["weights_path"] = mcfg["weights_path_without_voice_cloning"] = str(Path(a.weights).resolve())
    (work / "model.yaml").write_text(yaml.safe_dump(mcfg, sort_keys=False, allow_unicode=True))
    targs = yaml.safe_load(open(DC / "runs/full/args.yaml"))
    targs["model_config"], targs["run_dir"] = str(work / "model.yaml"), str(work / "run")
    (work / "args.yaml").write_text(yaml.safe_dump(targs, sort_keys=False, allow_unicode=True))
    device = torch.device(os.environ.get("RENDER_DEVICE", "cuda"))
    model, mimi, _ = gen.load(work / "args.yaml", None, "base", device)
    seeds = [int(s) for s in a.seeds.split(",")]
    cache: dict = {}
    for seed in seeds:
        tag = a.tag if len(seeds) == 1 else f"{a.tag}-s{seed}"
        for s in a.sets.split(","):
            sub = a.subdir or s
            d = Path(a.out) / tag
            log = gen.generate(model, mimi, I.items(s), d / sub, batch_size=32, seed=seed, voices=cache)
            with open(d / f"{sub}_gen.{s}.jsonl", "w", encoding="utf-8") as f:
                for r in log:
                    f.write(json.dumps({**r, "seed": seed}, ensure_ascii=False) + "\n")
            print(tag, s, len(log), "no_eos", sum(r["no_eos"] for r in log), "silent", sum(r["silent"] for r in log), flush=True)
    print("OK pt_render", a.tag)


if __name__ == "__main__":
    main()
