#!/usr/bin/env python3
"""Push voices away from the average voice before Pocket sees them: a listening test (#242).

#239 found that Pocket Spanish and Portuguese (German less) pull every clone toward their own
average voice, though the voice reaches the model intact. This tries the cheap counter-move: make
each voice a little MORE itself before the model reads it, and let Max listen.

The push. A voice is a [frames, 32] latent (the APK's shared latent, or a clip through the v34
encoder). Its identity sits mostly in its mean over frames; the frame-to-frame motion is what the
clip says and how. With mu_v the voice's mean and mu the average voice (the mean of every shipped
voice's mean, one vote per voice, from latents.bin):

    x'_t = x_t + (alpha - 1) * (mu_v - mu)

moves the whole voice further from the average by the factor alpha and leaves its motion alone.
(Scaling every frame, mu + alpha * (x_t - mu), would also exaggerate the motion, which is ~13x the
between-voice spread (#239's Fisher ratio 0.078), so it would change what the reference says, not
just who says it.) The projection W is linear, so this is the same push as one made on each
language's projected embeddings with that language's average: one adjusted latent serves every
engine. If it is ever shipped, it is precomputed in-house like today's latents (no on-phone step).

steps:
  plan    (hub)  PLAN.json from the native voices lab's same-words data: voice, language, model
                 text, the lab's original recording, the latent or clip
  render  (box)  each voice x alpha (1 = today's clone) on its language's engine, temperature 0.3,
                 seed 1, through the roster's PocketEngine port: OUT/renders/<voice>.<variant>.wav
  score   (box)  hints only: Whisper large-v3 word/character errors against the model text, ECAPA
                 similarity to the original recording
  export  (box)  every clip of a card (original and clones) at one loudness: the highest all reach
                 with sample peak <= -1 dBFS, at most -18 LUFS; Opus: OUT/audio/<voice>.<variant>.opus,
                 OUT/results.json
then push_page.py (hub) builds the lab page from results.json; push.sh runs the box steps.

usage: push.py plan --same-words SW.json --roster RESULTS.json --latents-kt KT --voices es:a,b pt:c ... --out PLAN
       push.py render|score|export PLAN OUT --bundles DIR --latents latents.bin --lab-originals DIR [--threads 6]
"""
import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
for p in (HERE, HERE.parent / "voice-roster", HERE.parent / "voice-library", HERE.parent / "pocket-bundle"):
    sys.path.insert(0, str(p))

ALPHAS = [1.0, 1.25, 1.5, 2.0]
TEMPERATURE, SEED = 0.3, 1
TARGET_LUFS, PEAK_DBFS = -18.0, -1.0
ENGINE_LABEL = {"es": "Pocket Spanish", "pt": "Pocket Portuguese", "de": "Pocket German"}


def variant(alpha):
    return "today" if alpha == 1.0 else f"a{alpha:g}"


def push(latent, mu, alpha):
    """x_t + (alpha - 1)(mu_v - mu): the voice's mean moved away from the average voice."""
    return (latent + (alpha - 1.0) * (latent.mean(0) - mu)).astype(np.float32)


def average_voice(latents_bin, index):
    raw = Path(latents_bin).read_bytes()
    means = [np.frombuffer(raw, "<f4", count=f * 32, offset=o).reshape(-1, 32).astype(np.float64).mean(0)
             for o, f in index]
    return np.mean(means, 0)


# -- plan (hub) --------------------------------------------------------------------------------------

def step_plan(a):
    sw = json.loads(Path(a.same_words).read_text())["voices"]
    roster = {v["key"]: v for v in json.loads(Path(a.roster).read_text())["voices"]}
    idx = {k: (int(o), int(f)) for k, o, f in
           re.findall(r'"([^"]+)" to PocketVoiceLatent\((\d+), (\d+)\)', Path(a.latents_kt).read_text())}
    cands = {}
    for row in Path(a.candidates).read_text(encoding="utf-8").splitlines()[1:]:
        f = row.split("\t")
        cands[f[0]] = f[5]
    shas = dict(x.split("=", 1) for x in a.clip_sha)
    voices = []
    for spec in a.voices:
        lang, keys = spec.split(":", 1)
        for k in keys.split(","):
            v, c = sw[k], sw[k]["clone"]
            if c["engine"] != lang:
                raise SystemExit(f"{k}: same-words clone is on {c['engine']}, not {lang}")
            row = {"key": k, "name": v["name"], "lang": lang, "engine": f"pocket-tts-{lang}",
                   "gender": (roster.get(k) or {}).get("gender") or v.get("gender") or "unknown",
                   "group": v["group"], "model_text": c["model_text"], "text": v["text"],
                   "original": v["original"]["file"], "held_out": v["original"]["held_out"],
                   "original_source": v["original"]["source"]}
            if k in idx and v["group"] == "app":
                row["latent"] = {"offset": idx[k][0], "frames": idx[k][1]}
            else:
                row["clip"] = {"path": cands[k], "sha256": shas[k]}
            voices.append(row)
    plan = {"alphas": ALPHAS, "temperature": TEMPERATURE, "seed": SEED, "voices": voices,
            "average_voice": {"from": "latents.bin", "voices": len(idx), "index": sorted(idx.values())}}
    Path(a.out).write_text(json.dumps(plan, indent=1, ensure_ascii=False))
    print(f"{len(voices)} voices x {len(ALPHAS)} = {len(voices) * len(ALPHAS)} renders")


