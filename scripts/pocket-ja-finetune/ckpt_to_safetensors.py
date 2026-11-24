#!/usr/bin/env python3
"""#258: a data-curator #154 trainer checkpoint -> a pocket-tts model.safetensors (the format takuma104 ships and
KevinAHM's ONNX exporter reads), with the EMA weights, through the trainer's own export_pocket_safetensors (the
call its save_checkpoint makes for run_dir/model.safetensors).

EMA, not raw: every render Max heard loaded the checkpoint with load_run(..., use_ema=True) (gen.load).

Checks, printed as JSON (a failed one exits non-zero):
  sha256       the checkpoint's sha256 equals --sha (data-curator's hand-off)
  same_as_gen  every flow_lm / mimi tensor equals the model gen.load builds (load_run, use_ema=True)
  vs_base      key set and shapes equal the base safetensors (--base); per module group, how many tensors moved
               and the largest change, so the frozen parts (flow head, Mimi) can be seen untouched
  reproduce    with --reproduce STEP FILE: the same export of checkpoint STEP equals FILE tensor for tensor
               (the run's own model.safetensors, written by the trainer at its last step)

Run with data-curator's venv, PYTHONPATH=<its pocket-tts checkout>, PYTHONDONTWRITEBYTECODE=1, HF_HUB_OFFLINE=1.
usage: ckpt_to_safetensors.py <run dir> <step> <out.safetensors> --sha SHA --base base.safetensors
       [--reproduce 2000 <run dir>/model.safetensors]
"""
import argparse
import hashlib
import json
import sys
from collections import defaultdict
from pathlib import Path

import safetensors.torch
import torch


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def export(run_dir: Path, step: int, out: Path):
    from training.args import load_args
    from training.checkpointing import EMA, export_pocket_safetensors, load_checkpoint
    from training.modules.builders import build_models
    args = load_args(run_dir / "args.yaml")
    args.distill_cfg_coef = 0.0          # as load_run: the teacher only shapes the training loss
    model, mimi, _ = build_models(args)
    ema = EMA(model, 1.0)
    got = load_checkpoint(run_dir / f"checkpoint_{step:08d}.pt", model, ema=ema)
    if got != step:
        sys.exit(f"checkpoint says step {got}, not {step}")
    export_pocket_safetensors(out, model.flow_lm, mimi, ema)


def group(key: str) -> str:
    parts = key.split(".")
    return ".".join(parts[:2]) if parts[0] == "mimi" else ".".join(parts[:3] if parts[1] == "transformer" else parts[:2])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("run_dir", type=Path)
    ap.add_argument("step", type=int)
    ap.add_argument("out", type=Path)
    ap.add_argument("--sha", required=True)
    ap.add_argument("--base", type=Path, required=True)
    ap.add_argument("--reproduce", nargs=2)
    a = ap.parse_args()
    torch.set_num_threads(8)
    report, ok = {}, True
    ckpt = a.run_dir / f"checkpoint_{a.step:08d}.pt"
    report["sha256"] = {"file": str(ckpt), "ok": sha256(ckpt) == a.sha}
    ok &= report["sha256"]["ok"]

    export(a.run_dir, a.step, a.out)
    new = safetensors.torch.load_file(str(a.out))

    # The model data-curator's gen.load renders with (load_run, EMA applied).
    from training.eval.librispeech import load_run
    model, mimi, _ = load_run(a.run_dir, torch.device("cpu"), use_ema=True, checkpoint=ckpt)
    ref = {f"flow_lm.{k}": v for k, v in model.flow_lm.state_dict().items()}
    ref.update({f"mimi.{k}": v for k, v in mimi.state_dict().items()})
    diff = [k for k in ref if k not in new or not torch.equal(ref[k].float().cpu(), new[k].float())]
    report["same_as_gen"] = {"tensors": len(ref), "exported": len(new), "differ": diff[:20], "ok": not diff and len(ref) == len(new)}
    ok &= report["same_as_gen"]["ok"]

    base = safetensors.torch.load_file(str(a.base))
    report["vs_base"] = {"base_sha256": sha256(a.base), "same_keys": set(base) == set(new),
                         "only_base": sorted(set(base) - set(new))[:20], "only_new": sorted(set(new) - set(base))[:20],
                         "shape_mismatch": [k for k in base if k in new and base[k].shape != new[k].shape][:20]}
    ok &= report["vs_base"]["same_keys"] and not report["vs_base"]["shape_mismatch"]
    groups = defaultdict(lambda: {"tensors": 0, "moved": 0, "max_abs": 0.0})
    for k in sorted(set(base) & set(new)):
        g = groups[group(k)]
        g["tensors"] += 1
        d = float((base[k].float() - new[k].float()).abs().max()) if base[k].numel() else 0.0
        if d > 0:
            g["moved"] += 1
            g["max_abs"] = max(g["max_abs"], d)
    report["vs_base"]["groups"] = dict(groups)

    if a.reproduce:
        step, theirs = int(a.reproduce[0]), Path(a.reproduce[1])
        tmp = a.out.with_name(f"reproduce_{step}.safetensors")
        export(a.run_dir, step, tmp)
        x, y = safetensors.torch.load_file(str(tmp)), safetensors.torch.load_file(str(theirs))
        bad = [k for k in y if k not in x or not torch.equal(x[k], y[k])]
        report["reproduce"] = {"step": step, "file": str(theirs), "tensors": len(y), "differ": bad[:20],
                               "bytes_equal": tmp.read_bytes() == theirs.read_bytes(),
                               "ok": not bad and set(x) == set(y)}
        ok &= report["reproduce"]["ok"]
        tmp.unlink()

    report["out"] = {"file": str(a.out), "sha256": sha256(a.out)}
    print(json.dumps(report, indent=1))
    if not ok:
        sys.exit("CHECK FAILED")
    print("OK ckpt_to_safetensors")


if __name__ == "__main__":
    main()
