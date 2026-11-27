#!/usr/bin/env python3
"""Same-words clones for the native voices lab (#231): plan, hub side (light).

For every voice on the native voices lab (#234: the app's voices, the judged Kyutai donors, Max's
character takes, and data-curator's voice-search candidates) the clone reads the same words as an original recording of that speaker, so the
two can be compared side by side:
  - held out: the clone is made from the voice's reference clip (the app's latent, or the clip
    through the v34 encoder) and reads the words of a DIFFERENT recording of the same speaker
    (data-curator's library/heldout.tsv: path, dataset transcript, utterance id, sha256);
  - same clip: only one recording exists (Kyutai donors, character takes): it is transcribed and
    the clone reads its words; labelled "same clip as the reference";
  - skipped: unintelligible originals, voices with no recording on record; the reason is recorded.
One clone per voice on the Pocket engine of the language its original's words are in (English
Pocket for languages without one, labelled), temperature 0.3 (the app default), seed 1; the Spanish- and
Portuguese-native voices also at 0.5, 0.7 and 1.0. A donor with a recut candidate clip gets a second
clone made from the recut. A voice with extra held-out takes ("<key>~pair2", ... rows, #251) gets one
more pair per take: that recording, and a clone from the usual reference reading its words.
A voice can also get other clones reading the card's words (#252): from alternative reference clips
(data-curator's library/ref-candidates.tsv, "<key>~refN" rows), pushed from the average voice (PUSH_VOICES), or
from the reference at a fixed loudness by plain gain (LEVEL_VOICES, LEVEL_LUFS, "<key>~alba").
No scores (Max, 2026-11-18: his ears judge): transcripts and audio only.

The plan lists the voices; same_words_remote.py (heavy-work box) transcribes, renders and exports
them, cached in the roster's shared cache. same_words.sh runs both halves.

usage: same_words.py --out same-words-plan.json --remote-inputs DIR
       [--lab ~/coding/marmalade-tts-android/docs/design] [--library ~/coding/data-curator/library]
       [--heldout library/heldout.tsv] [--candidates research/voice-search-candidates-2026-11.tsv]
       [--overrides LAB/native-voices-lab/same-words-overrides.json] [--refs library/ref-candidates.tsv] [--voices k1,k2]
--remote-inputs: where same_words.sh copies the character takes on the heavy-work box.
overrides (gitignored, next to the lab data): {"<voice key>": {"text": ..., "text_source": ...,
} | {"skip": "<reason>"} | {"same_clip": "<why the held-out one is not used>"}
| {"recut": {"path": <clip on the box>, "sha256": ..., "note": ...}}
| {"excerpt": {"end": <s>, "cut": [<s>, <s>], "text": <its words>, "note": ...}}}
An extra pair (#251) takes its own key: {"<voice>~pair2": {"text": ...} | {"skip": ...}}.
"""
import argparse
import copy
import csv
import hashlib
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import plan as P  # noqa: E402

LAB = Path.home() / "coding/marmalade-tts-android/docs/design"
LIBRARY = Path.home() / "coding/data-curator/library"
# The lab's own grouping (native-voices-lab.html): an English voice with one of these accents
# counts as that language's speaker; the clip-to-cut voices are off the page.
ACCENT_LANG = {"DE": "de", "AT": "de", "FR": "fr", "ES": "es", "IT": "it", "NL": "nl", "BR": "pt",
               "PT": "pt", "JP": "ja"}
OFF_PAGE = {"rasa_female", "rasa_male"}
# Temperature sweep (#231 scope additions, Max 2026-11-18): Spanish and Portuguese clones don't
# sound like their speakers (the roster's lowest native margins), so every voice the lab groups as
# a native of these gets a clone at each temperature; 0.3 (the app default) stays the main "clone".
SWEEP = (0.3, 0.5, 0.7, 1.0)
SWEEP_LANGS = {"es": "spanish", "pt": "portuguese"}
# Single voices Max asked to hear at each temperature (2026-11-19: Kurage he's unsure of; Ramone gets close).
# Kept here so a rerun's export keeps their clips (lab-only additions were wiped by an export once).
# A character take asks for the sweep in the lab's characters.json ("sweep": "max-asked"): its keys stay in-house.
SWEEP_VOICES = {"kurage": "max-asked"}  # ramone left the lab (Max, 2026-11-21)
# 1.4.0 shortlist (Max, 2026-11-21): every candidate at each temperature, so he can pick the level closest to
# its speaker (#232 locks each shipped voice to that level). The shortlist lab's build writes the keys.
SHORTLIST_SWEEP = "shortlist-lab/sweep.json"
# Other-reference rows Max asked to hear at each temperature (2026-11-22, Kathleen: "her clones at 0.3, 0.5, 0.7 and
# 1.0 on her best refs"; the head picked refs 4, 6 and 9: highest pitch and least low boom, brightest, least creak).
REF_SWEEP = {"kathleen~ref4", "kathleen~ref6", "kathleen~ref9"}
# Lab-side extra reference rows (heldout.tsv columns plus "label"): variants the head makes of data-curator's clips,
# e.g. Kathleen's EQ'd references (Max, 2026-11-22). Kept in the lab dir so every export keeps them.
REF_VARIANTS = "native-voices-lab/ref-variants.tsv"
# Candidate rows not rendered (head, #231 2026-11-18): already on the lab, or can't ship.
CANDIDATE_EXCLUDE = {
    "kerstin": "already on the lab", "thorsten": "already on the lab", "paola": "already on the lab",
    "pavoque": "non-commercial licence", "semaine_poppy": "CC BY-NC-SA", "semaine_prudence": "CC BY-NC-SA",
    "arctic_axb": "no stated licence for the recordings",
    # Max, 2026-11-22: base training only, never a shipped or replicated voice (Simon King: the speaker's rights went
    # to the University of Edinburgh and don't pass to third parties; data-curator 6371fde).
    "cstr_alba": "blocked: base training only",
}
# arctic_eey/ljm/lnh have no stated licence either, but Max asked to hear them (2026-11-19, listening only;
# the lab shows them held): they are rendered, not excluded.
LANG_NAME = {"bg": "Bulgarian", "da": "Danish", "el": "Greek", "ga": "Irish", "gl": "Galician",
             "hu": "Hungarian", "lt": "Lithuanian", "ml": "Malayalam", "ne": "Nepali", "pl": "Polish",
             "ro": "Romanian", "ru": "Russian", "sk": "Slovak", "sl": "Slovenian", "uk": "Ukrainian",
             **P.LANG_LABEL}