# -- heavy-work box ------------------------------------------------------------------------------------

def step_render(plan, out, a):
    from render import Engine, Voices, write_wav
    import cache
    voices = Voices(a.latents, Path(a.bundles) / "encoder")
    mu = average_voice(a.latents, plan["average_voice"]["index"])
    (out / "renders").mkdir(parents=True, exist_ok=True)
    engines = {}
    for v in plan["voices"]:
        if v["engine"] not in engines:
            engines = {v["engine"]: Engine(Path(a.bundles) / v["engine"], v["lang"], a.threads)}
        eng = engines[v["engine"]]
        base = voices.apk(v) if v.get("latent") else voices.encode(v)
        dist = float(np.linalg.norm(base.mean(0) - mu))
        for alpha in plan["alphas"]:
            name = out / "renders" / f"{v['key']}.{variant(alpha)}.wav"
            if name.is_file():
                continue
            pcm, meta = eng.render(eng.prompt(push(base, mu, alpha)), v["model_text"], plan["seed"], plan["temperature"])
            meta.update(voice=v["key"], alpha=alpha, distance_from_average=round(dist, 4),
                        frame_norm=round(float(np.linalg.norm(base, axis=1).mean()), 4))
            write_wav(name, pcm)
            cache.write_atomic(name.with_suffix(".json"), json.dumps(meta, ensure_ascii=False))
            print(v["key"], variant(alpha), meta["frames"], "frames", "" if meta["stopped_on_eos"] else "NO-EOS", flush=True)


def decode(src, dst):
    subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(src), "-ac", "1", str(dst)], check=True)


def originals(plan, out, lab_originals):
    """The lab's original recordings, decoded once to OUT/originals/<voice>.wav."""
    d = out / "originals"
    d.mkdir(parents=True, exist_ok=True)
    for v in plan["voices"]:
        w = d / f"{v['key']}.wav"
        if not w.is_file():
            decode(Path(lab_originals) / v["original"], w)   # the lab-relative path, e.g. same-words/<voice>.original.opus
    return d


def step_score(plan, out, a):
    from metrics import cer, wer
    from score import Ecapa, Whisper, load16k
    od = originals(plan, out, a.lab_originals)
    path = out / "scores.json"
    res = json.loads(path.read_text()) if path.is_file() else {}
    wh = Whisper(a.threads)
    for v in plan["voices"]:
        for alpha in plan["alphas"]:
            k = f"{v['key']}.{variant(alpha)}"
            if k in res.get("asr", {}):
                continue
            hyp = wh(load16k(out / "renders" / f"{k}.wav"), v["lang"])
            res.setdefault("asr", {})[k] = {"hyp": hyp, "wer": round(wer(v["model_text"], hyp, v["lang"]), 3),
                                            "cer": round(cer(v["model_text"], hyp, v["lang"]), 3)}
    del wh
    ec = Ecapa(a.threads)
    for v in plan["voices"]:
        o = ec(load16k(od / f"{v['key']}.wav"))
        for alpha in plan["alphas"]:
            k = f"{v['key']}.{variant(alpha)}"
            res.setdefault("ecapa", {})[k] = round(float(o @ ec(load16k(out / "renders" / f"{k}.wav"))), 4)
    path.write_text(json.dumps(res, indent=1, ensure_ascii=False))


def measure(src_wav):
    """(pcm, rate, integrated LUFS, the most gain the sample peak allows under PEAK_DBFS)."""
    import pyloudnorm
    import soundfile as sf
    pcm, sr = sf.read(str(src_wav), dtype="float64", always_2d=True)
    pcm = pcm.mean(1)
    peak = 20 * np.log10(np.abs(pcm).max() + 1e-12)
    return pcm, sr, pyloudnorm.Meter(sr).integrated_loudness(pcm), PEAK_DBFS - peak


