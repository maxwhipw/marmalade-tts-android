"""Export the AudioSeal base generator (and, for tests, the detector) to ONNX.

Reproduces app/src/main/assets/watermark/audioseal-gen16.onnx (#163):

  - downloads the base checkpoints from Hugging Face facebook/audioseal at the
    pinned revision and checks their SHA-256 (data-curator's conditions);
  - wraps the generator as 16 kHz audio in -> 16 kHz watermark out, with the
    fixed 16-bit message baked in (MESSAGE below: "Marmalade TTS", never a
    per-device or per-user ID). The app resamples to and from 16 kHz itself
    (audio/watermark/SincResampler.kt), so one model serves every engine rate;
  - stores the weights as fp16 with a Cast to fp32 in front of each (compute
    stays fp32; ORT folds the casts at load), when --fp16 is given;
  - drops the exporter's stack traces (strip_traces.py: they name this
    machine's files; ORT never reads them);
  - checks ORT against PyTorch on several lengths.

Run in a throwaway venv (requirements.txt), CPU only:
  python export_audioseal.py --out out/ [--fp16]
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnx import TensorProto, helper, numpy_helper

from strip_traces import strip

REVISION = "3c19eba53390776cf2cc9ed5f6c9ac67ce72ecba"
FILES = {
    "generator_base.pth": "7a845b5fbe9364a63a3909d8ab3fe064d13a76ae4c2e983573e08c69b7b51748",
    "detector_base.pth": "8a78e8a83584113523e161fc599fcab10fd0e94c04d2eb9d2fa1e9ec91ab69d9",
}
# 0x4D54, "MT" for Marmalade TTS, most significant bit first. Constant for
# every install and every version.
MESSAGE = [int(b) for b in format(0x4D54, "016b")]


def fetch(ckpt_dir):
    os.makedirs(ckpt_dir, exist_ok=True)
    for name, sha in FILES.items():
        path = os.path.join(ckpt_dir, name)
        if not os.path.exists(path):
            url = f"https://huggingface.co/facebook/audioseal/resolve/{REVISION}/{name}"
            subprocess.run(["curl", "-sSfL", "-A", "marmalade-research-bot", "-o", path, url], check=True)
        got = hashlib.sha256(open(path, "rb").read()).hexdigest()
        if got != sha:
            sys.exit(f"{name}: SHA-256 {got} != pinned {sha}")
    return [os.path.join(ckpt_dir, n) for n in FILES]


class Gen16(torch.nn.Module):
    """16 kHz audio [1, 1, T] -> the watermark to add [1, 1, T]."""

    def __init__(self, gen):
        super().__init__()
        self.g = gen
        self.register_buffer("msg", torch.tensor([MESSAGE]))

    def forward(self, audio):
        return self.g.get_watermark(audio, 16000, message=self.msg)


class Det16(torch.nn.Module):
    """16 kHz audio [1, 1, T] -> per-sample mark probability [1, T], message bit probabilities [1, 16]."""

    def __init__(self, det):
        super().__init__()
        self.d = det

    def forward(self, audio):
        result, message = self.d(audio, 16000)
        return result[:, 1, :], message


def export(module, path, outs):
    x = torch.randn(1, 1, 16000) * 0.1
    t = torch.export.Dim("T", min=320, max=16000 * 120)
    torch.onnx.export(module, (x,), path, dynamo=True, input_names=["audio"], output_names=outs,
                      dynamic_shapes={"audio": {2: t}}, opset_version=18)
    # One self-contained file (the dynamo exporter may write external data), without the
    # exporter's stack traces (they carry this machine's paths, #262).
    model = onnx.load(path, load_external_data=True)
    strip(model)
    for f in os.listdir(os.path.dirname(path) or "."):
        if f.startswith(os.path.basename(path)) and f != os.path.basename(path):
            os.remove(os.path.join(os.path.dirname(path), f))
    onnx.save_model(model, path, save_as_external_data=False)
    onnx.checker.check_model(path)


def fp16_storage(src, dst):
    """Store every large fp32 initializer as fp16 behind a Cast back to fp32."""
    model = onnx.load(src)
    graph = model.graph
    casts = []
    for init in graph.initializer:
        if init.data_type != TensorProto.FLOAT or np.prod(init.dims) < 16:
            continue
        arr = numpy_helper.to_array(init).astype(np.float16)
        name = init.name
        init.CopyFrom(numpy_helper.from_array(arr, name + "__fp16"))
        casts.append(helper.make_node("Cast", [name + "__fp16"], [name], to=TensorProto.FLOAT, name=name + "__cast"))
    for i, node in enumerate(casts):
        graph.node.insert(i, node)
    onnx.save_model(model, dst)
    onnx.checker.check_model(dst)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="out")
    ap.add_argument("--fp16", action="store_true")
    args = ap.parse_args()
    torch.set_num_threads(4)
    from audioseal import AudioSeal

    gen_path, det_path = fetch(os.path.join(args.out, "ckpt"))
    gen = AudioSeal.load_generator(gen_path, nbits=16).eval()
    det = AudioSeal.load_detector(det_path, nbits=16).eval()
    assert gen.normalizer is None and det.normalizer is None

    g32 = os.path.join(args.out, "audioseal-gen16-fp32.onnx")
    d32 = os.path.join(args.out, "audioseal-det16.onnx")
    export(Gen16(gen).eval(), g32, ["watermark"])
    export(Det16(det).eval(), d32, ["frame_prob", "message"])
    outs = [g32]
    if args.fp16:
        g16 = os.path.join(args.out, "audioseal-gen16.onnx")
        fp16_storage(g32, g16)
        outs.append(g16)

    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    rng = np.random.default_rng(163)
    report = {}
    for path in outs:
        sess = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
        rows = {}
        for n in [320, 640, 1600, 3200, 4321, 16000, 160000]:
            x = (rng.standard_normal(n) * 0.1).astype(np.float32).reshape(1, 1, n)
            with torch.no_grad():
                ref = Gen16(gen)(torch.from_numpy(x)).numpy()
            got = sess.run(None, {"audio": x})[0]
            rows[n] = dict(shape=list(got.shape), maxdiff=float(np.abs(ref - got).max()), refpeak=float(np.abs(ref).max()))
        report[os.path.basename(path)] = rows
    print(json.dumps(report, indent=1))
    for path in outs + [d32]:
        print(os.path.basename(path), os.path.getsize(path), hashlib.sha256(open(path, "rb").read()).hexdigest())


if __name__ == "__main__":
    main()
