#!/usr/bin/env python3
"""Pacing check for Pocket voices (#183). Build machine only (CPU heavy).

Renders a fixed English paragraph through a Pocket bundle the way the app's
PocketEngine does, for each voice and a few seeds, then measures the pauses
with an energy-based silence detector and writes a JSON report. Run it for
every new voice before it goes into a bundle; a voice whose pauses are far
longer than the rest gets a flag.

What it carries over from the app (PocketEngine.kt + engine/pocket/):
  - chunking: sentence chunks (split after . ! ? ; : and whitespace), runs of
    sentences merged until the chunk reaches 40 characters
    (pocketOuterChunks, TextChunker.mergeUpToMin); every chunk starts from the
    voice prompt and a fresh mimi state, and the chunks' audio is played back
    to back (Natural sentence pause = no added silence);
  - preprocessForPocket's English steps, the frame budget, frames after EOS
    (word count <= 4 ? 3 : 1, + 2) and PocketEosGate (a crossing of -4 must
    reach 0 within 3 frames);
  - the default temperature, Expressiveness.POCKET_DEFAULT = 0.3, with
    noise clamped to +-3 (resampled), and mimi decode in exact batches;
  - the voice: from a v35 bundle (#203), the APK's shared latent
    (app/src/main/assets/pocket-voices/latents.bin, indexed by latents.json)
    times the bundle's speaker_proj.npy; from an older bundle,
    voice_cache/<key>.emb as shipped; or a WAV encoded with
    make_voice_cache.py's port of the app's preprocessing (needs a bundle that
    still has its mimi_encoder).
Not carried over: the app's English text rules (preprocessing/Preprocessor),
which run before PocketEngine. s2's "14th" and "3:45 PM" reach the model as
written here; the app sends "fourteenth" and "three forty-five PM". Raw, the
model reads the time digit by digit ("3, 4, 5 p.m.", #186), so s2's pauses
are not the app's.
The sampler is numpy's, not java.util.Random, so a render is the app's in
distribution, not sample for sample: pacing is measured over --seeds renders.

Silence detector (fixed, so numbers compare across voices and runs):
  20 ms RMS windows every 10 ms; a window is silent below the clip's 95th
  percentile window level minus 35 dB. A pause inside a chunk is a silent run
  of at least 150 ms (shorter runs are stop closures). The pause between two
  sentence chunks is the first chunk's trailing silence plus the next one's
  leading silence, whatever its length. Speech rate counts hand-checked
  syllables: "articulation" over the time not spent in pauses, "overall" over
  the whole paragraph as heard. At 1.5x the app time-stretches Pocket's 1x
  render, so every duration scales by 1/1.5.

usage:
  pacing.py --bundle DIR --out DIR [--voices k1,k2 | --all] [--seeds 1,2,3]
            [--wav KEY=path.wav ...] [--trim KEY ...] [--trim-edges KEY ...]
            [--threads 8] [--strict]
  pacing.py --out DIR --analyze-only      (re-measure existing renders)
--voices defaults to the bundle's English voices (library.json + Alba).
--trim KEY renders KEY again from its library clip with every silence cut to
200 ms (variant KEY+trim); --trim-edges KEY cuts only the clip's leading and
trailing silence (KEY+edges). --strict exits 1 when a voice is flagged.
needs: numpy, onnxruntime, sentencepiece
"""
import argparse, json, os, re, sys, wave
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))

# The default-voice lab's s1-s5, then a comma-heavy and a list sentence; one
# request, in this order. Syllables counted by hand ("14th" = four-teenth,
# "3:45 PM" = three for-ty-five P M).
SENTENCES = [
    ("s1", "The library opens at nine, so let's grab a coffee first and walk over together.", 22),
    ("s2", "Your appointment is on Tuesday, March 14th, at 3:45 PM. Please arrive ten minutes early.", 26),
    ("s3", "She opened the letter slowly, read it twice, and then began to laugh.", 17),
    ("s4", "Did you remember to charge your phone before we left the house?", 15),
    ("s5", "In the morning the fog lifted from the valley, and for the first time in weeks "
           "we could see the mountains clearly.", 28),
    ("comma", "Well, honestly, if you ask me, the plan was fine, the timing was not, and nobody, "
              "not even Sam, saw it coming.", 30),
    ("list", "For the trip we need bread, cheese, apples, two bottles of water, sunscreen, and a map.", 20),
]
PARAGRAPH = " ".join(t for _, t, _ in SENTENCES)
SYLLABLES = sum(n for _, _, n in SENTENCES)

