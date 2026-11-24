#!/usr/bin/env python3
"""#257: the precision listening lab (one page, every engine checked so far).

Reads <lab dir>/<engine>/manifest.json (lab_assets.py) and <lab dir>/data/<engine>-table.json (table.py),
plus a small config (engines in page order, their sentences' text and notes), and writes the page.

usage: build_lab.py <lab dir> <config.json> <out.html>
config: {"title", "intro" (html), "engines": [{"code", "name", "note" (html), "sentences": {"<n>": text},
         "conds": [[cond, label], ...], "voice_names": {key: name}}]}
"""
import html
import json
import sys
from pathlib import Path

lab, cfg, out = Path(sys.argv[1]), json.loads(Path(sys.argv[2]).read_text()), Path(sys.argv[3])
rel = lab.name


def player(path, label, extra=""):
    """path: relative to the engine's folder (manifest.json); `base` is the engine being written."""
    return (f'<div class="row{extra}"><span>{html.escape(label)}</span>'
            f'<audio controls preload="none" src="{rel}/{base}/{path}"></audio></div>')


def table(e, t):
    conds = [c for c, _ in e["conds"] if c in t]
    labels = dict(e["conds"])
    head = "".join(f"<th>{html.escape(labels[c])}</th>" for c in conds)
    rows = []
    for m, name in (("held_ecapa", "like the speaker (ECAPA)"), ("held_wavlm", "like the speaker (WavLM)"),
                    ("ref_ecapa", "like the reference clip (ECAPA)")):
        cells = []
        for c in conds:
            xs = [r[m] for r in t[c].values() if m in r]
            cells.append(f"<td>{sum(xs) / len(xs):.3f}</td>" if xs else "<td>–</td>")
        rows.append(f"<tr><th>{name}</th>{''.join(cells)}</tr>")
    voices = sorted({v for c in conds for v in t[c]})
    per = []
    for v in voices:
        m = "held_ecapa" if any("held_ecapa" in t[c].get(v, {}) for c in conds) else "ref_ecapa"
        cells = "".join(f"<td>{t[c][v][m]:.3f}</td>" if m in t[c].get(v, {}) else "<td>–</td>" for c in conds)
        v_label = e["voice_names"].get(v, v) + ("" if m == "held_ecapa" else " (vs its clip)")
        per.append(f"<tr><th>{html.escape(v_label)}</th>{cells}</tr>")
    return (f'<table><tr><th></th>{head}</tr>{"".join(rows)}</table>'
            f'<details><summary>Per voice (ECAPA; vs other real recordings, or vs its clip where it has none)</summary><table><tr><th></th>{head}</tr>{"".join(per)}</table>'
            f'</details>')


parts = []
for e in cfg["engines"]:
    base = e["code"]
    man = json.loads((lab / e["code"] / "manifest.json").read_text())
    tp = lab / "data" / f"{e['code']}-table.json"
    t = json.loads(tp.read_text()) if tp.exists() else {}
    cards = []
    for v, ve in man["voices"].items():
        sents = []
        for n, s in ve["sentences"].items():
            rows = []
            if "real" in s:
                rows.append(player(s["real"], "Real reading", " real"))
            for c, label in e["conds"]:
                if c in s:
                    rows.append(player(s[c], label))
            lab_rows = ""
            if "current_lab" in s:
                lab_rows = ('<details><summary>As the native voices lab plays them (−20 LUFS, Opus)</summary>'
                            + (player(s["real_lab"], "Real reading, levelled") if "real_lab" in s else "")
                            + player(s["current_lab"], "Shipped, levelled") + "</details>")
            sents.append(f'<div class="sent"><p lang="{e["code"]}">{html.escape(e["sentences"].get(n, ""))}</p>'
                         f'{"".join(rows)}{lab_rows}</div>')
        cards.append(f'<section class="card"><h3>{html.escape(e["voice_names"].get(v, v))}</h3>'
                     f'{player(ve["ref"], "Reference clip (what the clone copies)", " real")}{"".join(sents)}</section>')
    parts.append(f'<h2 id="{e["code"]}">{html.escape(e["name"])}</h2><div class="note">{e["note"]}</div>'
                 f'{table(e, t) if t else ""}{"".join(cards)}')

nav = " · ".join(f'<a href="#{e["code"]}">{html.escape(e["name"])}</a>' for e in cfg["engines"])
out.write_text(f"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>{html.escape(cfg['title'])}</title>
<style>
body{{font-family:system-ui,sans-serif;max-width:46rem;margin:0 auto;padding:1rem;background:#fffaf2;color:#2b2118;line-height:1.45}}
h1{{font-size:1.4rem}} h2{{margin-top:2rem;border-bottom:2px solid #f0a030;padding-bottom:.2rem}}
.note,.intro{{background:#fff;border-radius:.6rem;padding:.6rem .8rem;margin:.6rem 0;box-shadow:0 1px 3px #0001}}
.card{{background:#fff;border-radius:.8rem;padding:.7rem .9rem;margin:1rem 0;box-shadow:0 1px 4px #0002}}
.card h3{{margin:.1rem 0 .5rem}} .sent{{border-top:1px solid #eee;margin-top:.6rem;padding-top:.4rem}}
.sent p{{margin:.2rem 0 .4rem;font-size:1.05rem}}
.row{{display:flex;align-items:center;gap:.5rem;margin:.25rem 0;flex-wrap:wrap}} .row span{{min-width:9.5rem;font-size:.9rem}}
.row.real span{{font-weight:600}} audio{{height:2.2rem;max-width:100%;flex:1}}
table{{border-collapse:collapse;margin:.5rem 0;font-size:.9rem}} td,th{{padding:.2rem .45rem;border-bottom:1px solid #eee;text-align:right}}
th:first-child{{text-align:left}} details{{margin:.4rem 0}} summary{{cursor:pointer;font-size:.9rem}}
</style></head><body><h1>{html.escape(cfg['title'])}</h1><div class="intro">{cfg['intro']}</div><p>{nav}</p>
{''.join(parts)}</body></html>
""", encoding="utf-8")
print("OK build_lab", out)
