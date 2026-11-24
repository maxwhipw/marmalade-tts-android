#!/usr/bin/env python3
"""#257: likeness table per voice x condition, the same measures as data-curator #154's score.py:
  ref   mean cosine of a voice's renders to its reference clip's embedding (real/<voice>_ref.wav)
  held  mean cosine of its renders to the unit mean embedding of its real held-out recordings
        (real/<voice>__<script id>.wav: never the clip it clones from)
for ECAPA and WavLM, averaged over the sentences of each seed, then over seeds (spread = the range of the
per-seed means). Conditions are the render dirs <cond>-s<seed>/voices/<voice>_<n>.wav.

usage: table.py <render dir> <max sentences> [voice,...]   -> prints markdown, writes <render dir>/table.json
"""
import json
import re
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np


def unit(x):
    return x / np.linalg.norm(x, axis=-1, keepdims=True)


def main():
    d, n = Path(sys.argv[1]), int(sys.argv[2])
    emb = {m: json.loads((d / "scores" / f"{m}.json").read_text()) for m in ("ecapa", "wavlm")}
    conds = defaultdict(list)
    for p in sorted(d.glob("*-s*/voices")):
        c, s = re.match(r"(.+)-s(\d+)$", p.parent.name).groups()
        conds[c].append(int(s))
    voices = sys.argv[3].split(",") if len(sys.argv) > 3 else sorted(
        {Path(k).name.split("_ref")[0] for k in emb["ecapa"] if k.endswith("_ref.wav")})
    res = {}
    for c, seeds in conds.items():
        for v in voices:
            row = {}
            for m, e in emb.items():
                ref = np.array(e[f"real/{v}_ref.wav"])
                held = [np.array(x) for k, x in e.items() if k.startswith(f"real/{v}__")]
                hc = unit(np.mean(held, 0)) if held else None
                per = {"ref": [], "held": []}
                for s in sorted(seeds):
                    names = [f"{c}-s{s}/voices/{v}_{k}.wav" for k in range(n)]
                    names = [x for x in names if x in e]       # per-voice sentence counts may differ
                    if not names:
                        continue
                    R = np.array([e[x] for x in names])
                    per["ref"].append(float((R @ ref).mean()))
                    if hc is not None:
                        per["held"].append(float((R @ hc).mean()))
                for kind, xs in per.items():
                    if xs:
                        row[f"{kind}_{m}"] = round(float(np.mean(xs)), 4)
                        row[f"{kind}_{m}_spread"] = round(float(max(xs) - min(xs)), 4)
                        row["seeds"] = len(xs)
                row["held_n"] = len(held)
            if row.get("seeds"):
                res.setdefault(c, {})[v] = row
    (d / "table.json").write_text(json.dumps(res, indent=1) + "\n")
    order = [c for c in ("dcbefore", "pt-fresh", "pt-apk", "current", "partial", "fp32") if c in res] + \
            sorted(c for c in res if c not in ("dcbefore", "pt-fresh", "pt-apk", "current", "partial", "fp32"))
    for m in ("ecapa", "wavlm"):
        for kind in ("held", "ref"):
            print(f"\n**{kind} {m.upper()}** (mean over seeds; ± = range of per-seed means)\n")
            print("| voice | " + " | ".join(order) + " |")
            print("|---" * (1 + len(order)) + "|")
            for v in voices + ["mean"]:
                cells = []
                for c in order:
                    if v == "mean":
                        xs = [res[c][u].get(f"{kind}_{m}") for u in voices if u in res[c]]
                        xs = [x for x in xs if x is not None]
                        cells.append(f"**{np.mean(xs):.3f}**" if xs else "–")
                    else:
                        r = res[c].get(v, {})
                        x = r.get(f"{kind}_{m}")
                        cells.append("–" if x is None else f"{x:.3f}" + (f" ±{r[f'{kind}_{m}_spread'] / 2:.3f}" if r.get("seeds", 0) > 1 else ""))
                print(f"| {v} | " + " | ".join(cells) + " |")
    print("\nOK table")


if __name__ == "__main__":
    main()
