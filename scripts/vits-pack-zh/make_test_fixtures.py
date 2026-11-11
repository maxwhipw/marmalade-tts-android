#!/usr/bin/env python3
"""Write the Mandarin front end's test fixtures (#173) into app/src/test/resources/vits/zh/.

  parity.tsv          200 of chaowen's own CC0 training sentences (seeded sample)
                      with the desktop pipeline's ids: `<text>\t<ids>`, the ids
                      of every desktop sentence with BOS/EOS stripped, joined.
  pinyin-zh.subset.txt  every row of the full dictionary that occurs as a
                      substring of a parity or feature sentence. The converter
                      only ever looks up substrings of its input, so the subset
                      gives the same output as the full file on these texts.

The desktop ids come from a reference JSON made at arm's length with piper-tts
1.8.0 (GPL, not part of this repo) on the heavy-work box:
  for each line: v.phonemize(text) -> v.phonemes_to_ids(p) per sentence
  -> [{"text": ..., "ids": [[...], ...]}, ...]

usage: make_test_fixtures.py <pinyin-zh.txt> <ref.json> <out dir>
"""
import json
import random
import sys
from pathlib import Path

N = 200
SEED = 173
# ChineseNumbers' output for the digit cases in features.tsv: the converter
# looks those words up, not the digits.
EXPANDED = ["三点四十五分", "一千二百五十元", "二零二六年", "百分之七十五", "一点五", "一点三十分"]


def main():
    dict_path, ref_path, out = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    ref = sorted(json.loads(ref_path.read_text(encoding="utf-8")), key=lambda r: r["text"])
    picked = random.Random(SEED).sample(ref, N)
    rows = []
    for r in picked:
        body = [i for ids in r["ids"] for i in ids[1:-1]]
        rows.append(f"{r['text']}\t{' '.join(map(str, body))}")
    (out / "parity.tsv").write_text("\n".join(rows) + "\n", encoding="utf-8")

    features = [l.split("\t")[0] for l in (out / "features.tsv").read_text(encoding="utf-8").splitlines()
                if l and not l.startswith("#")]
    texts = [r["text"] for r in picked] + features + EXPANDED
    lines = dict_path.read_text(encoding="utf-8").splitlines()
    header = [l for l in lines if l.startswith("#")]
    keep = []
    for line in lines:
        if line.startswith("#") or not line:
            continue
        key = line.split("\t", 1)[0]
        if any(key in t for t in texts):
            keep.append(line)
    note = ["# TEST SUBSET of the pack's pinyin-zh.txt: only rows found in the parity and feature",
            "# sentences. Built by scripts/vits-pack-zh/make_test_fixtures.py. CC-BY-SA-4.0 (precaution)."]
    (out / "pinyin-zh.subset.txt").write_text("\n".join(header + note + keep) + "\n", encoding="utf-8")
    print(f"parity {len(rows)} lines, subset {len(keep)} rows", file=sys.stderr)


if __name__ == "__main__":
    main()
