#!/usr/bin/env python3
"""#383: Max's final 2.0.0 listening pass. Every voice 2.0.0 offers, cloned as the app plays it, beside the exact
reference clip its shipped latent was made from.

  plan        (hub, light) the voices the app offers (data-curator's release list, `offer` = yes, each with a latent
              in latents.json), each with: its latent (the APK's latents.bin), the reference clip build_latents.py
              made it from (recording_sha256), the clip's own words (the data-curator voice file's transcript, or
              Whisper on the box), and the app's per-voice settings read from the Kotlin tables on this checkout:
              locked temperature (PocketVoiceTemperatureData), gain (PocketVoiceGainData), EQ (PocketVoiceEq).
              Plus dwp's untrimmed clip (refs/dwp.prev.wav), whose latent the cut v34 encoder makes (Max hasn't
              picked trimmed vs untrimmed, data-curator 2026-12-08).
  transcribe  (box) Whisper large-v3 on the clips with no transcript.
  render      (box) the clone reads its reference clip's words: chunked as PocketEngine.pocketOuterChunks does
              (sentences, under 40 characters merge with the next; French and Portuguese keep a <= 2-word opening
              apart), each chunk its own request (render.Engine: EOS gate, fade), seed 1 at the voice's locked
              temperature; the chunks joined, then the app's output stage over the whole request (gain, EQ,
              PocketLimiter, PCM16: pocketpcm). The original: plain gain to -20 LUFS, as the native voices lab.
              Both to 64 kbit/s Opus.
numpy sampling, not java.util.Random: a take is the app's in distribution, not sample for sample.

  manifest    (hub) the lab's manifest: the plan, the render results and the ASR check, with each voice's gender,
              accent, licence and credit from data-curator's library/voices.index.json.

usage: final200.py plan --out plan.json [--names-ref origin/child/381-voice-names-lab]
       final200.py transcribe plan.json transcripts.json
       final200.py render plan.json transcripts.json OUT --bundles DIR --latents latents.bin [--threads 6]
"""
import argparse
import csv
import json
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))
DC = Path.home() / "coding/data-curator"
POCKET = REPO / "app/src/main/java/app/marmalade/tts/engine/pocket"
SEED = 1
DEFAULT_TEMPERATURE = 0.3          # PocketTemperature.DEFAULT
ORIGINAL_LUFS = -20.0              # the native voices lab's level (same_words_remote.LAB_LUFS)
OPUS_KBPS = 64
MIN_CHARS, SHORT_OPENING_WORDS = 40, 2
SHORT_OPENINGS_APART = {"fr", "pt"}
ENGLISH_ENGINE = "pocket-tts-en-v2026_04"   # PocketVoiceCatalog.ENGINE
# The app's normaliser reads digits out; the model gets words (hand-spelled, checked against the clip).
SPELLED = {"dwp": ("10", "ten"), "yesid": ("6", "seis")}
DWP_UNTRIMMED = {"clip_path": "build-host:~/datasets/voice/kyutai-unmute-voice-donations/refs/dwp.prev.wav",
                 "sha256": "091c9b68"}  # prefix: data-curator's dwp.json status_note; the box checks the full hash


def engine_name(lang):
    return ENGLISH_ENGINE if lang == "en" else f"pocket-tts-{lang}"


# -- the app's Kotlin tables -------------------------------------------------------------------------

def kotlin_temperatures():
    src = (POCKET / "PocketVoiceTemperatureData.kt").read_text()
    return {k: float(v) for k, v in re.findall(r'"([^"]+)" to ([0-9.]+)f', src)}


def kotlin_gains():
    src = (POCKET / "PocketVoiceGainData.kt").read_text()
    body = src[src.index("val gainsDb"):]
    out = {}
    for engine, block in re.findall(r'"([^"]+)" to mapOf\((.*?)\n        \)', body, re.S):
        out[engine] = {k: float(v) for k, v in re.findall(r'"([^"]+)" to (-?[0-9.]+)f', block)}
    return out


