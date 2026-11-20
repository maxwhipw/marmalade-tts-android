#!/usr/bin/env python3
"""How far each Pocket language's weights moved from English (#239). Matrix math only, hub-safe.

Kyutai's languages continue from the English teacher; if a language's 6-layer student still sits
close to English's, the per-tensor cosine is high and the relative distance tells how far its
fine-tune went. Two passes:

  fp32  Kyutai's checkpoints (model.safetensors) against both English releases, grouped by part:
        transformer (attention + MLP + norms), flow_net, speaker_proj, input_linear, out_eos
  int8  every shipped download (flow_lm_main_int8_dyncache.onnx, same export, same initializer
        names) against the English download: covers the community Japanese and Hindi too

usage: drift.py --fp32 LANG=PATH ... --ref NAME=PATH ... | --int8 BUNDLES_DIR
needs: numpy, onnx (int8)
"""
import argparse
import json
from pathlib import Path

import numpy as np

GROUPS = {
    "transformer": lambda k: "flow_lm.transformer." in k,
    "flow_net": lambda k: "flow_lm.flow_net." in k,
    "speaker_proj": lambda k: k == "flow_lm.speaker_proj_weight",
    "input_linear": lambda k: k == "flow_lm.input_linear.weight",
    "out_eos": lambda k: k.startswith("flow_lm.out_eos"),
}


def read_safetensors(path):
    """name -> float32 array; reads bfloat16 too (Kyutai ships bf16, numpy has no bf16 dtype)."""
    raw = Path(path).read_bytes()
    n = int.from_bytes(raw[:8], "little")
    head = json.loads(raw[8:8 + n])
    out = {}
    for k, v in head.items():
        if k == "__metadata__":
            continue
        a, b = v["data_offsets"]
        buf = raw[8 + n + a: 8 + n + b]
        if v["dtype"] == "BF16":
            x = (np.frombuffer(buf, "<u2").astype(np.uint32) << 16).view(np.float32)
        else:
            x = np.frombuffer(buf, {"F32": "<f4", "F16": "<f2"}[v["dtype"]]).astype(np.float32)
        out[k] = x.reshape(v["shape"])
    return out


class Acc:
    """Running dot products, so two whole checkpoints never sit in float64 at once."""

    def __init__(self):
        self.ab = self.aa = self.bb = self.dd = 0.0

    def add(self, a, b):
        a, b = a.astype(np.float64).ravel(), b.astype(np.float64).ravel()
        self.ab += a @ b
        self.aa += a @ a
        self.bb += b @ b
        self.dd += (a - b) @ (a - b)

    def result(self):
        return {"rel_dist": float(np.sqrt(self.dd / self.bb)), "cos": float(self.ab / np.sqrt(self.aa * self.bb))}


def fp32(langs, refs):
    out = {lang: {} for lang in langs}
    for rname, rp in refs.items():
        ref = read_safetensors(rp)
        for lang, p in langs.items():
            W = read_safetensors(p)
            for g, f in GROUPS.items():
                acc, n = Acc(), 0
                for k in sorted(W):
                    if f(k) and k in ref and W[k].shape == ref[k].shape:
                        acc.add(W[k], ref[k])
                        n += 1
                if n:
                    out[lang][f"{g}~{rname}"] = acc.result()
            del W
        del ref
    return out


def int8(bundles):
    import onnx
    from onnx import numpy_helper

    def weights(lang):
        m = onnx.load(str(Path(bundles) / f"pocket-tts-{lang}" / "flow_lm_main_int8_dyncache.onnx"))
        init = {i.name: numpy_helper.to_array(i) for i in m.graph.initializer}
        out = {}
        for n in init:
            if n.endswith("_quantized"):
                b = n[: -len("_quantized")]
                out[b] = ((init[n].astype(np.float32) - init[b + "_zero_point"]) * init[b + "_scale"]).astype(np.float32)
            elif n.startswith("flow_lm.transformer.") or n.startswith("onnx::MatMul_") and not (
                    n.endswith("_scale") or n.endswith("_zero_point")):
                out[n] = init[n]
        return out

    en = weights("en")
    out = {}
    for lang in ["fr", "ja", "it", "de", "nl", "hi", "es", "pt"]:
        W = weights(lang)
        ks = sorted(k for k in W if k in en and W[k].shape == en[k].shape and W[k].ndim == 2 and W[k].shape[0] > 32)
        acc = Acc()
        for k in ks:
            acc.add(W[k], en[k])
        out[lang] = {"transformer_matmuls~en": acc.result(), "tensors": len(ks)}
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--fp32", nargs="*", default=[])
    ap.add_argument("--ref", nargs="*", default=[])
    ap.add_argument("--int8")
    ap.add_argument("--out", default="drift.json")
    a = ap.parse_args()
    res = {}
    if a.fp32:
        res["fp32"] = fp32(dict(x.split("=", 1) for x in a.fp32), dict(x.split("=", 1) for x in a.ref))
        for lang, d in res["fp32"].items():
            print(lang, " ".join(f"{k}: d={v['rel_dist']:.3f} cos={v['cos']:.3f}" for k, v in d.items()))
    if a.int8:
        res["int8"] = int8(a.int8)
        for lang, d in res["int8"].items():
            v = d["transformer_matmuls~en"]
            print(f"int8 {lang}: {d['tensors']} matmuls d={v['rel_dist']:.3f} cos={v['cos']:.3f}")
    Path(a.out).write_text(json.dumps(res, indent=1))


if __name__ == "__main__":
    main()
