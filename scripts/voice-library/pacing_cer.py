#!/usr/bin/env python3
"""Whisper character error rate for pacing.py's renders (#187). Build machine only (CPU heavy).

Transcribes every <out>/wav/<variant>_s<seed>.wav with faster-whisper
(large-v3-turbo, int8 on CPU, English, beam 5, no conditioning on earlier
text), normalizes the transcript and pacing.py's paragraph the same way
(lowercase, letters and digits only, single spaces) and writes each variant's
character error rate into <out>/cer.json: the mean and the worst over its
renders, plus every transcript. Whisper writes the paragraph's "14th" and
"3:45 PM" its own way, so every voice carries the same small floor: compare
voices with each other, not with zero.

usage: pacing_cer.py --out DIR [--model mobiuslabsgmbh/faster-whisper-large-v3-turbo] [--threads 8]
needs: faster-whisper (and numpy, for pacing.py's import)
"""
import argparse, json, re, sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from pacing import PARAGRAPH  # noqa: E402


def normalize(text):
    return " ".join(re.sub(r"[^a-z0-9]+", " ", text.lower()).split())


def cer(ref, hyp):
    """Levenshtein distance over characters / len(ref)."""
    prev = list(range(len(hyp) + 1))
    for i, r in enumerate(ref, 1):
        cur = [i]
        for j, h in enumerate(hyp, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (r != h)))
        prev = cur
    return prev[-1] / len(ref)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--model", default="mobiuslabsgmbh/faster-whisper-large-v3-turbo")
    ap.add_argument("--threads", type=int, default=8)
    a = ap.parse_args()
    from faster_whisper import WhisperModel
    model = WhisperModel(a.model, device="cpu", compute_type="int8", cpu_threads=a.threads)
    ref = normalize(PARAGRAPH)
    by_variant = {}
    for wav in sorted((a.out / "wav").glob("*_s*.wav")):
        variant, seed = wav.stem.rsplit("_s", 1)
        segments, _ = model.transcribe(str(wav), language="en", beam_size=5, condition_on_previous_text=False)
        text = " ".join(s.text.strip() for s in segments)
        by_variant.setdefault(variant, {})[seed] = {"cer": round(cer(ref, normalize(text)), 4), "text": text}
        print(f"{variant} seed {seed}: CER {by_variant[variant][seed]['cer']:.1%}", flush=True)
    report = {"tool": "scripts/voice-library/pacing_cer.py", "model": a.model, "reference": ref, "voices": {
        v: {"cer_mean": round(sum(r["cer"] for r in rs.values()) / len(rs), 4),
            "cer_max": max(r["cer"] for r in rs.values()), "renders": rs}
        for v, rs in by_variant.items()}}
    (a.out / "cer.json").write_text(json.dumps(report, indent=1, ensure_ascii=False) + "\n")
    print(f"report: {a.out / 'cer.json'}")


if __name__ == "__main__":
    main()