def app_native(v):
    """The language group the lab puts an app voice in."""
    if v.get("language") == "en" and ACCENT_LANG.get(v.get("region")):
        return ACCENT_LANG[v["region"]]
    return v.get("language")


def engine_for(lang, engines):
    """(engine, has its own model?) for the language of the words the clone reads: that language's
    Pocket engine, else English Pocket. Not the lab group's: a German-accented voice whose original
    is English reads English on English Pocket (head, #231 review)."""
    if lang in engines:
        return engines[lang], True
    return engines["en"], False


def engine_note(engine, lang, has_model):
    if has_model:
        return engine["label"]
    return f"{engine['label']} (no {LANG_NAME.get(lang, lang)} model)"


def read_heldout(path):
    """data-curator's library/heldout.tsv -> {key: row}; a row with a skip note is kept as a skip."""
    p = Path(path)
    if not p.is_file():
        return {}
    out = {}
    with p.open(newline="") as f:
        for row in csv.DictReader((line for line in f if not line.startswith("#")), delimiter="\t"):
            row = {k.strip(): (v or "").strip() for k, v in row.items() if k}
            if row.get("key"):
                out[row["key"]] = row
    return out


def row_path(row):
    """A held-out row's file: its "path", or data-curator's "<host>_path" (named after the machine it's on)."""
    return row.get("path") or next((v for k, v in row.items() if k.endswith("_path") and v), None)


def heldout_original(row):
    """A held-out row -> the plan's original, or None if data-curator marked it skip / gave no file."""
    path = row_path(row)
    if not path or path.lower().startswith("skip") or (row.get("skip") or "").strip():
        return None
    return {"path": path, "sha256": row.get("sha256") or None, "held_out": True,
            "utterance": row.get("utterance_id") or row.get("utterance") or None,
            "text": row.get("transcript") or None,
            "text_source": row.get("transcript_source") or ("dataset transcript" if row.get("transcript") else None)}


def heldout_skip_note(row):
    return (row.get("skip") or "").strip() or ((row.get("path") or "") if (row.get("path") or "").lower().startswith("skip") else "")


def same_clip_original(clip, source):
    return {"path": clip["path"], "sha256": clip["sha256"], "held_out": False, "utterance": None,
            "text": None, "text_source": None, "source": source}


def sweep_sets(native, key=None):
    """Which temperature-sweep sets a voice is in: Spanish/Portuguese natives, plus SWEEP_VOICES."""
    return ([SWEEP_LANGS[native]] if native in SWEEP_LANGS else []) + ([SWEEP_VOICES[key]] if key in SWEEP_VOICES else [])


def shortlist_sweep(entries, keys, name="shortlist"):
    """Puts entries with exactly these keys in the sweep set name (the shortlist's voices; REF_SWEEP's ref rows)."""
    for e in entries:
        if e["key"] in keys and name not in e["sets"]:
            e["sets"].append(name)
            e["temperatures"] = list(SWEEP)
    return entries


def entry(key, group, name, lang, native, voice, engines, original, skipped=None, sets=()):
    eng, has_model = engine_for(lang, engines)
    return {"key": key, "group": group, "name": name, "lang": lang, "native": native,
            "sets": list(sets), "temperatures": list(SWEEP) if sets else [P.TEMPERATURE],
            "engine": eng["id"], "engine_label": engine_note(eng, lang, has_model), "engine_native": has_model,
            "voice": voice, "original": original, "skipped": skipped}


