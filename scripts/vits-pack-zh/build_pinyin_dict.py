#!/usr/bin/env python3
"""Build `pinyin-zh.txt`, the Han→pinyin dictionary of the Mandarin VITS pack (#173).

Sources, each pinned to a commit (data-curator cleared both, 2026-11-10):
  - mozillazg/pinyin-data `pinyin.txt` (MIT): per-character readings, merged
    from Unicode Unihan plus manual fixes. The FIRST reading is the default.
  - mozillazg/phrase-pinyin-data `pinyin.txt` (MIT, seed origin unproven):
    phrase readings, which settle most polyphones. Only `pinyin.txt`: never
    its `large_pinyin.txt` or the zdic files (scraped dictionary data).
  - `overrides.tsv` next to this script: Marmalade's own few corrections.

The merged file is labelled CC-BY-SA-4.0 as a precaution (the phrase data's
seed may derive from CC-CEDICT), the same posture as the lexicon-zh of Kokoro
(removed in 1.4.0). It ships in the voice pack only, never in the APK.

Output: UTF-8 lines `<han>\t<syllable> <syllable> ...`, numbered tones
(1-4, 5 = neutral), `ü` written `v`. Only readings every syllable of which the
model can say are kept (`initial + final` from chaowen's phoneme map); a
character whose readings are all unsayable (嗯 ńg, 呒 m̄) is left out.

usage: build_pinyin_dict.py <out.txt> [--cache DIR]
Downloads the two sources into --cache (default ./.cache) unless present.
Deterministic: same inputs, same bytes.
"""
import argparse
import hashlib
import sys
import unicodedata
import urllib.request
from pathlib import Path

PINYIN_DATA = ("mozillazg/pinyin-data", "fe29ad32bdf352b31a02b9936e537f575432e9a6")
PHRASE_DATA = ("mozillazg/phrase-pinyin-data", "4afa3226ce53c9138b939e83c3bb294dbe0da511")
UA = "marmalade-research-bot"
# Longer rows are a few dozen whole sentences; dropping them bounds the
# converter's word match without losing any word.
MAX_PHRASE = 10

# chaowen's phoneme_id_map (zh_CN-chaowen-medium.onnx.json): every initial and
# final the model has a token for. Kept in sync with MandarinPinyin.INITIALS.
INITIALS = ["zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
            "j", "q", "x", "r", "z", "c", "s", "y", "w"]
FINALS = {"a", "o", "e", "ai", "ei", "ao", "ou", "an", "en", "ang", "eng", "ong",
          "i", "ia", "ie", "iao", "iu", "ian", "in", "iang", "ing", "iong",
          "u", "ua", "uo", "uai", "ui", "uan", "un", "uang", "ueng",
          "v", "ve", "van", "vn", "er", "ue"}

TONE_MARKS = {}
for base, marks in {"a": "āáǎà", "e": "ēéěè", "i": "īíǐì", "o": "ōóǒò",
                    "u": "ūúǔù", "ü": "ǖǘǚǜ"}.items():
    for tone, ch in enumerate(marks, start=1):
        TONE_MARKS[ch] = (base, tone)


def numbered(syllable):
    """`zhōng` → `zhong1`, `lǚ` → `lv3`, `de` → `de5`; None if unsayable."""
    s = unicodedata.normalize("NFC", syllable.strip().lower())
    tone, out = 5, []
    for ch in s:
        if ch in TONE_MARKS:
            base, tone = TONE_MARKS[ch]
            out.append(base)
        else:
            out.append(ch)
    plain = "".join(out).replace("ü", "v")
    if not plain.isascii() or not plain.isalpha():
        return None
    return f"{plain}{tone}" if split(plain) else None


def split(plain):
    """Toneless syllable → (initial, final), or None when the model has no tokens for it."""
    initial = next((i for i in INITIALS if plain.startswith(i)), "")
    final = plain[len(initial):]
    return (initial, final) if final in FINALS else None


def fetch(repo, commit, cache):
    path = cache / f"{repo.split('/')[1]}-{commit[:12]}.txt"
    if not path.exists():
        url = f"https://raw.githubusercontent.com/{repo}/{commit}/pinyin.txt"
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        with urllib.request.urlopen(req) as r:
            path.write_bytes(r.read())
    return path


def chars(path):
    """pinyin-data: `U+4E2D: zhōng,zhòng  # 中` → {'中': 'zhong1'} (first sayable reading)."""
    out = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        code, rest = line.split(":", 1)
        readings = rest.split("#", 1)[0].split(",")
        for r in readings:
            n = numbered(r)
            if n:
                out[chr(int(code.strip()[2:], 16))] = n
                break
    return out


def phrases(path):
    """phrase-pinyin-data: `银行: yín háng` → {'银行': 'yin2 hang2'}; drops unsayable or misaligned rows."""
    out = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        word, rest = line.split(":", 1)
        word = word.strip()
        syl = [numbered(s) for s in rest.split("#", 1)[0].split()]
        if len(syl) != len(word) or None in syl or len(word) > MAX_PHRASE:
            continue
        out[word] = " ".join(syl)
    return out


def overrides(path):
    out = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        word, reading = line.split("\t")
        syl = reading.split()
        assert len(syl) == len(word) and all(s[:-1] and split(s[:-1]) and s[-1] in "12345" for s in syl), line
        out[word] = reading
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--cache", default=".cache")
    a = ap.parse_args()
    cache = Path(a.cache)
    cache.mkdir(parents=True, exist_ok=True)
    table = chars(fetch(*PINYIN_DATA, cache))
    table.update(phrases(fetch(*PHRASE_DATA, cache)))
    table.update(overrides(Path(__file__).with_name("overrides.tsv")))
    header = [
        "# pinyin-zh: Han -> numbered pinyin for Marmalade's Mandarin VITS pack.",
        f"# Characters: {PINYIN_DATA[0]}@{PINYIN_DATA[1]} (MIT; Unicode Unihan + fixes).",
        f"# Phrases: {PHRASE_DATA[0]}@{PHRASE_DATA[1]} pinyin.txt (MIT).",
        "# Plus Marmalade overrides. Merged file: CC-BY-SA-4.0 (precaution; see PROVENANCE.md).",
    ]
    lines = header + [f"{k}\t{v}" for k, v in sorted(table.items())]
    data = ("\n".join(lines) + "\n").encode("utf-8")
    Path(a.out).write_bytes(data)
    print(f"{a.out}: {len(table)} entries, {len(data)} bytes, sha256 {hashlib.sha256(data).hexdigest()}",
          file=sys.stderr)


if __name__ == "__main__":
    main()
