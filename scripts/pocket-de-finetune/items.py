"""#261: the render set, built from data-curator #192's files (read in place) so the ONNX and PyTorch renders get
identical items. Standard library only.

  lab   #192's lab lines (lines192.py's render.tsv: 8 Thorsten FT-Mini lines, 4 held-out March 2020 Thorsten lines,
        4 Kerstin lines, none trained) x its two voices (voices.tsv: Thorsten from his library clip ~ref5, Kerstin
        from hers, sha256 checked), every voice on every line as render192.py renders them; key <voice>_<n>.
        Text: the model text #192's app-rule renders used (renders/rbase/manifest.json: mix.norm + a final stop).

A voice's "own" lines (scored against the speaker's real reading of the same line) are its key prefix's: kerstin_*
for Kerstin, the rest for Thorsten (endings192.py's rule).
Each item: {"key", "voice", "n", "text" (raw), "model_text", "prompt" (clip path), "own"}.
"""
import csv
import hashlib
import json
from pathlib import Path

HOME = Path.home()
W192 = HOME / "coding/scratch/c192-thorsten-train"
S192 = W192 / "repo/research/thorsten-train-2026-11"
RENDER_TSV = HOME / "datasets/derived/data-curator-192-thorsten-train/lab_lines/render.tsv"
MANIFEST = W192 / "renders/rbase/manifest.json"   # #192's app-rule renders: model_text per sentence


def _tsv(p: Path):
    return list(csv.DictReader(open(p, encoding="utf-8"), delimiter="\t"))


def voices() -> dict:
    """key -> reference clip path, sha256 checked against voices.tsv."""
    out = {}
    for v in _tsv(S192 / "voices.tsv"):
        p = Path(v["ref"]).expanduser()
        got = hashlib.sha256(p.read_bytes()).hexdigest()
        if got != v["sha256"]:
            raise SystemExit(f"{v['key']}: reference sha256 {got} != {v['sha256']}")
        out[v["key"]] = str(p)
    return out


def items() -> list[dict]:
    rows = _tsv(RENDER_TSV)
    man = json.loads(MANIFEST.read_text())["sentences"]
    if [s["key"] for s in man] != [r["key"] for r in rows]:
        raise SystemExit("render.tsv and #192's manifest list different sentences")
    out = []
    for voice, clip in voices().items():
        for n, (r, m) in enumerate(zip(rows, man)):
            out.append({"key": f"{voice}_{n}", "voice": voice, "n": n, "text": r["text"], "model_text": m["model_text"],
                        "prompt": clip, "own": r["key"].startswith("kerstin_") == (voice == "kerstin")})
    return out
