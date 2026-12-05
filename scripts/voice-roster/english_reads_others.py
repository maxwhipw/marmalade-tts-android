#!/usr/bin/env python3
"""How understandable are English voices reading other languages? (#329, research for #316)

The app's English Pocket engine reads one short paragraph per language (english_reads_others.json):
Latin-script languages as written, Japanese as hand-written Hepburn romaji (with macrons, and spelt
out in ASCII). Where a Pocket engine for the language exists, one of its shipped voices reads the
same paragraph as a baseline. Whisper large-v3, told the target language, transcribes each paragraph:
WER for Latin-script languages; Japanese is heard by Kana Whisper and scored as Kana-CER on its
reading, as the voice roster does, and the romaji clips are also heard by Whisper told English
(WER on the romaji). Same normalisation for every clip (metrics.norm_words, metrics.canon).

Reuses the voice roster: plan.py's voices and engines, render.py's PocketEngine port (unchanged; one
sentence = one request, as the app's chunker sends these), score.py's Whisper and Kana, metrics.py.

  plan    (hub)  english_reads_others.py plan --out plan.json [--bundles DIR]
  clips   (box)  english_reads_others.py clips PLAN CACHE OUT --bundles DIR
  score   (box)  english_reads_others.py score PLAN OUT [--threads 6]
  report  (hub)  english_reads_others.py report PLAN OUT --lab LAB.html

The render step between plan and clips is render.py itself:
  render.py PLAN CACHE --bundles DIR --latents latents.bin --threads 6
english_reads_others.sh runs the lot.
"""
import argparse
import hashlib
import html
import json
import subprocess
import sys
import tarfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import metrics  # noqa: E402

TEXTS = HERE / "english_reads_others.json"
# English voices the app offers on English Pocket (plan.py's `offered`): 3 to 4 of its 10, spread across
# gender (Kathleen is its only woman) and temperature (Greggy is locked at 0.5).
EN_VOICES = ["alba", "kathleen", "ramone", "greggy"]
# One shipped voice per native engine (offered there today), for the baseline.
NATIVE_VOICE = {"de": "thorsten", "fr": "estelle", "es": "rita", "it": "paola", "nl": "nathalie",
                "pt": "cadu", "ja": "kurage"}
GAP_S = 0.3        # silence between a paragraph's sentences in its clip
OPUS_KBPS = 64     # the roster's lab rate (#252)
CHUNK_TOKENS = 50  # every bundle's max_token_per_chunk: a sentence over it would be split by the app


def model_text(sentence, engine_lang, replace):
    """What the app sends the tokenizer for this sentence on this engine (PocketLanguageText): the bundle's
    replace_characters; Japanese also drops spaces. No digits or symbols in these texts, so the number and
    symbol steps change nothing."""
    s = "".join(replace.get(c, c) for c in sentence)
    return s.replace(" ", "") if engine_lang == "ja" else s


def paragraphs(texts):
    """Every paragraph to make: (id, engine id, sentences, scoring targets, label)."""
    out = []
    for lang, t in texts.items():
        if lang == "ja":
            kana = t["kana"][0]
            romaji = t["romaji"]
            for variant, sents in romaji.items():
                out.append({"id": f"ja-{variant}", "lang": "ja", "engine": "en", "reading": f"romaji ({variant})",
                            "sentences": sents,
                            "targets": [{"asr": "kana", "lang": "ja", "metric": "kana-cer", "refs": kana},
                                        {"asr": "whisper", "lang": "en", "metric": "wer",
                                         "refs": [" ".join(v) for v in romaji.values()]}]})
        else:
            out.append({"id": lang, "lang": lang, "engine": "en", "reading": "as written", "sentences": t["sentences"],
                        "targets": [{"asr": "whisper", "lang": lang, "metric": "wer",
                                     "refs": [" ".join(t["sentences"])]}]})
        if t.get("native"):
            refs = t["kana"][0] if lang == "ja" else [" ".join(t["sentences"])]
            out.append({"id": f"{lang}-native", "lang": lang, "engine": t["native"], "reading": "native engine",
                        "sentences": t["sentences"],
                        "targets": [{"asr": "kana" if lang == "ja" else "whisper", "lang": lang,
                                     "metric": "kana-cer" if lang == "ja" else "wer", "refs": refs}]})
    return out


