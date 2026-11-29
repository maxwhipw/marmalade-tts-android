#!/usr/bin/env python3
"""Plan the voice roster (#225): every voice the app carries x every Pocket engine x the language's sentences.

Light (hub): reads only this checkout and data-curator's library manifests, and writes plan.json:
  voices   every voice in the app's code: the library voices (scripts/voice-library/library.json),
           config.json's `kept` voices (Alba, the Japanese and Hindi own voices) and its `withheld`
           ones, each with its status, metadata gaps, where its sound comes from (the APK latent, or
           its clip through the encoder) and which engines the app offers it on today;
  engines  the Pocket downloads the app's catalog names today (install/PocketBundleReleases.kt,
           and data/SmallPocket.kt's chosen size), with their archives' sha256;
  jobs     one per voice x engine x sentence, keyed by cache.render_key, at the voice's locked temperature
           (PocketVoiceTemperatureData.kt, as the app plays it; #284), else 0.3.
render.py, score.py and export.py run from it on the heavy-work box.

Status: `withheld` = config.json's withheld list (no latent; the app can't speak it); `clear` =
data-curator status ready; `held` = anything else (pending-max: Max's consent review). A voice whose
manifest licence can't ship (#254, scripts/voice-library/licences.py: share-alike, non-commercial or
no-derivatives) is no row at all, nor an impostor: it can never be a candidate. Not every `blocked`
voice: that status mixes reasons, and Max keeps voices he ruled out (Mary) visible in the labs.

usage: plan.py --out plan.json [--library ~/coding/data-curator/library] [--voices k1,k2] [--engines en,ja]
--voices renders only those voices (a pilot); --engines keeps only those engines.
"""
import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "voice-library"))
sys.path.insert(0, str(HERE.parent))
import cache  # noqa: E402
import hidden_languages  # noqa: E402
import pocketpcm  # noqa: E402
from licences import restricted  # noqa: E402

TEMPERATURE = 0.3  # PocketTemperature.DEFAULT, the app's level for a voice without a lock (#232)
LOCKS = "engine/pocket/PocketVoiceTemperatureData.kt"   # each voice's locked level (temperatures.py writes it)
SEED = 1
KOTLIN = ROOT / "app/src/main/java/app/marmalade/tts"

# Voices without a latent (withheld) are encoded from their clip with English Pocket's v34 encoder,
# cut before its speaker projection exactly as build_latents.py cuts it.
ENCODER = {"file": "pocket-tts-en-v2026_11.tar.gz",
           "sha256": "852030918e0cd64c6a43cb8fb876f0e59747f0f13346651a70016dfa3a9fb2f6",
           "note": "v34 English Pocket download (the last with a mimi_encoder)"}

LANG_LABEL = {"en": "English", "de": "German", "fr": "French", "es": "Spanish", "it": "Italian",
              "pt": "Portuguese", "nl": "Dutch", "hi": "Hindi", "ja": "Japanese"}
ENGINE_ORDER = ["en", "de", "fr", "es", "it", "pt", "nl", "hi", "ja"]


def git_head(path):
    try:
        return subprocess.run(["git", "-C", str(path), "rev-parse", "--short", "HEAD"],
                              capture_output=True, text=True, check=True).stdout.strip()
    except (subprocess.CalledProcessError, FileNotFoundError):
        return None


# -- the app's catalogs (Kotlin sources, read as text) ----------------------------------------------

def pocket_releases(src):
    """root engine -> (archive file, sha256) from PocketBundleReleases.kt."""
    return {m[0]: (m[1], m[2]) for m in re.findall(
        r'"(pocket-tts-[a-z]{2})" to PocketBundleRelease\("([^"]+)", "([0-9a-f]{64})"', src)}


def only_voice_keys(src):
    """language -> the only voice keys its engine offers for now, from PocketLanguages.kt's ONLY_VOICE_KEYS (#261)."""
    table = re.search(r"ONLY_VOICE_KEYS: Map<String, Set<String>> =(.*?)(?:\n\s*\n|\Z)", src, re.S)  # to the blank line: any layout, emptyMap() too
    if table is None:
        raise SystemExit("PocketLanguages.kt has no ONLY_VOICE_KEYS table")
    return {m[0]: set(re.findall(r'"(\w+)"', m[1])) for m in re.findall(r'"(\w+)" to setOf\(([^)]*)\)', table.group(1))}


