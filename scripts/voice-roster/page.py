#!/usr/bin/env python3
"""Write the voice roster lab page (#225) from export.py's results.json. Light (hub).

The page reads results.json and audio/ next to it (OUT_HTML's folder + voice-roster-lab/), so this
only writes the HTML shell with the run's facts; all the views are built in the browser. Max's
verdicts save to the labs state API, key `voice-roster` (~/labs/_state/voice-roster.json).

Voices whose data-curator manifest licence can't ship (#254, scripts/voice-library/licences.py:
share-alike, non-commercial or no-derivatives) are written into the page, which leaves them out, so a
page rebuilt on an older results.json drops them without a rerun. Max's verdicts on them stay in the
state file. Other `blocked` voices stay listed (Max keeps voices he ruled out, like Mary, visible).

The page is retired as a rating page (data-curator #209): its scripts/retire_lab.py puts a banner and a
save blocker in marked blocks (<!-- retired:head --> … <!-- /retired:head -->, <!-- retired:body --> …
<!-- /retired:body -->). A rewrite carries those blocks over from the page it replaces (keep_retired), so a
roster render doesn't drop the banner.

usage: page.py RESULTS_JSON OUT_HTML [LIBRARY]   (LIBRARY: data-curator's library/, the default below)
"""
import html
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voice-library"))
from licences import restricted  # noqa: E402

LIBRARY = Path.home() / "coding/data-curator/library"