def write_opus(pcm, sr, gain, dst_opus):
    import soundfile as sf
    tmp = dst_opus.with_suffix(".lvl.wav")
    sf.write(str(tmp), (pcm * 10 ** (gain / 20)).astype(np.float32), sr, subtype="FLOAT")
    subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(tmp), "-ac", "1",
                    "-c:a", "libopus", "-b:a", "96k", str(dst_opus)], check=True)
    tmp.unlink()


def level_card(items):
    """items: [(src wav, dst opus)] of one card. Every clip goes to the same loudness: the highest all of
    them reach without a sample peak over PEAK_DBFS, at most TARGET_LUFS (a peaky clip caps its whole
    card instead of playing quieter than its neighbours). Returns [(lufs, gain, played)]."""
    m = [measure(src) for src, _ in items]
    target = min([TARGET_LUFS] + [lufs + room for _, _, lufs, room in m])
    out = []
    for (pcm, sr, lufs, _), (_, dst) in zip(m, items):
        write_opus(pcm, sr, target - lufs, dst)
        out.append((round(lufs, 2), round(target - lufs, 2), round(target, 2)))
    return out


def step_export(plan, out, a):
    od = originals(plan, out, a.lab_originals)
    scores = json.loads((out / "scores.json").read_text()) if (out / "scores.json").is_file() else {}
    (out / "audio").mkdir(exist_ok=True)
    rows = []
    for v in plan["voices"]:
        r = {k: v[k] for k in ("key", "name", "lang", "gender", "group", "text", "model_text", "held_out", "original_source")}
        r["engine_label"] = ENGINE_LABEL[v["lang"]]
        keys = [f"{v['key']}.{variant(alpha)}" for alpha in plan["alphas"]]
        levels = level_card([(od / f"{v['key']}.wav", out / "audio" / f"{v['key']}.original.opus")] +
                            [(out / "renders" / f"{k}.wav", out / "audio" / f"{k}.opus") for k in keys])
        lufs, gain, final = levels[0]
        r["original"] = {"file": f"audio/{v['key']}.original.opus", "lufs": lufs, "gain_db": gain, "played_lufs": final}
        r["clones"] = []
        for alpha, k, (lufs, gain, final) in zip(plan["alphas"], keys, levels[1:]):
            meta = json.loads((out / "renders" / f"{k}.json").read_text())
            r["clones"].append({"alpha": alpha, "variant": variant(alpha), "file": f"audio/{k}.opus",
                                "lufs": lufs, "gain_db": gain, "played_lufs": final,
                                "stopped_on_eos": meta["stopped_on_eos"], "seconds": round(meta["frames"] / 12.5, 2),
                                "asr": scores.get("asr", {}).get(k), "ecapa": scores.get("ecapa", {}).get(k)})
        r["distance_from_average"] = meta["distance_from_average"]
        rows.append(r)
    res = {"_generated": "by scripts/clone-diagnosis/push.py export", "alphas": plan["alphas"],
           "temperature": plan["temperature"], "seed": plan["seed"], "target_lufs": TARGET_LUFS,
           "level": "per card: every clip at the highest loudness all reach with sample peak <= -1 dBFS, at most -18 LUFS",
           "average_voice_from": {k: x for k, x in plan["average_voice"].items() if k != "index"}, "voices": rows}
    (out / "results.json").write_text(json.dumps(res, indent=1, ensure_ascii=False))
    print(f"exported {len(rows)} voices")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("step", choices=["plan", "render", "score", "export"])
    ap.add_argument("plan_file", nargs="?")
    ap.add_argument("out_dir", nargs="?")
    ap.add_argument("--same-words")
    ap.add_argument("--roster")
    ap.add_argument("--latents-kt")
    ap.add_argument("--candidates")
    ap.add_argument("--clip-sha", nargs="*", default=[], help="key=sha256 for clip voices")
    ap.add_argument("--voices", nargs="*", default=[])
    ap.add_argument("--out")
    ap.add_argument("--bundles")
    ap.add_argument("--latents")
    ap.add_argument("--lab-originals")
    ap.add_argument("--threads", type=int, default=6)
    a = ap.parse_args()
    if a.step == "plan":
        return step_plan(a)
    plan = json.loads(Path(a.plan_file).read_text())
    out = Path(a.out_dir)
    {"render": step_render, "score": step_score, "export": step_export}[a.step](plan, out, a)


if __name__ == "__main__":
    main()
