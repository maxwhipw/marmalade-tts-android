#!/usr/bin/env python3
"""The push-from-mean listening lab (#242) from push.py's results.json.

Writes LAB_DIR/push-from-mean-242-lab.html; the audio sits next to it in
LAB_DIR/push-from-mean-242-lab/ (results.json + audio/, copied by the caller). One card per voice:
the original recording, today's clone (T0) and the pushed clones (P1-P3), all level-matched; a pick
per card that saves to the labs server (state key push-from-mean-242) with a local fallback.

usage: push_page.py RESULTS_JSON LAB_DIR
"""
import html
import json
import sys
from pathlib import Path

PAGE = "push-from-mean-242-lab"
STATE = "push-from-mean-242"
LANG_NAME = {"es": "Spanish", "pt": "Portuguese", "de": "German"}
GARBLE = 0.15          # words wrong up this much over today's clone: flag it


def ids(alphas):
    out, n = {}, 0
    for a in alphas:
        if a == 1.0:
            out[a] = "T0"
        else:
            n += 1
            out[a] = f"P{n}"
    return out


def card(v, vid, base):
    today = next(c for c in v["clones"] if c["alpha"] == 1.0)
    tw = (today.get("asr") or {}).get("wer")
    tag = "Google Latin American Spanish" if v["group"] == "candidate" else "app voice"
    orig = ("another recording of the speaker" if v["held_out"] else "the reference clip itself")
    rows = [f'<div class="clip"><div class="lab">Original</div><audio controls preload="none" src="{base}/{v["original"]["file"]}"></audio>'
            f'<div class="hint">{html.escape(orig)}</div></div>']
    for c in v["clones"]:
        i = vid[c["alpha"]]
        label = "Clone today" if c["alpha"] == 1.0 else f"Clone pushed ×{c['alpha']:g}"
        asr = c.get("asr") or {}
        bits = []
        if asr:
            bits.append(f"words wrong {asr['wer'] * 100:.0f}%")
        if c.get("ecapa") is not None:
            bits.append(f"like original {c['ecapa']:.2f}")
        warn = ""
        if asr and tw is not None and asr["wer"] - tw >= GARBLE:
            warn = ' <span class="warn">words garbled?</span>'
        if not c["stopped_on_eos"]:
            warn += ' <span class="warn">no clean ending</span>'
        rows.append(f'<div class="clip"><div class="lab"><b>{i}</b> {label}</div>'
                    f'<audio controls preload="none" src="{base}/{c["file"]}"></audio>'
                    f'<div class="hint">{" · ".join(bits)}{warn}</div></div>')
    picks = "".join(f'<button data-v="{v["key"]}" data-p="{vid[c["alpha"]]}">{vid[c["alpha"]]}</button>' for c in v["clones"])
    picks += f'<button data-v="{v["key"]}" data-p="same">No difference</button>'
    return (f'<section class="card voice" data-lang="{v["lang"]}" id="v-{v["key"]}">'
            f'<h3>{html.escape(v["name"])} <small>{LANG_NAME[v["lang"]]} · {v["gender"]} · {tag}</small></h3>'
            f'<p class="text">“{html.escape(v["text"])}”</p>{"".join(rows)}'
            f'<div class="pick"><span>Sounds most like the original:</span>{picks}</div></section>')


