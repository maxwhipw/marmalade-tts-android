#!/usr/bin/env python3
"""Render the voice roster's missing pairs (#225). Heavy-work box only (CPU heavy).

Reads plan.json (plan.py) and renders every job whose key has no finished render in CACHE/renders/,
through a port of the app's PocketEngine, driven by each download's bundle.json the way the app
is (the 100M languages and Small Pocket run the same code there too):
  - the voice: the APK's shared latent (latents.bin) x the download's speaker_proj.npy; a voice with
    no latent (withheld) is its clip prepared as the app prepares a reference
    (make_voice_cache.preprocess) through English Pocket's v34 encoder cut before its projection
    (build_latents.cut), then x the same projection. --route-check proves that cut on voices that do
    have a latent;
  - BOS + voice prefill, the text conditioner on the model text from plan.json (one sentence = one
    request = one chunk), the frame budget (tokens / 3 + 2 s, capped by the flow cache), noise
    sqrt(temperature) clamped to +-3 by resampling, one Euler step, exact mimi batches on the
    bundle's ring axis;
  - PocketEosGate as on main: threshold and first frame from bundle.json, frames after EOS by the
    model text's word count (<= 4 words: 3, else 1, + 2), confirm at 0 or a crossing held through
    the window (#207); Japanese ends on its first crossing (#221);
  - the chunk's last 40 ms fade out (PocketChunkFade, #223).
Not carried over: the app samples with java.util.Random, this with numpy, so a take is the app's in
distribution, not sample for sample. Seed 1 for every request, each at its job's temperature: the voice's locked
level as the app plays it (#284), else 0.3 (the app default).

usage: render.py PLAN CACHE --bundles DIR --latents latents.bin [--threads 6] [--shard i/n] [--route-check]
DIR holds the downloads unpacked: DIR/<engine root>/bundle.json (pocket-tts-en, ..., pocket-tts-en-small)
and DIR/encoder/ (the v34 English download, for clip voices).
needs: numpy, onnx, onnxruntime, sentencepiece
"""
import argparse
import json
import sys
import time
import wave
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "voice-library"))
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))
import cache  # noqa: E402

SR = 24000
NOISE_CLAMP = 3.0
EOS_THRESHOLD, EOS_CONFIRM, EOS_WINDOW = -4.0, 0.0, 3   # PocketEosGate defaults
MAX_FRAMES_HARD_CAP, MAX_FLOW_CACHE = 500, 1000
DYNAMIC_MIMI_CAPACITY, MIMI_RING_AXIS = 320, 3
FADE_MS = 40
ENDS_ON_FIRST_EOS = {"ja"}                               # PocketLanguage.endsOnFirstEos (#221)


def word_count(text):
    return len(text.split())


def frames_after_eos(spec, text):
    """PocketEngine.framesAfterEosFor: the bundle's recommendation, else 3 (<= 4 words) or 1, plus 2."""
    rec = spec.get("model_recommended_frames_after_eos")
    if rec is not None:
        return rec + 2
    return (3 if word_count(text) <= 4 else 1) + 2


class EosGate:
    """PocketEosGate.onFrame, line for line."""

    def __init__(self, frames_after, confirm, threshold, min_frame):
        self.after, self.confirm, self.threshold, self.min_frame = frames_after, confirm, threshold, min_frame
        self.window = min(EOS_WINDOW, frames_after)
        self.fired, self.cand, self.peak, self.low = -1, -1, -np.inf, np.inf
        self.rejected = 0

    def on_frame(self, f, logit):
        if self.fired < 0:
            if self.cand < 0:
                if f >= self.min_frame and logit > self.threshold:
                    self.cand, self.peak, self.low = f, logit, logit
            else:
                self.peak, self.low = max(self.peak, logit), min(self.low, logit)
            if self.cand >= 0:
                done = f - self.cand + 1 >= self.window
                if self.peak >= self.confirm or (done and self.low > self.threshold):
                    self.fired = self.cand
                elif done:
                    self.rejected += 1
                    self.cand = -1
        return self.fired >= 0 and f - self.fired + 1 >= self.after


def fade_out(pcm, n):
    """PocketChunkFade.fadeOut: raised cosine over the last n samples."""
    n = min(n, len(pcm))
    if n:
        i = np.arange(1, n + 1)
        pcm[-n:] *= (0.5 + 0.5 * np.cos(np.pi * i / n)).astype(np.float32)
    return pcm


