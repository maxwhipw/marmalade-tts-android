#!/usr/bin/env python3
"""#257 (hub): add the non-Japanese engines to the lab config: sentence text from specs/<code>/sentences.tsv for
the indexes each manifest uses, voice names from the native voices lab, conditions and a measured note per
engine from its table.json and variants.json.

usage: gen_config.py <lab dir> <specs dir> <codes...>   (rewrites <lab dir>/data/config.json, keeps "ja")
"""
import csv
import json
import sys
from pathlib import Path

lab, specs, codes = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:]
NAMES = {"en": "English", "de": "German", "fr": "French", "es": "Spanish", "it": "Italian", "pt": "Portuguese",
         "nl": "Dutch", "hi": "Hindi"}
sw = json.loads((Path.home() / "coding/marmalade-tts-android/docs/design/native-voices-lab/same-words.json")
                .read_text())["voices"]
sw = sw if isinstance(sw, dict) else {x["key"]: x for x in sw}
cfgp = lab / "data" / "config.json"
cfg = json.loads(cfgp.read_text())
cfg["engines"] = [e for e in cfg["engines"] if e["code"] not in codes]


def mean(t, c, m):
    xs = [r[m] for r in t.get(c, {}).values() if m in r]
    return sum(xs) / len(xs) if xs else None


for code in codes:
    man = json.loads((lab / code / "manifest.json").read_text())
    sents = [r["text"] for r in csv.DictReader(open(specs / code / "sentences.tsv", encoding="utf-8"), delimiter="\t")]
    used = sorted({int(n) for v in man["voices"].values() for n in v["sentences"]})
    t = json.loads((lab / "data" / f"{code}-table.json").read_text())
    var = json.loads((lab / "data" / f"{code}-variants.json").read_text())
    if code == "hi":
        conds = [["current", "Shipped (half-squeezed: feed-forward 8-bit)"], ["fp32", "Unsqueezed"]]
        shipped = "the feed-forward part 8-bit, attention full precision (Saryps' own recipe)"
    else:
        conds = [["current", "Shipped (all 8-bit)"], ["partial", "Half-squeezed"], ["fp32", "Unsqueezed"]]
        shipped = "every weight matrix 8-bit"
    cells = []
    for m, label in (("held_ecapa", "like the speaker, ECAPA"), ("held_wavlm", "WavLM"), ("ref_ecapa", "like the clip, ECAPA")):
        xs = [mean(t, c, m) for c, _ in conds]
        cells.append(f"{label}: " + " / ".join("–" if x is None else f"{x:.3f}" for x in xs))
    names = {v: (sw.get(v, {}).get("name") or v) for v in man["voices"]}
    note = (f"<p><b>Shipped quantisation:</b> {shipped}. Re-squeezing a fresh export reproduces the shipped file "
            f"{'byte for byte' if var['repro']['bytes_equal'] else 'NOT byte for byte (see data)'}.</p>"
            f"<p><b>Measured</b> ({' / '.join(l for _, l in conds)}): {'; '.join(cells)}.</p>"
            + ("<p>Hindi has no shipped native voice with held-out recordings, so these are data-curator's Hindi "
               "candidates (not in the app).</p>" if code == "hi" else ""))
    cfg["engines"].append({"code": code, "name": NAMES[code], "note": note,
                           "sentences": {str(n): sents[n] for n in used}, "conds": conds, "voice_names": names})
order = ["ja", "en", "de", "fr", "es", "it", "pt", "nl", "hi"]
cfg["engines"].sort(key=lambda e: order.index(e["code"]))
cfgp.write_text(json.dumps(cfg, indent=1, ensure_ascii=False) + "\n")
print("OK gen_config", [e["code"] for e in cfg["engines"]])