def apply_overrides(e, ov):
    """Hand corrections: a transcript, a skip, or dropping a held-out take."""
    if not ov:
        return e
    if ov.get("skip"):
        e["skipped"] = ov["skip"]
    if ov.get("same_clip") and e["original"] and e["original"]["held_out"]:
        ref = e["voice"]["clip"]
        e["original"] = same_clip_original(ref, e["original"].get("source", "reference clip"))
        e["original"]["same_clip_reason"] = ov["same_clip"]
    if e["original"] and ov.get("text"):
        e["original"]["text"] = ov["text"]
        e["original"]["text_source"] = ov.get("text_source", "hand-corrected transcript")
    if e["original"] and ov.get("excerpt"):
        x = ov["excerpt"]
        e["original"]["excerpt"] = {"end": x["end"], "cut": x.get("cut"), "note": x.get("note")}
        e["original"]["text"] = x["text"]
        e["original"]["text_source"] = x.get("text_source", "the excerpt's words, from the clip's transcript")
    return e


# -- display excerpt (#250) ---------------------------------------------------------------------------
# A card whose original is a read list (every sentence read on its own, a pause at each boundary: the ARU
# and ARCTIC joins) is hard to compare by ear. Its card can show an excerpt of the original instead: the
# clip up to "end" seconds with the stretch "cut" (inside the pause between two sentences) taken out, and
# the clone reads the excerpt's words. The voice is still cloned from the whole clip (what would ship).

def excerpt_spans(x):
    """The (start, end) seconds of the original the excerpt keeps, in order."""
    if not x.get("cut"):
        return [(0.0, x["end"])]
    a, b = x["cut"]
    if not 0 < a < b < x["end"]:
        raise ValueError(f"excerpt cut {x['cut']} must lie inside (0, {x['end']})")
    return [(0.0, a), (b, x["end"])]


def excerpt_key(okey, x):
    """The excerpt's audio cache name: the original's, plus a hash of the cut."""
    if not x:
        return okey
    spec = json.dumps({"end": x["end"], "cut": x.get("cut")}, sort_keys=True)
    return f"{okey}-x{hashlib.sha256(spec.encode()).hexdigest()[:10]}"


def app_entries(voices, engines, heldout, overrides):
    out = []
    for v in voices:
        if v["key"] in OFF_PAGE:
            continue
        native = app_native(v)
        voice = {"key": v["key"], "latent": v["latent"], "clip": v["clip"]}
        skipped, original = None, None
        row = heldout.get(v["key"])
        if row and heldout_original(row):
            original = heldout_original(row)
            original["source"] = "another recording of the speaker" + (f" ({row['utterance_id']})" if row.get("utterance_id") else "")
        elif v["clip"]:
            src = "reference clip" + (f"; no held-out take: {heldout_skip_note(row)}" if row and heldout_skip_note(row) else "")
            original = same_clip_original(v["clip"], src)
        if not v["renderable"]:
            skipped = v.get("not_rendered", "no latent and no clip")
        elif not original:
            skipped = "no recording on record to compare against"
        e = entry(v["key"], "app", v["name"], v.get("language"), native, voice, engines, original, skipped,
                  sweep_sets(native, v["key"]))
        out.append(apply_overrides(e, overrides.get(v["key"])))
    return out


def donor_entries(donors, library, engines, heldout, overrides):
    out = []
    for d in donors:
        p = Path(library) / "voices" / f"{d['key']}.json"
        m = json.loads(p.read_text()) if p.is_file() else {}
        if P.licence_out(m):   # its licence can't ship (#254), so not a lab card
            continue
        clip = {"path": m["clip_path"], "sha256": m["sha256"]} if m.get("clip_path") and m.get("sha256") else None
        voice = {"key": d["key"], "latent": None, "clip": clip}
        row = heldout.get(d["key"])
        if row and heldout_original(row):
            original = heldout_original(row)
            original["source"] = "another recording of the donor"
        elif clip:
            original = same_clip_original(clip, "reference clip (Kyutai voice donation, one file per donor)")
        else:
            original = None
        e = entry(d["key"], "donor", d.get("name") or d["key"], m.get("language", "en"), d["native"], voice,
                  engines, original, None if clip else "no clip on record (no data-curator manifest)",
                  sweep_sets(d["native"]))
        e["manifest_transcript"] = m.get("transcript")
        out.append(apply_overrides(e, overrides.get(d["key"])))
    return out


def character_entries(chars, lab, remote_inputs, engines, overrides):
    """The in-house character takes: one take each, copied to the box by same_words.sh (in-house only)."""
    out = []
    for c in chars:
        src = Path(lab) / c["audio"]["original"]
        sha = hashlib.sha256(src.read_bytes()).hexdigest()
        clip = {"path": f"{remote_inputs.rstrip('/')}/{c['key']}.wav", "sha256": sha, "hub_path": str(src)}
        voice = {"key": c["key"], "latent": None, "clip": clip}
        original = same_clip_original(clip, "an in-house character take (the clone's reference)")
        e = entry(c["key"], "character", c["name"], c["native"], c["native"], voice, engines, original,
                  sets=sweep_sets(None, c["key"]) + ([c["sweep"]] if c.get("sweep") else []))
        out.append(apply_overrides(e, overrides.get(c["key"])))
    return out


