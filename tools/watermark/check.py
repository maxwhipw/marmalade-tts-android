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
GRID = 320  # the mark's grid: 20 ms at RATE
RUN = 5  # samples: how long the message stays readable around its right start
STEP = 2  # the search's steps, in samples (0.125 ms)
FINALS = 4  # the search's best starts, compared with the first on the whole stretch
PROBES = (64, 160, 224)  # starts that show whether a stretch holds any mark
BATCH = 16  # starts read at once
WINDOW = 75 * GRID  # 1.5 s: the part of a stretch the search reads
STRETCH = 4 * RATE  # also bounds the detector's memory
GIVE_UP = 3  # after this many unreadable stretches in a row, search only
RETRY = 8  # every so many stretches

# Measured (README "Checking a file", #211 and #460). The app's recordings
# scored 0.43 or more even around a jump, unmarked speech 0.084 at most. A
# random message matches MIN_BITS or more of Marmalade's 16 by chance 0.2% of
# the time.
PRESENT = 0.25
MIN_BITS = 14
MAYBE = 0.10
# Certainty about the message: the app's recordings scored 0.60 or more even
# trimmed and after Opus 24k. A stretch's first guess at a start needs
# ON_GRID, since a wrong start can look fairly sure.
ON_GRID = 0.8
READABLE = 0.6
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

    def _read(self, x16, offsets=(0,)):
        """The detector on 16 kHz samples, once per start offset: for each, the
        frames marked (0/1 per sample) and the message's 16 logits."""
        n = x16.shape[-1] - max(offsets)
        reads = []
        for i in range(0, len(offsets), BATCH):
            x = self.torch.stack([x16[o:o + n] for o in offsets[i:i + BATCH]])
            with self.torch.no_grad():
                frames, message = self.det(x[:, None], RATE)
            # The detector averages the message over time and applies a sigmoid: undo that.
            p = message.double().clamp(1e-12, 1 - 1e-12).numpy()
            reads += zip((frames[:, 1] > 0.5).float(), np.log(p / (1 - p)))
        return reads

    def _read_at(self, x16, start, step=STEP):
        """One stretch read from `start`: its marks, and the message averaged
        over a run of starts. Around the right start they agree; around a wrong
        one the message changes from start to start and averages out."""
        reads = self._read(x16, range(start, start + RUN, step))
        return reads[0][0], np.mean([z for _, z in reads], axis=0), start

    def _search(self, x16, first):
        """The start one stretch reads best at: its marks, message and start.

        The mark sits on a 20 ms grid, and its message can only be read within
        about a quarter of a millisecond of it; elsewhere the mark is still seen
        but the message comes out scrambled. The start is chosen by how sure the
        detector is of the message (`certainty`), never by how well it matches
        0x4D54: trying many starts that way would find our message by luck.
        """
        # Every start is read on a short window, the best few on it all. The
        # window is the loudest part that `first` saw as marked.
        w = min(WINDOW + GRID, x16.shape[-1])
        weight = self.torch.full_like(x16, 0.001)
        weight[first[2]:][:len(first[0])] += first[0]
        energy = self.torch.nn.functional.avg_pool1d((x16 ** 2 * weight).reshape(1, 1, -1), w, GRID)
        window = x16[int(energy.argmax()) * GRID:][:w]
        probes = self._read(window, [(first[2] + o) % GRID for o in (0, *PROBES)])
        if max(share(m) for m, _ in (first[:2], *probes)) < PRESENT:
            return None  # nothing here at any start: don't search for it

        starts = range(0, GRID, STEP)
        logits = np.array([z if share(m) >= MAYBE else 0 * z for m, z in self._read(window, starts)])
        k = range(0, RUN, STEP)
        sure = [certainty(np.mean([logits[(i + j // STEP) % len(starts)] for j in k], axis=0)) for i in range(len(starts))]
        finals = [first[2]]
        for i in np.argsort(sure)[::-1]:
            if len(finals) <= FINALS and all(RUN < (starts[i] - f) % GRID < GRID - RUN for f in finals):
                finals.append(starts[i])
        return max((self._read_at(x16, o, 1) for o in finals), key=lambda r: certainty(r[1]))

    def check(self, x, sr):
        """x: mono float32 samples at sr. Returns the share of frames marked,
        the marked seconds, the decoded message, its bits matching 0x4D54 and
        the detector's certainty about the message."""
        torch = self.torch
        import julius

        if len(x) == 0:
            raise ValueError("no audio")
        x16 = torch.from_numpy(np.ascontiguousarray(x, dtype=np.float32))
        if sr != RATE:
            x16 = julius.resample_frac(x16, sr, RATE)
        n = x16.shape[-1]
        # Stretches of STRETCH samples, each read at its own offset: a jump in
        # playback or a cut shifts the grid. A short tail joins the stretch before it.
        cuts = list(range(0, n, STRETCH))[1:]
        if cuts and n - cuts[-1] < STRETCH // 2:
            cuts.pop()
        # STRETCH is a whole number of grid steps, so a start carries over.
        marked, logits, grid, enough, failed = 0, np.zeros(16), 0, ON_GRID, 0
        for i, part in enumerate(torch.tensor_split(x16, cuts)):
            short = part.shape[-1] <= 2 * GRID  # too short to search
            read = (*self._read(part)[0], 0) if short else self._read_at(part, grid)
            clear = share(read[0]) >= PRESENT and certainty(read[1]) >= enough
            if not clear and not short and (failed < GIVE_UP or i % RETRY == 0):
                found = self._search(part, read)
                read = found or read
                clear = share(read[0]) >= MAYBE and certainty(read[1]) >= READABLE
                failed += bool(found)
            frames, z, start = read
            if clear:  # only a start that worked is carried on, and needs less to be kept
                grid, enough, failed = start, READABLE, 0
            marked += int(frames.sum())
            logits += z * int(frames.sum())  # an unmarked stretch has no message
        logits /= max(marked, 1)
        bits = (logits > 0).astype(int)
        value = int("".join(map(str, bits)), 2)
        match = 16 - bin(value ^ MARMALADE).count("1")
        return {"share": marked / n, "seconds": n / RATE, "marked_seconds": marked / RATE,
                "message": value, "bits": match, "certainty": certainty(logits)}


def share(frames):
    return float(frames.mean())


def certainty(logits):
    """How sure the detector is of the message: the mean logit of its 4 least
    sure bits. At the right start all 16 are about equally sure."""
    return float(np.sort(np.abs(logits))[:4].mean())


def verdict(r):
    if r["share"] < PRESENT:
        return False, "no watermark found"
    if r["bits"] >= MIN_BITS:
        return True, "Marmalade watermark found"
    if r["certainty"] < READABLE:
        return False, "an AudioSeal watermark, but its message can't be read"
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