class Engine:
    def __init__(self, bundle_dir, lang, threads):
        import onnxruntime as ort
        import sentencepiece as spm
        self.dir, self.lang = Path(bundle_dir), lang
        self.spec = json.loads((self.dir / "bundle.json").read_text())
        files = self.spec["onnx_files"]

        def sess(name, n):
            so = ort.SessionOptions()
            so.intra_op_num_threads, so.inter_op_num_threads = n, 1
            so.log_severity_level = 3
            so.add_session_config_entry("session.intra_op.allow_spinning", "0")
            return ort.InferenceSession(str(self.dir / files[name]), so, providers=["CPUExecutionProvider"])

        half = max(1, threads // 2)
        self.text = sess("text_conditioner", threads)
        self.main = sess("flow_lm_main", threads)
        self.flow = sess("flow_lm_flow", half)
        self.dec = sess("mimi_decoder", half)
        self.fm, self.mm = self.spec["flow_lm_state_manifest"], self.spec["mimi_state_manifest"]
        self.sp = spm.SentencePieceProcessor()
        self.sp.Load(str(self.dir / self.spec.get("tokenizer_file", "tokenizer.model")))
        self.bos = np.load(self.dir / self.spec.get("bos_before_voice_file", "bos_before_voice.npy")).astype(np.float32)
        self.proj = np.load(self.dir / self.spec.get("speaker_projection", "speaker_proj.npy")).astype(np.float32)
        self.cond_dim = int(self.spec["conditioning_dim"])
        self.main_out = [o.name for o in self.main.get_outputs()]
        self.dec_out = [o.name for o in self.dec.get_outputs()]
        self.threshold = float(self.spec.get("eos_threshold", EOS_THRESHOLD))
        self.min_frame = int(self.spec.get("min_frames_before_eos", 0))
        self.confirm = self.threshold if lang in ENDS_ON_FIRST_EOS else EOS_CONFIRM
        self.flow_dyn = self._dynamic(self.main, self.fm, 2)
        self.flow_rows = MAX_FLOW_CACHE if self.flow_dyn else min(e["shape"][2] for e in self.fm if self._cache(e))
        axis = int(self.spec.get("mimi_ring_axis", MIMI_RING_AXIS))
        mimi_dyn = self._dynamic(self.dec, self.mm, axis)
        cap = DYNAMIC_MIMI_CAPACITY if mimi_dyn else min(
            e["shape"][axis] for e in self.mm if self._cache(e) and not e["path"].startswith("encoder"))
        self.batch = max(1, (cap - 249) // 16)          # PocketMimiBatch.maxExactBatch
        self.mimi_init = {}
        for e in self.mm:
            shape = list(e["shape"])
            if self._cache(e) and mimi_dyn:
                shape[axis] = 0 if e["path"].startswith("encoder") else cap
            self.mimi_init[e["input_name"]] = self._fill(e, shape)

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
        st = {}
        for e in self.fm:
            if base is None:
                shape = list(e["shape"])
                if self._cache(e) and self.flow_dyn:
                    shape[2] = length
                a = self._fill(e, shape)
            else:
                a = base[e["input_name"]]
                if self._cache(e) and self.flow_dyn and a.shape[2] < length:
                    pad = np.full(a.shape[:2] + (length - a.shape[2],) + a.shape[3:], np.nan, np.float32)
                    a = np.concatenate([a, pad], axis=2)
            st[e["input_name"]] = np.ascontiguousarray(a)
        return st

    def prompt(self, latent):
        """BOS + voice prefill: (state, rows). The voice is latent x this download's projection."""
        emb = (latent @ self.proj).astype(np.float32)
        e = np.concatenate([self.bos, emb[None]], axis=1)
        rows = e.shape[1]
        length = (rows + 63) // 64 * 64 if self.flow_dyn else self.flow_rows
        _, _, st = self._run_main({"sequence": np.zeros((1, 0, 32), np.float32), "text_embeddings": e,
                                   **self._state(length)})
        return st, rows

    def render(self, prompt, text, seed, temperature):
        st0, rows = prompt
        rng = np.random.default_rng(seed)
        ids = np.array(self.sp.Encode(text), np.int64).reshape(1, -1)
        tokens = ids.shape[1]
        estimate = min(int(np.ceil((tokens / 3.0 + 2.0) * self.spec.get("frame_rate", 12.5))), MAX_FRAMES_HARD_CAP)
        budget = max(0, min(estimate, self.flow_rows - rows - tokens))   # PocketCacheShapes.frameBudget
        length = min(MAX_FLOW_CACHE, (rows + tokens + budget + 63) // 64 * 64) if self.flow_dyn else self.flow_rows
        te = self.text.run(None, {"token_ids": ids})[0]
        te = te[None] if te.ndim == 2 else te
        _, _, st = self._run_main({"sequence": np.zeros((1, 0, 32), np.float32), "text_embeddings": te,
                                   **self._state(length, st0)})
        gate = EosGate(frames_after_eos(self.spec, text), self.confirm, self.threshold, self.min_frame)
        curr = np.full((1, 1, 32), np.nan, np.float32)
        empty = np.zeros((1, 0, self.cond_dim), np.float32)
        std = np.sqrt(temperature)
        lat, stopped = [], False
        for f in range(budget):
            cond, eos, st = self._run_main({"sequence": curr, "text_embeddings": empty, **st})
            x = rng.normal(0, std, (1, 32)).astype(np.float32)
            while np.any(np.abs(x) > NOISE_CLAMP):
                bad = np.abs(x) > NOISE_CLAMP
                x[bad] = rng.normal(0, std, bad.sum())
            d = self.flow.run(None, {"c": cond, "s": np.zeros((1, 1), np.float32),
                                     "t": np.ones((1, 1), np.float32), "x": x})[0]
            curr = (x + d).reshape(1, 1, 32).astype(np.float32)
            lat.append(curr)
            if gate.on_frame(f, float(eos.reshape(-1)[0])):
                stopped = True
                break
        lat = np.concatenate(lat, axis=1)
        carry, pcm = dict(self.mimi_init), []
        for i in range(0, lat.shape[1], self.batch):
            out = self.dec.run(self.dec_out, {"latent": np.ascontiguousarray(lat[:, i:i + self.batch]), **carry})
            pcm.append(out[0].reshape(-1))
            carry = {e["input_name"]: out[1 + e["index"]] for e in self.mm}
        pcm = np.clip(np.nan_to_num(np.concatenate(pcm)), -1, 1).astype(np.float32)
        pcm = fade_out(pcm, SR * FADE_MS // 1000)
        return pcm, {"tokens": tokens, "budget": budget, "frames": int(lat.shape[1]), "eos_frame": gate.fired,
                     "stopped_on_eos": stopped, "rejected_crossings": gate.rejected,
                     "peak_dbfs": round(float(20 * np.log10(np.abs(pcm).max() + 1e-9)), 1)}


# -- voices ------------------------------------------------------------------------------------------

def local_path(clip_path):
    """'build-host:~/datasets/...' -> this machine's path."""
    return Path(clip_path.split(":", 1)[1] if ":" in clip_path else clip_path).expanduser()


class Voices:
    """Each voice's [frames, 32] latent: from the APK's latents.bin, or its clip through the cut encoder."""

    def __init__(self, latents_bin, encoder_dir):
        self.raw = Path(latents_bin).read_bytes()
        self.encoder_dir = Path(encoder_dir) if encoder_dir else None
        self._cut = None

    def apk(self, v):
        at = v["latent"]
        return np.frombuffer(self.raw, "<f4", count=at["frames"] * 32, offset=at["offset"]).reshape(-1, 32).copy()

    def prepare(self, v):
        """The clip as the encoder hears it (make_voice_cache.preprocess: resampled, clipping guard, 30 s cap)."""
        import hashlib
        from make_voice_cache import preprocess
        path = local_path(v["clip"]["path"])
        got = hashlib.sha256(path.read_bytes()).hexdigest()
        if got != v["clip"]["sha256"]:
            raise SystemExit(f"{v['key']}: {path} sha256 {got} != {v['clip']['sha256']}")
        return preprocess(path, json.loads((self.encoder_dir / "bundle.json").read_text()))

    def encode(self, v, gain_db=0.0):
        import onnx
        from build_latents import cut, run, session
        spec = json.loads((self.encoder_dir / "bundle.json").read_text())
        if self._cut is None:
            enc = onnx.load(str(self.encoder_dir / spec["onnx_files"]["mimi_encoder"]))
            self._cut = session(cut(enc))
        pcm = self.prepare(v)
        if gain_db:     # #252: plain gain after preprocess, so its clipping guard can't undo it (no clip: level_gain)
            pcm = pcm * np.float32(10 ** (gain_db / 20))
        return run(self._cut, pcm)

    def latent(self, v):
        return self.apk(v) if v.get("latent") else self.encode(v)


def route_check(voices, plan, n=3):
    """The cut encoder on a voice's clip must reproduce its APK latent (build_latents measured ~1e-6)."""
    out = []
    for v in [v for v in plan["voices"] if v.get("latent") and v.get("clip")
              and v["latent"]["recording_sha256"] == v["clip"]["sha256"]][:n]:
        a, b = voices.encode(v), voices.apk(v)
        rel = float(np.abs(a - b).max() / np.abs(b).max()) if a.shape == b.shape else f"shape {a.shape} vs {b.shape}"
        out.append({"voice": v["key"], "relative_max_difference": rel})
        print("route check", out[-1], flush=True)
    return out


def write_wav(path, pcm):
    import io
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1), w.setsampwidth(2), w.setframerate(SR)
        w.writeframes((np.clip(pcm, -1, 1) * 32767).astype("<i2").tobytes())
    cache.write_atomic(path, buf.getvalue())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("plan")
    ap.add_argument("cache")
    ap.add_argument("--bundles", required=True)
    ap.add_argument("--latents", required=True)
    ap.add_argument("--threads", type=int, default=6)
    ap.add_argument("--shard", default="0/1")
    ap.add_argument("--route-check", action="store_true")
    a = ap.parse_args()
    plan = json.loads(Path(a.plan).read_text())
    bundles, out = Path(a.bundles), Path(a.cache)
    voices = Voices(a.latents, bundles / "encoder")
    if a.route_check:
        cache.write_atomic(out / "route-check.json", json.dumps(route_check(voices, plan), indent=1))
    todo = cache.missing_renders(plan["jobs"], out)
    i, n = map(int, a.shard.split("/"))
    engines = [e for k, e in enumerate(plan["engines"]) if k % n == i]
    mine = {e["id"] for e in engines}
    todo = [j for j in todo if j["engine"] in mine]
    print(f"shard {a.shard}: {len(todo)} to render on {sorted(mine)}", flush=True)
    if not todo:
        return
    vmap = {v["key"]: v for v in plan["voices"]}
    sent = {(lang, s["id"]): s for lang, ss in plan["sentences"].items() for s in ss}
    latents = {}
    for e in engines:
        jobs = [j for j in todo if j["engine"] == e["id"]]
        if not jobs:
            continue
        eng = Engine(bundles / e["engine"], e["lang"], a.threads)
        prompts = {}
        for j in jobs:
            v = vmap[j["voice"]]
            if v["key"] not in latents:
                latents[v["key"]] = voices.latent(v)
            if v["key"] not in prompts:
                prompts = {v["key"]: eng.prompt(latents[v["key"]])}   # one voice's prompt at a time
            s = sent[(e["lang"], j["sentence"])]
            t0 = time.time()
            temp = j.get("temperature", plan["temperature"])
            pcm, meta = eng.render(prompts[v["key"]], s["model"], plan["seed"], temp)
            secs = len(pcm) / SR
            meta.update(key=j["key"], voice=v["key"], engine=e["id"], sentence=j["sentence"], text=s["model"],
                        seconds=round(secs, 2), render_s=round(time.time() - t0, 2),
                        rtf=round((time.time() - t0) / max(secs, 1e-3), 3), seed=plan["seed"],
                        temperature=temp, renderer=cache.RENDERER_VERSION,
                        voice_source="latent" if v.get("latent") else "clip+encoder")
            write_wav(out / "renders" / f"{j['key']}.wav", pcm)
            cache.write_atomic(out / "renders" / f"{j['key']}.json", json.dumps(meta, ensure_ascii=False))
            print(e["id"], v["key"], j["sentence"], meta["seconds"], "s", "" if meta["stopped_on_eos"] else "NO-EOS",
                  flush=True)


if __name__ == "__main__":
    main()
