#!/usr/bin/env python3
"""#257 (hub, light): per-engine inputs for the precision check from the native voices lab and data-curator's
library. For each engine: sentences.tsv (model text: the voice roster's sentences for the language, then the
words of each chosen voice's held-out originals as the lab sends them to the model), voices.json (key, clip
on the heavy-work box, its sha256, whether the APK has its latent, its held-out recordings) and realmap.json
(sentence n -> the held-out recording that reads it, per voice).

usage: make_specs.py <out dir> <engine>=<voice>[:ref],... ...   (":ref" = no held-out: scored against its clip)
"""
import csv
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
LAB = Path.home() / "coding/marmalade-tts-android/docs/design/native-voices-lab"
DC = Path.home() / "coding/data-curator"
HOST_PATH = re.compile(r"^[a-z][a-z0-9-]*:~?/")   # data-curator's "<host>:~/datasets/..."


def host_path(row):
    """A heldout.tsv row's clip: its "<host>_path" column, named after the machine the file is on."""
    return next(v for k, v in row.items() if k and k.endswith("_path"))


def main():
    out = Path(sys.argv[1])
    roster = json.loads((REPO / "scripts/voice-roster/sentences.json").read_text())["languages"]
    lib = {v["key"]: v for v in json.loads((REPO / "scripts/voice-library/library.json").read_text())["voices"]}
    for sec in json.loads((REPO / "scripts/voice-library/config.json").read_text()).values():   # kept/add/...
        if isinstance(sec, dict):
            for k, v in sec.items():
                if isinstance(v, dict) and "clip_path" in v:
                    lib.setdefault(k, {"key": k, **v})
    cands = {}
    for line in open(DC / "research/voice-search-candidates-2026-11.tsv", encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if len(f) > 5 and HOST_PATH.match(f[5]):
            cands[f[0]] = f[5]
    held = {}
    for r in csv.DictReader(open(DC / "library/heldout.tsv", encoding="utf-8"), delimiter="\t"):
        k, _, pair = r["key"].partition("~")
        held.setdefault(k, []).append({"id": pair or "main", "path": host_path(r).split(":", 1)[1]})
    latents = json.loads((REPO / "scripts/voice-library/latents.json").read_text())["voices"]
    sw = json.loads((LAB / "same-words.json").read_text())["voices"]
    sw = sw if isinstance(sw, dict) else {x["key"]: x for x in sw}
    for arg in sys.argv[2:]:
        eng, vs = arg.split("=", 1)
        d = out / eng
        d.mkdir(parents=True, exist_ok=True)
        sents = [s["model"] for s in roster[eng]]
        realmap, voices = {}, []
        for spec in vs.split(","):
            v, _, mode = spec.partition(":")
            clip = lib[v]["clip_path"] if v in lib else cands[v]
            entry = {"key": v, "clip": clip.split(":", 1)[1], "sha256": lib.get(v, {}).get("sha256"),
                     "latent": v in latents, "held": [] if mode == "ref" else held.get(v, [])}
            if mode != "ref":
                card = sw[v]
                words = [("main", card["clone"]["model_text"])] + [
                    (f"pair{p['n']}", (p.get("clone") or {}).get("model_text")) for p in card.get("pairs") or []]
                for hid, t in words:
                    if not t or hid not in {h["id"] for h in entry["held"]}:
                        continue
                    if t not in sents:
                        sents.append(t)
                    realmap.setdefault(v, {})[str(sents.index(t))] = hid
            voices.append(entry)
        with open(d / "sentences.tsv", "w", encoding="utf-8", newline="") as f:
            w = csv.writer(f, delimiter="\t")
            w.writerow(["text"])
            for s in sents:
                w.writerow([s])
        (d / "voices.json").write_text(json.dumps(voices, indent=1, ensure_ascii=False) + "\n")
        (d / "realmap.json").write_text(json.dumps(realmap, indent=1) + "\n")
        print(eng, len(sents), "sentences;", ", ".join(f"{v['key']}({len(v['held'])} held{', latent' if v['latent'] else ''})" for v in voices))


if __name__ == "__main__":
    main()