def candidate_entries(paths, library, engines, heldout, overrides, on_lab):
    """data-curator's voice-search candidates (TSV: key, language, gender, consent, status, clip_path,
    record, why): every row not excluded, not under a licence that can't ship (#254, licences.py) and not
    already on the lab, at 0.3, clip through the encoder."""
    out, seen = [], set(on_lab)
    for path in paths:
        p = Path(path)
        if not p.is_file():
            continue
        with p.open(newline="") as f:
            rows = list(csv.DictReader(f, delimiter="\t"))
        for row in rows:
            key = (row.get("key") or "").strip()
            if not key or key in seen or key in CANDIDATE_EXCLUDE:
                continue
            seen.add(key)
            mp = Path(library) / "voices" / f"{key}.json"
            m = json.loads(mp.read_text()) if mp.is_file() else {}
            if P.licence_out(m):
                continue
            path_ = m.get("clip_path") or row.get("clip_path")
            clip = {"path": path_, "sha256": m["sha256"]} if path_ and m.get("sha256") else None
            lang = (row.get("language") or m.get("language") or "en").split("-")[0]
            hrow = heldout.get(key)
            if hrow and heldout_original(hrow):
                original = heldout_original(hrow)
                original["source"] = "another recording of the speaker"
            else:
                original = same_clip_original(clip, "reference clip") if clip else None
            why = (f"no clip on record ({row.get('consent')} voice: {row.get('record')})" if row.get("consent") == "designed"
                   else "no clip with a sha256 on record")
            e = entry(key, "candidate", m.get("display_name_proposed") or key, lang, lang,
                      {"key": key, "latent": None, "clip": clip}, engines, original, None if clip else why)
            e.update(candidate=True, language=m.get("accent") or row.get("language"),
                     gender=row.get("gender") or m.get("gender"), record=row.get("record"))
            out.append(apply_overrides(e, overrides.get(key)))
    return out


def recut_entries(entries, overrides):
    """A recut candidate clip for a lab voice (overrides "recut"): a second same-clip clone made from
    the recut, keyed "<voice>~recut"; the export folds it into the voice's row as "recut"."""
    out = []
    for e in entries:
        r = (overrides.get(e["key"]) or {}).get("recut")
        if not r or e["skipped"]:
            continue
        clip = {"path": r["path"], "sha256": r["sha256"]}
        x = entry(f"{e['key']}~recut", e["group"], e["name"], e["lang"], e["native"],
                  {"key": e["key"], "latent": None, "clip": clip}, {e["engine"]: {"id": e["engine"], "label": e["engine_label"]}},
                  same_clip_original(clip, "recut candidate clip (the recut clone's reference)"))
        if r.get("text"):
            x["original"].update(text=r["text"], text_source=r.get("text_source", "hand-corrected transcript"))
        x.update(engine_label=e["engine_label"], engine_native=e["engine_native"], recut_of=e["key"],
                 recut_note=r.get("note"))
        out.append(x)
    return out


def pair_number(row_key, voice_key):
    """N for a held-out row keyed "<voice>~pairN" (#251), else None."""
    head, sep, n = row_key.partition("~pair")
    return int(n) if sep and head == voice_key and n.isdigit() else None


def pair_entries(entries, heldout, overrides):
    """Extra same-words pairs (#251): data-curator's held-out rows keyed "<voice>~pair2", "~pair3", ... (a
    bare-key row stays the card's main pair). Each is another recording of the speaker; its clone is made
    from the voice's usual reference (the voice never changes) and reads that recording's words. Keyed like
    the row; overrides use the same key; the export folds them into the voice's row as "pairs"."""
    out = []
    for e in entries:
        if e["skipped"] or e.get("recut_of"):
            continue
        rows = sorted((n, k) for k in heldout if (n := pair_number(k, e["key"])) is not None)
        for n, k in rows:
            o = heldout_original(heldout[k])
            if not o:
                continue
            o["source"] = "another recording of the speaker"
            x = entry(k, e["group"], e["name"], e["lang"], e["native"], e["voice"],
                      {e["engine"]: {"id": e["engine"], "label": e["engine_label"]}}, o)
            x.update(engine_label=e["engine_label"], engine_native=e["engine_native"], pair_of=e["key"], pair=n)
            out.append(apply_overrides(x, overrides.get(k)))
    return out


# -- other clones of a card's voice (#252) --------------------------------------------------------------
# For a voice whose clone isn't great, the card also shows clones made other ways, each reading the card's own
# words, compared with the card's own original: from an alternative reference clip (data-curator's
# library/ref-candidates.tsv, rows keyed "<voice>~ref2".."~ref4", the clip through the v34 encoder; it would
# become the voice's reference if Max picks it), or from the usual latent pushed away from the average voice
# (#242, PUSH_VOICES). Plan keys "<voice>~refN" / "<voice>~push", with "alt_of"; the export folds them into the
# voice's row as "alts". In-house listening only: nothing here changes what ships.

