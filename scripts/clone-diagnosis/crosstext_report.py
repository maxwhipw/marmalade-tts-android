#!/usr/bin/env python3
"""Summarise crosstext.py's results (#239): per model x text, how much of each voice the clone keeps.

Same measures as pull.py (own, alike, to_mean, keep, r2, spread, takes), per voice group (the roster
voices, the clean Google Latin American Spanish clips, both), plus the prefill table: per language
and layer, the contrast and mean cosine of the voices' attention values (from prefill.json).

usage: crosstext_report.py VOICES_JSON OUT_DIR [--out report.json]
OUT_DIR: crosstext.sh's HUB_OUT (emb/ecapa.json, emb/wavlm.json, renders/*.json, prefill.json)
"""
import argparse
import json
from collections import defaultdict
from pathlib import Path

import numpy as np

from pull import engine_stats, unit

RUN_ORDER = ["en.es", "fr.es", "it.es", "de.es", "nl.es", "es.es", "pt.es", "en.en", "es.en", "pt.en"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("voices")
    ap.add_argument("out_dir")
    ap.add_argument("--out", default="report.json")
    a = ap.parse_args()
    voices = {v["key"]: v for v in json.loads(Path(a.voices).read_text())}
    od = Path(a.out_dir)
    genders = {k: v["gender"] for k, v in voices.items()}
    groups = {"all": set(voices), "roster": {k for k, v in voices.items() if v["group"] == "roster"},
              "google-es": {k for k, v in voices.items() if v["group"] == "google-es"}}
    report = {}
    eos = defaultdict(lambda: [0, 0])
    for p in (od / "renders").glob("*.json"):
        m = json.loads(p.read_text())
        eos[f"{m['engine']}.{m['text']}"][0] += 1
        eos[f"{m['engine']}.{m['text']}"][1] += 0 if m["stopped_on_eos"] else 1
    for model in ["ecapa", "wavlm"]:
        f = od / "emb" / f"{model}.json"
        if not f.is_file():
            continue
        E = {k: np.array(v) for k, v in json.loads(f.read_text()).items()}
        clips = {k: unit(E[f"clip.{k}"]) for k in voices if f"clip.{k}" in E}
        takes = defaultdict(lambda: defaultdict(list))
        for key, e in E.items():
            if key.startswith("clip."):
                continue
            eng, text, voice, _sid = key.split(".")
            takes[f"{eng}.{text}"][voice].append(unit(e))
        report[model] = {}
        for gname, members in groups.items():
            report[model][gname] = {}
            for run in RUN_ORDER:
                if run not in takes:
                    continue
                rv = {v: unit(np.mean(t, 0)) for v, t in takes[run].items() if v in members and v in clips and len(t) == 3}
                if len(rv) < 4:
                    continue
                s = engine_stats(clips, rv, genders)
                tk = [np.mean([a @ b for i, a in enumerate(t) for b in t[i + 1:]]) for v, t in takes[run].items() if v in rv]
                s["takes"] = float(np.mean(tk))
                report[model][gname][run] = s
            print(f"== {model} / {gname}")
            cols = ["voices", "own", "alike", "clips_alike", "to_mean", "keep", "r2", "spread", "takes"]
            print("model.text " + " ".join(f"{c:>11}" for c in cols))
            for run, s in report[model][gname].items():
                print(f"{run:10} " + " ".join(f"{s[c]:11.3f}" for c in cols))
    print("== renders without EOS (of total)")
    print("  ".join(f"{r}: {eos[r][1]}/{eos[r][0]}" for r in RUN_ORDER if r in eos))
    report["no_eos"] = {r: eos[r] for r in eos}
    pf = od / "prefill.json"
    if pf.is_file():
        pre = json.loads(pf.read_text())
        report["prefill"] = pre
        print("== prefill: attention values over the voice frames, contrast / mean_cos / fisher per layer")
        for lang, layers in pre.items():
            print(f"{lang:3} " + "  ".join(f"L{i}:{s['contrast']:.3f}/{s['mean_cos']:.3f}/{s['fisher']:.3f}" for i, s in enumerate(layers)))
    Path(a.out).write_text(json.dumps(report, indent=1))


if __name__ == "__main__":
    main()
