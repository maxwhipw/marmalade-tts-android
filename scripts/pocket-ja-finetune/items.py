"""#258: the render sets, built from data-curator #154's files (read in place) so the ONNX and PyTorch renders
get identical items. Standard library only.

  lab2    data-curator's revised lab (#159): 6 trained voices x 8 held-out lines (lab2_lines.tsv), each voice
          cloned from lab2_voices.tsv's reference (sha256 checked); key <voice>_<n>. Its 1,250-step renders
          (renders/lab2/raw/1250, seed 0) are the ones Max chose the checkpoint by.
  gaijin  Gaijin (eval only, the drift check under the own-pack rule) x render.tsv's 10 sentences, cloned from
          eval_voices.tsv's reference; key gaijin_<n>
  jsut, short, jkyb   the kanji/reading guard sets (eval_gen.py): JSUT 1,000, 174 short texts, JKYB-mini 1,500,
          prompts rotated over four voices by crc32(key), as eval_gen.py does

Each item: {"key", "text" (raw; both renderers apply gen.py's model_text), "prompt" (clip path)}.
Real recordings for scoring: real_files() -> {name: path} (lab2 held-out lines, every reference clip).
"""
import csv
import hashlib
import json
import zlib
from pathlib import Path

HOME = Path.home()
DC = HOME / "coding/scratch/c154-japanese/scripts"
DATA = HOME / "datasets/derived/data-curator-154-japanese"
ROTATION = ["syn_female_05", "syn_male_05", "mahiro", "matsukaze"]   # eval_gen.py
SETS = ("lab2", "gaijin", "jsut", "short", "jkyb")


def _tsv(p: Path):
    return list(csv.DictReader(open(p, encoding="utf-8"), delimiter="\t"))


def _refs(name: str, keys=None) -> dict:
    """key -> clip path, sha256 checked. eval_voices.tsv still lists Kurage's old clip's sha256 though her file was
    replaced by ref5 (lab2_voices.tsv), so only the voices a set uses are checked."""
    out = {}
    for v in _tsv(DC / name):
        if keys is not None and v["key"] not in keys:
            continue
        p = Path(v["ref"]).expanduser()
        got = hashlib.sha256(p.read_bytes()).hexdigest()
        if got != v["sha256"]:
            raise SystemExit(f"{name} {v['key']}: reference sha256 {got} != {v['sha256']}")
        out[v["key"]] = str(p)
    return out


def items(name: str) -> list[dict]:
    if name == "lab2":
        ref = _refs("lab2_voices.tsv")
        return [{"key": f"{r['voice']}_{r['n']}", "text": r["text"], "prompt": ref[r["voice"]]}
                for r in _tsv(DC / "lab2_lines.tsv")]
    ev = _refs("eval_voices.tsv", {"gaijin", *ROTATION})
    if name == "gaijin":
        return [{"key": f"gaijin_{n}", "text": s["text"], "prompt": ev["gaijin"]}
                for n, s in enumerate(_tsv(DATA / "render.tsv"))]
    src = {"jsut": "jsut1k.jsonl", "short": "short.jsonl", "jkyb": "jkyb_mini.jsonl"}[name]
    rows = [json.loads(line) for line in open(DATA / src, encoding="utf-8")]
    return [{"key": r["key"], "text": r["text"], "prompt": ev[ROTATION[zlib.crc32(r["key"].encode()) % len(ROTATION)]]}
            for r in rows]


def real_files() -> dict:
    out = {f"{r['voice']}_{r['n']}.wav": r["real_path"] for r in _tsv(DC / "lab2_lines.tsv")}
    for k, p in {**_refs("eval_voices.tsv", {"gaijin"}), **_refs("lab2_voices.tsv")}.items():
        out[f"ref_{k}.wav"] = p
    return out
