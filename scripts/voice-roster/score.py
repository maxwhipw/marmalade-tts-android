#!/usr/bin/env python3
"""Transcribe and embed the voice roster's renders and original clips (#225). Heavy-work box only.

Models, as data-curator cleared them for evaluation (2026-11-18; records under
~/coding/data-curator/records/models/):
  whisper  Whisper large-v3 (not turbo; faster-whisper's CTranslate2 copy of the same weights, int8,
           beam 5), for en, de, fr, es, it, pt, nl and Small Pocket          openai-whisper-large-v3.md
  kana     Kana Whisper (SB Intuitions), Japanese straight into katakana: scored as Kana-CER
                                                                           sbintuitions-kana-whisper.md
  nemotron Nemotron 3.5 ASR Streaming 0.6B, sherpa-onnx int8 export (1120 ms chunks), language "hi"
                                                                           nvidia-nemotron-asr-streaming.md
  ecapa    SpeechBrain ECAPA-TDNN spkrec-ecapa-voxceleb (192-dim)          speechbrain-spkrec-ecapa-voxceleb.md
  wavlm    microsoft/wavlm-base-plus-sv (512-dim x-vector; Kyutai's own Pocket similarity metric)
                                                                           microsoft-wavlm.md
  loudness integrated LUFS (BS.1770-4, pyloudnorm) and true peak of each render, at its own rate (loudness.py)
Conditions: only audio we have the right to use; never to identify or search for a person.

Each result is cached by model and audio key: CACHE/scores/<model>/<key>.json, so a rerun only does
new audio. Renders are CACHE/renders/<key>.wav; original clips are named cache.ref_key(sha256).

usage: score.py PLAN CACHE [--models whisper,kana,nemotron,ecapa,wavlm,loudness] [--threads 8] [--nemotron DIR] [--shard i/n]
needs: numpy, scipy, soundfile, torch (CPU), transformers, speechbrain, faster-whisper, sherpa-onnx, pyloudnorm
"""
import argparse
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import loudness  # noqa: E402
from render import local_path  # noqa: E402

ASR_FOR_LANG = {"ja": "kana", "hi": "nemotron"}          # every other language: whisper
REPOS = {
    "whisper": "Systran/faster-whisper-large-v3",
    "kana": "sbintuitions/kana-whisper",
    "ecapa": "speechbrain/spkrec-ecapa-voxceleb",
    "wavlm": "microsoft/wavlm-base-plus-sv",
    "nemotron": "csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11",
}
# Revisions pinned where data-curator's records name them (full hashes are resolved and logged).
REVISIONS = {"nemotron": "cba1c96ca5ef0e8393b50584ae153a79145dc492"}


def asr_model(lang):
    return ASR_FOR_LANG.get(lang, "whisper")


