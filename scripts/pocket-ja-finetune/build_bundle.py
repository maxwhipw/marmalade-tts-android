#!/usr/bin/env python3
"""#258: a v35-layout Japanese Pocket download from a fresh ONNX export, built the way the shipped one was, and a
per-component diff against the shipped download.

The shipped pocket-tts-ja (engines v35, pocket-tts-ja-v2026_11b) came from #172's build_bundle.py (main: every
MatMul dynamic int8, then edit_cache.py main; decoder: the export's own Japanese Mimi decoder through
edit_cache.py mimi; flow head, text conditioner, BOS, tokenizer: the export's files) and #203's build_bundles.py
(no encoder or voices; speaker_proj.npy = the weight of the encoder's final MatMul; NOTICE.md; tar sorted, owner
0, mtime 0, gzip -n -9). This script does the same in one step:

  flow_lm_main_int8_dyncache.onnx  quantize_dynamic(MatMul, QInt8, every MatMul) of the shape-inferred export,
                                   then edit_cache.py main
  mimi_decoder_dyncache.onnx       edit_cache.py mimi on the export's decoder
  flow_lm_flow.onnx text_conditioner.onnx bos_before_voice.npy tokenizer.model   the export's, copied
  speaker_proj.npy                 build_latents.projection of the export's mimi_encoder; the encoder's other
                                   weights must equal --encoder-ref's (so the APK's shared latents still apply)
  bundle.json                      the shipped one (same files, manifests and text keys; checked against the
                                   export's state manifests)
  NOTICE.md                        the shipped one, or with --model-credit, its model line rewritten

With --name pocket-tts-ja and no --model-credit, a takuma104 export must rebuild the shipped archive byte for
byte (the recipe check). diff.json: per file, byte equality with the shipped download, and for ONNX/npy files
how many weights differ and by how much.

usage: build_bundle.py --export DIR --shipped DIR --out DIR --name NAME --edit-cache edit_cache.py
                       [--encoder-ref enc.onnx] [--model-credit TEXT]
needs: onnx, onnxruntime 1.28.0, numpy (the exporter venv); scripts/voice-library on the path (build_latents)
"""
import argparse
import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np
import onnx
from onnx import numpy_helper
from onnxruntime.quantization import QuantType, quantize_dynamic

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "voice-library"))
from build_latents import fingerprint, projection  # noqa: E402

COPIED = ["flow_lm_flow.onnx", "text_conditioner.onnx", "bos_before_voice.npy", "tokenizer.model"]
MAIN, DEC, PROJ = "flow_lm_main_int8_dyncache.onnx", "mimi_decoder_dyncache.onnx", "speaker_proj.npy"


def check(ok, msg):
    if not ok:
        sys.exit(msg)