def kotlin_eq():
    src = (POCKET / "PocketVoiceEq.kt").read_text()
    out = {}
    for engine, block in re.findall(r'"([^"]+)" to mapOf\((.*?)\)\),?\n', src, re.S):
        for k, f, g, s in re.findall(r'"([^"]+)" to PocketShelf\(freqHz = ([0-9.]+), gainDb = (-?[0-9.]+), '
                                     r'slope = ([0-9.]+)', block + ")"):
            out.setdefault(engine, {})[k] = (float(f), float(g), float(s))
    return out


# -- chunking (PocketEngine.pocketOuterChunks at Natural pace) ----------------------------------------

CLAUSE_END = re.compile(r"(?<=[.!?:;])\s+|(?<=[。！？])|\n+")   # TextChunker.CLAUSE_END (sentenceOnly)


def chunks(text, lang):
    """TextChunker.chunk(sentenceOnly, minChars 40, maxChars 255) + mergeUpToMin: a chunk under 40 characters takes
    the next sentence (joined by a space), unless shortOpeningsApart (fr, pt) and the chunk is <= 2 words ending a
    real sentence. Abbreviation handling (SentenceGaps) is not ported: check the transcripts have none."""
    sentences = [s.strip() for s in CLAUSE_END.split(" ".join(text.split())) if s.strip()]
    out, cur = [], ""
    for s in sentences:
        if not cur:
            cur = s
            continue
        short_opening = (lang in SHORT_OPENINGS_APART and re.search(r"[.!?。！？]$", cur) and
                         sum(any(c.isalnum() for c in w) for w in cur.split(" ")) <= SHORT_OPENING_WORDS)
        if len(cur) < MIN_CHARS and not short_opening:
            cur = f"{cur} {s}"
        else:
            out.append(cur)
            cur = s
    if cur:
        out.append(cur)
    assert all(len(c) <= 255 for c in out), out
    return out


def model_text(text, lang):
    t = " ".join(text.split())
    return t.replace("、", ",").replace("。", ".") if lang == "ja" else t


# -- plan (hub) --------------------------------------------------------------------------------------

def names(ref):
    """key -> display name 2.0.0 ships (#381's branch: config.json name_overrides over the library name), and the
    name on main today."""
    def read(lib, cfg):
        over = json.loads(cfg).get("name_overrides", {})
        return {v["key"]: over.get(v["key"]) or v.get("display_name") or v.get("name") for v in json.loads(lib)["voices"]}
    show = lambda path: subprocess.check_output(["git", "-C", str(REPO), "show", f"{ref}:{path}"])
    new = read(show("scripts/voice-library/library.json"), show("scripts/voice-library/config.json"))
    old = read((REPO / "scripts/voice-library/library.json").read_text(),
               (REPO / "scripts/voice-library/config.json").read_text())
    return new, old