def load16k(path):
    """Mono float32 at 16 kHz."""
    import soundfile as sf
    from scipy.signal import resample_poly
    pcm, sr = sf.read(str(path), dtype="float32", always_2d=True)
    pcm = pcm.mean(axis=1)
    if sr != 16000:
        g = np.gcd(int(sr), 16000)
        pcm = resample_poly(pcm, 16000 // g, int(sr) // g).astype(np.float32)
    return pcm


def snapshot(model):
    from huggingface_hub import snapshot_download
    p = Path(snapshot_download(REPOS[model], revision=REVISIONS.get(model)))
    print(f"{model}: {REPOS[model]} @ {p.name}", flush=True)
    return p


# -- ASR ---------------------------------------------------------------------------------------------

class Whisper:
    def __init__(self, threads):
        from faster_whisper import WhisperModel
        self.m = WhisperModel(str(snapshot("whisper")), device="cpu", compute_type="int8", cpu_threads=threads)

    def __call__(self, pcm, lang):
        segs, _ = self.m.transcribe(pcm, language=lang, beam_size=5, condition_on_previous_text=False,
                                    vad_filter=False)
        return " ".join(s.text.strip() for s in segs).strip()


class Kana:
    def __init__(self, threads):
        import torch
        from transformers import AutoModelForSpeechSeq2Seq, AutoProcessor
        torch.set_num_threads(threads)
        p = snapshot("kana")
        self.torch = torch
        self.proc = AutoProcessor.from_pretrained(str(p))
        self.m = AutoModelForSpeechSeq2Seq.from_pretrained(str(p), torch_dtype=torch.float32).eval()

    def __call__(self, pcm, lang):
        feats = self.proc(pcm, sampling_rate=16000, return_tensors="pt").input_features
        with self.torch.inference_mode():
            ids = self.m.generate(feats, language="ja", task="transcribe", num_beams=5, max_new_tokens=200)
        return self.proc.batch_decode(ids, skip_special_tokens=True)[0].strip()


class Nemotron:
    def __init__(self, threads, model_dir=None):
        import sherpa_onnx
        d = Path(model_dir) if model_dir else snapshot("nemotron")
        self.r = sherpa_onnx.OnlineRecognizer.from_transducer(
            encoder=str(d / "encoder.int8.onnx"), decoder=str(d / "decoder.int8.onnx"),
            joiner=str(d / "joiner.int8.onnx"), tokens=str(d / "tokens.txt"), num_threads=threads, provider="cpu")

    def __call__(self, pcm, lang):
        s = self.r.create_stream()
        s.set_option("language", lang)
        # Half a second of silence first: started cold on speech, it dropped the first word (#225 pilot).
        s.accept_waveform(16000, np.zeros(8000, np.float32))
        s.accept_waveform(16000, pcm)
        s.accept_waveform(16000, np.zeros(int(2.5 * 16000), np.float32))   # flush the 1120 ms chunks
        s.input_finished()
        while self.r.is_ready(s):
            self.r.decode_stream(s)
        return self.r.get_result(s).strip()


# -- speaker embeddings ------------------------------------------------------------------------------

class Ecapa:
    def __init__(self, threads):
        import torch
        from speechbrain.inference.speaker import EncoderClassifier
        torch.set_num_threads(threads)
        self.torch = torch
        self.m = EncoderClassifier.from_hparams(source=str(snapshot("ecapa")), run_opts={"device": "cpu"},
                                                savedir=str(Path.home() / ".cache/voice-roster-speechbrain"))

    def __call__(self, pcm):
        with self.torch.inference_mode():
            e = self.m.encode_batch(self.torch.from_numpy(pcm)[None]).reshape(-1).numpy()
        return (e / np.linalg.norm(e)).astype(np.float32)


class WavLM:
    def __init__(self, threads):
        import torch
        from transformers import AutoFeatureExtractor, WavLMForXVector
        torch.set_num_threads(threads)
        p = snapshot("wavlm")
        self.torch = torch
        self.fe = AutoFeatureExtractor.from_pretrained(str(p))
        self.m = WavLMForXVector.from_pretrained(str(p)).eval()

    def __call__(self, pcm):
        x = self.fe(pcm, sampling_rate=16000, return_tensors="pt")
        with self.torch.inference_mode():
            e = self.m(**x).embeddings.reshape(-1).numpy()
        return (e / np.linalg.norm(e)).astype(np.float32)


# -- what to score -----------------------------------------------------------------------------------

def references(plan):
    """(key, local path, sha256) of every voice's original clip, checked against its sha256."""
    out = []
    for v in plan["voices"]:
        if not v.get("clip"):
            continue
        p = local_path(v["clip"]["path"])
        got = hashlib.sha256(p.read_bytes()).hexdigest()
        if got != v["clip"]["sha256"]:
            raise SystemExit(f"{v['key']}: {p} sha256 {got} != {v['clip']['sha256']}")
        out.append((cache.ref_key(v["clip"]["sha256"]), p))
    return out


def renders(plan, root):
    eng = {e["id"]: e for e in plan["engines"]}
    return [(j["key"], root / "renders" / f"{j['key']}.wav", eng[j["engine"]]["lang"])
            for j in plan["jobs"] if cache.rendered(root, j["key"])]


def run_model(name, items, root, make, fn, shard=(0, 1)):
    i, n = shard
    todo = [it for k, it in enumerate(items) if k % n == i and not cache.scored(root, name, it[0])]
    print(f"{name}: {len(todo)} of {len(items)} to do", flush=True)
    if not todo:
        return
    m = make()
    t0 = time.time()
    for n, it in enumerate(todo, 1):
        res = fn(m, it)
        cache.write_atomic(root / "scores" / name / f"{it[0]}.json", json.dumps(res, ensure_ascii=False))
        if n % 50 == 0 or n == len(todo):
            print(f"{name}: {n}/{len(todo)} ({(time.time() - t0) / n:.2f} s each)", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("plan")
    ap.add_argument("cache")
    ap.add_argument("--models", default="whisper,kana,nemotron,ecapa,wavlm,loudness")
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--nemotron", help="the sherpa-onnx model dir, if not from the HF cache")
    ap.add_argument("--shard", default="0/1", help="i/n: this worker's share of every model's items")
    a = ap.parse_args()
    plan = json.loads(Path(a.plan).read_text())
    root = Path(a.cache)
    models = a.models.split(",")
    shard = tuple(map(int, a.shard.split("/")))
    rend = renders(plan, root)
    refs = references(plan) if {"ecapa", "wavlm"} & set(models) else []
    asr = {"whisper": lambda: Whisper(a.threads), "kana": lambda: Kana(a.threads),
           "nemotron": lambda: Nemotron(a.threads, a.nemotron)}
    for name in ("whisper", "kana", "nemotron"):
        if name in models:
            items = [r for r in rend if asr_model(r[2]) == name]
            run_model(name, items, root, asr[name],
                      lambda m, it: {"text": m(load16k(it[1]), it[2]), "lang": it[2]}, shard)
    spk = {"ecapa": lambda: Ecapa(a.threads), "wavlm": lambda: WavLM(a.threads)}
    for name in ("ecapa", "wavlm"):
        if name in models:
            items = [(k, p) for k, p, _ in rend] + refs
            run_model(name, items, root, spk[name],
                      lambda m, it: {"embedding": [round(float(x), 6) for x in m(load16k(it[1]))]}, shard)
    if "loudness" in models:
        run_model("loudness", [(k, p) for k, p, _ in rend], root, lambda: None,
                  lambda m, it: loudness.measure(it[1]), shard)


if __name__ == "__main__":
    main()
