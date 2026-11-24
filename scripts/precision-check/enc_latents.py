#!/usr/bin/env python3
"""#257: each clip through a bundle encoder cut before its projection (the roster's clip-voice path) -> npz,
and how far that is from the APK latent where one exists. usage: enc_latents.py enc.onnx latents.bin latents.json out.npz voice=clip ..."""
import json
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "voice-library"))
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))
import onnx  # noqa: E402
from build_latents import cut, run, session  # noqa: E402
from make_voice_cache import preprocess  # noqa: E402

enc, lb, lj, out = sys.argv[1:5]
sess = session(cut(onnx.load(enc)))
index, raw = json.loads(Path(lj).read_text())["voices"], Path(lb).read_bytes()
res = {}
for kv in sys.argv[5:]:
    v, clip = kv.split("=", 1)
    res[v] = run(sess, preprocess(Path(clip).expanduser(), {"sample_rate": 24000}))
    if v in index:
        at = index[v]
        apk = np.frombuffer(raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32)
        d = float(np.abs(res[v] - apk).max() / np.abs(apk).max()) if res[v].shape == apk.shape else f"shape {res[v].shape} vs {apk.shape}"
        print(v, "encoder vs APK latent rel max diff", d)
    else:
        print(v, "no APK latent; encoder latent", res[v].shape)
np.savez(out, **res)
print("OK enc")