def plan(a):
    cfg = json.loads((REPO / "scripts/voice-library/config.json").read_text())
    lat = json.loads((REPO / "scripts/voice-library/latents.json").read_text())
    lib = {v["key"]: v for v in json.loads((REPO / "scripts/voice-library/library.json").read_text())["voices"]}
    rows = [r for r in csv.DictReader(open(DC / "research/release-2.0.0-voices.tsv"), delimiter="\t")
            if r["offer"] == "yes"]
    temps, gains, eq = kotlin_temperatures(), kotlin_gains(), kotlin_eq()
    import pocketpcm
    assert {e: {k: tuple(v) for k, v in m.items()} for e, m in pocketpcm.VOICE_EQ.items()} == eq, (eq, pocketpcm.VOICE_EQ)
    new_names, old_names = names(a.names_ref)
    voices, mismatches = [], []
    for r in rows:
        k, lang = r["key"], r["language"]
        latent = lat["voices"][k]               # KeyError = an offered voice with no latent: stop
        clip = (cfg["recording_overrides"].get(k) or cfg["kept"].get(k) or lib[k])["clip_path"]
        vf = json.loads((DC / f"library/voices/{k}.json").read_text())
        if vf.get("sha256") != latent["recording_sha256"]:
            mismatches.append({"key": k, "latent_clip": latent["recording_sha256"], "voice_file": vf.get("sha256")})
        text = vf.get("transcript") or None
        if text and k in SPELLED:
            text = text.replace(*SPELLED[k])
        eng = engine_name(lang)
        voices.append({
            "key": k, "row": k, "lang": lang, "engine_dir": f"pocket-tts-{lang}", "engine": eng,
            "name": new_names.get(k) or old_names.get(k) or vf.get("display_name_proposed") or k,
            "original_name": old_names.get(k) or vf.get("display_name_proposed") or k,
            "latent": {"offset": latent["offset"], "frames": latent["frames"], "sha256": latent["sha256"]},
            "clip": {"path": clip, "sha256": latent["recording_sha256"]},
            "text": text, "text_source": "data-curator voice file transcript" if text else None,
            "temperature": temps.get(k, DEFAULT_TEMPERATURE), "temperature_locked": k in temps,
            "gain_db": gains[eng][k], "eq": eq.get(eng, {}).get(k), "seed": SEED,
        })
    dwp = next(v for v in voices if v["key"] == "dwp")
    voices.append({**dwp, "row": "dwp~untrimmed", "latent": None,
                   "clip": {"path": DWP_UNTRIMMED["clip_path"], "sha256_prefix": DWP_UNTRIMMED["sha256"]}})
    out = {"_generated": "scripts/voice-roster/final200.py plan (#383)",
           "repo_commit": subprocess.check_output(["git", "-C", str(REPO), "rev-parse", "HEAD"], text=True).strip(),
           "latents_sha256": lat["sha256"], "names_ref": a.names_ref, "voices": voices,
           "voice_file_mismatches": mismatches}
    Path(a.out).write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print(f"{len(voices) - 1} voices + dwp untrimmed; no transcript: "
          f"{[v['row'] for v in voices if not v['text']]}; clip sha mismatches vs voice files: {mismatches}")


# -- box steps -------------------------------------------------------------------------------------

def local(path):
    return Path(path.split(":", 1)[1] if ":" in path else path).expanduser()


def check_clip(v):
    import hashlib
    p = local(v["clip"]["path"])
    got = hashlib.sha256(p.read_bytes()).hexdigest()
    want = v["clip"].get("sha256")
    if (want and got != want) or not got.startswith(v["clip"].get("sha256_prefix", "")):
        raise SystemExit(f"{v['row']}: {p} sha256 {got} != {want or v['clip']['sha256_prefix']}")
    return p, got


def transcribe(a):
    import score   # Whisper large-v3 as the roster runs it (same_words_remote.Asr's settings)
    p = json.loads(Path(a.plan).read_text())
    whisper, out = score.Whisper(a.threads), {}
    for v in [v for v in p["voices"] if not v["text"] or not v["latent"]]:
        path, _ = check_clip(v)
        segs, _ = whisper.m.transcribe(score.load16k(path), language=v["lang"], beam_size=5,
                                       condition_on_previous_text=False, vad_filter=False)
        segs = list(segs)
        out[v["row"]] = {"text": " ".join(s.text.strip() for s in segs).strip(), "lang": v["lang"],
                         "avg_logprob": round(sum(s.avg_logprob for s in segs) / max(1, len(segs)), 3)}
        print(v["row"], repr(out[v["row"]]["text"]), out[v["row"]]["avg_logprob"], flush=True)
    Path(a.out).write_text(json.dumps(out, ensure_ascii=False, indent=1))


def opus(wav, dst):
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", str(wav), "-c:a", "libopus", "-b:a",
                    f"{OPUS_KBPS}k", str(dst)], check=True)


