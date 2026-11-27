#!/usr/bin/env python3
"""#261: the parity table from a render dir laid out for data-curator's eval_score.py:
  DIR/<variant>-s<seed>/<voice>_<n>.wav    onnx-{ft,shipped}-{clip,apk} (the app's port, int8; ft with its own
                                           decoder, shipped with v27's), onnx-ft-v27dec-clip and onnx-shipped-owndec-clip
                                           (the other decoder: latent stats), pt-base, pt-ft (#192's PyTorch renderer);
                                           logs in DIR/logs/
  DIR/real/sentence_<n>.wav, DIR/real/<voice>_ref.wav   the real reading of each line, the clip each voice clones
  DIR/scores/{ecapa,wavlm}.json            eval_score.py: unit embeddings per file

Per voice and variant: "line" = cosine of a render to the speaker's real reading of the same line (the voice's own
lines: Thorsten 12, Kerstin 4), "ref" = cosine to the cloned clip over every line; mean over lines, then over seeds,
± half the range of the seed means. Also: no-EOS / silent rows, mean seconds, and whether pt-base seed 0 reproduces
#192's renders/rbase/base (same samples).

usage: parity_table.py DIR [--dc-base ~/coding/scratch/c192-thorsten-train/renders/rbase/base] [--json out.json]
needs: numpy, soundfile
"""
import json
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np
import soundfile as sf

sys.path.insert(0, str(Path(__file__).resolve().parent))
import items as I  # noqa: E402

VARIANTS = ["pt-base", "onnx-shipped-clip", "onnx-shipped-owndec-clip", "onnx-shipped-apk",
            "pt-ft", "onnx-ft-clip", "onnx-ft-v27dec-clip", "onnx-ft-apk"]


def arg(name, default=None):
    return sys.argv[sys.argv.index(name) + 1] if name in sys.argv else default


def main():
    d = Path(sys.argv[1])
    dc_base = Path(arg("--dc-base", str(I.W192 / "renders/rbase/base")))
    emb = {m: {k: np.array(v) for k, v in json.loads((d / "scores" / f"{m}.json").read_text()).items()}
           for m in ("ecapa", "wavlm") if (d / "scores" / f"{m}.json").exists()}
    runs = defaultdict(list)
    for p in sorted(d.iterdir()):
        if p.is_dir() and "-s" in p.name and any(p.glob("*.wav")):
            v, _, s = p.name.rpartition("-s")
            runs[v].append(p.name)
    its = I.items()
    res = {"voices": {}, "logs": {}}
    for m in emb:
        for voice in sorted({it["voice"] for it in its}):
            row = res["voices"].setdefault(voice, {}).setdefault(m, {})
            mine = [it for it in its if it["voice"] == voice]
            ref = emb[m].get(f"real/{voice}_ref.wav")
            for var in VARIANTS:
                per_seed = {"line": [], "ref": []}
                for r in runs.get(var, []):
                    got = {it["key"]: emb[m][f"{r}/{it['key']}.wav"] for it in mine if f"{r}/{it['key']}.wav" in emb[m]}
                    lines = [float(got[it["key"]] @ emb[m][f"real/sentence_{it['n']}.wav"]) for it in mine
                             if it["own"] and it["key"] in got and f"real/sentence_{it['n']}.wav" in emb[m]]
                    if lines:
                        per_seed["line"].append(np.mean(lines))
                    if got and ref is not None:
                        per_seed["ref"].append(np.mean([float(g @ ref) for g in got.values()]))
                row[var] = {k: [round(float(np.mean(x)), 3), round(float((max(x) - min(x)) / 2), 3), len(x)]
                            for k, x in per_seed.items() if x}
    for var, rs in runs.items():
        rows = []
        for r in rs:
            for f in (d / "logs").glob(f"{r}*.jsonl"):
                rows += [json.loads(line) for line in open(f, encoding="utf-8")]
        if rows:
            res["logs"][var] = {"rows": len(rows), "no_eos": sum(bool(x.get("no_eos")) for x in rows),
                                "silent": sum(bool(x.get("silent")) for x in rows),
                                "mean_seconds": round(float(np.mean([x["seconds"] for x in rows if "seconds" in x])), 2)}
    same, n, maxdiff = 0, 0, 0.0
    for it in its:
        a, b = d / "pt-base-s0" / f"{it['key']}.wav", dc_base / f"{it['key']}.wav"
        if a.exists() and b.exists():
            n += 1
            x, y = sf.read(a, dtype="int16"), sf.read(b, dtype="int16")
            if x[1] == y[1] and len(x[0]) == len(y[0]):
                same += int(np.array_equal(x[0], y[0]))
                maxdiff = max(maxdiff, float(np.abs(x[0].astype(int) - y[0].astype(int)).max()) / 32768)
            else:
                maxdiff = float("inf")
    res["pt_base_s0_vs_dc"] = {"compared": n, "identical": same, "max_abs_diff": maxdiff}

    for m in emb:
        for kind in ("line", "ref"):
            print(f"\n{m.upper()} {kind} (mean ± half-range over seeds; n seeds)")
            print("| voice | " + " | ".join(VARIANTS) + " |")
            print("|---|" + "---|" * len(VARIANTS))
            for voice, r in res["voices"].items():
                cells = []
                for var in VARIANTS:
                    c = r[m].get(var, {}).get(kind)
                    cells.append(f"{c[0]:.3f} ±{c[1]:.3f} ({c[2]})" if c else "–")
                print(f"| {voice} | " + " | ".join(cells) + " |")
    print("\nlogs:", json.dumps(res["logs"]))
    print("pt-base s0 vs #192's renders/rbase/base:", json.dumps(res["pt_base_s0_vs_dc"]))
    if arg("--json"):
        Path(arg("--json")).write_text(json.dumps(res, indent=1) + "\n")


if __name__ == "__main__":
    main()