# #242's push-from-the-mean, x' = x + (alpha - 1)(mu_v - mu), at the alpha #242 found best for the voice
# (Max, 2026-11-20: it helped Kerstin; ECAPA .59 -> .68 at x1.5, her best of 1.25/1.5/2).
PUSH_VOICES = {"kerstin": 1.5, "thorsten": 1.5}  # thorsten: Max 2026-11-21, "a barrage of clips trying different things"


# Does a reference's input level change how good its clone is? (Max, 2026-11-20.) These voices also get a clone
# from their reference changed by plain gain only (no normalising, compressing or limiting) to the integrated
# LEVEL_LUFS. Where that gain would clip, the clone takes the most gain that doesn't, and the row says how far short
# it is. The base is the card's cleaned #249 clip where it has one (its "cleaned: ..." recut), else its reference.
# LEVEL_LUFS is the integrated loudness measured on CSTR Alba's raw reference (one of the best clones), 2026-11-20.
# Her recording is no longer used at all (blocked, Max 2026-11-22: base training only); only this number stays, and
# the rows keep their "~alba" keys so the lab's files and Max's notes still line up.
LEVEL_LUFS = -19.54
LEVEL_NAME = "a strong reference (-19.54 LUFS)"
LEVEL_VOICES = ("wef_06136", "arctic_eey", "sof_05679", "kerstin", "thorsten")


def ref_number(row_key, voice_key):
    """N for a ref-candidates row keyed "<voice>~refN" (#252), else None."""
    head, sep, n = row_key.partition("~ref")
    return int(n) if sep and head == voice_key and n.isdigit() else None


def latent_index(kt_text):
    """PocketVoiceLatentsData.kt -> [[offset, frames], ...] of every shipped voice: the average voice's votes."""
    return sorted([int(o), int(f)] for o, f in re.findall(r'"[^"]+" to PocketVoiceLatent\((\d+), (\d+)\)', kt_text))


def alt_base(e):
    return not (e["skipped"] or e.get("recut_of") or e.get("pair_of") or e.get("alt_of"))


def alt_entry(e, key, voice, alt):
    """A clone of e's voice made another way (voice), reading e's words, against e's original."""
    x = entry(key, e["group"], e["name"], e["lang"], e["native"], voice,
              {e["engine"]: {"id": e["engine"], "label": e["engine_label"]}}, copy.deepcopy(e["original"]))
    x.update(engine_label=e["engine_label"], engine_native=e["engine_native"], alt_of=e["key"], alt=alt)
    return x


# Pairs past the first three are read only by the references named here (and by the voice's usual reference,
# as every pair is): a voice with many candidates would otherwise clone each new sentence once per candidate.
# Max, 2026-11-23: Kathleen's ref8 (his pick) on more of her real sentences, to check it holds.
LATE_PAIRS_ONLY = {"kathleen": {"kathleen~ref8"},
                   # Max, 2026-11-23: Thorsten's 2020-only reference options (#163) on 5 FT-Mini readings (pair4-8)
                   "thorsten": {"thorsten~ref3", "thorsten~ref10", "thorsten~ref11", "thorsten~ref12"}}


def ref_entries(entries, refs):
    """Clones from data-curator's alternative reference clips (rows "<voice>~refN"); a skip row is left out.
    Each also reads the words of the voice's extra pairs (#251), keyed "<voice>~refN~pairM", so Max can judge a
    reference over several sentences (Max, 2026-11-23: one take per voice is too noisy to pick by ear)."""
    out = []
    pairs = {}
    for p in entries:
        if p.get("pair_of") and not p["skipped"]:
            pairs.setdefault(p["pair_of"], []).append(p)
    for e in filter(alt_base, entries):
        for n, k in sorted((n, k) for k in refs if (n := ref_number(k, e["key"])) is not None):
            r = refs[k]
            path = row_path(r)
            if not path or path.lower().startswith("skip") or not r.get("sha256") or (r.get("skip") or "").strip():
                continue
            clip = {"path": path, "sha256": r["sha256"]}
            alt = {"kind": "ref", "n": n, **({"label": r["label"]} if r.get("label") else {}),
                   "clip": {**clip, "utterance": r.get("utterance_id") or None,
                                                   "text": r.get("transcript") or None,
                                                   "duration_s": float(r["duration_s"]) if r.get("duration_s") else None}}
            voice = {"key": e["voice"]["key"], "latent": None, "clip": clip}
            out.append(alt_entry(e, k, voice, alt))
            for p in pairs.get(e["key"], []):
                if p["pair"] > 3 and e["key"] in LATE_PAIRS_ONLY and k not in LATE_PAIRS_ONLY[e["key"]]:
                    continue
                x = alt_entry(p, f"{k}~pair{p['pair']}", copy.deepcopy(voice), {**copy.deepcopy(alt), "pair": p["pair"]})
                x["alt_of"] = e["key"]
                out.append(x)
    return out


