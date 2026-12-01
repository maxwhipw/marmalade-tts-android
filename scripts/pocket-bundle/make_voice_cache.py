#!/usr/bin/env python3
"""Precompute a Pocket bundle's voice embeddings (issue #38).

Writes `<out>/<voice>.emb` for every voice in bundle.json's
`predefined_voices`, from `voices/<voice>.wav` and the SAME bundle's
`mimi_encoder.onnx`. Bundles v27 to v34 shipped these as
`voice_cache/<voice>.emb`, so no phone had to encode a built-in voice on first
use (that encode peaked at +1.1 GB on a Pixel 6a for a 10 s reference and
+2.65 GB for Jenny's 16.8 s one).

The preprocessing mirrors the app's former encode path for a built-in voice
exactly (PocketAudio.readWav, then PocketAudio.prepareReference: resample,
normalizeIfClipping, the 30 s cap, at least half a second), in float32 with the
same operation order, and no loudness normalisation. The resampler is a port of
the app's former SincResampler.kaiserBest (#229). The .emb format is
PocketEngine.writeEmbCache's: int32 LE frame count, then frames x 1024 float32 LE.
Since #241 the app has no encode path and reads no .emb (it speaks only the
APK's latents, which build_latents.py makes with this preprocessing); this is
an in-house voice tool.

ITS OUTPUT MUST NEVER SHIP (#241: the app carries no path from audio to a
voice). The .emb files go to --out, a directory of their own: it refuses one
inside or under a bundle (a bundle.json in it or above it), inside an app
checkout (app/src/main/assets above it), holding anything but .emb files, or
beside a bundle or an archive (a release staging directory holds archives and
bundle dirs).

Checks (the script fails if one doesn't hold):
  - two encodes of each voice are bit-identical (one ORT thread, deterministic);
  - each embedding is [frames, conditioning_dim] with frames = ceil(samples / samples_per_frame);
  - with --compare DIR: each DIR/<voice>.emb (written by the app's own encode
    path, e.g. pulled from a device's voice_cache) is reported as max abs diff,
    and must stay under --tolerance.

usage: make_voice_cache.py <bundle-dir> --out DIR [--compare DIR] [--tolerance 1e-4]
needs: numpy, onnxruntime
"""
import argparse, functools, json, math, struct, sys
from pathlib import Path

import numpy as np
import onnxruntime as ort


