#!/usr/bin/env python3
"""How much speaker information each Pocket language's conditioning path keeps (#239). Weights only.

Matrix math on the shipped weights, no model is run, so it is fine on the hub. For every language
download it measures what the voice frames look like at each step the model reads them:

  latent [frames, 32]   the APK's shared latent (same for every language, #203)
  emb  = latent x W     W = the download's speaker projection [32, 1024]
  ln0  = LayerNorm(emb) with flow_lm_main's layer-0 norm1 (what attention reads first)
  k0, v0 = ln0 x W_k, ln0 x W_v   layer-0 attention keys and values (in_proj, int8, dequantized)

and per step:
  fisher       between-voice variance / within-voice (frame to frame) variance: how strongly the
               space separates speakers relative to what changes within one clip (scale free)
  contrast     RMS distance of each voice's mean from the grand mean / norm of the grand mean: how
               far voices stand out from the "average voice" direction the model also sees
  mean_cos     mean pairwise cosine of the 75 voice means (1 = every voice looks the same)
  eff_rank     participation ratio of the between-voice covariance's eigenvalues: how many
               directions the voices differ in
plus W's own spectrum, the voice frames' norm next to BOS and the text embeddings', and the int8
activation step at ln0 next to the between-voice spread (dynamic per-tensor quantization).

usage: weights.py BUNDLES_DIR LATENTS_BIN LATENTS_KT [--out weights.json]
BUNDLES_DIR holds pocket-tts-<lang>/{speaker_proj.npy, bos_before_voice.npy,
flow_lm_main_int8_dyncache.onnx, text_conditioner.onnx}.
needs: numpy, onnx
"""
import argparse
import json
import re
from pathlib import Path

import numpy as np

LANGS = ["en", "fr", "ja", "it", "de", "nl", "hi", "es", "pt"]


def load_latents(bin_path, kt_path):
    raw = Path(bin_path).read_bytes()
    out = {}
    for key, off, frames in re.findall(r'"([^"]+)" to PocketVoiceLatent\((\d+), (\d+)\)', Path(kt_path).read_text()):
        out[key] = np.frombuffer(raw, "<f4", count=int(frames) * 32, offset=int(off)).reshape(-1, 32).astype(np.float64)
    return out


def onnx_weights(path):
    import onnx
    from onnx import numpy_helper
    m = onnx.load(str(path))
    init = {i.name: i for i in m.graph.initializer}

    def get(n):
        return numpy_helper.to_array(init[n]).astype(np.float64)

    def deq(n):
        q = get(n + "_quantized")
        return (q - get(n + "_zero_point")) * get(n + "_scale")

    # layer-0 in_proj, fed by norm1's output: int8 (MatMulInteger) in most exports, fp32 in Hindi's
    in_proj = None
    for node in m.graph.node:
        if node.name == "/transformer/layers.0/self_attn/in_proj/MatMul_quant":
            in_proj = deq(node.input[1][: -len("_quantized")])
        elif node.name == "/transformer/layers.0/self_attn/in_proj/MatMul":
            in_proj = get(node.input[1])
    return {
        "norm1_w": get("flow_lm.transformer.layers.0.norm1.weight"),
        "norm1_b": get("flow_lm.transformer.layers.0.norm1.bias"),
        "in_proj": in_proj,
    }


def layer_norm(x, w, b, eps=1e-5):
    mu = x.mean(-1, keepdims=True)
    var = ((x - mu) ** 2).mean(-1, keepdims=True)
    return (x - mu) / np.sqrt(var + eps) * w + b