SR = 24000
TEMPERATURE = 0.3
NOISE_CLAMP = 3.0
EOS_THRESHOLD, EOS_CONFIRM, EOS_WINDOW = -4.0, 0.0, 3
MAX_FRAMES_HARD_CAP, MAX_FLOW_CACHE, MIMI_CAPACITY = 500, 1000, 320
MIN_CHUNK_CHARS = 40

WIN_MS, HOP_MS = 20, 10
REL_DB = 35.0
MIN_PAUSE_MS = 150
TRIM_KEEP_MS = 200

# Flag limits, from the v33 English bundle's 71 voices (#183, one seed each): the
# median pause between sentences spans 600-770 ms (quartiles), 965 at p90; the
# longest pause 810 ms median, 1280 at p90; silence 24% median, 32% at p90.
# Alba is at 590 ms, the Kyutai donors Stephen, Mary, Ramone and Javert at
# 960-1020. A render with almost no silence means a noise floor the detector
# can't see under (its pauses go unmeasured), not a voice that never pauses.
FLAG_SENTENCE_PAUSE_MS = 900
FLAG_LONGEST_PAUSE_MS = 1500
FLAG_SILENCE_SHARE = 0.33
FLAG_NO_SILENCE_SHARE = 0.05

SMART = {"‘": "'", "’": "'", "“": '"', "”": '"', "–": "-", "—": "-", "…": ".", " ": " "}


# -- text, as PocketEngine prepares it -------------------------------------

def prepare(text):
    """PocketEngine.preprocessForPocket for plain English text."""
    s = " ".join("".join(SMART.get(c, c) for c in text.strip()).split())
    s = s[0].upper() + s[1:]
    return s + "." if s[-1].isalnum() else s


def chunks(text):
    """pocketOuterChunks at Natural: sentence chunks, short runs merged up to 40 chars."""
    out, acc = [], ""
    for sent in re.split(r"(?<=[.!?;:])\s+", prepare(text)):
        acc = f"{acc} {sent}".strip()
        if len(acc) >= MIN_CHUNK_CHARS:
            out.append(acc)
            acc = ""
    if acc:
        out.append(acc)
    return out


# -- render ------------------------------------------------------------------

