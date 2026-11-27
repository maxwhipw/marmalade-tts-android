#!/usr/bin/env python3
"""Build crosstext.py's voice list (#239): roster voices + the clean Google Latin American Spanish clips.

Roster voices: every voice in the roster's results.json with a clip, an APK latent and a known gender;
all the women and as many men, spread evenly over the men sorted by language. Google voices: every
data-curator voice-search candidate whose clip is in google-crowdsourced-latin-american-spanish
(no latent: crosstext encodes the clip). SHA256 lists the clips' sha256 (`sha256sum *.wav` in the
clips' folder on the heavy-work box).

usage: make_voices.py RESULTS_JSON LATENTS_KT CANDIDATES_TSV SHA256 > voices.json
"""
import csv
import json
import re
import sys
from pathlib import Path

GOOGLE = "~/datasets/voice/google-crowdsourced-latin-american-spanish/"   # after data-curator's "<host>:"


def main(results, latents_kt, candidates, sha_file):
    r = json.loads(Path(results).read_text())
    idx = {k: (int(o), int(f)) for k, o, f in
           re.findall(r'"([^"]+)" to PocketVoiceLatent\((\d+), (\d+)\)', Path(latents_kt).read_text())}
    vs = [v for v in r["voices"] if v.get("clip") and v["key"] in idx and v["gender"] in ("female", "male")]
    women = sorted([v for v in vs if v["gender"] == "female"], key=lambda v: (v["language"], v["key"]))
    men = sorted([v for v in vs if v["gender"] == "male"], key=lambda v: (v["language"], v["key"]))
    men = [men[round(i * len(men) / len(women))] for i in range(len(women))]
    out = [{"key": v["key"], "gender": v["gender"], "group": "roster", "language": v["language"],
            "latent": {"offset": idx[v["key"]][0], "frames": idx[v["key"]][1]}, "clip": v["clip"]}
           for v in women + men]
    sha = {line.split()[1]: line.split()[0] for line in Path(sha_file).read_text().splitlines() if line.strip()}
    for row in csv.DictReader(open(candidates, encoding="utf-8"), delimiter="\t"):
        path = row["clip_path"].partition(":")[2]
        if path.startswith(GOOGLE):
            name = path.rsplit("/", 1)[1]
            out.append({"key": "g_" + row["key"], "gender": row["gender"], "group": "google-es", "language": "es",
                        "latent": None, "clip": {"path": "build-host:" + path, "sha256": sha[name]}})
    json.dump(out, sys.stdout, indent=1)


if __name__ == "__main__":
    main(*sys.argv[1:5])
