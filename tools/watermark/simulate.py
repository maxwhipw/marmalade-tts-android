"""Desktop model of the app's watermark stage (#163), for detection checks.

Mirrors audio/watermark/: the torchaudio sinc resampler to and from 16 kHz,
the 20 ms grid and 0.1 s of context per window (WatermarkWindows), and the
window sizes of the app's two paths (system TTS: whole engine slices up to
1 s; the Narrator's writer: 0.25-0.5 s, or less when it runs out of audio).
Marks speech clips, then runs the AudioSeal detector after codecs (ffmpeg)
and reports, per attack, the share of frames detected and how many of the
16 message bits match 0x4D54; also SNR and PESQ against the clip.

  python simulate.py <gen16.onnx> <det16.onnx> <clip.wav>...
"""

import json
import math
import subprocess
import sys
import tempfile

import numpy as np
import onnxruntime as ort
import soundfile as sf
import torch
import torchaudio.functional as AF
import librosa
from pesq import pesq


def kernel(orig, new, width=6, rolloff=0.99):
    """torchaudio's _get_sinc_resample_kernel (sinc_interp_hann), gcd-reduced rates."""
    g = math.gcd(orig, new)
    orig, new = orig // g, new // g
    base = min(orig, new) * rolloff
    w = math.ceil(width * orig / base)
    idx = np.arange(-w, w + orig, dtype=np.float64)[None, :] / orig
    t = np.arange(0, -new, -1, dtype=np.float64)[:, None] / new + idx
    t = np.clip(t * base, -width, width)
    win = np.cos(t * math.pi / width / 2) ** 2
    t = t * math.pi
    k = np.where(t == 0, 1.0, np.sin(t) / np.where(t == 0, 1.0, t)) * win * (base / orig)
    return k.astype(np.float32), w, orig, new


def resample(x, sr_in, sr_out, n_out=None):
    if sr_in == sr_out:
        return x.copy()
    k, w, o, n = kernel(sr_in, sr_out)
    if n_out is None:
        n_out = math.ceil(n * len(x) / o)
    pad = np.concatenate([np.zeros(w, np.float32), x, np.zeros(w + o + k.shape[1], np.float32)])
    frames = (n_out + n - 1) // n
    idx = np.arange(frames)[:, None] * o + np.arange(k.shape[1])[None, :]
    y = (pad[idx] @ k.T).reshape(-1)  # [frames, new] -> interleaved
    return y[:n_out].astype(np.float32)


class Marker:
    def __init__(self, gen_path):
        so = ort.SessionOptions()
        so.intra_op_num_threads = 4
        self.s = ort.InferenceSession(gen_path, so, providers=["CPUExecutionProvider"])

    def mark(self, x, sr):
        x16 = resample(x, sr, 16000)
        wm16 = self.s.run(None, {"audio": x16.reshape(1, 1, -1)})[0].reshape(-1)
        return x + resample(wm16, 16000, sr, len(x))