class Pocket:
    def __init__(self, bundle, threads):
        import onnxruntime as ort
        import sentencepiece as spm
        self.ort, self.bundle = ort, Path(bundle)
        self.spec = json.loads((self.bundle / "bundle.json").read_text())
        files = self.spec["onnx_files"]

        def sess(name, n):
            so = ort.SessionOptions()
            so.intra_op_num_threads, so.inter_op_num_threads = n, 1
            so.log_severity_level = 3
            so.add_session_config_entry("session.intra_op.allow_spinning", "0")
            return ort.InferenceSession(str(self.bundle / files[name]), so, providers=["CPUExecutionProvider"])

        half = max(1, threads // 2)
        self.text = sess("text_conditioner", threads)
        self.main = sess("flow_lm_main", threads)
        self.flow = sess("flow_lm_flow", half)
        self.dec = sess("mimi_decoder", half)
        self.fm, self.mm = self.spec["flow_lm_state_manifest"], self.spec["mimi_state_manifest"]
        self.sp = spm.SentencePieceProcessor()
        self.sp.Load(str(self.bundle / self.spec["tokenizer_file"]))
        self.bos = np.load(self.bundle / self.spec["bos_before_voice_file"]).astype(np.float32)
        self.main_out = [o.name for o in self.main.get_outputs()]
        self.dec_out = [o.name for o in self.dec.get_outputs()]
        self.flow_dyn = self._dynamic(self.main, self.fm, 2)
        mimi_dyn = self._dynamic(self.dec, self.mm, 3)
        cap = MIMI_CAPACITY if mimi_dyn else min(
            e["shape"][3] for e in self.mm if self._cache(e) and not e["path"].startswith("encoder"))
        self.batch = max(1, (cap - 249) // 16)  # PocketMimiBatch: larger runs corrupt
        self.mimi_init = {}
        for e in self.mm:
            shape = list(e["shape"])
            if self._cache(e) and mimi_dyn:
                shape[3] = 0 if e["path"].startswith("encoder") else cap
            self.mimi_init[e["input_name"]] = self._fill(e, shape)
        self.encoder = None

    @staticmethod
    def _cache(e):
        return e["dtype"] == "float32" and len(e["shape"]) == 5

    @staticmethod
    def _fill(e, shape):
        dt = {"float32": np.float32, "int64": np.int64, "bool": np.bool_}[e["dtype"]]
        if e["fill"] == "nan":
            return np.full(shape, np.nan, dt)
        return np.ones(shape, dt) if e["fill"] == "ones" else np.zeros(shape, dt)

    def _dynamic(self, s, manifest, axis):
        e = next(e for e in manifest if self._cache(e) and not e["path"].startswith("encoder"))
        return not isinstance({i.name: i.shape for i in s.get_inputs()}[e["input_name"]][axis], int)

    def _run_main(self, feed):
        out = self.main.run(self.main_out, feed)
        return out[0], out[1], {e["input_name"]: out[2 + e["index"]] for e in self.fm}

    def _state(self, length, base=None):
        """flow_lm state with caches of `length` rows: fresh, or `base` padded with NaN."""
        st = {}
        for e in self.fm:
            if base is None:
                shape = list(e["shape"])
                if self._cache(e):
                    shape[2] = length
                a = self._fill(e, shape)
            else:
                a = base[e["input_name"]]
                if self._cache(e) and a.shape[2] < length:
                    pad = np.full(a.shape[:2] + (length - a.shape[2],) + a.shape[3:], np.nan, np.float32)
                    a = np.concatenate([a, pad], axis=2)
            st[e["input_name"]] = np.ascontiguousarray(a)
        return st

    def embedding(self, voice=None, wav=None):
        """[frames, 1024]: the APK's shared latent x the bundle's projection (v35), the shipped
        voice_cache/<voice>.emb (older bundles), or WAV encoded as the app does."""
        if wav is None:
            projection = self.bundle / "speaker_proj.npy"
            if projection.exists():
                latents = json.loads((HERE / "latents.json").read_text())
                at = latents["voices"][voice]
                raw = (HERE.parents[1] / "app/src/main/assets" / latents["asset"]).read_bytes()
                z = np.frombuffer(raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32)
                return (z @ np.load(projection)).astype(np.float32)
            b = (self.bundle / "voice_cache" / f"{voice}.emb").read_bytes()
            n = int.from_bytes(b[:4], "little", signed=True)
            return np.frombuffer(b, "<f4", offset=4).reshape(n, -1).astype(np.float32)
        import make_voice_cache as mvc
        if self.encoder is None:
            so = self.ort.SessionOptions()
            so.intra_op_num_threads = so.inter_op_num_threads = 1
            self.encoder = self.ort.InferenceSession(
                str(self.bundle / self.spec["onnx_files"]["mimi_encoder"]), so, providers=["CPUExecutionProvider"])
        return mvc.encode(self.encoder, mvc.preprocess(Path(wav), self.spec))

    def prompt(self, emb):
        """BOS + voice prefill, once per voice: (state, rows)."""
        e = np.concatenate([self.bos, emb[None]], axis=1)
        rows = e.shape[1]
        length = (rows + 63) // 64 * 64 if self.flow_dyn else MAX_FLOW_CACHE
        _, _, st = self._run_main({"sequence": np.zeros((1, 0, 32), np.float32),
                                   "text_embeddings": e, **self._state(length)})
        return st, rows

    def render_chunk(self, prompt, text, rng):
        st0, rows = prompt
        ids = np.array(self.sp.Encode(text), np.int64).reshape(1, -1)
        frames = min(int(np.ceil((ids.shape[1] / 3.0 + 2.0) * 12.5)), MAX_FRAMES_HARD_CAP)
        length = (min(MAX_FLOW_CACHE, (rows + ids.shape[1] + frames + 63) // 64 * 64)
                  if self.flow_dyn else MAX_FLOW_CACHE)
        te = self.text.run(None, {"token_ids": ids})[0]
        te = te[None] if te.ndim == 2 else te
        _, _, st = self._run_main({"sequence": np.zeros((1, 0, 32), np.float32),
                                   "text_embeddings": te, **self._state(length, st0)})
        after = (3 if len(text.split()) <= 4 else 1) + 2
        window = min(EOS_WINDOW, after)
        curr = np.full((1, 1, 32), np.nan, np.float32)
        empty_te = np.zeros((1, 0, 1024), np.float32)
        std = np.sqrt(TEMPERATURE)
        lat, fired, cand, peak = [], -1, -1, -np.inf
        for f in range(frames):
            cond, eos, st = self._run_main({"sequence": curr, "text_embeddings": empty_te, **st})
            x = rng.normal(0, std, (1, 32)).astype(np.float32)
            while np.any(np.abs(x) > NOISE_CLAMP):
                bad = np.abs(x) > NOISE_CLAMP
                x[bad] = rng.normal(0, std, bad.sum())
            d = self.flow.run(None, {"c": cond, "s": np.zeros((1, 1), np.float32),
                                     "t": np.ones((1, 1), np.float32), "x": x})[0]
            curr = (x + d).reshape(1, 1, 32).astype(np.float32)
            lat.append(curr)
            logit = float(eos.reshape(-1)[0])
            if fired < 0:  # PocketEosGate
                if cand < 0:
                    if logit > EOS_THRESHOLD:
                        cand, peak = f, logit
                elif logit > peak:
                    peak = logit
                if cand >= 0:
                    if peak >= EOS_CONFIRM:
                        fired = cand
                    elif f - cand + 1 >= window:
                        cand = -1
            if fired >= 0 and f - fired + 1 >= after:
                break
        lat = np.concatenate(lat, axis=1)
        carry, pcm = dict(self.mimi_init), []
        for i in range(0, lat.shape[1], self.batch):
            out = self.dec.run(self.dec_out, {"latent": np.ascontiguousarray(lat[:, i:i + self.batch]), **carry})
            pcm.append(out[0].reshape(-1))
            carry = {e["input_name"]: out[1 + e["index"]] for e in self.mm}
        return np.clip(np.nan_to_num(np.concatenate(pcm)), -1, 1).astype(np.float32)

    def render(self, prompt, seed):
        """The paragraph as one request: per-chunk PCM, played back to back."""
        rng = np.random.default_rng(seed)
        return [self.render_chunk(prompt, c, rng) for c in chunks(PARAGRAPH)]


# -- audio io ------------------------------------------------------------------

def read_wav(path):
    w = wave.open(str(path))
    sr, ch, n = w.getframerate(), w.getnchannels(), w.getnframes()
    if w.getsampwidth() != 2:
        raise SystemExit(f"{path}: not 16-bit PCM")
    a = np.frombuffer(w.readframes(n), "<i2").astype(np.float32) / 32768
    return (a.reshape(-1, ch).mean(axis=1) if ch > 1 else a), sr


def write_wav(path, pcm, sr=SR):
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1), w.setsampwidth(2), w.setframerate(sr)
        w.writeframes((np.clip(pcm, -1, 1) * 32767).astype("<i2").tobytes())


# -- silence detector ------------------------------------------------------

def silent_windows(pcm, sr, ref_db=None):
    """Per 10 ms hop: True when the 20 ms window is REL_DB below the reference level."""
    win, hop = sr * WIN_MS // 1000, sr * HOP_MS // 1000
    n = max(1, 1 + (len(pcm) - win) // hop)
    idx = np.arange(win)[None] + hop * np.arange(n)[:, None]
    rms = np.sqrt(np.mean(np.pad(pcm, (0, max(0, idx.max() + 1 - len(pcm))))[idx] ** 2, axis=1))
    db = 20 * np.log10(rms + 1e-9)
    ref = np.percentile(db, 95) if ref_db is None else ref_db
    return db < ref - REL_DB, ref


def runs(mask):
    """(start, length) of each True run, in hops."""
    out, start = [], None
    for i, m in enumerate(np.append(mask, False)):
        if m and start is None:
            start = i
        elif not m and start is not None:
            out.append((start, i - start))
            start = None
    return out


def edges(mask):
    """Leading and trailing silent hops; an all-silent clip is all leading."""
    lead = int(np.argmin(mask)) if not mask.all() else len(mask)
    tail = int(np.argmin(mask[::-1])) if not mask.all() else 0
    return lead, tail


def inner_pauses(mask):
    lead, tail = edges(mask)
    return [n * HOP_MS for s, n in runs(mask)
            if s >= lead and s + n <= len(mask) - tail and s != 0 and n * HOP_MS >= MIN_PAUSE_MS]


def p90(xs):
    return float(np.percentile(xs, 90)) if xs else 0.0


def measure_render(chunk_pcm):
    """Pacing of one paragraph render (a list of chunk PCM played back to back)."""
    whole = np.concatenate(chunk_pcm)
    _, ref = silent_windows(whole, SR)
    masks = [silent_windows(c, SR, ref)[0] for c in chunk_pcm]
    joins, inside = [], []
    for a, b in zip(masks, masks[1:]):
        joins.append((edges(a)[1] + edges(b)[0]) * HOP_MS)
    for m in masks:
        inside += inner_pauses(m)
    total_s = len(whole) / SR
    silent_s = sum(m.sum() for m in masks) * HOP_MS / 1000
    pause_s = (sum(joins) + sum(inside) + edges(masks[0])[0] * HOP_MS + edges(masks[-1])[1] * HOP_MS) / 1000
    return {"duration_s": total_s, "joins_ms": joins, "inside_ms": inside,
            "silence_share": silent_s / total_s,
            "articulation_syl_s": SYLLABLES / max(1e-6, total_s - pause_s),
            "overall_syl_s": SYLLABLES / total_s}


def summarize(renders):
    joins = [j for r in renders for j in r["joins_ms"]]
    inside = [p for r in renders for p in r["inside_ms"]]
    mean = lambda k: float(np.mean([r[k] for r in renders]))  # noqa: E731
    return {
        "renders": len(renders),
        "sentence_pause_ms": {"median": float(np.median(joins)), "p90": p90(joins), "max": float(max(joins))},
        "inside_pause_ms": {"median": float(np.median(inside)) if inside else 0.0, "p90": p90(inside),
                            "per_render": len(inside) / len(renders)},
        "longest_pause_ms": float(max(joins + inside)),
        "silence_share": mean("silence_share"),
        "articulation_syl_s": mean("articulation_syl_s"),
        "overall_syl_s": mean("overall_syl_s"),
        "duration_s": mean("duration_s"),
    }


def measure_reference(path):
    pcm, sr = read_wav(path)
    mask, _ = silent_windows(pcm, sr)
    lead, tail = edges(mask)
    inner = inner_pauses(mask)
    return {"duration_s": len(pcm) / sr, "silence_share": float(mask.mean()),
            "speech_s": float((~mask).sum() * HOP_MS / 1000),
            "lead_ms": lead * HOP_MS, "tail_ms": tail * HOP_MS,
            "inner_pauses": len(inner), "longest_inner_ms": max(inner, default=0),
            "inner_pause_total_ms": sum(inner)}


def trim_reference(src, dst, edges_only=False):
    """Cut every silence in the clip, or only its leading and trailing one, to TRIM_KEEP_MS."""
    pcm, sr = read_wav(src)
    mask, _ = silent_windows(pcm, sr)
    hop, keep = sr * HOP_MS // 1000, TRIM_KEEP_MS // HOP_MS
    cut = np.zeros(len(pcm), bool)
    for s, n in runs(mask):
        if n > keep and (not edges_only or s == 0 or s + n == len(mask)):
            a, b = s + keep // 2, s + n - (keep - keep // 2)
            cut[a * hop: b * hop] = True
    write_wav(dst, pcm[~cut], sr)
    return dst


def flags(m):
    out = []
    if m["sentence_pause_ms"]["median"] > FLAG_SENTENCE_PAUSE_MS:
        out.append(f"sentence pause median {m['sentence_pause_ms']['median']:.0f} ms > {FLAG_SENTENCE_PAUSE_MS}")
    if m["longest_pause_ms"] > FLAG_LONGEST_PAUSE_MS:
        out.append(f"longest pause {m['longest_pause_ms']:.0f} ms > {FLAG_LONGEST_PAUSE_MS}")
    if m["silence_share"] > FLAG_SILENCE_SHARE:
        out.append(f"silence share {m['silence_share']:.0%} > {FLAG_SILENCE_SHARE:.0%}")
    if m["silence_share"] < FLAG_NO_SILENCE_SHARE:
        out.append(f"silence share {m['silence_share']:.0%} < {FLAG_NO_SILENCE_SHARE:.0%}: noisy, pauses unmeasured")
    return out


# -- main --------------------------------------------------------------------

def library_clips():
    lib = json.loads((HERE / "library.json").read_text())["voices"]
    return {v["key"]: (v["language"], Path(os.path.expanduser(v["clip_path"].split(":", 1)[1]))) for v in lib}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--bundle", type=Path)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--voices")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--seeds", default="1,2,3")
    ap.add_argument("--wav", action="append", default=[], metavar="KEY=PATH")
    ap.add_argument("--trim", action="append", default=[], metavar="KEY")
    ap.add_argument("--trim-edges", action="append", default=[], metavar="KEY")
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--analyze-only", action="store_true")
    ap.add_argument("--strict", action="store_true")
    a = ap.parse_args()
    seeds = [int(s) for s in a.seeds.split(",")]
    clips = library_clips()
    wav_dir = a.out / "wav"

    jobs = {}  # variant -> (emb voice key | None, wav path | None)
    if not a.analyze_only:
        if a.bundle is None:
            ap.error("--bundle is required unless --analyze-only")
        spec = json.loads((a.bundle / "bundle.json").read_text())
        # A v35 bundle (#203) carries no voices: they're the APK's latents (latents.json).
        voices = spec.get("predefined_voices") or list(json.loads((HERE / "latents.json").read_text())["voices"])
        if a.voices is not None:
            voices = [v for v in a.voices.split(",") if v]
        elif not a.all:
            voices = [v for v in voices if v == "alba" or clips.get(v, ("",))[0] == "en"]
        jobs = {v: (v, None) for v in voices}
        for kv in a.wav:
            k, p = kv.split("=", 1)
            jobs[k] = (None, Path(p))
        for k in a.trim:
            src = clips[k][1] if k in clips else a.bundle / "voices" / f"{k}.wav"
            jobs[f"{k}+trim"] = (None, trim_reference(src, a.out / "refs" / f"{k}+trim.wav"))
        for k in a.trim_edges:
            src = clips[k][1] if k in clips else a.bundle / "voices" / f"{k}.wav"
            jobs[f"{k}+edges"] = (None, trim_reference(src, a.out / "refs" / f"{k}+edges.wav", edges_only=True))
        pocket = Pocket(a.bundle, a.threads)
        for variant, (key, wav) in jobs.items():
            prompt = pocket.prompt(pocket.embedding(key, wav))
            for seed in seeds:
                parts = pocket.render(prompt, seed)
                write_wav(wav_dir / f"{variant}_s{seed}.wav", np.concatenate(parts))
                np.save(wav_dir / f"{variant}_s{seed}.chunks.npy", np.cumsum([len(p) for p in parts]))
                print(f"rendered {variant} seed {seed}: {sum(map(len, parts)) / SR:.1f} s", flush=True)

    report_path = a.out / "pacing.json"
    old_report = json.loads(report_path.read_text()) if report_path.exists() else {}
    old = old_report.get("voices", {})
    rendered = [p.name[: -len(".chunks.npy")].rsplit("_s", 1) for p in wav_dir.glob("*.chunks.npy")]
    variants = sorted({v for v, _ in rendered})
    seeds = sorted({int(n) for _, n in rendered})
    report = {"tool": "scripts/voice-library/pacing.py", "bundle": str(a.bundle) if a.bundle else old_report.get("bundle"),
              "temperature": TEMPERATURE, "seeds": seeds, "paragraph": PARAGRAPH, "syllables": SYLLABLES,
              "chunks": chunks(PARAGRAPH),
              "detector": {"window_ms": WIN_MS, "hop_ms": HOP_MS, "below_p95_db": REL_DB,
                           "min_inside_pause_ms": MIN_PAUSE_MS, "trim_keep_ms": TRIM_KEEP_MS},
              "flag_limits": {"sentence_pause_median_ms": FLAG_SENTENCE_PAUSE_MS,
                              "longest_pause_ms": FLAG_LONGEST_PAUSE_MS, "silence_share": FLAG_SILENCE_SHARE,
                              "min_silence_share": FLAG_NO_SILENCE_SHARE},
              "voices": {}}
    flagged = False
    for v in variants:
        renders = []
        for wav in sorted(wav_dir.glob(f"{v}_s*.wav")):
            if wav.name.rsplit("_s", 1)[0] != v:
                continue
            pcm, _ = read_wav(wav)
            bounds = np.load(wav.with_suffix(".chunks.npy"))
            renders.append(measure_render(np.split(pcm, bounds[:-1])))
        m = summarize(renders)
        base = v.split("+")[0]
        ref = a.out / "refs" / f"{v}.wav" if "+" in v else clips.get(base, (None, None))[1]
        if ref is None and a.bundle and (a.bundle / "voices" / f"{base}.wav").exists():
            ref = a.bundle / "voices" / f"{base}.wav"
        if ref is not None and Path(ref).exists():
            m["reference"] = {"path": str(ref).replace(str(Path.home()), "~"), **measure_reference(ref)}
        elif "reference" in old.get(v, {}):
            m["reference"] = old[v]["reference"]
        m["flags"] = flags(m)
        flagged |= bool(m["flags"])
        report["voices"][v] = m
    report_path.write_text(json.dumps(report, indent=1) + "\n")

    print(f"\n{'voice':16} {'sent.pause med/p90':>19} {'inside med':>10} {'longest':>8} {'silence':>8}"
          f" {'syl/s art/all':>14} {'ref silence':>11}  flags")
    for v, m in report["voices"].items():
        sp, r = m["sentence_pause_ms"], m.get("reference")
        print(f"{v:16} {sp['median']:8.0f} /{sp['p90']:6.0f} ms {m['inside_pause_ms']['median']:7.0f} ms"
              f" {m['longest_pause_ms']:5.0f} ms {m['silence_share']:7.0%} "
              f" {m['articulation_syl_s']:5.2f}/{m['overall_syl_s']:5.2f}"
              f" {(format(r['silence_share'], '9.0%') if r else '        -'):>11}  {'; '.join(m['flags'])}")
    print(f"\nreport: {report_path}")
    sys.exit(1 if a.strict and flagged else 0)


if __name__ == "__main__":
    main()