ONLY_VOICE_KEYS = only_voice_keys((KOTLIN / "data/PocketLanguages.kt").read_text())
# Languages the app hides for now (#264, HiddenLanguages.kt: Hindi, Chinese): their engine offers nothing.
HIDDEN_LANGUAGES = hidden_languages.codes(ROOT)


def small_pocket(src):
    """(size id, label, archive file, sha256) of SmallPocket.SIZE, from SmallPocket.kt."""
    size = re.search(r'const val SIZE: String = "(\w+)"', src).group(1)
    for m in re.finditer(r'"(\w+)", "(\w+)", "(pocket-tts-en-small-[^"]+)",\s*"([0-9a-f]{64})"', src):
        if m.group(1) == size:
            return m.groups()
    raise SystemExit(f"SmallPocket.kt: no catalog row for SIZE {size}")


def language_blocks(src):
    """language code -> {"engine", "own": [(key, name, gender)]} from PocketLanguages.kt."""
    out = {}
    parts = re.split(r"PocketLanguage\(\s*", src)[1:]
    for p in parts:
        m = re.match(r'"([a-z]{2})",\s*"(pocket-tts-[a-z]{2})"', p)
        if not m:
            continue
        out[m.group(1)] = {
            "engine": m.group(2),
            "own": re.findall(r'PocketOwnVoice\("(\w+)", "([^"]+)", (?:"(\w+)"|null)', p),
        }
    return out


def shared_names(src):
    """key -> display name from VoiceLibraryData.kt's SharedVoice rows."""
    return dict(re.findall(r'SharedVoice\("(\w+)", "([^"]+)"', src))


# -- voices ------------------------------------------------------------------------------------------

def region_of(accent):
    """'es-PE' -> 'PE'; a bare language ('en') has no region."""
    if not accent or "-" not in accent:
        return None
    return accent.split("-", 1)[1]


def status_of(key, manifest, withheld):
    if key in withheld:
        return "withheld", withheld[key]
    if manifest is None:
        return "held", "no data-curator manifest"
    if manifest.get("status") == "ready":
        return "clear", manifest.get("status_note", "")
    return "held", f"{manifest.get('status')}: {manifest.get('status_note', '')}"


def missing_fields(v):
    gaps = []
    if v["gender"] not in ("female", "male"):
        gaps.append("gender")
    if not v["accent"]:
        gaps.append("accent")
    if not v["region"]:
        gaps.append("region")
    if not v["licence"]:
        gaps.append("licence")
    return gaps


def licence_out(manifest):
    """True when a data-curator manifest's licence can't ship (#254, licences.py), so the voice is never
    a lab candidate. Reads `licence`, else `license`; no manifest or no licence keeps the voice."""
    m = manifest or {}
    return restricted(m.get("licence") or m.get("license"))


def licence_out_keys(manifests):
    """The keys whose manifest licence can't ship: the plan leaves them out (#254)."""
    return sorted(k for k, m in manifests.items() if licence_out(m))