def render(a):
    import numpy as np
    import soundfile as sf
    import loudness
    import pocketpcm
    import render as R
    p = json.loads(Path(a.plan).read_text())
    texts = json.loads(Path(a.transcripts).read_text()) if a.transcripts else {}
    out = Path(a.out)
    (out / "wav").mkdir(parents=True, exist_ok=True)
    bundles = Path(a.bundles)
    voices = R.Voices(a.latents, bundles / "encoder")
    results = {}
    by_engine = {}
    for v in p["voices"]:
        by_engine.setdefault(v["engine_dir"], []).append(v)
    for edir, vs in by_engine.items():
        eng = R.Engine(bundles / edir, vs[0]["lang"], a.threads)
        for v in vs:
            path, sha = check_clip(v)
            text = v["text"] or texts[v["row"]]["text"]
            if v["latent"]:
                latent = voices.apk({"latent": v["latent"]})
            else:   # dwp untrimmed: its clip through the cut v34 encoder, as build_latents.py makes a latent
                latent = voices.encode({"key": v["row"], "clip": {"path": v["clip"]["path"], "sha256": sha}})
            prompt = eng.prompt(latent)
            pieces, metas = [], []
            for c in chunks(text, v["lang"]):
                pcm, meta = eng.render(prompt, model_text(c, v["lang"]), v["seed"], v["temperature"])
                pieces.append(pcm)
                metas.append({"text": model_text(c, v["lang"]), **{k: meta[k] for k in
                              ("frames", "budget", "stopped_on_eos", "eos_frame")}})
            raw = np.concatenate(pieces)
            played = np.asarray(pocketpcm.render(raw.tolist(), R.SR, v["gain_db"], shelf=v["eq"]), np.float32)
            stem = v["row"].replace("~", "-")
            sf.write(str(out / "wav" / f"{stem}.clone.wav"), played, R.SR, subtype="PCM_16")
            m_clone = loudness.measure_pcm(played, R.SR)
            orig, sr = sf.read(str(path), dtype="float64", always_2d=True)
            orig = orig.mean(axis=1)
            m_orig = loudness.measure_pcm(orig, sr)
            g = ORIGINAL_LUFS - m_orig["lufs"]
            leveled = orig * 10 ** (g / 20)
            sf.write(str(out / "wav" / f"{stem}.original.wav"), np.clip(leveled, -1, 1), sr, subtype="PCM_16")
            for side in ("clone", "original"):
                opus(out / "wav" / f"{stem}.{side}.wav", out / f"{stem}.{side}.opus")
            results[v["row"]] = {
                "text": text, "chunks": metas, "seconds": round(len(played) / R.SR, 2),
                "clone_lufs": round(m_clone["lufs"], 2), "clone_true_peak": round(m_clone["true_peak"], 2),
                "original_seconds": round(len(orig) / sr, 2), "original_gain_db": round(g, 2),
                "original_peak_dbfs": round(float(20 * np.log10(np.abs(leveled).max() + 1e-12)), 2),
                "clip_sha256": sha, "latent_from": "latents.bin" if v["latent"] else "clip + cut v34 encoder",
            }
            print(v["row"], results[v["row"]]["seconds"], "s", "LUFS", results[v["row"]]["clone_lufs"],
                  "EOS" if all(m["stopped_on_eos"] for m in metas) else "NO-EOS", flush=True)
    # The encoder route must reproduce a shipped latent: dwp's trimmed clip vs its latents.bin entry.
    dwp = next(v for v in p["voices"] if v["row"] == "dwp")
    a1 = voices.encode({"key": "dwp", "clip": {"path": dwp["clip"]["path"], "sha256": dwp["clip"]["sha256"]}})
    b1 = voices.apk({"latent": dwp["latent"]})
    rel = float(np.abs(a1 - b1).max() / np.abs(b1).max()) if a1.shape == b1.shape else f"{a1.shape} vs {b1.shape}"
    print("route check dwp trimmed: relative max difference", rel, flush=True)
    (out / "results.json").write_text(json.dumps({"route_check_dwp": rel, "voices": results}, ensure_ascii=False,
                                                 indent=1))