def main(results, lab_dir):
    r = json.loads(Path(results).read_text())
    vid = ids(r["alphas"])
    base = PAGE
    langs = [lang for lang in ("es", "pt", "de") if any(v["lang"] == lang for v in r["voices"])]
    chips = '<button class="chip on" data-f="all">All</button>' + "".join(
        f'<button class="chip" data-f="{lang}">{LANG_NAME[lang]}</button>' for lang in langs)
    legend = " · ".join(f"<b>{vid[a]}</b> {'today' if a == 1.0 else f'pushed ×{a:g}'}" for a in r["alphas"])
    cards = "\n".join(card(v, vid, base) for v in r["voices"])
    doc = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Marmalade TTS — Push-from-mean Lab (#242)</title>
<link rel="stylesheet" href="/_assets/lab.css"><script src="/_assets/lab-toc.js" defer></script>
<style>
.chips{{display:flex;gap:.5rem;overflow-x:auto;flex-wrap:nowrap;padding:.25rem 0 .75rem;position:sticky;top:0;z-index:5;background:inherit}}
.chip{{flex:0 0 auto;min-height:44px;padding:0 1rem;border-radius:22px;border:1px solid #555;background:transparent;color:inherit;font-size:15px}}
.chip.on{{background:#e8a33d;color:#111;border-color:#e8a33d}}
.voice h3 small{{font-weight:400;opacity:.75;font-size:14px;display:block}}
.voice .text{{font-style:italic;opacity:.85}}
.clip{{margin:.6rem 0}} .clip .lab{{font-size:15px}} .clip audio{{width:100%}}
.hint{{font-size:13.5px;opacity:.7}} .warn{{color:#ff8a65;font-weight:600}}
.pick{{display:flex;flex-wrap:wrap;gap:.4rem;align-items:center;margin-top:.6rem}}
.pick span{{width:100%;font-size:14px;opacity:.8}}
.pick button{{min-height:44px;min-width:56px;border-radius:10px;border:1px solid #555;background:transparent;color:inherit;font-size:15px}}
.pick button.on{{background:#4caf50;color:#111;border-color:#4caf50}}
#status{{font-size:14px;opacity:.8}}
</style></head><body><main>
<h1>Marmalade TTS — <span>Push-from-mean Lab</span></h1>
<p class="lede">#239 found that Pocket Spanish and Portuguese (German a little) pull every clone toward
their own "average voice". Here each voice is pushed a little <b>further from that average</b> before
the model hears it, so it should come out more like itself. Does it, without spoiling the words?</p>
<p>Each card: the original recording, then {legend}. All clones read the same words as the original,
at the app's temperature 0.3, seed 1. All clips on a card play at the same loudness, so volume doesn't
sway you. The small numbers are machine hints (Whisper word errors, ECAPA likeness), not verdicts.
Tap the one that sounds most like the original; your picks save to the hub.
<span id="status"></span></p>
<h2>Voices</h2>
<div class="chips">{chips}</div>
{cards}
<h2>How the push works</h2>
<details><summary>Method</summary>
<p>A voice reaches Pocket as a short sequence of 32-number frames (the same for every language,
#203). Who is speaking lives mostly in the voice's average frame; how it moves from frame to frame is
what the clip says. The push moves the voice's average frame further from the average of all
{r["average_voice_from"]["voices"]} shipped voices by the factor shown (×1.25, ×1.5, ×2) and leaves
the frame-to-frame motion alone. The projection into each language is linear, so it's the same push
as one made with that language's own average voice. If it helps, it would ship as adjusted
precomputed voices made in-house, never as a step on the phone.</p>
<p>Renders: the roster's port of the app's Pocket engine (scripts/voice-roster/render.py). Google
voices are encoded from their clips with the v34 encoder, as on the native voices lab. Script:
scripts/clone-diagnosis/push.py (#242).</p></details>
</main>
<script>
const KEY = "{STATE}", picks = JSON.parse(localStorage.getItem(KEY) || "{{}}");
const status = document.getElementById("status");
function paint() {{
  document.querySelectorAll(".pick button").forEach(b => b.classList.toggle("on", picks[b.dataset.v] === b.dataset.p));
}}
async function save() {{
  localStorage.setItem(KEY, JSON.stringify(picks));
  try {{
    const r = await fetch("/_state/" + KEY + ".json", {{method: "POST", headers: {{"Content-Type": "application/json"}},
      body: JSON.stringify({{picks, saved: new Date().toISOString()}})}});
    status.textContent = r.ok ? "Saved to the hub." : "Saved on this phone only.";
  }} catch (e) {{ status.textContent = "Saved on this phone only."; }}
}}
fetch("/_state/" + KEY + ".json").then(r => r.ok ? r.json() : null).then(s => {{
  if (s && s.picks) Object.assign(picks, s.picks); paint();
}}).catch(paint);
document.querySelectorAll(".pick button").forEach(b => b.addEventListener("click", () => {{
  picks[b.dataset.v] = picks[b.dataset.v] === b.dataset.p ? undefined : b.dataset.p; paint(); save();
}}));
document.querySelectorAll(".chip").forEach(c => c.addEventListener("click", () => {{
  document.querySelectorAll(".chip").forEach(x => x.classList.toggle("on", x === c));
  document.querySelectorAll(".voice").forEach(v => v.hidden = c.dataset.f !== "all" && v.dataset.lang !== c.dataset.f);
}}));
document.addEventListener("play", e => document.querySelectorAll("audio").forEach(a => {{ if (a !== e.target) a.pause(); }}), true);
</script></body></html>
"""
    out = Path(lab_dir) / f"{PAGE}.html"
    out.write_text(doc, encoding="utf-8")
    print("wrote", out)


if __name__ == "__main__":
    main(*sys.argv[1:3])
