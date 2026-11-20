#!/usr/bin/env python3
"""How hard each Pocket engine pulls clones toward its own average voice (#239). No renders, no models.

Reads the voice roster's results (#225: every voice on every engine, 3 sentences, temperature 0.3)
and the speaker embeddings its score step cached for every render and original clip
(CACHE/scores/<ecapa|wavlm>/<key>.json). Per engine, over the same voices:

  own        cosine of a voice's renders (mean of its 3 takes) to its own clip
  alike      mean cosine between the renders of two different voices of the same gender
             (1 = the engine gives everyone the same voice); clips_alike is the same for the clips
  to_mean    mean cosine of a render to the engine's average render (its "generic voice")
  keep       how much of the voices' differences survives: regress each voice's centred render on
             its centred clip (centred on the engine's / the clips' mean); keep is the slope and
             r2 the share of the renders' between-voice variance the clips explain
  spread     between-voice RMS spread of the renders / of the clips
  takes      mean cosine between a voice's own 3 takes (does one voice stay one voice)

usage: pull.py RESULTS_JSON SCORES_DIR [--out pull.json]
"""
import argparse
import json
from pathlib import Path

import numpy as np

ORDER = ["en", "fr", "ja", "it", "de", "nl", "hi", "es", "pt", "en-small"]


def unit(x):
    return x / np.linalg.norm(x, axis=-1, keepdims=True)


def emb(scores, model, key):
    p = Path(scores) / model / f"{key}.json"
    return np.array(json.loads(p.read_text())["embedding"]) if p.is_file() else None


def engine_stats(clips, renders, genders):
    """clips, renders: {voice: unit vector}; renders[v] is the mean of the voice's takes."""
    vs = sorted(renders)
    C = np.stack([clips[v] for v in vs])
    R = np.stack([renders[v] for v in vs])
    g = np.array([genders[v] for v in vs])
    same = (g[:, None] == g[None, :]) & (g[:, None] != "unknown") & ~np.eye(len(vs), dtype=bool)
    Rc, Cc = R - R.mean(0), C - C.mean(0)
    keep = float((Rc * Cc).sum() / (Cc * Cc).sum())
    resid = Rc - keep * Cc
    return {
        "voices": len(vs),
        "own": float((R * C).sum(1).mean()),
        "alike": float((unit(R) @ unit(R).T)[same].mean()),
        "clips_alike": float((C @ C.T)[same].mean()),
        "to_mean": float((unit(R) @ unit(R.mean(0))).mean()),
        "keep": keep,
        "r2": float(1 - (resid ** 2).sum() / (Rc ** 2).sum()),
        "spread": float(np.sqrt((Rc ** 2).sum(1).mean()) / np.sqrt((Cc ** 2).sum(1).mean())),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("results")
    ap.add_argument("scores")
    ap.add_argument("--out", default="pull.json")
    a = ap.parse_args()
    res = json.loads(Path(a.results).read_text())
    voices = {v["key"]: v for v in res["voices"] if v.get("clip")}
    genders = {k: v.get("gender") or "unknown" for k, v in voices.items()}
    out = {}
    for model in ["ecapa", "wavlm"]:
        clips = {}
        for k, v in voices.items():
            e = emb(a.scores, model, "ref-" + v["clip"]["sha256"][:20])
            if e is not None:
                clips[k] = unit(e)
        per_engine, takes = {}, {}
        for p in res["pairs"]:
            if p["voice"] not in clips:
                continue
            es = [emb(a.scores, model, k) for k in p["keys"]]
            if any(e is None for e in es):
                continue
            es = unit(np.stack(es))
            per_engine.setdefault(p["engine"], {})[p["voice"]] = unit(es.mean(0))
            t = es @ es.T
            takes.setdefault(p["engine"], []).append(t[np.triu_indices(len(es), 1)].mean())
        common = set.intersection(*[set(d) for d in per_engine.values()])
        out[model] = {}
        for eng in ORDER:
            if eng not in per_engine:
                continue
            s = engine_stats(clips, {v: per_engine[eng][v] for v in common}, genders)
            s["takes"] = float(np.mean(takes[eng]))
            out[model][eng] = s
        print(f"== {model} ({len(common)} voices with a clip and every engine)")
        cols = ["own", "alike", "clips_alike", "to_mean", "keep", "r2", "spread", "takes"]
        print("eng      " + " ".join(f"{c:>11}" for c in cols))
        for eng, s in out[model].items():
            print(f"{eng:8} " + " ".join(f"{s[c]:11.3f}" for c in cols))
    Path(a.out).write_text(json.dumps(out, indent=1))


if __name__ == "__main__":
    main()
