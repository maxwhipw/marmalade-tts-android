#!/usr/bin/env python3
"""#258: the parity table from a render dir laid out for data-curator's eval_score.py:
  DIR/<variant>-s<seed>/voices/<key>.wav + voices_gen.*.jsonl   (pt-base, pt-ft1250, onnx-shipped, onnx-ft1250)
  DIR/dc-1250-s0/voices/<key>.wav                                 (data-curator's renders/lab2/raw/1250, seed 0)
  DIR/real/<voice>_<n>.wav (lab2's held-out line), DIR/real/ref_<voice>.wav (the clip each voice clones)
  DIR/scores/{ecapa,wavlm}.json                                   (eval_score.py: unit embeddings per file)

Per voice and variant: "line" = cosine of a render to the real recording of the same line (lab2 voices; their 8
held-out lines), "ref" = cosine to the cloned clip; mean over the voice's lines, then over seeds, ± half the range
of the seed means. Gaijin has no held-out lines here: ref only. Also: no-EOS / silent rows, mean seconds, and
whether pt-ft1250 seed 0 reproduces data-curator's files (same samples).

usage: parity_table.py DIR [--json out.json]   (numpy, soundfile)
"""
import json
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np
import soundfile as sf

VARIANTS = ["pt-base", "pt-ft1250", "onnx-shipped", "onnx-ft1250", "dc-1250"]


def main():
    d = Path(sys.argv[1])
    emb = {m: {k: np.array(v) for k, v in json.loads((d / "scores" / f"{m}.json").read_text()).items()}
           for m in ("ecapa", "wavlm")}
    runs = defaultdict(list)                          # variant -> [(seed, dir)]
    for p in sorted(d.iterdir()):
        if (p / "voices").is_dir() and "-s" in p.name:
            v, _, s = p.name.rpartition("-s")
            runs[v].append((int(s), p.name))
    res = {"voices": {}, "logs": {}}
    keys = sorted({w.stem for _, r in runs["onnx-ft1250"] for w in (d / r / "voices").glob("*.wav")})
    voices = sorted({k.rsplit("_", 1)[0] for k in keys})
    for m in emb:
        for voice in voices:
            row = res["voices"].setdefault(voice, {}).setdefault(m, {})
            ks = [k for k in keys if k.rsplit("_", 1)[0] == voice]
            ref = emb[m].get(f"real/ref_{voice}.wav")
            for var in VARIANTS:
                per_seed = {"line": [], "ref": []}
                for _, r in runs.get(var, []):
                    got = [emb[m][f"{r}/voices/{k}.wav"] for k in ks if f"{r}/voices/{k}.wav" in emb[m]]
                    lines = [float(emb[m][f"{r}/voices/{k}.wav"] @ emb[m][f"real/{k}.wav"]) for k in ks
                             if f"{r}/voices/{k}.wav" in emb[m] and f"real/{k}.wav" in emb[m]]
                    if lines:
                        per_seed["line"].append(np.mean(lines))
                    if got and ref is not None:
                        per_seed["ref"].append(np.mean([float(g @ ref) for g in got]))
                row[var] = {k: [round(float(np.mean(x)), 3), round(float((max(x) - min(x)) / 2), 3), len(x)]
                            for k, x in per_seed.items() if x}
    for var, rs in runs.items():
        rows = []
        for _, r in rs:
            for f in (d / r).glob("voices_gen.*.jsonl"):
                rows += [json.loads(line) for line in open(f, encoding="utf-8")]
        if rows:
            res["logs"][var] = {"rows": len(rows), "no_eos": sum(x["no_eos"] for x in rows),
                                "silent": sum(x["silent"] for x in rows),
                                "mean_seconds": round(float(np.mean([x["seconds"] for x in rows])), 2)}
    # pt-ft1250 seed 0 against data-curator's own seed-0 renders of the same checkpoint.
    same, maxdiff, n = 0, 0.0, 0
    for k in keys:
        a, b = d / "pt-ft1250-s0/voices" / f"{k}.wav", d / "dc-1250-s0/voices" / f"{k}.wav"
        if a.exists() and b.exists():
            n += 1
            x, y = sf.read(a, dtype="int16")[0], sf.read(b, dtype="int16")[0]
            if len(x) == len(y):
                same += int(np.array_equal(x, y))
                maxdiff = max(maxdiff, float(np.abs(x.astype(int) - y.astype(int)).max()) / 32768)
            else:
                maxdiff = float("inf")
    res["pt_vs_dc_seed0"] = {"compared": n, "identical": same, "max_abs_diff": maxdiff}

    for m in emb:
        for kind in ("line", "ref"):
            print(f"\n{m.upper()} {kind} (mean ± half-range over seeds; n seeds)")
            print("| voice | " + " | ".join(VARIANTS) + " |")
            print("|---|" + "---|" * len(VARIANTS))
            cols = defaultdict(list)
            for voice in voices:
                cells = []
                for var in VARIANTS:
                    c = res["voices"][voice][m].get(var, {}).get(kind)
                    cells.append(f"{c[0]:.3f} ±{c[1]:.3f}" if c and c[2] > 1 else (f"{c[0]:.3f}" if c else "–"))
                    if c and voice != "gaijin":
                        cols[var].append(c[0])
                if any(x != "–" for x in cells):
                    print(f"| {voice} | " + " | ".join(cells) + " |")
            print("| **mean (excl. gaijin)** | " + " | ".join(f"**{np.mean(cols[v]):.3f}**" if cols[v] else "–" for v in VARIANTS) + " |")
    print("\nlogs:", json.dumps(res["logs"]))
    print("pt-ft1250 s0 vs data-curator lab2/raw/1250:", json.dumps(res["pt_vs_dc_seed0"]))
    if "--json" in sys.argv:
        Path(sys.argv[sys.argv.index("--json") + 1]).write_text(json.dumps(res, indent=1) + "\n")


if __name__ == "__main__":
    main()