def push_entries(entries, index, latents_sha):
    """PUSH_VOICES' clones from the usual latent pushed from the average voice (mu: the mean of the shipped
    voices' mean latents in latents.bin, one vote each, as #242)."""
    out = []
    for e in filter(alt_base, entries):
        alpha = PUSH_VOICES.get(e["key"])
        if alpha is None or not e["voice"].get("latent"):
            continue
        push = {"alpha": alpha, "latents_sha256": latents_sha, "index": index}
        out.append(alt_entry(e, f"{e['key']}~push", {**e["voice"], "push": push}, {"kind": "push", "alpha": alpha}))
    return out


def level_entries(entries):
    """LEVEL_VOICES' clones from their reference (or cleaned clip) at LEVEL_LUFS, keyed "<voice>~alba". A cleaned
    base reads the cleaned clip's words against that clip, so the gain is the only change from its row."""
    by = {e["key"]: e for e in entries}
    out = []
    for k in LEVEL_VOICES:
        e = by.get(k)
        if not e or not alt_base(e):
            continue
        r = by.get(f"{k}~recut")
        cleaned = bool(r and (r.get("recut_note") or "").startswith("cleaned"))
        src = r if cleaned else e
        voice = {"key": e["voice"]["key"], "latent": None, "clip": src["voice"]["clip"],
                 "level": {"lufs": LEVEL_LUFS}}
        x = alt_entry(e, f"{k}~alba", voice, {"kind": "level", "to": "lufs", "to_name": LEVEL_NAME,
                                              "base": "cleaned clip" if cleaned else "reference clip"})
        x["original"] = copy.deepcopy(src["original"])
        out.append(x)
    return out


# -- what the clone reads (used by same_words_remote.py; pure) ----------------------------------------

NO_WHISPER = {"ga"}                 # Whisper large-v3 has no Irish
# faster-whisper's own "failed" bar (log_prob_threshold). Its no-speech test needs a high no-speech
# probability AND a log-prob under this, so a confident transcript is never thrown out for no-speech
# alone (#231: manahen's clear Spanish scored 0.65 no-speech at -0.22).
UNINTELLIGIBLE_LOGPROB = -1.0


def asr_models(lang):
    """ASR for a recording's words (the roster's choices): Whisper large-v3 (Japanese too: the clone
    reads kanji), Nemotron for Hindi. [] = none."""
    if lang == "hi":
        return ["nemotron"]
    return [] if lang in NO_WHISPER else ["whisper"]


def resolve_text(e, asr):
    """(text, text_source, skip) for one plan entry, given the original's ASR results
    {model: {"text", "avg_logprob"?, "no_speech_prob"?}}. text None = not transcribed yet."""
    o = e["original"]
    if e["skipped"] or not o:
        return None, None, e["skipped"]
    text, source = o.get("text"), o.get("text_source")
    if not text:
        models = asr_models(e["lang"])
        if not models:
            return None, None, f"no transcript and no ASR for {LANG_NAME.get(e['lang'], e['lang'])}"
        first = asr.get(models[0])
        if first is None:
            return None, None, None
        text = (first.get("text") or "").strip()
        lp, ns = first.get("avg_logprob"), first.get("no_speech_prob")
        if not text or (lp is not None and lp < UNINTELLIGIBLE_LOGPROB):
            return None, None, (f"unintelligible: Whisper large-v3 heard {text[:60]!r} "
                                      f"(mean log-prob {lp}, no-speech {ns})")
        source = {"whisper": "Whisper large-v3 (ASR)", "nemotron": "Nemotron 3.5 ASR (ASR)"}[models[0]]
    return text, source, None


def model_text(text, engine):
    """The text as the engine's bundle sees it after chunking (sentences.json's rules): Japanese
    、。 -> , . (replace_characters); Hindi keeps Devanagari alone (punctuation goes)."""
    t = " ".join(text.split())
    if engine == "ja":
        return t.replace("、", ",").replace("。", ".")
    if engine == "hi":
        def keep(c):   # Devanagari letters and marks, not its danda punctuation; other letters/digits
            return ("\u0900" <= c <= "\u097f" and c not in "\u0964\u0965") or c.isalnum()
        return " ".join("".join(c if keep(c) else " " for c in t).split())
    return t


# -- verify: does each side say the card's words? (#247; pure) ------------------------------------------
# ASR only points where to listen (Max's ears judge): a flag never drops or ranks a voice.
# Error = the best (lowest) of the models that heard it, so one model's misreading isn't a flag.
# Bars from the 87 held-out pairs (#247, 2026-11-20): on a language with its own Pocket model every
# original and clone that says the card's words scored WER <= 0.22 (CER <= 0.24), the whole error being
# numerals ("7th" for "seventh", 1877 for 千八百七十七), split letters (एमबीबीएस) and ASR spellings.
# The bars sit above that, so a flag means words missing or different, not formatting: a wrong take,
# a misaligned transcript, a dropped or repeated clause. Smaller slips (a repeated word, one misread
# word) stay under the bar; the per-model numbers are in the export for anyone looking closer.
VERIFY_BAR = {"wer": 0.35, "cer": 0.25}
CHAR_LANGS = {"ja", "zh"}            # no spaces between words: character error rate


# Whisper large-v3 can't check these (#247): it wrote Malayalam in Devanagari or Gurmukhi (WER > 1 on
# correct readings) and spelled a correct Nepali reading at WER 0.67. No check beats a false flag.
NO_VERIFY = NO_WHISPER | {"ml", "ne"}


