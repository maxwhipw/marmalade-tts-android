#!/usr/bin/env python3
"""#383 round 2: the manifest data-curator's final-2-0-0-round2-lab.html reads, from final200_r2.py's results.

usage: final200_r2_manifest.py AUDIO --final200-manifest PATH --round1-state PATH --out PATH
AUDIO: the copied-back round-2 folder (results.json + opus); PATH: the round-1 manifest (names, licence, originals)
and Max's round-1 answers (~/labs/_state/final200.json).
"""
import argparse
import json
from pathlib import Path

import final200_r2 as R2

# What Max said of the take he rated (data-curator, from ~/labs/_state/native-voices-lab.json, UTC).
RATED = {
    "matsukaze": "2026-11-22: clone \"great\", \"original clip clones well\"",
    "yesid": "2026-11-22: clone \"good\"; 0.5 picked as his level 2026-11-23",
    "rita": "2026-11-22: clone \"great\", 5 stars",
    "greggy": "2026-11-21: clone \"great\", 4 stars; 0.5 picked as his level",
    "ronnie": "2026-11-22: clone \"great\", 5 stars",
    "ssa150803": "2026-11-22: clone \"great\", 3 stars",
    "pim": "2026-11-22: clone \"good\", \"the samples sound muffled\"",
    "manahen": "2026-11-22: clone \"good\", 3 stars",
    "midlands_bedfordshire_dialect": "2026-11-21: clone \"good\"",
    "estelle": "2026-11-21/22: \"okay\"",
    "chujus": "2026-11-21/22: \"okay\"",
}
# What a pick would change in the app.
CHANGES = {"temperature": "the voice's locked temperature (PocketVoiceTemperatureData)",
           "gentle": "a lower gain for this voice (PocketVoiceGainData via gains.py: a per-voice limit on limiting)",
           "seed": "nothing: the app samples a new take every time",
           "base-ja": "nothing in 2.0.0: it ships one Japanese engine for all four voices; shown so you can hear the "
                      "difference (a per-voice engine would be later work)",
           "cut": "his reference clip (data-curator re-cuts it) and a new latent (the head rebuilds it)"}


def diag_label(d, r):
    return {"then": f"The take you rated, at the lab's level (-20 LUFS): temperature {d.get('temperature')}, the lab's sentence",
            "then-ft": "The same words on the shipped Japanese engine (the fine-tune): your \"great\" was on the base engine",
            "then-app20": f"That take through the app's limiter, at the lab's loudness: only the limiting differs "
                          f"(the limiter takes off {d.get('lu_cut')} LU)",
            "words": "The clip's own words in one request, as the app plays it"}.get(d["id"])


def opt(o, r):
    t, cur = o["temperature"], o.get("current")
    if o["id"].startswith("t"):
        return f"Temperature {t}" + (" (current)" if cur else ""), "temperature"
    if o["id"] == "gentle":
        return (f"Current, gentler level: {round(o['app_gain_db'] - o['gain_db'], 1)} dB less gain so the limiter "
                f"barely works (plays about {round(o['lufs'], 1)} LUFS, the other voices -15)"), "gentle"
    if o["id"].startswith("seed"):
        return f"Another take at {t} (seed {o['seed']}), random variation (not a fix)", "seed"
    if o["id"] == "base-ja":
        return f"Base Japanese engine, temperature {t} (not a 2.0.0 option)", "base-ja"
    if o["id"].startswith("cut-"):
        return f"Clip cut to start at \"There\", temperature {t}", "cut"
    raise ValueError(o["id"])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("audio")
    ap.add_argument("--final200-manifest", required=True)
    ap.add_argument("--round1-state", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    res = json.loads((Path(a.audio) / "results.json").read_text())
    m1 = {v["row"]: v for v in json.loads(Path(a.final200_manifest).read_text())["voices"]}
    notes = json.loads(Path(a.round1_state).read_text())["voices"]
    rows = []
    for k in R2.FIRST + R2.HELD:
        r, v = res[k], m1[k]
        diag = [{"id": d["id"], "label": diag_label(d, r), "file": f"final200-r2/{d['file']}"}
                for d in r["diagnosis"] if diag_label(d, r)]
        opts = []
        for o in r["options"]:
            label, kind = opt(o, r)
            opts.append({"id": o["id"], "label": label, "file": f"final200-r2/{o['file']}", "current": bool(o.get("current")),
                         "changes": CHANGES[kind], "lufs": o["lufs"], "limiter_lu_cut": o["lu_cut"],
                         "asr": o.get("asr"), "stopped_on_eos": o["stopped_on_eos"]})
        row = {"key": k, "lang": v["lang"], "name": v["name"], "original_name": v["original_name"],
               "gender": v["gender"], "accent": v["accent"], "licence": v["licence"], "credit": v["credit"],
               "held": r["held"], "locked": r["locked"], "text": r["text"], "original": v["original"],
               "round1_note": notes.get(k, {}).get("note"), "rated": RATED.get(k), "diagnosis": diag, "options": opts}
        if "cut" in r:
            row["cut"] = {"original": f"final200-r2/{r['cut']['original']}", "text": r["cut"]["text"],
                          "seconds": r["cut"]["seconds"], "from_s": r["cut"]["from_s"]}
        rows.append(row)
    out = {"_generated": "marmalade-tts-android scripts/voice-roster/final200_r2_manifest.py (#383 round 2, 2026-12-09)",
           "voices": rows}
    Path(a.out).write_text(json.dumps(out, ensure_ascii=False, indent=1) + "\n")
    print(len(rows), "voices ->", a.out)


if __name__ == "__main__":
    main()