def build_voices(library, config, latents, manifests, names, langs):
    """Every voice in the app's code but those whose licence can't ship, in a stable order: library
    voices, then kept, then withheld-only."""
    withheld = config.get("withheld", {})
    overrides = config.get("recording_overrides", {})
    kept = config.get("kept", {})
    own = {k: (n, g, code) for code, b in langs.items() for k, n, g in b["own"]}
    keys = [v["key"] for v in library["voices"]]
    keys += [k for k in kept if k not in keys]
    keys += [k for k in withheld if k not in keys]
    lib = {v["key"]: v for v in library["voices"]}
    out = set(licence_out_keys(manifests))
    voices = []
    for key in keys:
        if key in out:
            continue
        m = manifests.get(key)
        rec = overrides.get(key) or lib.get(key) or kept.get(key) or {}
        clip_path = rec.get("clip_path") or (m or {}).get("clip_path")
        clip_sha = rec.get("sha256") or (m or {}).get("sha256")
        status, note = status_of(key, m, withheld)
        lat = latents["voices"].get(key)
        v = {
            "key": key,
            "name": names.get(key) or (own.get(key) or [None])[0] or (m or {}).get("display_name_proposed") or key,
            "gender": (m or {}).get("gender") or (own.get(key) or [None, None])[1],
            "language": ((m or {}).get("language") or lib.get(key, {}).get("language") or kept.get(key, {}).get("language")
                         or (own.get(key) or [None] * 3)[2]),
            "accent": (m or {}).get("accent"),
            "licence": (m or {}).get("licence"),
            "credit": (m or {}).get("credit"),
            "status": status,
            "status_note": note,
            "latent": ({"sha256": lat["sha256"], "offset": lat["offset"], "frames": lat["frames"],
                        "recording_sha256": lat["recording_sha256"]} if lat else None),
            "clip": {"path": clip_path, "sha256": clip_sha} if clip_path and clip_sha else None,
        }
        v["region"] = region_of(v["accent"])
        v["missing"] = missing_fields(v)
        if lat and v["clip"] and lat["recording_sha256"] != clip_sha:
            v["missing"].append("clip-differs-from-latent")
        v["renderable"] = bool(v["latent"] or v["clip"])
        if not v["renderable"]:
            v["not_rendered"] = "no latent and no clip on record" + (f" ({note})" if status == "withheld" else "")
        voices.append(v)
    return voices


def offered(voice, engine, config):
    """Does the app offer this voice on this engine today (SharedVoices.forEngine, SmallPocket.voices)? Only
    the engine of the language its clip is recorded in (#259, the app's SharedVoices.offers), unless that language
    offers only some of its voices for now (#261, ONLY_VOICE_KEYS: German, Thorsten alone), and no withheld voice
    nor any voice on a hidden language's engine (#264, HIDDEN_LANGUAGES: Hindi)."""
    if voice["key"] in config.get("withheld", {}) or engine["lang"] in HIDDEN_LANGUAGES:
        return False
    if engine["id"] == "en-small":
        # English Pocket's offered voices that have a shared latent.
        return bool(voice["latent"]) and offered(voice, {"id": "en", "engine": "pocket-tts-en", "lang": "en"}, config)
    only = ONLY_VOICE_KEYS.get(engine["lang"])
    return voice["language"] == engine["lang"] and (only is None or voice["key"] in only)


# -- engines -----------------------------------------------------------------------------------------

def build_engines():
    releases = pocket_releases((KOTLIN / "install/PocketBundleReleases.kt").read_text())
    engines = []
    for code in ENGINE_ORDER:
        root = f"pocket-tts-{code}"
        if root not in releases:
            raise SystemExit(f"PocketBundleReleases.kt has no {root}")
        f, sha = releases[root]
        engines.append({"id": code, "engine": root, "lang": code, "label": f"Pocket {LANG_LABEL[code]}",
                        "file": f, "sha256": sha})
    size, label, f, sha = small_pocket((KOTLIN / "data/SmallPocket.kt").read_text())
    engines.append({"id": "en-small", "engine": "pocket-tts-en-small", "lang": "en",
                    "label": f"Pocket {label} (English)", "file": f, "sha256": sha, "size": size})
    return engines


def app_engine_names(kotlin=None):
    """Roster engine id -> the engine name the app routes by (TtsEngine.engineName)."""
    kotlin = kotlin or KOTLIN
    en = re.search(r'const val ENGINE = "([^"]+)"', (kotlin / "data/PocketVoiceCatalog.kt").read_text()).group(1)
    small = re.search(r'const val ENGINE = "([^"]+)"', (kotlin / "data/SmallPocket.kt").read_text()).group(1)
    names = {"en": en, "en-small": small}
    for code, block in language_blocks((kotlin / "data/PocketLanguages.kt").read_text()).items():
        names.setdefault(code, block["engine"])
    return names


def voice_eq(engines):
    """Roster engine id -> voice -> its high shelf [Hz, dB, slope] (pocketpcm.VOICE_EQ, #237): export.py measures
    those pairs' loudness with the shelf on, as the app plays them."""
    names = app_engine_names()
    return {e["id"]: {v: list(sh) for v, sh in pocketpcm.VOICE_EQ.get(names[e["id"]], {}).items()}
            for e in engines if pocketpcm.VOICE_EQ.get(names[e["id"]])}