def sha256(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def weights(path: Path):
    return {i.name: numpy_helper.to_array(i) for i in onnx.load(str(path)).graph.initializer}


def compare(a: Path, b: Path) -> dict:
    """Byte equality, and for weights files which tensors differ."""
    r = {"bytes_equal": a.read_bytes() == b.read_bytes(), "sha256": sha256(a)}
    if r["bytes_equal"]:
        return r
    if a.suffix == ".onnx":
        x, y = weights(a), weights(b)
        shared = sorted(set(x) & set(y))
        moved = {k: float(np.abs(x[k].astype(np.float64) - y[k].astype(np.float64)).max())
                 for k in shared if x[k].shape == y[k].shape and x[k].size and not np.array_equal(x[k], y[k])}
        r.update(initializers=len(x), shipped_initializers=len(y), shared=len(shared), differ=len(moved),
                 max_abs_diff=max(moved.values()) if moved else 0.0,
                 largest=sorted(moved, key=moved.get, reverse=True)[:5])
    elif a.suffix == ".npy":
        x, y = np.load(a), np.load(b)
        r.update(shape=list(x.shape), max_abs_diff=float(np.abs(x - y).max()) if x.shape == y.shape else "shape",
                 rel_max_diff=float(np.abs(x - y).max() / np.abs(y).max()) if x.shape == y.shape else "shape")
    return r


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--export", type=Path, required=True)
    ap.add_argument("--shipped", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--name", required=True)
    ap.add_argument("--edit-cache", type=Path, required=True)
    ap.add_argument("--encoder-ref", type=Path)
    ap.add_argument("--model-credit")
    a = ap.parse_args()
    py = sys.executable
    out = a.out / a.name
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    work = a.out / f"_work-{a.name}"
    work.mkdir(parents=True, exist_ok=True)

    # flow_lm_main: every MatMul int8 (#172's Japanese recipe), then the symbolic cache axis.
    m = onnx.shape_inference.infer_shapes(onnx.load(str(a.export / "flow_lm_main.onnx")))
    shaped, q = work / "flow_lm_main.shaped.onnx", work / "flow_lm_main_int8.onnx"
    onnx.save(m, str(shaped))
    quantize_dynamic(model_input=str(shaped), model_output=str(q), weight_type=QuantType.QInt8,
                     op_types_to_quantize=["MatMul"], nodes_to_quantize=None,
                     extra_options={"ForceQuantizeNoType": True, "DefaultTensorType": 1})
    shaped.unlink()
    subprocess.run([py, str(a.edit_cache), "main", str(q), str(out / MAIN)], check=True)
    n_int8 = sum(n.op_type == "MatMulInteger" for n in onnx.load(str(out / MAIN)).graph.node)
    check(n_int8 == 26, f"expected 26 int8 MatMuls (12 MLP + 14 attention/projections), got {n_int8}")
    subprocess.run([py, str(a.edit_cache), "mimi", str(a.export / "mimi_decoder.onnx"), str(out / DEC)], check=True)
    for f in COPIED:
        shutil.copy2(a.export / f, out / f)

    enc = onnx.load(str(a.export / "mimi_encoder.onnx"))
    node, w = projection(enc)
    spec = json.loads((a.shipped / "bundle.json").read_text())
    check(w.shape == (32, spec["conditioning_dim"]), f"speaker projection {w.shape}")
    if a.encoder_ref:
        ref = onnx.load(str(a.encoder_ref))
        check(fingerprint(enc, node.input[1]) == fingerprint(ref, projection(ref)[0].input[1]),
              "the encoder's weights before the speaker projection differ from --encoder-ref: the APK latents won't fit")
    np.save(out / PROJ, w.astype("<f4"))

    exp = json.loads((a.export / "bundle.json").read_text())
    for k in ("flow_lm_state_manifest", "mimi_state_manifest", "sample_rate", "frame_rate", "latent_dim",
              "conditioning_dim", "max_token_per_chunk", "insert_bos_before_voice"):
        check(exp[k] == spec[k], f"export bundle.json {k} differs from the shipped one")
    shutil.copy2(a.shipped / "bundle.json", out / "bundle.json")
    notice = (a.shipped / "NOTICE.md").read_text()
    if a.model_credit:
        lines = notice.split("\n")
        i = next(n for n, l in enumerate(lines) if l.startswith("- Model weights"))
        lines[i] = f"- Model weights (`{spec['bundle_name']}`): {a.model_credit} Licence: CC BY 4.0"
        notice = "\n".join(lines).replace("# pocket-tts-ja\n", f"# {a.name}\n", 1)
    (out / "NOTICE.md").write_text(notice)
    check(sorted(p.name for p in out.iterdir()) == sorted(p.name for p in a.shipped.iterdir()),
          "the file list differs from the shipped download")

    diff = {f.name: compare(f, a.shipped / f.name) for f in sorted(out.iterdir())}
    archive = a.out / f"{a.name}.tar.gz"
    tar = subprocess.Popen(["tar", "--sort=name", "--owner=0", "--group=0", "--numeric-owner", "--mtime=@0",
                            "-C", str(a.out), "-cf", "-", a.name], stdout=subprocess.PIPE)
    with open(archive, "wb") as f:
        subprocess.run(["gzip", "-n", "-9"], stdin=tar.stdout, stdout=f, check=True)
    check(tar.wait() == 0, "tar failed")
    shutil.rmtree(work)
    result = {"archive": archive.name, "sha256": sha256(archive), "size": archive.stat().st_size,
              "installed": sum(p.stat().st_size for p in out.iterdir()),
              "speaker_projection_sha256": hashlib.sha256(w.astype("<f4").tobytes()).hexdigest(),
              "int8_matmuls": n_int8, "files": diff}
    (a.out / f"{a.name}.diff.json").write_text(json.dumps(result, indent=1, ensure_ascii=False) + "\n")
    (a.out / f"{a.name}.tar.gz.sha256").write_text(f"{result['sha256']}  {archive.name}\n")
    for name, r in diff.items():
        state = "same bytes" if r["bytes_equal"] else "CHANGED " + json.dumps({k: v for k, v in r.items() if k not in ("bytes_equal", "sha256", "largest")})
        print(f"{name:34s} {state}")
    print(archive, result["sha256"], result["size"])
    print("OK build_bundle")


if __name__ == "__main__":
    main()
