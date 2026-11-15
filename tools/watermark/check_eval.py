"""Measure check.py on known audio, to set and re-check its thresholds (#211).

  python check_eval.py --marked <app voice-samples dir> --unmarked <dir of speech clips> [--out eval.jsonl]

Runs check.py's Checker (same detector, resampler and decoding) on:
  marked     the app's voice samples (marked by the app, then Opus 32k);
  unmarked   human speech never marked;
  other      unmarked clips marked here with AudioSeal's base generator and a
             random 16-bit message other than 0x4D54 (another AudioSeal user);
  splice     one marked sample between two unmarked clips;
  noise      silence and white noise;
each as-is and, except splice and noise, after MP3 64k, Opus 24k and a phone
call (300-3400 Hz, 8 kHz G.711). Writes one JSON row per run and prints a
summary per set and condition. Needs ffmpeg; downloads generator_base.pth
(pinned, SHA-256 checked) once into check.py's cache.
"""

import argparse
import glob
import json
import os
import subprocess
import tempfile

import julius
import numpy as np
import soundfile as sf
import torch

import check

GENERATOR = "generator_base.pth"
GENERATOR_SHA256 = "7a845b5fbe9364a63a3909d8ab3fe064d13a76ae4c2e983573e08c69b7b51748"

CODECS = {
    "mp3_64k": ("mp3", ["-c:a", "libmp3lame", "-b:a", "64k"]),
    "opus_24k": ("ogg", ["-c:a", "libopus", "-b:a", "24k"]),
    "phone": ("wav", ["-af", "highpass=f=300,lowpass=f=3400", "-ar", "8000", "-c:a", "pcm_mulaw"]),
}


def codec(x, sr, name):
    ext, args = CODECS[name]
    with tempfile.TemporaryDirectory() as d:
        i, m = f"{d}/i.wav", f"{d}/m.{ext}"
        sf.write(i, x, sr, subtype="PCM_16")
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", i] + args + [m], check=True)
        out = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", m, "-f", "f32le", "-ac", "1", "-ar", str(sr), "-"],
                             capture_output=True, check=True)
        return np.frombuffer(out.stdout, dtype=np.float32)


def to16(x, sr):
    t = torch.from_numpy(np.ascontiguousarray(x))
    return t if sr == check.RATE else julius.resample_frac(t, sr, check.RATE)


def generator():
    from audioseal import AudioSeal

    path = os.path.join(check.cache_dir(), GENERATOR)
    if not os.path.exists(path):
        url = f"https://huggingface.co/facebook/audioseal/resolve/{check.REVISION}/{GENERATOR}"
        subprocess.run(["curl", "-sSfL", "-A", "marmalade-research-bot", "-o", path, url], check=True)
    assert check.sha256(path) == GENERATOR_SHA256, path
    return AudioSeal.load_generator(path, nbits=16).eval()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--marked", required=True)
    ap.add_argument("--unmarked", required=True)
    ap.add_argument("--out", default="eval.jsonl")
    ap.add_argument("--other", type=int, default=150, help="unmarked clips to mark with other messages")
    ap.add_argument("--splice", type=int, default=50)
    ap.add_argument("--unmarked-codecs", type=int, help="codecs on only the first N unmarked clips (the rest as-is)")
    ap.add_argument("--unmarked-max", type=int, help="use only the first N unmarked clips")
    ap.add_argument("--resume", action="store_true", help="append to --out, skipping runs already in it")
    args = ap.parse_args()
    torch.set_num_threads(int(os.environ.get("THREADS", "8")))
    checker = check.Checker()
    rng = np.random.default_rng(211)
    done = set()
    if args.resume and os.path.exists(args.out):
        done = {(r["set"], r["clip"], r["condition"]) for r in map(json.loads, open(args.out))}
    out = open(args.out, "a" if args.resume else "w")

    def run(set_, clip, x, sr, conditions=("as_is", *CODECS), **extra):
        for c in conditions:
            if (set_, clip, c) in done:
                continue
            y = x if c == "as_is" else codec(x, sr, c)
            r = checker.check(y, sr)
            ok, text = check.verdict(r)
            row = {"set": set_, "clip": clip, "condition": c, **{k: round(v, 4) if isinstance(v, float) else v
                                                               for k, v in r.items()}, "verdict": text, **extra}
            out.write(json.dumps(row) + "\n")
            out.flush()

    marked = sorted(glob.glob(os.path.join(args.marked, "**", "*.opus"), recursive=True))
    unmarked = sorted(glob.glob(os.path.join(args.unmarked, "**", "*.wav"), recursive=True)
                      + glob.glob(os.path.join(args.unmarked, "**", "*.flac"), recursive=True))
    unmarked = unmarked[:args.unmarked_max]
    print(f"{len(marked)} marked, {len(unmarked)} unmarked", flush=True)
    for p in marked:
        run("marked", os.path.relpath(p, args.marked), *check.read_audio(p))
    for i, p in enumerate(unmarked):
        codecs = args.unmarked_codecs is None or i < args.unmarked_codecs
        run("unmarked", os.path.basename(p), *check.read_audio(p), **({} if codecs else {"conditions": ("as_is",)}))

    gen = generator()
    for p in rng.choice(unmarked, size=min(args.other, len(unmarked)), replace=False):
        while True:
            value = int(rng.integers(0, 1 << 16))
            if 16 - bin(value ^ check.MARMALADE).count("1") < check.MIN_BITS:
                break
        x16 = to16(*check.read_audio(p))
        msg = torch.tensor([[int(b) for b in format(value, "016b")]])
        with torch.no_grad():
            y = x16 + gen.get_watermark(x16.reshape(1, 1, -1), check.RATE, message=msg).reshape(-1)
        run("other", os.path.basename(p), y.numpy(), check.RATE, message_sent=value,
            bits_sent=16 - bin(value ^ check.MARMALADE).count("1"))

    for i in range(args.splice):
        m, a, b = rng.choice(marked), *rng.choice(unmarked, size=2, replace=False)
        parts = [to16(*check.read_audio(p)) for p in (a, m, b)]
        y = torch.cat(parts).numpy()
        run("splice", f"{os.path.basename(a)}+{os.path.relpath(m, args.marked)}+{os.path.basename(b)}", y, check.RATE,
            conditions=("as_is",), marked_part=round(len(parts[1]) / len(y), 3))

    n = 5 * check.RATE
    run("noise", "silence", np.zeros(n, np.float32), check.RATE, conditions=("as_is",))
    for level in (0.001, 0.01, 0.1):
        run("noise", f"white_{level}", (rng.standard_normal(n) * level).astype(np.float32), check.RATE, conditions=("as_is",))
    out.close()
    summarize(args.out)


def summarize(path):
    rows = [json.loads(line) for line in open(path)]
    groups = {}
    for r in rows:
        groups.setdefault((r["set"], r["condition"]), []).append(r)
    print(f"{'set':9} {'condition':9} {'n':>4}  share min/median/max   bits min/median  verdicts")
    for (s, c), g in groups.items():
        share = np.array([r["share"] for r in g])
        bits = np.array([r["bits"] for r in g])
        verdicts = {}
        for r in g:
            verdicts[r["verdict"]] = verdicts.get(r["verdict"], 0) + 1
        print(f"{s:9} {c:9} {len(g):4}  {share.min():.3f} {np.median(share):.3f} {share.max():.3f}   "
              f"{bits.min():2d} {np.median(bits):4.1f}   {verdicts}")


if __name__ == "__main__":
    main()
