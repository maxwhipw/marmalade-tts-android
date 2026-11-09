# AudioSeal watermark generator

The APK ships `assets/watermark/audioseal-gen16.onnx`, which adds an
inaudible watermark to all speech the app synthesizes on the device (#163).

| | |
|---|---|
| Component | AudioSeal base generator ("audioseal_wm_16bits", `generator_base.pth`) |
| Authors | Meta FAIR (San Roman, Fernandez, Elsahar, Défossez, Furon, Tran), "Proactive Detection of Voice Cloning with Localized Watermarking", ICML 2024, https://arxiv.org/abs/2401.17264 |
| Source | https://huggingface.co/facebook/audioseal at revision `3c19eba53390776cf2cc9ed5f6c9ac67ce72ecba`; code https://github.com/facebookresearch/audioseal at `1496f7662d6aa625602bb0dcd1b4997b63b47609` (release 0.2.1) |
| License | MIT, code and weights: "Copyright (c) Meta Platforms, Inc. and affiliates." The text is in the app as `assets/licenses/audioseal.txt`, verbatim from the pinned commit |
| Training data (per the paper) | A 4.5K-hour subset of VoxPopuli: European Parliament event recordings, 2009-2020, published by the European Parliament for reuse with source credit |
| What Marmalade changed | Exported to ONNX (`tools/watermark/export_audioseal.py`) as 16 kHz audio in, watermark out, with a fixed 16-bit message (0x4D54) built in; weights stored as fp16 (computed in fp32). The detector is not shipped |

SHA-256 of the inputs and the shipped file: `tools/watermark/SHA256SUMS`.