class Windows:
    """WatermarkWindows: every model input starts on the 20 ms grid, with up to
    0.1 s of the audio before the window as context."""

    def __init__(self, x, sr):
        self.x, self.grid = x, (sr // 50 if sr % 50 == 0 else 1)
        self.ctx = (sr // 10) // self.grid * self.grid
        self.taken = 0

    def take(self, appended, n):
        n = min(appended - self.taken, n)
        if n <= 0:
            return None
        begin = max(0, self.taken // self.grid * self.grid - self.ctx)
        w = (self.x[begin:self.taken + n], self.taken - begin, n)
        self.taken += n
        return w


def stream(marker, x, sr, policy, rng):
    """Mark x the way one of the app's two paths does.
    tts: random engine slices, each marked at once in windows of <= 1 s.
    narrator: 20 ms slices; a window once 0.25 s wait (<= 0.5 s), and at
    random moments (the writer has nothing more to shape) whatever waits."""
    win, out = Windows(x, sr), []

    def run(w):
        seg, discard, n = w
        out.append(marker.mark(seg, sr)[discard:discard + n])

    appended = 0
    if policy == "tts":
        while appended < len(x):
            appended = min(len(x), appended + int(rng.integers(sr // 20, 2 * sr)))
            while (w := win.take(appended, sr)) is not None:
                run(w)
    else:
        step, lo, hi = sr // 50, sr // 4, sr // 2
        while appended < len(x):
            appended = min(len(x), appended + step)
            if appended - win.taken >= lo:
                run(win.take(appended, hi))
            elif rng.random() < 0.01 or appended == len(x):
                while (w := win.take(appended, hi)) is not None:
                    run(w)
    return np.concatenate(out)


def ff(x, sr, args):
    with tempfile.TemporaryDirectory() as d:
        i, m, o = f"{d}/i.wav", f"{d}/m.{args[0]}", f"{d}/o.wav"
        sf.write(i, x, sr, subtype="PCM_16")
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", i] + args[1] + [m], check=True)
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", m, "-ar", str(sr), "-ac", "1", o], check=True)
        return sf.read(o, dtype="float32")[0][:len(x)]


ATTACKS = {
    "pcm16": lambda x, sr: np.round(x * 32767) / 32767,
    "mp3_64k": lambda x, sr: ff(x, sr, ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"])),
    "opus_24k": lambda x, sr: ff(x, sr, ("ogg", ["-c:a", "libopus", "-b:a", "24k"])),
    "opus_12k": lambda x, sr: ff(x, sr, ("ogg", ["-c:a", "libopus", "-b:a", "12k"])),
    "phone": lambda x, sr: ff(x, sr, ("wav", ["-af", "highpass=f=300,lowpass=f=3400", "-ar", "8000", "-c:a", "pcm_mulaw"])),
}
MSG = np.array([int(b) for b in format(0x4D54, "016b")])


class Detector:
    def __init__(self, path):
        self.s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])

    def __call__(self, x, sr):
        x16 = AF.resample(torch.from_numpy(np.ascontiguousarray(x)), sr, 16000).numpy()
        fp, msg = self.s.run(None, {"audio": x16.reshape(1, 1, -1).astype(np.float32)})
        return round(float((fp > 0.5).mean()), 3), int(((msg[0] > 0.5).astype(int) == MSG).sum())


def main():
    gen, det_path, clips = sys.argv[1], sys.argv[2], sys.argv[3:]
    det = Detector(det_path)
    rng = np.random.default_rng(163)
    # Resampler parity against torchaudio.
    z = rng.standard_normal(5000).astype(np.float32) * 0.1
    par = {}
    for a, b in [(24000, 16000), (16000, 24000), (22050, 16000), (16000, 22050)]:
        ref = AF.resample(torch.from_numpy(z), a, b).numpy()
        par[f"{a}->{b}"] = float(np.abs(resample(z, a, b) - ref).max())
    print("resampler vs torchaudio", par, flush=True)
    marker = Marker(gen)
    res = []
    for clip in clips:
        x, sr = sf.read(clip, dtype="float32")
        row = {"clip": clip.split("/")[-1], "sr": sr, "sec": round(len(x) / sr, 1)}
        for policy in ["whole", "tts", "narrator"]:
            y = marker.mark(x, sr) if policy == "whole" else stream(marker, x, sr, policy, rng)
            assert len(y) == len(x), (len(y), len(x))
            snr = 10 * np.log10((x ** 2).sum() / ((y - x) ** 2).sum())
            p = pesq(16000, librosa.resample(x, orig_sr=sr, target_sr=16000), librosa.resample(y, orig_sr=sr, target_sr=16000), "wb")
            row[policy] = {"snr": round(float(snr), 1), "pesq": round(float(p), 2), **{a: det(f(y, sr), sr) for a, f in ATTACKS.items()}}
            if policy == "narrator":
                row["shift"] = {k: det(ATTACKS["pcm16"](y[k:], sr), sr) for k in [1, 7, 100, 240, sr // 50 - 1]}
        row["unmarked"] = {a: det(f(x, sr), sr) for a, f in ATTACKS.items()}
        print(json.dumps(row), flush=True)
        res.append(row)
    json.dump(res, open("simulate.json", "w"), indent=1)


if __name__ == "__main__":
    main()