def space_stats(per_voice):
    """per_voice: list of [frames, d] arrays."""
    means = np.stack([v.mean(0) for v in per_voice])
    grand = means.mean(0)
    between = ((means - grand) ** 2).sum(1).mean()
    within = np.mean([((v - v.mean(0)) ** 2).sum(1).mean() for v in per_voice])
    n = means / np.linalg.norm(means, axis=1, keepdims=True)
    cos = n @ n.T
    iu = np.triu_indices(len(means), 1)
    ev = np.clip(np.linalg.eigvalsh(np.cov((means - grand).T)), 0, None)
    return {
        "fisher": float(between / within),
        "contrast": float(np.sqrt(between) / np.linalg.norm(grand)),
        "mean_cos": float(cos[iu].mean()),
        "eff_rank": float(ev.sum() ** 2 / (ev ** 2).sum()),
        "between_rms": float(np.sqrt(between)),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("bundles")
    ap.add_argument("latents_bin")
    ap.add_argument("latents_kt")
    ap.add_argument("--out", default="weights.json")
    a = ap.parse_args()
    lat = load_latents(a.latents_bin, a.latents_kt)
    keys = sorted(lat)
    voices = [lat[k] for k in keys]
    base = space_stats(voices)
    print(f"{len(keys)} voices; shared latent: " + " ".join(f"{k}={v:.3f}" for k, v in base.items()))
    res = {"voices": len(keys), "latent": base, "languages": {}}
    Ws = {}
    for lang in LANGS:
        d = Path(a.bundles) / f"pocket-tts-{lang}"
        W = np.load(d / "speaker_proj.npy").astype(np.float64)
        Ws[lang] = W
        bos = np.load(d / "bos_before_voice.npy").astype(np.float64).reshape(-1)
        ow = onnx_weights(d / "flow_lm_main_int8_dyncache.onnx")
        import onnx
        from onnx import numpy_helper
        tc = onnx.load(str(d / "text_conditioner.onnx"))
        text = numpy_helper.to_array(next(i for i in tc.graph.initializer if i.name.endswith("embed.weight")))
        s = np.linalg.svd(W, compute_uv=False)
        emb = [v @ W for v in voices]
        ln0 = [layer_norm(e, ow["norm1_w"], ow["norm1_b"]) for e in emb]
        q_w, k_w, v_w = np.split(ow["in_proj"], 3, axis=1)
        k0 = [x @ k_w for x in ln0]
        v0 = [x @ v_w for x in ln0]
        allln = np.concatenate(ln0)
        # DynamicQuantizeLinear: uint8 over [min(x,0), max(x,0)] of the whole tensor, step = range / 255
        step = (max(allln.max(), 0) - min(allln.min(), 0)) / 255
        r = {
            "W_fro": float(np.linalg.norm(W)),
            "W_sv": [round(float(x), 4) for x in s],
            "W_eff_rank": float(s.sum() ** 2 / (s ** 2).sum()),
            "W_sv_ratio_top_bottom": float(s[0] / s[-1]),
            "emb_frame_norm": float(np.mean([np.linalg.norm(e, axis=1).mean() for e in emb])),
            "bos_norm": float(np.linalg.norm(bos)),
            "text_emb_norm": float(np.linalg.norm(text[1:], axis=1).mean()),
            "ln0_int8_step": float(step),
            "emb": space_stats(emb), "ln0": space_stats(ln0), "k0": space_stats(k0), "v0": space_stats(v0),
        }
        r["ln0_between_rms_per_dim_over_step"] = r["ln0"]["between_rms"] / np.sqrt(1024) / step
        res["languages"][lang] = r
    # how far each W is from English's (all six Kyutai languages continue from the English teacher)
    for lang in LANGS:
        W, E = Ws[lang], Ws["en"]
        res["languages"][lang]["W_rel_dist_from_en"] = float(np.linalg.norm(W - E) / np.linalg.norm(E))
        res["languages"][lang]["W_cos_with_en"] = float((W * E).sum() / np.linalg.norm(W) / np.linalg.norm(E))
    Path(a.out).write_text(json.dumps(res, indent=1))
    cols = ["W_fro", "W_eff_rank", "W_rel_dist_from_en", "W_cos_with_en", "emb_frame_norm", "bos_norm", "text_emb_norm"]
    print("lang " + " ".join(f"{c:>14}" for c in cols))
    for lang in LANGS:
        r = res["languages"][lang]
        print(f"{lang:4} " + " ".join(f"{r[c]:14.3f}" for c in cols))
    for sp in ["emb", "ln0", "k0", "v0"]:
        print(f"-- {sp}: fisher contrast mean_cos eff_rank")
        for lang in LANGS:
            x = res["languages"][lang][sp]
            print(f"{lang:4} {x['fisher']:8.4f} {x['contrast']:8.4f} {x['mean_cos']:8.4f} {x['eff_rank']:8.2f}")
    print("-- ln0 between-voice RMS per dim / int8 step")
    for lang in LANGS:
        print(f"{lang:4} {res['languages'][lang]['ln0_between_rms_per_dim_over_step']:.3f}")


if __name__ == "__main__":
    main()
