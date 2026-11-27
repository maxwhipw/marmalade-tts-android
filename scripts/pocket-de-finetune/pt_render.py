#!/usr/bin/env python3
"""#261: render items.py's lab set with data-curator #192's PyTorch renderer (its render192.py, read in place and
imported: EMA weights, temperature 0.3, 1 LSD step, cfg 1, EOS -4, and its port of the app's end rule, EosGate +
framesAfterEos + the 40 ms fade) on the base German 6L or a checkpoint of a #192 run, for several seeds.

Seed 0 is render192.py's own seed per item (crc32("<voice>|<n>")), so pt-base-s0 must reproduce #192's
renders/rbase/base files sample for sample (parity_table.py checks); seed s > 0 is crc32("<voice>|<n>|<s>").

Layout as onnx_render.py: OUT/<tag>-s<seed>/<voice>_<n>.wav, OUT/logs/<tag>-s<seed>.jsonl (frames, the first and
the confirmed EOS crossing, the ignored ones).
Run with #192's trainer venv, PYTHONPATH=<its pocket-tts checkout>:<render192.py's dir>, PYTHONDONTWRITEBYTECODE=1,
HF_HUB_OFFLINE=1 (and data-curator's ROCm settings for the GPU; RENDER_DEVICE=cpu for the CPU).
usage: pt_render.py --run DIR --ckpt base|<step> --out OUT --tag T --seeds 0,1,2
"""
import argparse
import json
import os
import sys
import zlib
from pathlib import Path

import sphn
import torch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import items as I  # noqa: E402
import render192 as R  # noqa: E402  data-curator's, on PYTHONPATH
from training.args import load_args  # noqa: E402
from training.eval.librispeech import latents_to_wav, load_mono, load_run  # noqa: E402
from training.modules.builders import build_models  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    for k in ("run", "ckpt", "out", "tag", "seeds"):
        ap.add_argument("--" + k, required=True)
    a = ap.parse_args()
    run_dir = Path(a.run)
    device = torch.device(os.environ.get("RENDER_DEVICE", "cuda"))
    if a.ckpt == "base":   # render192.py's "base": start_from_pretrained, the released weights
        args = load_args(run_dir / "args.yaml")
        args.distill_cfg_coef = 0.0
        model, mimi, _ = build_models(args)
        model, mimi = model.to(device).eval(), mimi.to(device)
    else:
        model, mimi, _ = load_run(run_dir, device, use_ema=True, checkpoint=run_dir / f"checkpoint_{int(a.ckpt):08d}.pt")
    tokenize = model.flow_lm.conditioner.tokenizer.encode
    its = I.items()
    voices = {}
    for it in its:
        if it["voice"] not in voices:
            with torch.no_grad():
                voices[it["voice"]] = mimi.encode_to_latent(load_mono(it["prompt"], mimi.sample_rate)[None, None].to(device))[0]
    (Path(a.out) / "logs").mkdir(parents=True, exist_ok=True)
    sr = int(mimi.sample_rate)
    for seed in (int(s) for s in a.seeds.split(",")):
        d = Path(a.out) / f"{a.tag}-s{seed}"
        d.mkdir(parents=True, exist_ok=True)
        with open(Path(a.out) / "logs" / f"{a.tag}-s{seed}.jsonl", "w", encoding="utf-8") as log:
            for it in its:
                base = f"{it['voice']}|{it['n']}"
                torch.manual_seed(zlib.crc32((base if seed == 0 else f"{base}|{seed}").encode()))
                with torch.no_grad():
                    lat, info = R.generate_app_end(model, torch.tensor(tokenize(it["model_text"]), dtype=torch.long),
                                                   voices[it["voice"]], it["text"])
                    wav = latents_to_wav(mimi, lat, device)
                row = {"key": it["key"], "seed": seed, **info, "silent": wav is None}
                if wav is not None:
                    wav = R.fade_out(wav, sr)
                    sphn.write_wav(str(d / f"{it['key']}.wav"), wav.float().cpu().numpy(), sr)
                    row["seconds"] = round(wav.shape[-1] / sr, 3)
                row["no_eos"] = info["fired_at"] < 0
                log.write(json.dumps(row) + "\n")
        print(a.tag, seed, len(its), flush=True)
    print("OK pt_render", a.tag)


if __name__ == "__main__":
    main()
