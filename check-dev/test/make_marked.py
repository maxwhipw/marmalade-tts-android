"""Make marked.wav: 3 s of a made-up buzz (nobody's voice) with Marmalade's mark, for page.test.js.

  python make_marked.py <audioseal-gen16.onnx> marked.wav

The model is the app's own (`main`: app/src/main/assets/watermark/audioseal-gen16.onnx).
"""

import sys

import numpy as np
import onnxruntime as ort
import soundfile as sf

RATE, rng = 16000, np.random.default_rng(493)
t = np.arange(3 * RATE) / RATE
pitch = 140 + 25 * np.sin(2 * np.pi * 0.7 * t)
phase = 2 * np.pi * np.cumsum(pitch) / RATE
buzz = sum(np.sin(k * phase) / k ** 1.2 * (1 + np.sin(2 * np.pi * (0.5 + 0.13 * k) * t)) for k in range(1, 40))
x = buzz * (0.6 + 0.4 * np.sin(2 * np.pi * 3 * t)) + 0.3 * rng.standard_normal(len(t))
x = (0.25 * x / np.abs(x).max()).astype(np.float32)
mark = ort.InferenceSession(sys.argv[1]).run(None, {"audio": x[None, None]})[0].reshape(-1)
sf.write(sys.argv[2], x + mark, RATE, subtype="PCM_16")