def read_wav(path):
    """PocketAudio.readWav: 16-bit PCM, mono or stereo (channel average), / 32768."""
    b = path.read_bytes()
    assert b[:4] == b"RIFF" and b[8:12] == b"WAVE", f"{path}: not a RIFF/WAVE file"
    pos, rate, ch, bits, fmt, data = 12, 0, 0, 0, 0, None
    while pos + 8 <= len(b):
        cid, size = b[pos:pos + 4], struct.unpack_from("<i", b, pos + 4)[0]
        body = pos + 8
        if cid == b"fmt ":
            fmt, ch, rate = struct.unpack_from("<HHi", b, body)
            bits = struct.unpack_from("<H", b, body + 14)[0]
        elif cid == b"data":
            data = b[body:body + size]
            break
        pos = body + size + (size & 1)
    assert fmt in (1, 0xFFFE) and bits == 16 and ch in (1, 2), f"{path}: fmt={fmt} bits={bits} ch={ch}"
    pcm = np.frombuffer(data[: len(data) // 2 * 2], dtype="<i2")
    if ch == 1:
        return pcm.astype(np.float32) / np.float32(32768), rate
    frames = pcm[: len(pcm) // 2 * 2].reshape(-1, 2).astype(np.int32)
    # Kotlin: ((l + r) / 2f) / 32768f, in float32
    return ((frames[:, 0] + frames[:, 1]).astype(np.float32) / np.float32(2)) / np.float32(32768), rate


# The app's former SincResampler.kaiserBest (#229; removed from the app in #241):
# torchaudio's "kaiser_best" windowed sinc.
KAISER_BEST = {"zero_crossings": 64.0, "rolloff": 0.9475937167399596, "beta": 14.769656459379492}


def bessel_i0(x):
    """SincResampler.besselI0: the power series, summed until a term no longer changes the total."""
    q = x * x / 4
    term = total = 1.0
    k = 1
    while True:
        term = term * q / (float(k) * k)
        nxt = total + term
        if nxt == total:
            return total
        total = nxt
        k += 1


@functools.lru_cache(maxsize=None)
def sinc_kernel(src, dst, zero_crossings, rolloff, beta):
    """SincResampler's kernel: (orig, new, width, [new, taps] float32), each coefficient in float64
    with the Kotlin expression order, then rounded to float32."""
    g = math.gcd(src, dst)
    orig, new = src // g, dst // g
    base = min(orig, new) * rolloff
    width = math.ceil(zero_crossings * orig / base)
    taps = 2 * width + orig
    i0_beta = bessel_i0(beta)
    kernel = np.zeros((new, taps), dtype=np.float32)
    for k in range(new):
        for i in range(taps):
            t = (-float(k) / new + float(i - width) / orig) * base
            if t <= -zero_crossings or t >= zero_crossings:
                continue                                # outside the window: 0 (torchaudio: ~1e-23)
            r = t / zero_crossings
            window = bessel_i0(beta * math.sqrt(1 - r * r)) / i0_beta
            x = t * math.pi
            sinc = 1.0 if x == 0.0 else math.sin(x) / x
            kernel[k, i] = np.float32(sinc * window * base / orig)
    return orig, new, width, kernel


def resample(pcm, src, dst):
    """PocketAudio.resample: identity, else SincResampler.kaiserBest(src, dst).process(pcm). Input past
    either end counts as silence; ceil(len * dst / src) samples out. The sum runs tap by tap in
    float32, the Kotlin loop's order, so both sides agree to the bit (the golden test pins it)."""
    if src == dst:
        return pcm
    orig, new, width, kernel = sinc_kernel(src, dst, **KAISER_BEST)
    taps = kernel.shape[1]
    out = math.ceil(new * len(pcm) / orig)
    padded = np.concatenate([np.zeros(width, np.float32), pcm.astype(np.float32),
                             np.zeros(width + orig + taps, np.float32)])
    m = np.arange(out)
    j = m // new
    phase = m - j * new
    start = j * orig
    acc = np.zeros(out, dtype=np.float32)
    for i in range(taps):
        acc += padded[start + i] * kernel[phase, i]
    return acc


def normalize_if_clipping(pcm):
    """PocketAudio.normalizeIfClipping: divide by the peak only when it exceeds 1."""
    m = np.float32(np.abs(pcm).max()) if len(pcm) else np.float32(0)
    return pcm if m <= 1 else pcm * (np.float32(1) / m)


def preprocess(wav, spec):
    pcm, rate = read_wav(wav)
    pcm = normalize_if_clipping(resample(pcm, rate, spec["sample_rate"]))
    pcm = pcm[: 30 * spec["sample_rate"]]               # PocketAudio.MAX_REFERENCE_SECONDS
    assert len(pcm) >= spec["sample_rate"] // 2, f"{wav}: under half a second"  # MIN_REFERENCE_MS
    return pcm


def encode(session, pcm):
    out = session.run(["latents"], {"audio": pcm.reshape(1, 1, -1).astype(np.float32)})[0]
    return np.ascontiguousarray(out[0], dtype=np.float32)


def write_emb(path, emb):
    path.write_bytes(struct.pack("<i", emb.shape[0]) + emb.astype("<f4").tobytes())


def read_emb(path, dim):
    b = path.read_bytes()
    frames = struct.unpack_from("<i", b)[0]
    assert len(b) == 4 + frames * dim * 4, f"{path}: size mismatch"
    return np.frombuffer(b, dtype="<f4", offset=4).reshape(frames, dim)


WARNING = ("make_voice_cache: in-house tool. Its .emb files must never ship: never into a bundle, a release "
           "staging directory or the app (#241).")


def refuse_reason(out, bundle):
    """Why [out] may not take the .emb files, or None. See the module doc: never a bundle, an app checkout
    or a release staging directory, so nothing this writes can reach a download or the APK."""
    out, bundle = out.resolve(), bundle.resolve()
    if out == bundle or bundle in out.parents:
        return f"{out} is inside the bundle {bundle}"
    for d in (out, *out.parents):
        if (d / "bundle.json").exists():
            return f"{out} is in or under a bundle ({d / 'bundle.json'})"
        if (d / "app" / "src" / "main" / "assets").is_dir():
            return f"{out} is inside an app checkout ({d})"
    if out.is_dir() and (other := sorted(p.name for p in out.iterdir() if p.suffix != ".emb")):
        return f"{out} holds more than .emb files ({', '.join(other[:5])}): a staging directory?"
    if out.parent.is_dir() and (beside := sorted(p.name for p in out.parent.iterdir()
                                                 if (p / "bundle.json").exists() or p.name.endswith(".tar.gz"))):
        return f"{out.parent} holds bundles or archives ({', '.join(beside[:5])}): a staging directory?"
    return None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("bundle", type=Path)
    ap.add_argument("--out", type=Path, required=True,
                    help="a directory of its own for the .emb files; never a bundle, staging dir or the app")
    ap.add_argument("--compare", type=Path)
    ap.add_argument("--tolerance", type=float, default=1e-4)
    a = ap.parse_args()
    print(WARNING, file=sys.stderr)
    if reason := refuse_reason(a.out, a.bundle):
        sys.exit(f"make_voice_cache: refusing to write: {reason}")
    spec = json.loads((a.bundle / "bundle.json").read_text())
    dim, spf = spec["conditioning_dim"], spec["samples_per_frame"]
    so = ort.SessionOptions()
    so.intra_op_num_threads = so.inter_op_num_threads = 1
    so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    session = ort.InferenceSession(str(a.bundle / spec["onnx_files"]["mimi_encoder"]), so,
                                   providers=["CPUExecutionProvider"])
    out_dir = a.out
    out_dir.mkdir(parents=True, exist_ok=True)
    ok = True
    for voice in spec["predefined_voices"]:
        pcm = preprocess(a.bundle / "voices" / f"{voice}.wav", spec)
        emb, again = encode(session, pcm), encode(session, pcm)
        frames = math.ceil(len(pcm) / spf)
        assert emb.shape == (frames, dim), f"{voice}: shape {emb.shape}, expected ({frames}, {dim})"
        assert np.array_equal(emb, again), f"{voice}: two encodes differ (not deterministic)"
        write_emb(out_dir / f"{voice}.emb", emb)
        assert np.array_equal(read_emb(out_dir / f"{voice}.emb", dim), emb)
        line = f"{voice:10} {len(pcm) / spec['sample_rate']:5.2f} s  {frames:4d} frames  deterministic"
        if a.compare:
            ref = a.compare / f"{voice}.emb"
            if ref.is_file():
                app = read_emb(ref, dim)
                if app.shape != emb.shape:
                    line += f"  app {app.shape}: SHAPE MISMATCH"; ok = False
                else:
                    diff = float(np.abs(app - emb).max())
                    line += f"  vs app: max abs diff {diff:.3g} (embedding max {float(np.abs(emb).max()):.3g})"
                    ok &= diff <= a.tolerance
            else:
                line += "  (no app .emb to compare)"
        print(line, flush=True)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