def clip_key(job_keys):
    return "c329-" + hashlib.sha256(json.dumps([job_keys, GAP_S]).encode()).hexdigest()[:20]


def bundle_spec(archive):
    with tarfile.open(archive) as tf:
        m = next(m for m in tf.getmembers() if m.name.endswith("/bundle.json") and m.name.count("/") == 1)
        return json.loads(tf.extractfile(m).read())


def build_plan(full, texts, specs):
    """The roster plan cut down to this test: render.py reads engines, voices, sentences and jobs from it."""
    engines = {e["id"]: e for e in full["engines"]}
    voices = {v["key"]: v for v in full["voices"]}
    sentences, jobs, paras = {}, [], []
    seen = set()
    for p in paragraphs(texts):
        e = engines[p["engine"]]
        replace = specs[e["id"]].get("replace_characters") or {}
        keys = [NATIVE_VOICE[p["engine"]]] if p["engine"] != "en" else EN_VOICES
        for vk in keys:
            v = voices[vk]
            if not v["offered"].get(e["id"]):
                raise SystemExit(f"{vk} isn't offered on {e['id']} by the app")
            ident = cache.voice_identity(v, full["encoder"]["sha256"])
            temp = v["temperature"]
            job_keys, models = [], []
            for i, s in enumerate(p["sentences"], 1):
                sid = f"{p['id']}.{i}"
                model = model_text(s, e["lang"], replace)
                models.append(model)
                if (e["lang"], sid) not in seen:
                    seen.add((e["lang"], sid))
                    sentences.setdefault(e["lang"], []).append({"id": sid, "source": s, "model": model})
                key = cache.render_key(ident, e["sha256"], model, full["seed"], temp)
                job_keys.append(key)
                if key not in {j["key"] for j in jobs}:
                    jobs.append({"key": key, "voice": vk, "engine": e["id"], "sentence": sid, "temperature": temp})
            paras.append({**p, "voice": vk, "voice_name": v["name"], "gender": v["gender"], "temperature": temp,
                          "engine_label": e["label"], "models": models, "jobs": job_keys, "clip": clip_key(job_keys)})
    used = {j["voice"] for j in jobs}
    return {**{k: full[k] for k in ("repo_commit", "library_commit", "temperature", "seed", "renderer", "encoder",
                                    "latents")},
            "_generated": "by scripts/voice-roster/english_reads_others.py plan (#329)",
            "engines": [e for e in full["engines"] if e["id"] in {p["engine"] for p in paras}],
            "voices": [v for v in full["voices"] if v["key"] in used],
            "sentences": sentences, "jobs": jobs, "paragraphs": paras,
            "labels": {k: t["label"] for k, t in texts.items()}}


def cmd_plan(a):
    full_path = Path(a.out).with_suffix(".full.json")
    subprocess.run([sys.executable, str(HERE / "plan.py"), "--out", str(full_path), "--library", a.library],
                   check=True, stdout=subprocess.DEVNULL)
    full = json.loads(full_path.read_text())
    texts = json.loads(TEXTS.read_text())["texts"]
    specs = {e["id"]: bundle_spec(Path(a.bundles) / e["file"]) for e in full["engines"]
             if e["id"] in {p["engine"] for p in paragraphs(texts)}}
    plan = build_plan(full, texts, specs)
    cache.write_atomic(a.out, json.dumps(plan, ensure_ascii=False, indent=1))
    full_path.unlink()
    print(f"{len(plan['paragraphs'])} paragraphs, {len(plan['jobs'])} sentence renders, "
          f"{sum(len(p['targets']) for p in plan['paragraphs'])} transcriptions -> {a.out}")


