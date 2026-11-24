#!/usr/bin/env python3
"""#257: three precision variants of a Pocket language's flow_lm_main, everything else the shipped bundle's.

  current  the shipped download, untouched
  partial  attention fp32, feed-forward (linear1/linear2) MatMuls int8: Hindi's recipe (Saryps' release)
  fp32     no quantisation
Each variant dir is a copy of the shipped bundle dir with only flow_lm_main swapped (bundle.json's
onnx_files.flow_lm_main renamed), so the same decoder, flow head, text conditioner, BOS and speaker
projection serve all three.

Also reports which MatMuls the shipped main quantises, and whether quantising the fresh export the same way
reproduces the shipped weights (proof that the fresh export is the model that shipped).

usage: variants.py <export dir with flow_lm_main.onnx> <shipped bundle dir> <out dir> <edit_cache.py>
needs: onnx, onnxruntime, numpy (the exporter venv)
"""
import json
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np
import onnx
from onnx import numpy_helper
from onnxruntime.quantization import QuantType, quantize_dynamic


def quantize(src: Path, dst: Path, nodes):
    m = onnx.shape_inference.infer_shapes(onnx.load(str(src)))
    tmp = dst.with_suffix(".shaped.onnx")
    onnx.save(m, str(tmp))
    quantize_dynamic(model_input=str(tmp), model_output=str(dst), weight_type=QuantType.QInt8,
                     op_types_to_quantize=["MatMul"], nodes_to_quantize=nodes,
                     extra_options={"ForceQuantizeNoType": True, "DefaultTensorType": 1})
    tmp.unlink()


def quantized_nodes(model):
    """Names of the MatMuls a dynamic-int8 graph quantised (MatMulInteger nodes, by their prefix)."""
    return sorted(n.name for n in model.graph.node if n.op_type == "MatMulInteger")


def weights(model):
    return {i.name: numpy_helper.to_array(i) for i in model.graph.initializer}


def main():
    export, shipped, out, edit_cache = map(Path, sys.argv[1:5])
    py = sys.executable
    spec = json.loads((shipped / "bundle.json").read_text())
    main_name = spec["onnx_files"]["flow_lm_main"]
    shipped_main = onnx.load(str(shipped / main_name))
    q = quantized_nodes(shipped_main)
    attn = [n for n in q if "/linear1/" not in n and "/linear2/" not in n]
    mlp = [n for n in q if n not in attn]
    report = {"shipped_main": main_name, "quantized_matmuls": len(q), "mlp": len(mlp), "attention_or_other": len(attn),
              "quantization_variant": spec.get("quantization_variant")}
    fresh = onnx.shape_inference.infer_shapes(onnx.load(str(export / "flow_lm_main.onnx")))
    all_mm = [n.name for n in fresh.graph.node if n.op_type == "MatMul"]
    mlp_mm = [n for n in all_mm if "/linear1/" in n or "/linear2/" in n]
    report.update(fresh_matmuls=len(all_mm), fresh_mlp_matmuls=len(mlp_mm))
    work = out / "_work"
    work.mkdir(parents=True, exist_ok=True)

    # Reproduce the shipped quantisation from the fresh export and compare weights.
    shipped_set = set(n.replace("_quant", "") for n in q)
    nodes = [n for n in all_mm if n in shipped_set] if shipped_set else []
    report["shipped_nodes_found_in_fresh"] = len(nodes)
    if q:
        repro = work / "repro_int8.onnx"
        quantize(export / "flow_lm_main.onnx", repro, nodes if len(nodes) == len(q) else None)
        repro_dyn = work / "repro_int8_dyncache.onnx"
        subprocess.run([py, str(edit_cache), "main", str(repro), str(repro_dyn)], check=True)
        a, b = weights(onnx.load(str(repro_dyn))), weights(shipped_main)
    else:
        repro_dyn = work / "repro_fp32_dyncache.onnx"
        subprocess.run([py, str(edit_cache), "main", str(export / "flow_lm_main.onnx"), str(repro_dyn)], check=True)
        a, b = weights(onnx.load(str(repro_dyn))), weights(shipped_main)
    same_names = sorted(set(a) & set(b))
    diffs = [float(np.abs(a[k].astype(np.float64) - b[k].astype(np.float64)).max()) for k in same_names
             if a[k].shape == b[k].shape and a[k].size]
    report["repro"] = {"initializers_fresh": len(a), "initializers_shipped": len(b), "shared_names": len(same_names),
                       "identical": sum(d == 0 for d in diffs), "max_abs_diff": max(diffs) if diffs else None,
                       "bytes_equal": (repro_dyn.read_bytes() == (shipped / main_name).read_bytes())}

    def variant(tag, main_file):
        d = out / tag
        if d.exists():
            shutil.rmtree(d)
        shutil.copytree(shipped, d)
        if main_file is not None:
            (d / main_name).unlink()
            shutil.copy2(main_file, d / main_file.name)
            s = json.loads((d / "bundle.json").read_text())
            s["onnx_files"]["flow_lm_main"] = main_file.name
            (d / "bundle.json").write_text(json.dumps(s, indent=2, ensure_ascii=False) + "\n")
        report.setdefault("sizes_mb", {})[tag] = round((d / json.loads((d / "bundle.json").read_text())
                                                        ["onnx_files"]["flow_lm_main"]).stat().st_size / 1e6, 1)

    variant("current", None)
    p = work / "flow_lm_main_partial.onnx"
    quantize(export / "flow_lm_main.onnx", p, mlp_mm)
    pd = work / "flow_lm_main_partial_int8_dyncache.onnx"
    subprocess.run([py, str(edit_cache), "main", str(p), str(pd)], check=True)
    variant("partial", pd)
    fd = work / "flow_lm_main_fp32_dyncache.onnx"
    subprocess.run([py, str(edit_cache), "main", str(export / "flow_lm_main.onnx"), str(fd)], check=True)
    variant("fp32", fd)
    (out / "variants.json").write_text(json.dumps(report, indent=1) + "\n")
    print(json.dumps(report, indent=1))
    print("OK variants")


if __name__ == "__main__":
    main()