ROW_NOTES = {
    "dwp": "Max's open pick: trimmed or untrimmed reference. This row is the trimmed clip (#136), which ships now.",
    "dwp~untrimmed": "Max's open pick: trimmed or untrimmed reference. This row is the untrimmed clip (refs/dwp.prev.wav), "
                     "its latent made the way build_latents.py makes one. Both clones read the trimmed clip's words.",
    "chujus": "His one donation is the whole reference: the original here is the same audio his latent was made from "
              "(no second recording exists). Max took him off the native lab on 2026-11-21 because he couldn't judge "
              "the clone for that reason.",
}


def manifest(a):
    p = json.loads((Path(a.audio) / "plan.json").read_text())
    res = json.loads((Path(a.audio) / "results.json").read_text())
    asr = json.loads((Path(a.audio) / "asr.json").read_text())
    idx = {v["key"]: v for v in json.loads((Path(a.data_curator) / "library/voices.index.json").read_text())["voices"]}
    rows = []
    for v in p["voices"]:
        r, m, stem = res["voices"][v["row"]], idx[v["key"]], v["row"].replace("~", "-")
        rows.append({
            "row": v["row"], "key": v["key"], "lang": v["lang"], "name": v["name"], "original_name": v["original_name"],
            "gender": m.get("gender"), "accent": m.get("accent"), "licence": m.get("licence"), "credit": m.get("credit"),
            "clone": f"final200/{stem}.clone.opus", "original": f"final200/{stem}.original.opus",
            "text": r["text"], "text_source": v["text_source"] or "Whisper large-v3 on the reference clip",
            "chunks": len(r["chunks"]), "stopped_on_eos": all(c["stopped_on_eos"] for c in r["chunks"]),
            "temperature": v["temperature"], "temperature_locked": v["temperature_locked"], "gain_db": v["gain_db"],
            "eq": v["eq"], "seed": v["seed"], "seconds": r["seconds"], "original_seconds": r["original_seconds"],
            "clip_sha256": r["clip_sha256"], "latent_from": r["latent_from"],
            "asr": asr[v["row"]]["asr"], "ships_now": v["row"] != "dwp~untrimmed", "note": ROW_NOTES.get(v["row"]),
        })
    out = {"_generated": "marmalade-tts-android scripts/voice-roster/final200.py manifest (#383, 2026-12-08)",
           "repo_commit": p["repo_commit"], "latents_sha256": p["latents_sha256"],
           "engines": "Pocket TTS downloads v35 (GitHub release maxwhipw/marmalade-tts-android-engines v35)",
           "route_check_dwp": res["route_check_dwp"], "original_lufs": ORIGINAL_LUFS, "voices": rows}
    Path(a.out).write_text(json.dumps(out, ensure_ascii=False, indent=1) + "\n")
    print(len(rows), "rows ->", a.out)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("plan")
    s.add_argument("--out", required=True)
    s.add_argument("--names-ref", default="origin/child/381-voice-names-lab")
    s = sub.add_parser("transcribe")
    s.add_argument("plan")
    s.add_argument("out")
    s.add_argument("--threads", type=int, default=6)
    s = sub.add_parser("render")
    s.add_argument("plan")
    s.add_argument("transcripts")
    s.add_argument("out")
    s.add_argument("--bundles", required=True)
    s.add_argument("--latents", required=True)
    s.add_argument("--threads", type=int, default=6)
    s = sub.add_parser("manifest")
    s.add_argument("audio", help="the copied-back render folder: plan.json, results.json, asr.json")
    s.add_argument("--data-curator", default=str(DC))
    s.add_argument("--out", required=True)
    a = ap.parse_args()
    {"manifest": manifest, "plan": plan, "transcribe": transcribe, "render": render}[a.cmd](a)


if __name__ == "__main__":
    main()
