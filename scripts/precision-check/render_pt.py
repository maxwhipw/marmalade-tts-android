#!/usr/bin/env python3
"""#257 (Japanese): data-curator #154's PyTorch pipeline (its gen.py, read in place) on the released takuma104
weights, rendering the same voices x sentences x seeds with two voice latents:
  pt-fresh  the clip encoded fresh by mimi.encode_to_latent (data-curator's "Before" way)
  pt-apk    our APK latent (latents.bin; a voice without one: the clip through the ONNX encoder cut, as the roster)
and the latent check: APK latent vs fresh latent (frames, cosine, relative difference), the shipped
speaker_proj.npy vs the model's speaker_proj_weight, and the shipped BOS vs bos_before_voice.

Run with data-curator's venv, PYTHONPATH=<its pocket-tts checkout>:<its scripts dir>, PYTHONDONTWRITEBYTECODE=1,
HF_HUB_OFFLINE=1, from any cwd.
usage: render_pt.py --config base.yaml --out OUT --voices-tsv eval_voices.tsv --voices k1,.. --sentences render.tsv
       --seeds 0,1,2 --latents latents.bin --latents-json latents.json --bundle shipped_dir --encoder-latents enc.npz
"""
import argparse
import csv
import json
from pathlib import Path

import numpy as np
import torch

import gen  # data-curator's gen.py (on PYTHONPATH)


def main():
    ap = argparse.ArgumentParser()
    for k in ("config", "out", "voices_tsv", "voices", "sentences", "seeds", "latents", "latents_json", "bundle"):
        ap.add_argument("--" + k.replace("_", "-"), required=True)
    ap.add_argument("--encoder-latents", default="")
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--tags", default="pt-fresh,pt-apk")
    ap.add_argument("--skip-check", action="store_true")
    a = ap.parse_args()
    torch.set_num_threads(a.threads)
    dev = torch.device("cpu")
    out = Path(a.out)
    model, mimi, _ = gen.load(Path(a.config), None, "base", dev)
    fl = model.flow_lm
    keys = a.voices.split(",")
    refs = {r["key"]: str(Path(r["ref"]).expanduser())
            for r in csv.DictReader(open(a.voices_tsv, encoding="utf-8"), delimiter="\t")}
    def sentences_for(v):
        """--sentences is one TSV for every voice, or a directory of <voice>.tsv (per-voice words)."""
        p = Path(a.sentences)
        p = p / f"{v}.tsv" if p.is_dir() else p
        return [r["text"] for r in csv.DictReader(open(p, encoding="utf-8"), delimiter="\t")]
    index = json.loads(Path(a.latents_json).read_text())["voices"]
    raw = Path(a.latents).read_bytes()
    enc = dict(np.load(a.encoder_latents)) if a.encoder_latents else {}

    report = {}
    W = fl.speaker_proj_weight.detach().float().numpy()          # [1024, 32]
    P = np.load(Path(a.bundle) / "speaker_proj.npy")              # [32, 1024]
    report["speaker_proj"] = {"model_shape": list(W.shape), "npy_shape": list(P.shape),
                              "max_abs_diff_vs_model_T": float(np.abs(W.T - P).max())}
    B = fl.bos_before_voice.detach().float().numpy().reshape(-1)
    Bn = np.load(Path(a.bundle) / "bos_before_voice.npy").reshape(-1)
    report["bos_max_abs_diff"] = float(np.abs(B - Bn).max())

    fresh, ours = {}, {}
    for v in keys:
        fresh[v] = gen.voice_latent(mimi, refs[v], dev).float()
        if v in index:
            at = index[v]
            o = np.frombuffer(raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32).copy()
            src = "apk"
        else:
            o, src = enc[v], "clip+onnx-encoder"
        ours[v] = torch.from_numpy(o)
        f = fresh[v].numpy()
        n = min(len(f), len(o))
        cos = float((f[:n] * o[:n]).sum() / (np.linalg.norm(f[:n]) * np.linalg.norm(o[:n])))
        ef, eo = f[:n] @ W.T, o[:n] @ W.T                       # the embeddings the transformer sees
        report[v] = {"source": src, "frames_fresh": len(f), "frames_ours": len(o), "latent_cosine": cos,
                     "latent_rel_max_diff": float(np.abs(f[:n] - o[:n]).max() / np.abs(f[:n]).max()),
                     "embedding_rel_max_diff": float(np.abs(ef - eo).max() / np.abs(ef).max())}
        print(v, report[v], flush=True)
    if not a.skip_check:
        np.savez(out / "fresh_latents.npz", **{v: fresh[v].numpy() for v in keys})
        (out / "latent_check.json").write_text(json.dumps(report, indent=1) + "\n")

    for tag, lat in (("pt-fresh", fresh), ("pt-apk", ours)):
        if tag not in a.tags.split(","):
            continue
        for seed in [int(s) for s in a.seeds.split(",")]:
            d = out / f"{tag}-s{seed}"
            items = [{"key": f"{v}_{k}", "text": s, "prompt": refs[v]} for v in keys for k, s in enumerate(sentences_for(v))]
            log = gen.generate(model, mimi, items, d / "voices", batch_size=32, seed=seed,
                               voices={refs[v]: lat[v] for v in keys})
            with open(d / "voices_gen.jsonl", "w", encoding="utf-8") as fh:
                for r in log:
                    fh.write(json.dumps(r, ensure_ascii=False) + "\n")
            print(tag, seed, len(log), "no_eos", sum(r["no_eos"] for r in log), flush=True)
    print("OK render_pt")


if __name__ == "__main__":
    main()