# -- box: paragraph clips ----------------------------------------------------------------------------

def cmd_clips(a):
    import numpy as np
    import sentencepiece as spm
    import soundfile as sf
    plan = json.loads(Path(a.plan).read_text())
    root, out = Path(a.cache), Path(a.out)
    (out / "audio").mkdir(parents=True, exist_ok=True)
    eng = {e["id"]: e for e in plan["engines"]}
    sps = {}
    info = {}
    for p in plan["paragraphs"]:
        e = eng[p["engine"]]
        if e["id"] not in sps:
            spec = json.loads((Path(a.bundles) / e["engine"] / "bundle.json").read_text())
            sps[e["id"]] = spm.SentencePieceProcessor(
                model_file=str(Path(a.bundles) / e["engine"] / spec.get("tokenizer_file", "tokenizer.model")))
        pcm, metas = [], []
        for k in p["jobs"]:
            x, sr = sf.read(str(root / "renders" / f"{k}.wav"), dtype="float32")
            if pcm:
                pcm.append(np.zeros(int(GAP_S * sr), np.float32))
            pcm.append(x)
            metas.append(json.loads((root / "renders" / f"{k}.json").read_text()))
        wav = out / "audio" / f"{p['clip']}.wav"
        sf.write(str(wav), np.concatenate(pcm), sr, subtype="PCM_16")
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(wav), "-c:a", "libopus", "-b:a", f"{OPUS_KBPS}k",
                        str(wav.with_suffix(".opus"))], check=True)
        tokens = [len(sps[e["id"]].Encode(m)) for m in p["models"]]
        info[p["clip"]] = {"seconds": round(sum(m["seconds"] for m in metas) + GAP_S * (len(metas) - 1), 2),
                           "tokens": tokens, "over_chunk": [t > CHUNK_TOKENS for t in tokens],
                           "no_eos": [not m["stopped_on_eos"] for m in metas],
                           "unk": [sps[e["id"]].unk_id() in sps[e["id"]].Encode(m) for m in p["models"]]}
    cache.write_atomic(out / "clips.json", json.dumps(info, indent=1))
    print(f"{len(info)} clips -> {out}/audio")


# -- box: transcripts --------------------------------------------------------------------------------

def cmd_score(a):
    import score
    plan = json.loads(Path(a.plan).read_text())
    out = Path(a.out)
    path = out / "transcripts.json"
    have = json.loads(path.read_text()) if path.is_file() else {}
    todo = {}
    for p in plan["paragraphs"]:
        for t in p["targets"]:
            k = f"{p['clip']}|{t['asr']}|{t['lang']}"
            if k not in have:
                todo.setdefault(t["asr"], []).append((k, p["clip"], t["lang"]))
    make = {"whisper": lambda: score.Whisper(a.threads), "kana": lambda: score.Kana(a.threads)}
    for asr, items in todo.items():
        m = make[asr]()
        for k, clip, lang in dict.fromkeys(items):
            have[k] = m(score.load16k(out / "audio" / f"{clip}.wav"), lang)
            print(asr, lang, clip, have[k], flush=True)
            cache.write_atomic(path, json.dumps(have, ensure_ascii=False, indent=1))
    print(f"{len(have)} transcripts -> {path}")


# -- hub: numbers, report, lab -----------------------------------------------------------------------

def error(target, hyp):
    """Best match over the target's references, normalised the same way for every clip."""
    if target["metric"] == "kana-cer":
        return min(metrics.kana_cer(r, hyp) for r in target["refs"])
    return min(metrics.wer(r, hyp, target["lang"]) for r in target["refs"])