def verify_models(lang):
    """ASR that checks a side: Whisper large-v3 (not where NO_VERIFY says it can't), plus Nemotron for Hindi."""
    return (["whisper"] if lang not in NO_VERIFY else []) + (["nemotron"] if lang == "hi" else [])


def verify_side(text, heard, lang):
    """One side's check against the card text. heard: {model: {"text": ...}}. None = nothing heard yet."""
    import metrics
    metric = "cer" if lang in CHAR_LANGS else "wer"
    fn = metrics.cer if metric == "cer" else metrics.wer
    per = {m: round(fn(text, r["text"] or "", lang), 3) for m, r in heard.items() if r is not None}
    if not per:
        return None
    best = min(per, key=per.get)
    return {"metric": metric, "value": per[best], "model": best, "asr": heard[best]["text"], "by_model": per,
            "flag": per[best] > VERIFY_BAR[metric]}


def verify_flag(clone, original, engine_native=True):
    """A short card label for a side that doesn't say the card's words, or None. A clone on English Pocket
    reading a language it has no model for can't say them (the card says "no model"): not flagged."""
    bad = [n for n, s in (("original", original), ("clone", clone if engine_native else None)) if s and s["flag"]]
    if not bad:
        return None
    return "ASR: " + " and ".join(bad) + " may not say the card's words, listen"


def warnings_for(text):
    """Things the app's normaliser would read out differently than a bare model call: hand-check."""
    w = []
    if any(c.isdigit() for c in text):
        w.append("digits")
    if any(c in text for c in "%&@#/$€£"):
        w.append("symbols")
    return w


def engine_override(engines, spec):
    """--engine-override ID=PATH[=LABEL]: render engine ID from a lab-only bundle file instead of the shipped one
    (#258: the Japanese fine-tune). Renders, scores and lab files all key on the bundle's sha256, so the shipped
    engine's cache is untouched; the lab shows LABEL."""
    eid, path, *label = spec.split("=", 2)
    if eid not in engines:
        raise SystemExit(f"--engine-override: no engine {eid}")
    f = Path(path).expanduser()
    sha = hashlib.sha256(f.read_bytes()).hexdigest()
    engines[eid] = {**engines[eid], "file": f.name, "sha256": sha,
                    "label": label[0] if label else f"{engines[eid]['label']} ({f.name}, not shipped)"}


def build(lab, library, heldout_path, overrides_path, remote_inputs, only=None, candidates=(), refs_path=None,
          overrides_engines=()):
    vl = HERE.parent / "voice-library"
    vlib = json.loads((vl / "library.json").read_text())
    config = json.loads((vl / "config.json").read_text())
    latents = json.loads((vl / "latents.json").read_text())
    langs = P.language_blocks((P.KOTLIN / "data/PocketLanguages.kt").read_text())
    names = P.shared_names((P.KOTLIN / "data/VoiceLibraryData.kt").read_text())
    names.setdefault("alba", "Alba")
    keys = [v["key"] for v in vlib["voices"]] + list(config.get("kept", {})) + list(config.get("withheld", {}))
    voices = P.build_voices(vlib, config, latents, P.load_manifests(library, dict.fromkeys(keys)), names, langs)
    engines = {e["id"]: e for e in P.build_engines() if e["id"] != "en-small"}
    for spec in overrides_engines:
        engine_override(engines, spec)
    heldout = read_heldout(heldout_path)
    ovp = Path(overrides_path)
    overrides = json.loads(ovp.read_text()) if ovp.is_file() else {}
    donors = json.loads((Path(lab) / "native-voices-lab/donors.json").read_text())["donors"]
    chars = json.loads((Path(lab) / "native-voices-lab/characters.json").read_text())["chars"]
    entries = (app_entries(voices, engines, heldout, overrides)
               + donor_entries(donors, library, engines, heldout, overrides)
               + character_entries(chars, lab, remote_inputs, engines, overrides))
    entries += candidate_entries(candidates, library, engines, heldout, overrides, {e["key"] for e in entries})
    entries += recut_entries(entries, overrides)
    entries += pair_entries(entries, heldout, overrides)
    entries += ref_entries(entries, {**(read_heldout(refs_path) if refs_path else {}),
                                     **read_heldout(Path(lab) / REF_VARIANTS)})
    entries += push_entries(entries, latent_index((P.KOTLIN / "engine/pocket/PocketVoiceLatentsData.kt").read_text()),
                            latents["sha256"])
    entries += level_entries(entries)
    sweep = Path(lab) / SHORTLIST_SWEEP
    shortlist_sweep(entries, set(json.loads(sweep.read_text())["keys"]) if sweep.is_file() else set())
    shortlist_sweep(entries, REF_SWEEP, "ref-levels")
    if only:
        entries = [e for e in entries if e["key"] in only or e.get("recut_of") in only or e.get("pair_of") in only
                   or e.get("alt_of") in only]
    used = sorted({e["engine"] for e in entries if not e["skipped"]})
    return {
        "_generated": "by scripts/voice-roster/same_words.py (#231)",
        "repo_commit": P.git_head(P.ROOT),
        "library_commit": P.git_head(library),
        "temperature": P.TEMPERATURE,
        "seed": P.SEED,
        "renderer": cache.RENDERER_VERSION,
        "encoder": P.ENCODER,
        "latents": {"asset": latents["asset"], "sha256": latents["sha256"]},
        "engines": [engines[i] for i in used],
        "voice_eq": P.voice_eq(list(engines.values())),   # #252: app voices' clones play through their EQ
        "voices": entries,
    }


