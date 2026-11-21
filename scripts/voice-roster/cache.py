"""Cache keys for the voice roster (#225): what makes a render, a transcript or an embedding new.

A render's key covers everything that changes its audio: the voice (its APK latent, or its
clip and the encoder that turns it into a latent), the engine download, the exact text the
model gets, the seed, the temperature and the renderer's own version. Same inputs, same key,
so a rerun with nothing changed finds every key on disk and renders nothing.

Pure functions, no third-party imports: plan.py (hub), render.py, score.py and export.py
(heavy-work box) all use them, and test_cache.py checks them.
"""
import hashlib
import json
from pathlib import Path

# Bump when render.py changes what it produces for the same inputs (every render is redone).
RENDERER_VERSION = "1"

# How a clip voice's audio is resampled for the encoder (make_voice_cache.preprocess). A clip
# resampled another way is another voice: #229 replaced linear interpolation with this.
CLIP_RESAMPLER = "kaiser_best"


def digest(obj, n=20):
    """Short sha256 of a JSON-able object, key order independent."""
    blob = json.dumps(obj, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    return hashlib.sha256(blob).hexdigest()[:n]


def voice_identity(voice, encoder_sha=None):
    """What the renderer turns into this voice's embedding: its APK latent, or its clip through an encoder."""
    if voice.get("latent"):
        ident = {"latent": voice["latent"]["sha256"]}
        if voice.get("push"):       # #252: pushed from the average voice (#242) of a latents.bin
            ident["push"] = {"alpha": voice["push"]["alpha"], "average_of": voice["push"]["latents_sha256"]}
        return ident
    if voice.get("clip"):
        if not encoder_sha:
            raise ValueError(f"{voice['key']}: a clip voice needs the encoder's sha256")
        ident = {"clip": voice["clip"]["sha256"], "encoder": encoder_sha, "resampler": CLIP_RESAMPLER}
        if voice.get("level"):      # #252: the clip by plain gain at another clip's loudness
            ident["level_to"] = voice["level"]["clip"]["sha256"]
        return ident
    raise ValueError(f"{voice['key']}: neither a latent nor a clip")


def render_key(identity, engine_sha, model_text, seed, temperature, renderer=RENDERER_VERSION):
    return digest({"voice": identity, "engine": engine_sha, "text": model_text, "seed": seed,
                   "temperature": temperature, "renderer": renderer})


def score_key(model_id, render_or_ref_key):
    """A transcript or embedding is a function of the audio (its key) and the model."""
    return f"{model_id}/{render_or_ref_key}"


def ref_key(recording_sha):
    """An original clip is named by its recording's sha256."""
    return f"ref-{recording_sha[:20]}"


def rendered(cache, key):
    """A render counts as done only when both its audio and its metadata are on disk."""
    d = Path(cache) / "renders"
    return (d / f"{key}.wav").is_file() and (d / f"{key}.json").is_file()


def missing_renders(jobs, cache):
    """The plan's jobs that have no finished render in `cache` yet (one per key)."""
    seen, out = set(), []
    for j in jobs:
        if j["key"] not in seen and not rendered(cache, j["key"]):
            seen.add(j["key"])
            out.append(j)
    return out


def scored(cache, model_id, key):
    return (Path(cache) / "scores" / model_id / f"{key}.json").is_file()


def missing_scores(keys, cache, model_id):
    return [k for k in dict.fromkeys(keys) if not scored(cache, model_id, k)]


def write_atomic(path, data):
    """Write bytes or text so a killed run never leaves a half file under the final name."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".part")
    if isinstance(data, str):
        tmp.write_text(data)
    else:
        tmp.write_bytes(data)
    tmp.replace(path)