def results(plan, transcripts, clips):
    rows = []
    for p in plan["paragraphs"]:
        scores = []
        for t in p["targets"]:
            hyp = transcripts.get(f"{p['clip']}|{t['asr']}|{t['lang']}")
            scores.append({"asr": t["asr"], "lang": t["lang"], "metric": t["metric"], "transcript": hyp,
                           "error": None if hyp is None else round(error(t, hyp), 3)})
        rows.append({k: p[k] for k in ("id", "lang", "engine", "engine_label", "reading", "voice", "voice_name",
                                       "gender", "temperature", "sentences", "models", "clip")}
                    | {"scores": scores, "clip_info": clips.get(p["clip"], {})})
    return rows


def pct(x):
    return "–" if x is None else f"{round(100 * x)}%"


def grid(rows, labels):
    """language -> {"en": {voice: row}, "native": row|None} in the texts' order."""
    out = {}
    for r in rows:
        g = out.setdefault(r["id"].removesuffix("-native") if r["engine"] != "en" else r["id"], {"en": {}, "native": None})
        if r["engine"] == "en":
            g["en"][r["voice"]] = r
        else:
            g["native"] = r
    # the native Japanese row belongs beside both romaji rows
    if "ja" in out:
        nat = out.pop("ja")["native"]
        for k in out:
            if k.startswith("ja-"):
                out[k]["native"] = nat
    return out


def row_label(gid, labels):
    if gid.startswith("ja-"):
        return f"Japanese, romaji ({'with macrons' if gid.endswith('hepburn') else 'ASCII, long vowels spelt out'})"
    return labels[gid]