def locked_temperatures(kotlin=None):
    """Voice key -> its locked temperature, as the app plays it (PocketVoiceTemperatureData.kt, #232)."""
    src = ((kotlin or KOTLIN) / LOCKS).read_text()
    return {k: float(t) for k, t in re.findall(r'"([^"]+)" to ([0-9.]+)f', src)}


def build_jobs(voices, engines, sentences, encoder_sha):
    """One job per voice x engine x sentence, at the voice's temperature (its lock, #284), else TEMPERATURE."""
    jobs = []
    for v in voices:
        if not v["renderable"]:
            continue
        ident = cache.voice_identity(v, encoder_sha)
        temp = v.get("temperature", TEMPERATURE)
        for e in engines:
            for s in sentences[e["lang"]]:
                key = cache.render_key(ident, e["sha256"], s["model"], SEED, temp)
                jobs.append({"key": key, "voice": v["key"], "engine": e["id"], "sentence": s["id"], "temperature": temp})
    return jobs


def load_manifests(library_dir, keys):
    out = {}
    for k in keys:
        p = Path(library_dir) / "voices" / f"{k}.json"
        if p.is_file():
            out[k] = json.loads(p.read_text())
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--library", default=str(Path.home() / "coding/data-curator/library"))
    ap.add_argument("--voices", help="render only these keys (a pilot); every voice stays a row and an impostor")
    ap.add_argument("--engines", help="only these engine ids")
    a = ap.parse_args()

    vl = HERE.parent / "voice-library"
    library = json.loads((vl / "library.json").read_text())
    config = json.loads((vl / "config.json").read_text())
    latents = json.loads((vl / "latents.json").read_text())
    sentences = json.loads((HERE / "sentences.json").read_text())["languages"]
    langs = language_blocks((KOTLIN / "data/PocketLanguages.kt").read_text())
    names = shared_names((KOTLIN / "data/VoiceLibraryData.kt").read_text())
    names.setdefault("alba", "Alba")

    keys = [v["key"] for v in library["voices"]] + list(config.get("kept", {})) + list(config.get("withheld", {}))
    manifests = load_manifests(a.library, dict.fromkeys(keys))
    voices = build_voices(library, config, latents, manifests, names, langs)
    engines = build_engines()
    if a.engines:
        want = a.engines.split(",")
        engines = [e for e in engines if e["id"] in want]
    locks = locked_temperatures()
    for v in voices:
        v["offered"] = {e["id"]: offered(v, e, config) for e in engines}
        v["temperature"] = locks.get(v["key"], TEMPERATURE)
    jobs = build_jobs(voices, engines, sentences, ENCODER["sha256"])
    if a.voices:
        want = set(a.voices.split(","))
        jobs = [j for j in jobs if j["voice"] in want]

    plan = {
        "_generated": "by scripts/voice-roster/plan.py",
        "repo_commit": git_head(ROOT),
        "library_commit": git_head(a.library),
        "app_library_commit": library.get("source_commit"),
        "temperature": TEMPERATURE,   # a voice without a lock; each voice's own is voices[].temperature (#284)
        "seed": SEED,
        "renderer": cache.RENDERER_VERSION,
        "encoder": ENCODER,
        "latents": {"asset": latents["asset"], "sha256": latents["sha256"]},
        "engines": engines,
        "voice_eq": voice_eq(engines),
        "voices": voices,
        "sentences": {e["lang"]: sentences[e["lang"]] for e in engines},
        "jobs": jobs,
    }
    cache.write_atomic(a.out, json.dumps(plan, ensure_ascii=False, indent=1))
    n = sum(v["renderable"] for v in voices)
    print(f"{len(voices)} voices ({n} renderable), {len(engines)} engines, {len(jobs)} renders -> {a.out}")
    for v in voices:
        if not v["renderable"]:
            print(f"  not rendered: {v['key']}: {v['not_rendered']}")
    for key in licence_out_keys(manifests):
        m = manifests[key]
        print(f"  left out, its licence can't ship: {key} ({m.get('licence') or m.get('license')})")


if __name__ == "__main__":
    main()