COUNTS = ("cards", "rendered", "clones", "pairs", "other clones")


def lab_counts(doc):
    """(cards, rendered cards, clones, extra pairs, other clones) of a same-words.json: each compared on its own by
    the shrink guard, so new rows of one kind can't hide lost rows of another (#252)."""
    rows = doc["voices"].values()
    done = [r for r in rows if not r["skipped"]]
    return (len(doc["voices"]), len(done), sum(len(r.get("clones") or [1]) for r in done),
            sum(rendered_pairs(r) for r in done), sum(rendered_alts(r) for r in done))


def rendered_pairs(row):
    """How many of a lab row's extra pairs (#251) have a clone."""
    return sum(1 for p in row.get("pairs") or [] if not p["skipped"])


def rendered_alts(row):
    """How many of a lab row's other clones (#252: alternative references, push) are rendered."""
    return sum(1 for a in row.get("alts") or [] if not a["skipped"])


def shrinks(old, new):
    """Why an export would shrink the lab (fewer cards, rendered cards or renders), or None."""
    o, n = lab_counts(old), lab_counts(new)
    bad = [f"{what} {a} -> {b}" for what, a, b in zip(COUNTS, o, n) if b < a]
    return "; ".join(bad) or None


def check_shrink(old_path, new_path):
    """same_words.sh's guard before an export replaces the lab (it wiped the lab once, 2026-11-20)."""
    new = json.loads(Path(new_path).read_text())
    if not Path(old_path).is_file():
        return 0
    old = json.loads(Path(old_path).read_text())
    print("lab now: %s; this export: %s" % tuple(", ".join(f"{n} {w}" for w, n in zip(COUNTS, lab_counts(d))) for d in (old, new)))
    why = shrinks(old, new)
    if why:
        print(f"the export would shrink the lab ({why}): not replacing it (SAME_WORDS_ALLOW_SHRINK=1 if meant)")
        return 1
    return 0


def main():
    if len(sys.argv) == 4 and sys.argv[1] == "--check-shrink":
        sys.exit(check_shrink(sys.argv[2], sys.argv[3]))
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--remote-inputs", required=True)
    ap.add_argument("--lab", default=str(LAB))
    ap.add_argument("--library", default=str(LIBRARY))
    ap.add_argument("--heldout", help="default: LIBRARY/heldout.tsv")
    ap.add_argument("--overrides", help="default: LAB/native-voices-lab/same-words-overrides.json")
    ap.add_argument("--candidates", action="append",
                    help="voice-search candidate TSV(s); default: data-curator research/voice-search-candidates-2026-11.tsv")
    ap.add_argument("--refs", help="alternative reference clips (#252); default: LIBRARY/ref-candidates.tsv")
    ap.add_argument("--voices")
    ap.add_argument("--engine-override", action="append", default=[], metavar="ID=PATH[=LABEL]",
                    help="render engine ID from a lab-only bundle file (#258); its folder must be on the bundles path")
    a = ap.parse_args()
    plan = build(a.lab, a.library, a.heldout or Path(a.library) / "heldout.tsv",
                 a.overrides or Path(a.lab) / "native-voices-lab/same-words-overrides.json",
                 a.remote_inputs, set(a.voices.split(",")) if a.voices else None,
                 a.candidates or [Path(a.library).parent / "research/voice-search-candidates-2026-11.tsv"],
                 a.refs or Path(a.library) / "ref-candidates.tsv", a.engine_override)
    cache.write_atomic(a.out, json.dumps(plan, ensure_ascii=False, indent=1))
    vs = plan["voices"]
    held = sum(1 for e in vs if not e["skipped"] and e["original"]["held_out"])
    skip = sum(1 for e in vs if e["skipped"])
    renders = sum(len(e["temperatures"]) for e in vs if not e["skipped"])
    sweep = [e["key"] for e in vs if e["sets"]]
    pairs = [e["key"] for e in vs if e.get("pair_of") and not e["skipped"]]
    alts = [e["key"] for e in vs if e.get("alt_of") and not e["skipped"]]
    print(f"{len(vs)} entries: {held} held out, {len(vs) - held - skip} same clip, {skip} skipped; "
          f"{len(sweep)} in the temperature sweep, {len(pairs)} extra pairs, {len(alts)} other clones "
          f"({', '.join(alts) or 'none'}), {renders} renders -> {a.out}")
    for e in vs:
        if e["skipped"]:
            print(f"  skipped: {e['key']}: {e['skipped']}")


if __name__ == "__main__":
    main()