def report_md(plan, rows):
    labels = plan["labels"]
    g = grid(rows, labels)
    voices = [f"{p['voice_name']} ({p['gender']}, {p['temperature']})" for p in
              {p["voice"]: p for p in plan["paragraphs"] if p["engine"] == "en"}.values()]
    lines = ["| Language | " + " | ".join(voices) + " | median | native baseline |",
             "|---|" + "---|" * (len(voices) + 2)]
    for gid, cell in g.items():
        errs = [r["scores"][0]["error"] for r in cell["en"].values()]
        med = sorted(e for e in errs if e is not None)
        med = med[len(med) // 2] if med else None
        nat = cell["native"]
        natv = f"{pct(nat['scores'][0]['error'])} ({nat['voice_name']})" if nat else "no engine"
        metric = cell["en"][EN_VOICES[0]]["scores"][0]["metric"].upper()
        lines.append(f"| {row_label(gid, labels)} ({metric}) | " + " | ".join(pct(e) for e in errs) +
                     f" | {pct(med)} | {natv} |")
    ja_en = [(gid, r) for gid, c in g.items() if gid.startswith("ja-") for r in c["en"].values()]
    if ja_en:
        lines += ["", "Romaji clips heard by Whisper told English (WER on the romaji):", "",
                  "| Romaji | " + " | ".join(voices) + " |", "|---|" + "---|" * len(voices)]
        for gid in dict.fromkeys(gid for gid, _ in ja_en):
            lines.append(f"| {row_label(gid, labels)} | " + " | ".join(
                pct(r["scores"][1]["error"]) for r in g[gid]["en"].values()) + " |")
    return "\n".join(lines)


def cmd_report(a):
    plan = json.loads(Path(a.plan).read_text())
    out = Path(a.out)
    transcripts = json.loads((out / "transcripts.json").read_text())
    clips = json.loads((out / "clips.json").read_text())
    rows = results(plan, transcripts, clips)
    cache.write_atomic(out / "results.json", json.dumps(rows, ensure_ascii=False, indent=1))
    md = report_md(plan, rows)
    cache.write_atomic(out / "table.md", md)
    print(md)
    if a.lab:
        summary = Path(a.summary).read_text() if a.summary else ""
        cache.write_atomic(a.lab, lab_html(plan, rows, summary, Path(a.lab).stem))


def lab_html(plan, rows, summary_html, slug):
    labels = plan["labels"]
    g = grid(rows, labels)
    esc = html.escape
    audio = f"{slug}/"

    def cell(r):
        s = r["scores"][0]
        extra = ""
        if len(r["scores"]) > 1:
            e = r["scores"][1]
            extra = (f"<details><summary>Whisper told English: {pct(e['error'])} WER</summary>"
                     f"<p class=tr>{esc(e['transcript'] or '')}</p></details>")
        flags = []
        ci = r.get("clip_info", {})
        if any(ci.get("no_eos", [])):
            flags.append("a sentence ran to its frame budget (no end of speech)")
        if any(ci.get("over_chunk", [])):
            flags.append("a sentence is over the 50-token chunk limit")
        flag = f"<p class=flag>{esc('; '.join(flags))}</p>" if flags else ""
        return (f"<td><audio controls preload=none src=\"{audio}{r['clip']}.opus\"></audio>"
                f"<div class=err>{pct(s['error'])} <span>{'CER' if s['metric'] == 'kana-cer' else 'WER'}</span></div>"
                f"<details><summary>What Whisper heard</summary><p class=tr>{esc(s['transcript'] or '')}</p></details>"
                f"{extra}{flag}</td>")

    voices = [p for p in {p["voice"]: p for p in plan["paragraphs"] if p["engine"] == "en"}.values()]
    sections = []
    for gid, c in g.items():
        en = c["en"]
        first = en[EN_VOICES[0]]
        text = " ".join(first["sentences"])
        orig = ""
        if gid.startswith("ja-") and c["native"]:
            orig = f"<p class=orig>Original: {esc(' '.join(c['native']['sentences']))}</p>"
        head = "".join(f"<th>{esc(v['voice_name'])} <span>({esc(v['gender'])}, {v['temperature']})</span></th>"
                       for v in voices)
        nat = c["native"]
        nath = (f"<th>Native: {esc(nat['voice_name'])} <span>({esc(nat['engine_label'])}, {nat['temperature']})</span></th>"
                if nat else "<th>Native</th>")
        natc = cell(nat) if nat else "<td><p class=none>No Pocket engine for this language</p></td>"
        sections.append(
            f"<section id=\"{esc(gid)}\"><h2>{esc(row_label(gid, labels))}</h2>"
            f"<p class=text>{esc(text)}</p>{orig}"
            f"<table class=cards><tr>{head}{nath}</tr><tr>{''.join(cell(en[v['voice']]) for v in voices)}{natc}</tr></table>"
            f"<div class=note><label for=\"n-{esc(gid)}\">Your note</label>"
            f"<textarea id=\"n-{esc(gid)}\" data-k=\"{esc(gid)}\" rows=2></textarea></div></section>")
    return LAB_TEMPLATE.replace("%SUMMARY%", summary_html).replace("%SECTIONS%", "\n".join(sections))


LAB_TEMPLATE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Marmalade TTS — English voices reading other languages (#329)</title>
<link rel="stylesheet" href="/_assets/lab.css">
<script src="/_assets/lab-toc.js" defer></script>
<style>
.summary{background:var(--panel);border:1px solid var(--line);border-radius:12px;padding:12px 16px;max-width:900px}
section{margin:28px 0}
.text{font-size:17px;max-width:900px}.orig{color:var(--dim);font-size:15px}
table.cards{border-collapse:collapse;width:100%;max-width:1200px}
table.cards th,table.cards td{border:1px solid var(--line);padding:8px;vertical-align:top;text-align:left}
table.cards th span{font-weight:400;color:var(--dim);font-size:14px}
audio{width:100%;min-width:200px;max-width:320px}
.err{font-size:20px;font-weight:600;margin:4px 0}.err span{font-size:14px;font-weight:400;color:var(--dim)}
details summary{min-height:44px;display:flex;align-items:center;cursor:pointer;font-size:15px}
.tr{font-size:15px;color:var(--dim);margin:2px 0 8px}
.flag{font-size:14px;color:#b45309}.none{color:var(--dim)}
.note{max-width:900px;margin-top:10px}.note label{display:block;font-size:14px;color:var(--dim)}
.note textarea{width:100%;box-sizing:border-box;font:inherit;font-size:16px;padding:8px;border-radius:8px;border:1px solid var(--line);background:var(--panel2);color:var(--ink)}
#savestate{font-size:14px;color:var(--dim)}
</style></head><body>
<h1>English voices reading other languages (#329)</h1>
<p>The app's English Pocket engine (v35) reads one everyday paragraph per language as written; Japanese
as hand-written romaji. Whisper large-v3 is told the target language and transcribes each clip:
<b>WER</b> is the share of words it got wrong (lower is better; 0% = every word right). Japanese is
heard by Kana Whisper and scored on its reading (<b>CER</b>, share of kana wrong). The native column is
the same paragraph on that language's own Pocket engine. Each voice at the temperature the app plays it
at, seed 1. Tap a clip to play; "What Whisper heard" shows the transcript. <span id=savestate></span></p>
<div class=summary>%SUMMARY%</div>
%SECTIONS%
<script>
const KEY = "english-reads-others";
const state = {notes: {}};
const status = document.getElementById("savestate");
let timer = null;
function save() {
  localStorage.setItem(KEY, JSON.stringify(state));
  clearTimeout(timer);
  timer = setTimeout(async () => {
    try {
      const r = await fetch("/_state/" + KEY + ".json", {method: "POST", headers: {"Content-Type": "application/json"},
        body: JSON.stringify(Object.assign({saved: new Date().toISOString()}, state))});
      status.textContent = r.ok ? "Notes saved to the hub " + new Date().toLocaleTimeString() : "Notes on this phone only (save failed)";
    } catch (e) { status.textContent = "Notes on this phone only (offline)"; }
  }, 500);
}
document.querySelectorAll("textarea[data-k]").forEach(t =>
  t.addEventListener("input", () => { state.notes[t.dataset.k] = t.value; save(); }));
(async () => {
  try {
    const r = await fetch("/_state/" + KEY + ".json", {cache: "no-store"});
    if (r.ok) { Object.assign(state, await r.json()); status.textContent = "Notes loaded from the hub"; }
    else { const l = localStorage.getItem(KEY); if (l) Object.assign(state, JSON.parse(l)); }
  } catch (e) { const l = localStorage.getItem(KEY); if (l) Object.assign(state, JSON.parse(l)); }
  state.notes = state.notes || {};
  document.querySelectorAll("textarea[data-k]").forEach(t => t.value = state.notes[t.dataset.k] || "");
})();
// one clip at a time
document.addEventListener("play", e => document.querySelectorAll("audio").forEach(a => { if (a !== e.target) a.pause(); }), true);
</script>
</body></html>
"""


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("plan")
    p.add_argument("--out", required=True)
    p.add_argument("--bundles", default=str(Path.home() / "labs/tts-rc-mirror/v35"), help="the download archives")
    p.add_argument("--library", default=str(Path.home() / "coding/data-curator/library"))
    p = sub.add_parser("clips")
    p.add_argument("plan"), p.add_argument("cache"), p.add_argument("out")
    p.add_argument("--bundles", required=True, help="the downloads unpacked, as render.py takes them")
    p = sub.add_parser("score")
    p.add_argument("plan"), p.add_argument("out")
    p.add_argument("--threads", type=int, default=6)
    p = sub.add_parser("report")
    p.add_argument("plan"), p.add_argument("out")
    p.add_argument("--lab")
    p.add_argument("--summary", help="an HTML fragment for the lab's summary box")
    a = ap.parse_args()
    {"plan": cmd_plan, "clips": cmd_clips, "score": cmd_score, "report": cmd_report}[a.cmd](a)


if __name__ == "__main__":
    main()