PAGE = r"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Marmalade TTS — Voice Roster Lab</title>
<link rel="stylesheet" href="/_assets/lab.css">
<script src="/_assets/lab-toc.js" defer></script>
<style>
main{max-width:1080px}
.ctl{position:sticky;top:0;z-index:5;background:var(--bg);border-bottom:1px solid var(--line);padding:8px 0;margin:0 0 10px}
.row1{display:flex;gap:8px;overflow-x:auto;white-space:nowrap;scrollbar-width:thin;padding-bottom:4px;-webkit-overflow-scrolling:touch}
.row1>*{flex:none}
.chip{background:var(--panel2);color:var(--dim);border:1px solid var(--line);border-radius:999px;padding:8px 14px;min-height:40px;font:inherit;font-size:14px;cursor:pointer}
.chip.on{background:var(--orange);color:#2b1400;border-color:var(--orange);font-weight:600}
select.chip{appearance:auto;padding-right:8px}
.thr{display:flex;gap:14px;flex-wrap:wrap;align-items:center;font-size:14px;color:var(--dim);margin:6px 0 14px}
.thr label{display:flex;gap:8px;align-items:center}
.thr input[type=range]{width:120px;accent-color:var(--orange)}
.thr b{color:var(--toast);font-family:var(--mono);font-size:13px;min-width:44px;display:inline-block}
.sum{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:10px}
.sum .tile{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:10px 12px;cursor:pointer}
.sum .tile.on{border-color:var(--orange)}
.sum .n{font-size:26px;color:var(--toast);font-weight:650;line-height:1.1}
.sum .l{font-size:13.5px;color:var(--dim)}
.sum .s{font-size:13.5px;color:var(--dimmer)}
.vl{display:flex;flex-direction:column;gap:8px}
.v{background:var(--panel);border:1px solid var(--line);border-radius:12px}
.v>.hd{display:flex;gap:10px;align-items:center;padding:10px 12px;cursor:pointer;min-height:52px}
.v .nm{font-weight:600;color:var(--ink);font-size:16px}
.v .facts{font-size:13.5px;color:var(--dimmer)}
.v .grow{flex:1;min-width:0}
.badge{font-size:12.5px;border-radius:6px;padding:1px 7px;margin-left:6px;font-weight:600;white-space:nowrap}
.b-clear{background:#14532d;color:#bbf7d0}.b-held{background:#713f12;color:#fde68a}.b-withheld{background:#7f1d1d;color:#fecaca}
.miss{color:var(--warn)}
.play{flex:none;width:44px;height:44px;border-radius:50%;border:1px solid var(--line);background:var(--panel2);color:var(--peach);font-size:16px;cursor:pointer}
.play.on{background:var(--orange);color:#2b1400}
.strip{display:grid;grid-template-columns:repeat(10,1fr);gap:3px;padding:0 12px 10px}
.cell{border-radius:5px;padding:3px 0;text-align:center;font-size:11.5px;font-family:var(--mono);color:#111;cursor:pointer;min-height:34px;line-height:1.25}
.cell small{display:block;font-size:10.5px;opacity:.8}
.cell.off{outline:1px dashed #0009;outline-offset:-3px}
.g-ok{background:#4ade80}.g-id{background:#facc15}.g-wer{background:#fb923c}.g-bad{background:#f87171}.g-na{background:#57534e;color:#ddd}
.metric{display:flex;gap:10px;align-items:center;padding:0 12px 10px;font-size:14px;color:var(--dim);flex-wrap:wrap}
.metric b{color:var(--toast);font-family:var(--mono);font-size:13.5px}
.det{border-top:1px solid var(--line);padding:12px}
.det h4{margin:6px 0;font-size:15px;color:var(--peach)}
.take{display:flex;gap:10px;align-items:flex-start;padding:8px 0;border-bottom:1px dashed var(--line)}
.take .tx{font-size:14px;color:var(--dim);min-width:0;overflow-wrap:anywhere}
.take .tx i{color:var(--dimmer)}
.ver{display:flex;gap:8px;flex-wrap:wrap;margin:10px 0}
.ver .chip{min-height:44px}
textarea.note2{width:100%;min-height:60px;background:#0d0b09;border:1px solid var(--line);color:var(--toast);border-radius:8px;padding:8px;font:inherit;font-size:14px}
.status{font-size:13.5px;color:var(--dimmer)}
.worst{display:flex;flex-direction:column;gap:6px}
.wrow{display:flex;gap:8px;align-items:center;background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:6px 10px;font-size:14px;color:var(--dim)}
.wrow .grow{flex:1;min-width:0}
.wrow b{color:var(--toast)}
.legend{display:flex;gap:10px;flex-wrap:wrap;font-size:13.5px;color:var(--dim);margin:6px 0}
.legend span{display:inline-flex;align-items:center;gap:5px}
.legend i{width:14px;height:14px;border-radius:3px;display:inline-block}
.lrows{display:flex;flex-direction:column;gap:8px}
.lrow{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:8px 12px;font-size:14px;color:var(--dim)}
.lrow b{color:var(--toast)}
.lrow .bar{margin:6px 0}
.bar{position:relative;height:18px;background:var(--panel2);border-radius:4px}
.bar .wh{position:absolute;top:8px;height:2px;background:var(--dimmer)}
.bar .bx{position:absolute;top:3px;height:12px;background:#fb923c99;border-radius:3px}
.bar .md{position:absolute;top:0;width:2px;height:18px;background:var(--toast)}
.lchips{display:flex;gap:6px;flex-wrap:wrap;padding:0 0 8px}
.lchip{font-family:var(--mono);font-size:12.5px;border:1px solid var(--line);border-radius:6px;padding:2px 7px;color:var(--dim);background:var(--panel2);cursor:pointer}
.lchip.hot{border-color:var(--warn);color:var(--warn)}
@media (max-width:640px){main{padding:14px}.strip{gap:2px}.cell{font-size:10.5px}.cell small{font-size:9.5px}}
</style>
</head>
<body>
<header>
<h1>Marmalade TTS — <span>Voice Roster Lab</span></h1>
<div class="sub">Every voice in the app, its original clip, and 3 sentences on every Pocket engine. Does it still sound like the same person?</div>
<div class="meta">__META__</div>
</header>
<main>
<div class="ctl" data-no-toc>
  <div class="row1" id="filters"></div>
</div>

<h2 class="sec">Usable voices per language</h2>
<p class="lede" id="sumLede"></p>
<div class="thr">
    <label>Words wrong ≤ <input type="range" id="tErr" min="0" max="0.5" step="0.01"><b id="vErr"></b></label>
    <label>Identity margin ≥ <input type="range" id="tMar" min="-0.3" max="0.3" step="0.01"><b id="vMar"></b></label>
    <label><select class="chip" id="tModel"><option value="ecapa">ECAPA</option><option value="wavlm">WavLM</option><option value="both">both models</option></select></label>
  </div>

<div class="sum" id="sum"></div>
<div class="legend" id="legend"></div>

<h2 class="sec">Biggest identity loss</h2>
<p class="lede">Cross-language pairs whose renders sound most like some other voice in the library (ECAPA: the lowest margin of the own clip over the nearest other voice of the same gender). These are the "stranger we have no consent for" candidates. Tap the first ▶ for the original clip, the second for the render (sentence 1).</p>
<div class="worst" id="worst"></div>

<h2 class="sec">Loudness</h2>
<p class="lede" id="loudLede"></p>
<div id="loud"></div>

<h2 class="sec">Voices</h2>
<p class="lede" id="voiceLede"></p>
<div class="vl" id="voices"></div>

<h2 class="sec">How it was measured</h2>
<div id="method"></div>
<audio id="player" preload="metadata" src="__FIRST_AUDIO__"></audio>
</main>
<script>
const DATA_URL = "voice-roster-lab/results.json";
const AUDIO = "voice-roster-lab/audio/";
const STATE_URL = "/_state/voice-roster.json";
const LICENCE_OUT = new Set(__LICENCE_OUT__);   // licence can't ship (#254, licences.py) when the page was written: not candidates
const LS = "voice-roster-state";
let R, ENG, VOICES, PAIRS, SENT, TAKES;
const ui = {engine: "all", status: "all", missing: false, offered: false, sort: "name", open: null, openEngine: null,
            err: 0.15, mar: 0, model: "ecapa", disagree: false};
let state = {verdicts: {}};
const $ = s => document.querySelector(s);
const esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
const pct = x => x == null ? "–" : (100 * x).toFixed(0) + "%";
const f2 = x => x == null ? "–" : x.toFixed(2);

function margin(p) {
  const a = p.ecapa?.margin, b = p.wavlm?.margin;
  if (ui.model === "ecapa") return a ?? null;
  if (ui.model === "wavlm") return b ?? null;
  if (a == null || b == null) return a ?? b ?? null;
  return Math.min(a, b);
}
// ECAPA keeps the own clip nearest but WavLM ranks it past 5th, or the other way round: Max listens.
function disagree(p) {
  const a = p?.ecapa?.rank, b = p?.wavlm?.rank;
  if (a == null || b == null) return false;
  return (a === 1 && b > 5) || (b === 1 && a > 3);
}
function grade(p) {
  if (!p || p.err == null) return "na";
  const idOk = (margin(p) ?? -9) >= ui.mar, wOk = p.err <= ui.err;
  return idOk && wOk ? "ok" : wOk ? "id" : idOk ? "wer" : "bad";
}
const GR = {ok: "usable", id: "words fine, identity lost", wer: "identity kept, words wrong", bad: "both fail", na: "not rendered"};

// ---- audio --------------------------------------------------------------------------------------
let playing = null;
function play(btn, file) {
  const a = $("#player");
  if (playing === btn && !a.paused) { a.pause(); return; }
  document.querySelectorAll(".play.on").forEach(b => b.classList.remove("on"));
  a.src = AUDIO + file; a.play(); playing = btn; btn.classList.add("on");
}
document.addEventListener("click", e => {
  const b = e.target.closest(".play"); if (!b) return;
  e.stopPropagation(); play(b, b.dataset.f);
});
$("#player").addEventListener("ended", () => document.querySelectorAll(".play.on").forEach(b => b.classList.remove("on")));
const refFile = v => v.clip ? `ref-${v.clip.sha256.slice(0, 20)}.opus` : null;
const playBtn = (file, label) => file ? `<button class="play" data-f="${file}" title="${esc(label)}" aria-label="${esc(label)}">▶</button>` : "";

// ---- state --------------------------------------------------------------------------------------
async function loadState() {
  try { const r = await fetch(STATE_URL, {cache: "no-store"}); if (r.ok) { state = await r.json(); setStatus("saved on the hub"); return; } } catch (e) {}
  try { state = JSON.parse(localStorage.getItem(LS)) || state; } catch (e) {}
  state.verdicts ||= {};
}
let saveT;
function save() {
  state.updated = new Date().toISOString();
  localStorage.setItem(LS, JSON.stringify(state));
  clearTimeout(saveT);
  saveT = setTimeout(async () => {
    try {
      const r = await fetch(STATE_URL, {method: "POST", headers: {"Content-Type": "application/json"}, body: JSON.stringify(state)});
      setStatus(r.ok ? "saved on the hub" : "on this phone only (" + r.status + ")");
    } catch (e) { setStatus("on this phone only"); }
  }, 400);
}
function setStatus(s) { document.querySelectorAll(".status").forEach(x => x.textContent = s); }

// ---- views --------------------------------------------------------------------------------------
function filters() {
  const eng = [["all", "All engines"], ...ENG.map(e => [e.id, e.label.replace("Pocket ", "")])];
  const st = [["all", "Any status"], ["clear", "Clear"], ["held", "Held"], ["withheld", "Withheld"]];
  $("#filters").innerHTML =
    `<select class="chip" id="fEng">${eng.map(([k, l]) => `<option value="${k}" ${ui.engine === k ? "selected" : ""}>${esc(l)}</option>`).join("")}</select>` +
    `<select class="chip" id="fSt">${st.map(([k, l]) => `<option value="${k}" ${ui.status === k ? "selected" : ""}>${l}</option>`).join("")}</select>` +
    `<button class="chip ${ui.missing ? "on" : ""}" id="fMiss">Missing data</button>` +
    `<button class="chip ${ui.offered ? "on" : ""}" id="fOff">Offered today</button>` +
    `<button class="chip ${ui.disagree ? "on" : ""}" id="fDis">Models disagree</button>` +
    `<select class="chip" id="fSort"><option value="name">Sort: name</option><option value="mar" ${ui.sort === "mar" ? "selected" : ""}>Sort: identity</option><option value="err" ${ui.sort === "err" ? "selected" : ""}>Sort: words wrong</option><option value="lufs" ${ui.sort === "lufs" ? "selected" : ""}>Sort: loudness</option></select>`;
  $("#fEng").onchange = e => { ui.engine = e.target.value; render(); };
  $("#fSt").onchange = e => { ui.status = e.target.value; render(); };
  $("#fMiss").onclick = () => { ui.missing = !ui.missing; render(); };
  $("#fOff").onclick = () => { ui.offered = !ui.offered; render(); };
  $("#fDis").onclick = () => { ui.disagree = !ui.disagree; render(); };
  $("#fSort").onchange = e => { ui.sort = e.target.value; render(); };
}

function summary() {
  $("#sumLede").innerHTML = `A voice counts as <b>usable</b> on an engine when, over its 3 sentences, the words wrong stay at or below <b>${pct(ui.err)}</b> and its renders sound nearer its own clip than any other library voice of the same gender, by a margin of at least <b>${f2(ui.mar)}</b> (cosine, ${ui.model === "both" ? "both speaker models" : ui.model === "ecapa" ? "ECAPA" : "WavLM"}). ECAPA is the default: WavLM's scores sit close together, so even in their own language many voices rank their own clip 2nd or 3rd with it. Tiles marked ≠ are pairs where the two models disagree; those need an ear. Change the limits below; tap a tile to filter the list.`;
  $("#sum").innerHTML = ENG.map(e => {
    const ps = PAIRS.filter(p => p.engine === e.id && p.err != null);
    const ok = ps.filter(p => grade(p) === "ok");
    const offOk = ok.filter(p => p.offered).length, off = ps.filter(p => p.offered).length;
    const clear = ok.filter(p => VOICES[p.voice].status === "clear").length;
    const clearAll = ps.filter(p => VOICES[p.voice].status === "clear").length;
    return `<div class="tile ${ui.engine === e.id ? "on" : ""}" data-e="${e.id}"><div class="n">${ok.length}<span class="s"> / ${ps.length}</span></div>
      <div class="l">${esc(e.label.replace("Pocket ", ""))}</div><div class="s">clear voices: ${clear} of ${clearAll}</div><div class="s">offered today: ${offOk} of ${off}</div></div>`;
  }).join("");
  document.querySelectorAll("#sum .tile").forEach(t => t.onclick = () => { ui.engine = ui.engine === t.dataset.e ? "all" : t.dataset.e; render(); });
  $("#legend").innerHTML = Object.entries(GR).map(([k, l]) => `<span><i class="g-${k}"></i>${l}</span>`).join("") +
    `<span><i style="outline:1px dashed #fff;background:transparent"></i>not offered in the app today</span>`;
}

function worst() {
  // Cross-language pairs whose renders sit nearest another voice's clip (lowest ECAPA margin).
  const rows = PAIRS.filter(p => p.ecapa?.margin != null && VOICES[p.voice].language !== ENG.find(e => e.id === p.engine).lang)
    .sort((a, b) => a.ecapa.margin - b.ecapa.margin).slice(0, 15);
  $("#worst").innerHTML = rows.map(p => {
    const v = VOICES[p.voice], e = ENG.find(x => x.id === p.engine);
    return `<div class="wrow">${playBtn(refFile(v), v.name + " original")}${playBtn(p.keys[0] + ".opus", v.name + " on " + e.label)}
      <div class="grow"><b>${esc(v.name)}</b> on ${esc(e.label.replace("Pocket ", ""))} · margin ${f2(p.ecapa.margin)}, own clip ranks ${p.ecapa.rank} of ${p.ecapa.of} · similarity ${f2(p.ecapa.sim)} (${p.ecapa.baseline_kind === "own-language" ? "home" : "best engine"} ${f2(p.ecapa.baseline)}) · WavLM rank ${p.wavlm?.rank ?? "–"}${p.offered ? " · <span class=miss>offered today</span>" : ""}</div></div>`;
  }).join("") || "<p class=lede>No cross-language pairs scored yet.</p>";
}

// ---- loudness (for #228) ------------------------------------------------------------------------
const lufsOf = p => p?.loudness?.lufs ?? null;
const PEAK_CEIL = -1;   // dBTP: #228's no-clipping bar
function loudPairs(eid) {
  // The voices the list shows (status filter; the "Offered today" chip keeps only pairs the app offers).
  return PAIRS.filter(p => p.engine === eid && lufsOf(p) != null && (ui.status === "all" || VOICES[p.voice].status === ui.status) && (!ui.offered || p.offered));
}
function quant(xs, q) { const k = (xs.length - 1) * q, lo = Math.floor(k), hi = Math.ceil(k); return xs[lo] + (xs[hi] - xs[lo]) * (k - lo); }
function engineMedian(eid) {
  const xs = PAIRS.filter(p => p.engine === eid && lufsOf(p) != null).map(lufsOf).sort((a, b) => a - b);
  return xs.length ? quant(xs, 0.5) : null;
}
function loud() {
  const LO = -34, HI = -14, pos = x => (100 * (Math.min(HI, Math.max(LO, x)) - LO) / (HI - LO)).toFixed(1) + "%";
  $("#loudLede").innerHTML = `Integrated loudness (LUFS) of each voice on each engine: the median of its 3 sentences. Switching voices on one engine jumps by the gap between them, so the spread across voices is what #228 evens out. Bar: ${LO} to ${HI} LUFS; whiskers = quietest to loudest voice, box = the middle 80% (10th to 90th percentile), line = median. Peaks over ${PEAK_CEIL} dBTP (true peak, the highest of the 3 takes) would clip once made louder. ${ui.offered ? "<b>Only pairs the app offers today</b> (the Offered today chip)." : "All voices; the Offered today chip keeps only pairs the app offers."} Data: <code>voice-roster-lab/loudness.json</code>.`;
  const rows = ENG.map(e => {
    const ps = loudPairs(e.id).sort((a, b) => lufsOf(a) - lufsOf(b));
    if (!ps.length) return `<div class="lrow"><b>${esc(e.label.replace("Pocket ", ""))}</b>: no measurements</div>`;
    const xs = ps.map(lufsOf), lo = ps[0], hi = ps[ps.length - 1], p10 = quant(xs, 0.1), p90 = quant(xs, 0.9), med = quant(xs, 0.5);
    const hot = ps.filter(p => (p.loudness.true_peak ?? -99) > PEAK_CEIL).sort((a, b) => b.loudness.true_peak - a.loudness.true_peak);
    const nm = p => esc(VOICES[p.voice].name);
    return `<div class="lrow"><b>${esc(e.label.replace("Pocket ", ""))}</b> · ${ps.length} voices · median <b>${med.toFixed(1)}</b> LUFS · spread <b>${(lufsOf(hi) - lufsOf(lo)).toFixed(1)} LU</b>
      <div class="bar"><div class="wh" style="left:${pos(lufsOf(lo))};right:calc(100% - ${pos(lufsOf(hi))})"></div><div class="bx" style="left:${pos(p10)};right:calc(100% - ${pos(p90)})"></div><div class="md" style="left:${pos(med)}"></div></div>
      <div class="facts">quietest ${nm(lo)} ${lufsOf(lo).toFixed(1)} → loudest ${nm(hi)} ${lufsOf(hi).toFixed(1)} · middle 80% ${p10.toFixed(1)} to ${p90.toFixed(1)}</div>
      <div class="facts">peaks over ${PEAK_CEIL} dBTP: ${hot.length ? `<span class=miss>${hot.length}</span> (${hot.slice(0, 3).map(p => `${nm(p)} ${p.loudness.true_peak.toFixed(1)}`).join(", ")}${hot.length > 3 ? ", …" : ""})` : "none"}</div></div>`;
  }).join("");
  $("#loud").innerHTML = `<div class="lrows">${rows}</div>`;
}

function voiceFacts(v) {
  const m = new Set(v.missing || []);
  const f = (k, val) => m.has(k) ? `<span class="miss">no ${k}</span>` : esc(val);
  return `${f("gender", v.gender)} · ${esc(v.language)} · accent ${f("accent", v.accent)} · region ${f("region", v.region)} · ${f("licence", v.licence)}`;
}

function pairOf(vk, eid) { return PAIRS.find(p => p.voice === vk && p.engine === eid); }

function voiceList() {
  let vs = Object.values(VOICES);
  if (ui.status !== "all") vs = vs.filter(v => v.status === ui.status);
  if (ui.missing) vs = vs.filter(v => (v.missing || []).length);
  if (ui.offered && ui.engine !== "all") vs = vs.filter(v => v.offered?.[ui.engine]);
  if (ui.disagree) vs = vs.filter(v => ENG.some(e => (ui.engine === "all" || ui.engine === e.id) && disagree(pairOf(v.key, e.id))));
  const key = v => {
    if (ui.sort === "lufs") {
      // Loudest first: LU above the engine's median (the mean over engines when "All engines").
      const es = ui.engine === "all" ? ENG : ENG.filter(e => e.id === ui.engine);
      const ds = es.map(e => [lufsOf(pairOf(v.key, e.id)), engineMedian(e.id)]).filter(([x, m]) => x != null && m != null).map(([x, m]) => x - m);
      return ds.length ? ds.reduce((s, d) => s + d, 0) / ds.length : null;
    }
    if (ui.engine === "all") {
      const ps = ENG.map(e => pairOf(v.key, e.id)).filter(p => p && p.err != null);
      if (!ps.length) return null;
      return ui.sort === "err" ? ps.reduce((s, p) => s + p.err, 0) / ps.length : ps.reduce((s, p) => s + (margin(p) ?? 0), 0) / ps.length;
    }
    const p = pairOf(v.key, ui.engine);
    return p ? (ui.sort === "err" ? p.err : margin(p)) : null;
  };
  if (ui.sort === "name") vs.sort((a, b) => a.name.localeCompare(b.name));
  else vs.sort((a, b) => { const x = key(a), y = key(b); if (x == null) return 1; if (y == null) return -1; return ui.sort === "mar" ? x - y : y - x; });
  $("#voiceLede").innerHTML = `${vs.length} voices. Each row: status, metadata (gaps in yellow), the original clip, then one tile per engine (top: words wrong, bottom: identity margin). Tap a voice to hear its renders and mark whether it keeps its identity.`;
  $("#voices").innerHTML = vs.map(v => {
    const tiles = ENG.map(e => {
      const p = pairOf(v.key, e.id), g = grade(p);
      return `<div class="cell g-${g} ${p && !p.offered ? "off" : ""}" data-v="${v.key}" data-e="${e.id}" title="${esc(e.label)}: ${GR[g]}">${esc(e.id.replace("en-small", "7M"))}${disagree(p) ? "≠" : ""}<small>${p && p.err != null ? pct(p.err) : "–"}</small><small>${p ? f2(margin(p)) : ""}</small></div>`;
    }).join("");
    const open = ui.open === v.key;
    return `<div class="v" id="v-${v.key}"><div class="hd" data-v="${v.key}">${playBtn(refFile(v), v.name + " original clip")}
      <div class="grow"><span class="nm">${esc(v.name)}</span><span class="badge b-${v.status}">${v.status}</span>
      <div class="facts">${voiceFacts(v)}</div></div></div>
      ${v.renderable ? `<div class="strip">${tiles}</div>` : `<div class="metric">Not rendered: ${esc(v.not_rendered)}</div>`}
      ${open ? detail(v) : ""}</div>`;
  }).join("");
  document.querySelectorAll(".v .hd").forEach(h => h.onclick = () => { ui.open = ui.open === h.dataset.v ? null : h.dataset.v; ui.openEngine = null; render(); });
  document.querySelectorAll(".lchip").forEach(c => c.onclick = () => { ui.openEngine = c.dataset.e; render(); });
  document.querySelectorAll(".cell").forEach(c => c.onclick = () => { ui.open = c.dataset.v; ui.openEngine = c.dataset.e; render(); document.getElementById("v-" + c.dataset.v).scrollIntoView({block: "nearest"}); });
  document.querySelectorAll(".ver .chip").forEach(b => b.onclick = () => {
    const k = b.dataset.k; state.verdicts[k] = {...(state.verdicts[k] || {}), v: state.verdicts[k]?.v === b.dataset.val ? null : b.dataset.val};
    save(); render();
  });
  document.querySelectorAll("textarea.note2").forEach(t => t.oninput = () => {
    const k = t.dataset.k; state.verdicts[k] = {...(state.verdicts[k] || {}), note: t.value}; save();
  });
}

function detail(v) {
  const eid = ui.openEngine || (ui.engine !== "all" ? ui.engine : (ENG.find(e => e.lang === v.language) || ENG[0]).id);
  const e = ENG.find(x => x.id === eid), p = pairOf(v.key, eid);
  const k = `${v.key}|${eid}`, ver = state.verdicts[k] || {};
  const takes = p ? p.keys.map((key, i) => {
    const t = TAKES[key] || {}, s = SENT[e.lang][i];
    return `<div class="take">${playBtn(key + ".opus", `${v.name} ${e.label} ${s.id}`)}<div class="tx"><b>${s.id}</b> ${esc(s.model)}<br>
      <i>heard:</i> ${esc(t.asr ?? "–")}<br><i>${t.metric || "wer"} ${pct(t.err)} · ${t.seconds ?? "–"} s · ${t.lufs ?? "–"} LUFS, peak ${t.true_peak ?? "–"} dBTP${(t.flags || []).length ? " · <span class=miss>" + t.flags.join(", ") + "</span>" : ""}</i></div></div>`;
  }).join("") : "";
  const lchips = ENG.map(x => {
    const q = pairOf(v.key, x.id), l = lufsOf(q), med = engineMedian(x.id);
    if (l == null) return "";
    const d = l - med, hot = Math.abs(d) > 3 || (q.loudness.true_peak ?? -99) > PEAK_CEIL;
    return `<span class="lchip ${hot ? "hot" : ""}" data-v="${v.key}" data-e="${x.id}" title="${esc(x.label)}: ${l.toFixed(1)} LUFS, ${d >= 0 ? "+" : ""}${d.toFixed(1)} LU from the engine's median; true peak ${q.loudness.true_peak ?? "–"} dBTP">${esc(x.id.replace("en-small", "7M"))} ${l.toFixed(1)}</span>`;
  }).join("");
  const id = m => p?.[m] ? `${m.toUpperCase()} ${f2(p[m].sim)} (home ${f2(p[m].baseline)}, gap ${f2(p[m].gap)}) · margin ${f2(p[m].margin)} · rank ${p[m].rank}/${p[m].of}` : "";
  return `<div class="det"><h4>${esc(e.label)} ${p && !p.offered ? "<span class=miss>(not offered in the app today)</span>" : ""}</h4>
    <div class="metric">${p ? `<span>words wrong <b>${pct(p.err)}</b></span><span>${id("ecapa")}</span><span>${id("wavlm")}</span>${p.flags.length ? `<span class=miss>${p.flags.join(", ")}</span>` : ""}` : "not rendered"}</div>
    <div class="metric">Loudness, LUFS per engine (yellow: over 3 LU from that engine's median, or a peak over ${PEAK_CEIL} dBTP):</div>
    <div class="lchips" style="padding:0 12px 8px">${lchips}</div>
    ${takes}
    <div class="ver">${[["keeps", "Keeps identity"], ["loses", "Loses identity"], ["unsure", "Unsure"]].map(([val, l]) => `<button class="chip ${ver.v === val ? "on" : ""}" data-k="${k}" data-val="${val}">${l}</button>`).join("")}</div>
    <textarea class="note2" data-k="${k}" placeholder="Notes on ${esc(v.name)} on ${esc(e.label)}">${esc(ver.note || "")}</textarea>
    <div class="status"></div>
    <div class="facts" style="margin-top:6px">${esc(v.credit || "")} · ${esc(v.status_note || "")}</div></div>`;
}

function method() {
  const pl = R.plan, models = R.models.join(", ");
  const rc = (R.route_check || []).map(r => `${esc(r.voice)} ${typeof r.relative_max_difference === "number" ? r.relative_max_difference.toExponential(1) : esc(r.relative_max_difference)}`).join(", ");
  $("#method").innerHTML = `<div class="note">Desktop renders through a port of the app's Pocket engine at <b>temperature ${pl.temperature} (the app's default)</b>, seed ${pl.seed} for every request, one sentence per request. The phone samples with another random generator, so a take is the app's in kind, not sample for sample.</div>
  <details class="phase"><summary><h2>Details</h2></summary><div class="inner">
  <p class="why"><b>Voices.</b> Every voice the app carries in code: the library voices, Alba, the Japanese and Hindi own voices, and the withheld ones. A voice with an APK latent speaks from it (latent × each download's speaker projection), as in the app. A withheld voice has no latent, so its clip goes through English Pocket's v34 encoder, cut before its projection like the latent builder${rc ? ` (that cut reproduces APK latents to ${rc})` : ""}. Status: <b>clear</b> = data-curator ready; <b>held</b> = waiting on Max's consent review; <b>withheld</b> = config.json withheld. Voices whose licence can't ship (share-alike, non-commercial or no-derivatives, #254) aren't listed.</p>
  <p class="why"><b>Engines.</b> The downloads the app's catalog names today (v35 Pocket for 9 languages, Small Pocket 7M), every voice on every engine, including pairs the app hides today (dashed tiles).</p>
  <p class="why"><b>Words wrong.</b> Whisper large-v3 for the European languages and 7M, Kana Whisper for Japanese (reading-level error on katakana), Nemotron 3.5 streaming for Hindi; the best match among the model text, the typed source and a few written variants counts. The pair's number is the mean over its 3 sentences.</p>
  <p class="why"><b>Identity.</b> Cosine similarity of each render to the voice's own clip, with ECAPA-TDNN and WavLM-SV. Every model scores another language lower for everyone, so a raw number isn't comparable across engines. Two relative numbers instead: the <b>margin</b> over the nearest other library voice of the same gender (above 0 = the render is nearer its own clip than any other voice's) with the own clip's <b>rank</b>, and the <b>gap</b> from the same voice on its own language's engine (or its best engine, for a language with no engine).</p>
  <p class="why"><b>Loudness.</b> Integrated loudness per ITU-R BS.1770-4 (K-weighted, gated; pyloudnorm) of each render as written, before the app's watermark, and its true peak (oversampled to 192 kHz). A pair's LUFS is the median of its 3 takes, its peak the highest. A take that is all silence has no LUFS and is left out of the median.</p>
  <p class="why"><b>End of speech.</b> Flags: no EOS (ran to the frame budget), near silent, or far longer or shorter than the sentence's median on that engine.</p>
  <p class="why">Models: ${esc(models)}. Repo ${esc(pl.repo_commit)}, data-curator ${esc(pl.library_commit)}, renderer v${esc(pl.renderer)}. Rebuild: <code>scripts/voice-roster/run.sh</code> (README there).</p>
  </div></details>`;
}

function render() {
  ui.err = +$("#tErr").value; ui.mar = +$("#tMar").value; ui.model = $("#tModel").value;
  $("#vErr").textContent = pct(ui.err); $("#vMar").textContent = f2(ui.mar);
  filters(); summary(); worst(); loud(); voiceList();
  setStatus(document.querySelector(".status") ? (localStorage.getItem(LS) ? "" : "") : "");
}

(async function () {
  R = await (await fetch(DATA_URL, {cache: "no-store"})).json();
  R.voices = R.voices.filter(v => !LICENCE_OUT.has(v.key));
  ENG = R.engines; SENT = R.sentences; TAKES = R.takes; PAIRS = R.pairs.filter(p => !LICENCE_OUT.has(p.voice));
  VOICES = Object.fromEntries(R.voices.map(v => [v.key, v]));
  $("#tErr").value = ui.err; $("#tMar").value = ui.mar;
  ["tErr", "tMar", "tModel"].forEach(id => $("#" + id).oninput = render);
  await loadState();
  method(); render();
})();
</script>
</body>
</html>
"""


def licence_out(keys, library):
    """The keys whose data-curator manifest licence can't ship (#254; `licence`, else `license`)."""
    out = []
    for k in keys:
        f = Path(library) / "voices" / f"{k}.json"
        m = json.loads(f.read_text()) if f.is_file() else {}
        if restricted(m.get("licence") or m.get("license")):
            out.append(k)
    return sorted(out)


RETIRED_BLOCKS = (("<!-- retired:head -->", "<!-- /retired:head -->", r"<head(\s[^>]*)?>"),
                  ("<!-- retired:body -->", "<!-- /retired:body -->", r"<body[^>]*>"))


def keep_retired(old, new):
    """[new] with the retired blocks [old] carries, each put right after <head>/<body> as retire_lab.py does."""
    for start, end, tag in RETIRED_BLOCKS:
        m = re.search(re.escape(start) + ".*?" + re.escape(end), old, flags=re.S)
        at = re.search(tag, new, flags=re.I)
        if m and at and m.group(0) not in new:
            new = new[:at.end()] + "\n" + m.group(0) + "\n" + new[at.end():]
    return new


def main():
    res = json.loads(Path(sys.argv[1]).read_text())
    gone = licence_out([v["key"] for v in res["voices"]], sys.argv[3] if len(sys.argv) > 3 else LIBRARY)
    res["voices"] = [v for v in res["voices"] if v["key"] not in gone]
    p = res["plan"]
    meta = (f"temperature <b>{p['temperature']}</b> (app default) · seed {p['seed']}<br>"
            f"{len(res['voices'])} voices · {len(res['engines'])} engines · {len(res['takes'])} takes<br>"
            f"repo {html.escape(str(p['repo_commit']))} · data-curator {html.escape(str(p['library_commit']))}")
    # The one shared player starts on the reference voice's original clip (Alba, else the first clip;
    # Stephen until he left the app in #269), so the page's media check decodes a real file.
    clips = {v["key"]: v["clip"]["sha256"] for v in res["voices"] if v.get("clip")}
    sha = clips.get("alba") or next(iter(clips.values()))
    first = f"voice-roster-lab/audio/ref-{sha[:20]}.opus"
    out = Path(sys.argv[2])
    page = PAGE.replace("__META__", meta).replace("__FIRST_AUDIO__", first).replace("__LICENCE_OUT__", json.dumps(gone))
    out.write_text(keep_retired(out.read_text(), page) if out.is_file() else page)
    print("wrote", sys.argv[2], f"(left out, licence can't ship: {', '.join(gone)})" if gone else "")


if __name__ == "__main__":
    main()
