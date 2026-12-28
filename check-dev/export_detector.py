"""Export AudioSeal's detector to the ONNX file the checker page serves.

  python export_detector.py --ckpt detector_base.pth --out ../check/model/detector.onnx

The checkpoint is the one tools/watermark/check.py on `main` pins: Hugging Face
facebook/audioseal, the revision and SHA-256 below (Meta, MIT). Run it in the venv
of tools/watermark/requirements.txt (`main`), CPU only.

The graph is Meta's detector with three changes that don't change what it says:
  - its last two layers (a transposed convolution and a 1x1 convolution, both
    linear) are multiplied into one;
  - it returns what check.py computes from the probabilities: `marked`, the log
    odds that each sample is marked (> 0 is check.py's "probability > 0.5"), and
    `message`, the 16 message logits averaged over the audio;
  - the weights are stored as fp16 and turned back into fp32 when the page loads
    them, which halves the download. All arithmetic is fp32.
"""

import argparse
import hashlib
import os
import tempfile

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnx import TensorProto, helper, numpy_helper

REVISION = "3c19eba53390776cf2cc9ed5f6c9ac67ce72ecba"
SHA256 = "8a78e8a83584113523e161fc599fcab10fd0e94c04d2eb9d2fa1e9ec91ab69d9"


class Detector(torch.nn.Module):
    """16 kHz audio [B, 1, T] -> log odds of the mark [B, T], message logits [B, 16]."""

    def __init__(self, det):
        super().__init__()
        encoder, last = det.detector
        up = encoder.reverse_convolution
        self.model = encoder.model
        self.head = torch.nn.ConvTranspose1d(up.in_channels, last.out_channels, up.kernel_size, up.stride)
        with torch.no_grad():
            self.head.weight.copy_(torch.einsum("oc,ick->iok", last.weight[:, :, 0], up.weight))
            self.head.bias.copy_(last.weight[:, :, 0] @ up.bias + last.bias)

    def forward(self, audio):
        y = self.head(self.model(audio))[:, :, : audio.shape[-1]]
        return y[:, 1] - y[:, 0], y[:, 2:].mean(dim=-1)


def fp16_weights(model):
    """Store the big weights as fp16, behind casts ONNX Runtime folds once, at load."""
    graph, casts = model.graph, []
    for init in list(graph.initializer):
        w = numpy_helper.to_array(init)
        if w.dtype != np.float32 or w.size < 1024:
            continue
        name = init.name
        graph.initializer.remove(init)
        graph.initializer.append(numpy_helper.from_array(w.astype(np.float16), name + "_16"))
        casts.append(helper.make_node("Cast", [name + "_16"], [name], to=TensorProto.FLOAT))
    for i, n in enumerate(casts):
        graph.node.insert(i, n)


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--ckpt", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    torch.set_num_threads(4)
    if hashlib.sha256(open(args.ckpt, "rb").read()).hexdigest() != SHA256:
        raise SystemExit(f"{args.ckpt}: not the pinned checkpoint")

    from audioseal import AudioSeal

    det = AudioSeal.load_detector(args.ckpt, nbits=16).eval()
    assert det.normalizer is None
    batch, time = torch.export.Dim("B", min=1, max=64), torch.export.Dim("T", min=320, max=16000 * 60)
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, "detector.onnx")
        torch.onnx.export(Detector(det).eval(), (torch.randn(2, 1, 16000) * 0.1,), path, dynamo=True, opset_version=18,
                          input_names=["audio"], output_names=["marked", "message"],
                          dynamic_shapes={"audio": {0: batch, 2: time}})
        model = onnx.load(path, load_external_data=True)
    # The exporter records its own stack traces and file paths: drop them.
    for thing in (model, model.graph, *model.graph.node, *model.graph.value_info, *model.graph.input,
                  *model.graph.output, *model.graph.initializer):
        del thing.metadata_props[:]
    for n in model.graph.node:
        n.doc_string = ""
    del model.functions[:]
    fp16_weights(model)
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    onnx.save_model(model, args.out, save_as_external_data=False)
    onnx.checker.check_model(args.out)
    assert b"site-packages" not in open(args.out, "rb").read()

    session = ort.InferenceSession(args.out, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(493)
    for n in (640, 4321, 24001, 64000):
        x = (rng.standard_normal((2, 1, n)) * 0.1).astype(np.float32)
        with torch.no_grad():
            frames, message = det(torch.from_numpy(x), 16000)
        marked, logits = session.run(None, {"audio": x})
        print(n, "samples: message differs by at most", float(np.abs(torch.logit(message.double()).numpy() - logits).max()),
              "| marks differ on", int(((marked > 0) != (frames[:, 1] > 0.5).numpy()).sum()), "of", marked.size)
    print(args.out, os.path.getsize(args.out), hashlib.sha256(open(args.out, "rb").read()).hexdigest())


if __name__ == "__main__":
    main()
