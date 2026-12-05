"""Is this audio from Marmalade? Checks files for Marmalade's AudioSeal watermark.

Marmalade (2.0.0 and later) adds Meta's AudioSeal watermark to all speech its
on-device voices make, carrying the fixed 16-bit message 0x4D54 ("MT"). This
runs Meta's official AudioSeal detector on each file and reports:

  - the share of the audio where the detector finds a watermark;
  - the 16-bit message it decodes, and how many bits match 0x4D54;
  - a verdict: Marmalade's watermark, some other AudioSeal watermark, or none.

  python check.py <audio file>...

Reads WAV, FLAC, Ogg (Vorbis or Opus) and MP3 directly, and any other format
through ffmpeg when it is installed. The detector (detector_base.pth from
Hugging Face facebook/audioseal, pinned revision, SHA-256 checked) is
downloaded once into ~/.cache/marmalade-watermark/; pass --model to use a
copy you already have. Nothing else leaves the computer.

Exit status: 0 every file has Marmalade's watermark, 1 at least one doesn't,
2 a file couldn't be read.

A missing watermark doesn't prove audio isn't from Marmalade (heavy editing
can remove it), and a motivated person can strip or forge it: it is a
good-faith label, not proof. Measurements behind the thresholds:
tools/watermark/README.md.
"""

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import urllib.request
import warnings

import numpy as np

REVISION = "3c19eba53390776cf2cc9ed5f6c9ac67ce72ecba"
DETECTOR = "detector_base.pth"
DETECTOR_SHA256 = "8a78e8a83584113523e161fc599fcab10fd0e94c04d2eb9d2fa1e9ec91ab69d9"
DETECTOR_URL = f"https://huggingface.co/facebook/audioseal/resolve/{REVISION}/{DETECTOR}"
MARMALADE = 0x4D54
RATE = 16000
CHUNK = 30 * RATE  # the detector keeps full time resolution: bound its memory

# Measured (README "Checking a file", #211): the app's samples scored 0.48 or
# more even after Opus 24k, unmarked speech 0.08 at most. A random message
# matches MIN_BITS or more of Marmalade's 16 bits by chance 0.2% of the time.
PRESENT = 0.25
MIN_BITS = 14
# Below PRESENT, a second or more of marked frames that still decode
# Marmalade's message points at a marked clip inside longer audio: a hint only.
HINT_SECONDS = 1.0


def cache_dir():
    base = os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache")
    return os.path.join(base, "marmalade-watermark")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def detector_path(model):
    """The pinned detector checkpoint, downloaded once. The checkpoint is a
    pickle (torch.load), so it is only loaded after its SHA-256 matches."""
    path = model or os.path.join(cache_dir(), DETECTOR)
    if not os.path.exists(path):
        if model:
            sys.exit(f"{model}: no such file")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        print(f"Downloading the AudioSeal detector (once) from {DETECTOR_URL}", file=sys.stderr)
        req = urllib.request.Request(DETECTOR_URL, headers={"User-Agent": "marmalade-research-bot"})
        with urllib.request.urlopen(req) as r, open(path + ".part", "wb") as f:
            shutil.copyfileobj(r, f)
        os.replace(path + ".part", path)
    got = sha256(path)
    if got != DETECTOR_SHA256:
        sys.exit(f"{path}: SHA-256 {got}, expected {DETECTOR_SHA256}. Delete it and run again.")
    return path


def read_audio(path):
    """Mono float32 samples and their rate."""
    import soundfile as sf

    if not os.path.isfile(path):
        raise ValueError("no such file")
    try:
        x, sr = sf.read(path, dtype="float32", always_2d=True)
        return x.mean(axis=1), sr
    except (sf.LibsndfileError, RuntimeError, TypeError):
        if not shutil.which("ffmpeg"):
            raise ValueError("can't read this format; install ffmpeg to read it") from None
    out = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-f", "f32le", "-ac", "1", "-ar", str(RATE), "-"],
                         capture_output=True)
    if out.returncode != 0:
        raise ValueError(out.stderr.decode(errors="replace").strip() or "ffmpeg failed")
    return np.frombuffer(out.stdout, dtype=np.float32).copy(), RATE


class Checker:
    def __init__(self, model=None):
        import torch
        from audioseal import AudioSeal

        self.torch = torch
        self.det = AudioSeal.load_detector(detector_path(model), nbits=16).eval()

    def check(self, x, sr):
        """x: mono float32 samples at sr. Returns the share of frames marked,
        the marked seconds, the decoded message and its bits matching 0x4D54."""
        torch = self.torch
        import julius

        if len(x) == 0:
            raise ValueError("no audio")
        x16 = torch.from_numpy(np.ascontiguousarray(x, dtype=np.float32))
        if sr != RATE:
            x16 = julius.resample_frac(x16, sr, RATE)
        n = x16.shape[-1]
        # Chunks of CHUNK samples; a short tail joins the chunk before it.
        cuts = list(range(0, n, CHUNK))[1:]
        if cuts and n - cuts[-1] < RATE:
            cuts.pop()
        marked, logits = 0, np.zeros(16)
        with torch.no_grad():
            for part in torch.tensor_split(x16, cuts):
                frames, message = self.det(part.reshape(1, 1, -1), RATE)
                marked += int((frames[0, 1] > 0.5).sum())
                # The detector averages the message over time and applies a
                # sigmoid; weight each chunk's average by its length.
                p = message[0].double().clamp(1e-12, 1 - 1e-12).numpy()
                logits += np.log(p / (1 - p)) * part.shape[-1]
        bits = (logits > 0).astype(int)
        value = int("".join(map(str, bits)), 2)
        match = 16 - bin(value ^ MARMALADE).count("1")
        return {"share": marked / n, "seconds": n / RATE, "marked_seconds": marked / RATE,
                "message": value, "bits": match}


def verdict(r):
    if r["share"] < PRESENT:
        return False, "no watermark found"
    if r["bits"] >= MIN_BITS:
        return True, "Marmalade watermark found"
    return False, "an AudioSeal watermark, but not Marmalade's"


def main():
    ap = argparse.ArgumentParser(description="Check audio files for Marmalade's AudioSeal watermark.")
    ap.add_argument("files", nargs="+", metavar="FILE")
    ap.add_argument("--model", help=f"a local copy of {DETECTOR} (default: download once)")
    args = ap.parse_args()
    warnings.filterwarnings("ignore")  # torch/audioseal deprecation notices
    checker = Checker(args.model)
    found, failed = [], False
    for path in args.files:
        print(path)
        try:
            r = checker.check(*read_audio(path))
        except (OSError, ValueError, RuntimeError) as e:
            print(f"  error: {e}")
            failed = True
            continue
        ok, text = verdict(r)
        found.append(ok)
        print(f"  watermark in {r['share']:.0%} of the audio ({r['marked_seconds']:.1f} s of {r['seconds']:.1f} s)")
        print(f"  message 0x{r['message']:04X}: {r['bits']} of 16 bits match Marmalade's 0x{MARMALADE:04X}")
        print(f"  verdict: {text}")
        if r["share"] < PRESENT and r["bits"] >= MIN_BITS and r["marked_seconds"] >= HINT_SECONDS:
            print("  note: part of this audio may carry Marmalade's watermark; cut that part out and check it alone")
    sys.exit(2 if failed else 0 if all(found) else 1)


if __name__ == "__main__":
    main()
