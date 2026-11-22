#!/usr/bin/env python3
"""Sync the app's shared Pocket voices from data-curator's voice library (#175).

Reads `library/voices/*.json` (one manifest per voice; only `status: ready`
ships) and `library/related-languages.json`, and writes:

  app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt
      the voices and the related-language table, as Kotlin (generated)
  scripts/voice-library/library.json
      what build_latents.py needs: key, clip path, sha256 (generated)
  LICENSES/pocket-voices.md
      the per-voice licence table (generated)

Adding voices later is a data change: data-curator marks them ready, you run
this, then build_latents.py on the build machine (the voices ride in the APK
since #203; the engine downloads don't change), then commit what both wrote.
config.json maps licence strings to the app's licence ids and lists ready
voices the app can't ship yet (the app must carry every voice's licence text);
an unknown licence stops the sync, and so does a share-alike or copyleft one
(#253, Max's ruling), a non-commercial one (the project ships commercial-use
material only) or a no-derivatives one (#254); the rule is licences.py. It
applies to a library voice, a kept voice and a config.json `licences` entry.

Every voice that ships needs an entry in data-curator's library/consent.json
(by its record, or a per-voice override; the curator's rule, 2026-11-11): the
sync stops on a ready voice without one.

A voice that leaves the library (a donor withdraws, or it's excluded) must be
listed in config.json's `retired` (key -> the key that replaces it, or null
for each engine's default voice): the app deletes its rows and moves every
alias on it to the replacement. The sync stops if a voice the last sync
shipped is gone and not retired. Null is for a man's voice only (its
manifest, any status, says so): the default of English and Kyutai's
languages, Alba, is a man's voice, and a woman's never moves to one (#198).

--keep-keys syncs metadata only (#184): the voices library.json already ships,
with their accents, names and credits as the library has them now, and none of
the newly ready voices. It stops if any of them changed its recording (sha256
or clip path), so the built latents stay valid without a rebuild.
--keep-keys --update-recordings (#187) also takes the library's new recordings
for those same voices, and lists each one that changed: the latents then need
a rebuild (build_latents.py) before the app's tests pass again.

config.json's recording_overrides (#187) pins a voice to a recording other
than the one its manifest names (key -> clip_path, sha256, duration_s, note):
the plain clip of a donor whose manifest names the enhanced one, or a trimmed
cut, without editing data-curator's manifests. A pin replaces the manifest's
recording everywhere the sync writes it (library.json, so build_latents.py
checks and ships the pinned file; the Kotlin sha; the licence table). A pin
for a voice the sync doesn't ship stops it.

config.json's accent_regions is the table the app's accent-region tier reads
(`SharedVoices`, #184): a speaker whose accent region belongs to an engine's
language comes right after that engine's natives.

Notices (#203): every voice the app lists (the ready ones and config.json's
`kept`, withheld ones included: the app still names them) needs a row in
data-curator's redistribution table (config.json's `attribution_table`, a
path in the data-curator repo, read at its HEAD): the public source link (its "Source:" URL) and the change note
("Clip ... by Marmalade.", which CC0 rows leave out) go into
`VoiceLibraryData.notices` (the in-app licence screen) and the licence table.
The sync stops on a voice without a row. The licence table leaves out
config.json's `withheld` voices: no latent of theirs ships.

usage: sync_library.py [--library ~/coding/data-curator/library] [--keep-keys [--update-recordings]]
"""
import argparse, hashlib, json, re, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from licences import restricted  # noqa: E402  (#254: the rule pre_upload_check and release-smoke use too)
KT_OUT = ROOT / "app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt"
JSON_OUT = HERE / "library.json"
MD_OUT = ROOT / "LICENSES/pocket-voices.md"

KEY = re.compile(r"^[a-z0-9_]+$")
SHA = re.compile(r"^[0-9a-f]{64}$")
LANG = re.compile(r"^[a-z]{2,3}$")
REGION = re.compile(r"^([A-Z]{2}|[0-9]{3})$")


def check(ok, message):
    """A guard that `python -O` can't skip, unlike assert."""
    if not ok:
        sys.exit(message)


def kt(s):
    """A Kotlin string literal."""
    if s is None:
        return "null"
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$") + '"'


def strip_licence(credit, raw_licence, short):
    """The manifest's credit ends with its licence (", CC0"); the app shows the licence apart."""
    for tail in filter(None, {raw_licence, short, "CC0", "CC BY 4.0", "CC BY-SA 4.0", "CC BY 3.0", "Apache-2.0", "Apache 2.0"}):
        if credit.endswith(", " + tail):
            return credit[: -len(tail) - 2]
    return credit


def consent_entry(manifest, consent):
    """The voice's library/consent.json entry, as data-curator's public-library.py reads it: its
    record's entry with the per-voice overrides on top, or None when the record has none."""
    slug = Path(manifest["record"]).stem
    base = consent["records"].get(slug)
    if base is None:
        return None
    return {**base, **consent["voices"].get(manifest["key"], {})}


def pinned(manifest, overrides):
    """The manifest with its voice's recording_overrides pin (config.json) in place of its recording."""
    pin = overrides.get(manifest["key"])
    if pin is None:
        return manifest
    return {**manifest, **{k: pin[k] for k in ("clip_path", "sha256", "duration_s")}}


ROW = re.compile(r"(?m)^\| `([a-z0-9_]+)` \|(.*)\|\s*$")
SOURCE = re.compile(r"Source: (\S+)")
CHANGE = re.compile(r"(Clip [^.]*?by Marmalade\.)")


def notices(table):
    """data-curator's redistribution table -> key -> {"source": URL, "change": note or None}: its
    last column, the paste-ready attribution string, names the source once and (unless CC0) the change."""
    out = {}
    for key, rest in ROW.findall(table):
        attribution = rest.split(" | ")[-1]
        source = SOURCE.findall(attribution)
        if len(source) != 1:
            continue
        change = CHANGE.findall(attribution)
        out[key] = {"source": source[0].rstrip(".,;"), "change": change[0] if len(change) == 1 else None}
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--library", type=Path, default=Path.home() / "coding/data-curator/library")
    ap.add_argument("--keep-keys", action="store_true",
                    help="metadata only: keep exactly the voices library.json ships, recordings unchanged")
    ap.add_argument("--update-recordings", action="store_true",
                    help="with --keep-keys: also take the library's new recordings for those voices (needs a bundle rebuild)")
    args = ap.parse_args()
    check(args.keep_keys or not args.update_recordings, "--update-recordings goes with --keep-keys (a full sync takes new recordings anyway)")
    lib = args.library
    config = json.loads((HERE / "config.json").read_text())
    copyleft = sorted(k for k, v in config["licences"].items() if restricted(k) or restricted(v["id"]))
    check(not copyleft, f"config.json licences maps share-alike/non-commercial/no-derivatives licences ({', '.join(copyleft)}): "
                        "no such voice ships (#253, #254)")
    commit = subprocess.run(["git", "-C", str(lib), "rev-parse", "--short", "HEAD"],
                            capture_output=True, text=True, check=True).stdout.strip()
    dirty = subprocess.run(["git", "-C", str(lib), "status", "--porcelain", "--", "."],
                           capture_output=True, text=True, check=True).stdout.strip()
    if dirty:
        sys.exit(f"{lib} has uncommitted changes; sync from a commit")

    top = subprocess.run(["git", "-C", str(lib), "rev-parse", "--show-toplevel"],
                         capture_output=True, text=True, check=True).stdout.strip()
    table = subprocess.run(["git", "-C", top, "show", f"HEAD:{config['attribution_table']}"],
                           capture_output=True, text=True)
    check(table.returncode == 0, f"no {config['attribution_table']} at data-curator HEAD: {table.stderr.strip()}")
    rows = notices(table.stdout)
    related = json.loads((lib / "related-languages.json").read_text())
    related = {k: v for k, v in related.items() if not k.startswith("_")}
    regions = config["accent_regions"]
    for region, langs in regions.items():
        check(REGION.match(region), f"accent_regions: bad region {region!r}")
        check(langs and all(LANG.match(x) for x in langs), f"accent_regions {region}: bad languages {langs!r}")
    previous = json.loads(JSON_OUT.read_text())["voices"] if JSON_OUT.exists() else []
    if args.keep_keys:
        check(previous, f"--keep-keys needs {JSON_OUT}")
        kept_keys = {v["key"] for v in previous}
    consent = json.loads((lib / "consent.json").read_text())
    overrides = config["recording_overrides"]
    for key, pin in overrides.items():
        check(set(pin) == {"clip_path", "sha256", "duration_s", "note"},
              f"recording_overrides {key}: needs exactly clip_path, sha256, duration_s and note")
        check(SHA.match(pin["sha256"]), f"recording_overrides {key}: bad sha256")
        check(pin["clip_path"].startswith("build-host:"), f"recording_overrides {key}: clip_path {pin['clip_path']!r}")
        check(isinstance(pin["duration_s"], (int, float)) and pin["duration_s"] > 0, f"recording_overrides {key}: bad duration_s")
        check(pin["note"].strip(), f"recording_overrides {key}: say in note why the pin exists")

    voices, skipped, pins, genders, manifests = [], [], [], {}, {}
    for f in sorted((lib / "voices").glob("*.json")):
        m = json.loads(f.read_text())
        genders[m["key"]] = m["gender"]
        manifests[m["key"]] = m
        if m["status"] != "ready":
            continue
        key = m["key"]
        if args.keep_keys and key not in kept_keys:
            skipped.append((key, "not shipped yet (--keep-keys)"))
            continue
        if key in config["exclude"]:
            skipped.append((key, config["exclude"][key]))
            continue
        check(KEY.match(key), f"{f}: bad key {key!r}")
        if key in overrides:
            pins.append((key, m["sha256"], overrides[key]))
            m = pinned(m, overrides)
        check(consent_entry(m, consent) is not None,
              f"{key}: no entry in library/consent.json for its record {m['record']}; data-curator adds one before it ships")
        check(SHA.match(m["sha256"]), f"{key}: bad sha256")
        check(m["clip_path"].startswith("build-host:"), f"{key}: clip_path {m['clip_path']!r}")
        check(LANG.match(m["language"]), f"{key}: language {m['language']!r}")
        check(m["gender"] in ("female", "male", "unknown"), f"{key}: gender {m['gender']!r}")
        check(not restricted(m["licence"]),
              f"{key}: licence {m['licence']!r} is share-alike, non-commercial or no-derivatives, and no such voice ships (#253, #254); "
              "data-curator blocks it")
        lic = config["licences"].get(m["licence"])
        if lic is None:
            sys.exit(f"{key}: licence {m['licence']!r} isn't in config.json; add it or exclude the voice")
        attribution = strip_licence(m["credit"], m["licence"], lic["short"])
        if m["record"] in config["donor_records"]:
            credit = {"source": None, "license": lic["short"], "donor": True}
        else:
            credit = {"source": attribution, "license": lic["short"], "donor": False}
        credit.update(config["credit_overrides"].get(key, {}))
        voices.append({
            "key": key,
            "name": m["display_name_proposed"],
            "gender": None if m["gender"] == "unknown" else m["gender"],
            "language": m["language"],
            "accent": m["accent"] or None,
            "credit": credit,
            "attribution": attribution,
            "licence_id": lic["id"],
            "licence": m["licence"],
            "record": m["record"],
            "sha256": m["sha256"],
            "clip_path": m["clip_path"],
            "duration_s": m["duration_s"],
        })
    voices.sort(key=lambda v: (v["language"], v["name"].lower(), v["key"]))
    keys = [v["key"] for v in voices]
    check(len(keys) == len(set(keys)), "duplicate keys")
    stray = sorted(set(overrides) - set(keys))
    check(not stray, f"recording_overrides for voices the sync doesn't ship: {', '.join(stray)}")
    featured = config["featured"]
    for lang, key in featured.items():
        check(any(v["key"] == key and v["language"] == lang for v in voices), f"featured {lang}: {key} isn't a ready {lang} voice")
    retired = config["retired"]
    live = set(keys) | set(config["kept"])
    for key, to in retired.items():
        check(key not in live, f"retired {key} is still shipped (library or kept)")
        check(to is None or to in keys, f"retired {key}: replacement {to!r} isn't a shipped library voice")
        check(to is not None or genders.get(key) == "male",
              f"retired {key}: name a replacement; null (each engine's default, mostly Alba, a man's voice) is for a man's voice only")
        check(genders.get(key) != "female" or genders[to] != "male", f"retired {key} is a woman's voice: {to} is a man's")
    gone = sorted({v["key"] for v in previous} - live - set(retired))
    check(not gone, f"{', '.join(gone)} left the library; add each to config.json's retired (key -> replacement or null)")
    was = {v["key"]: v for v in previous}
    moved = [v for v in voices if v["key"] in was and (v["sha256"], v["clip_path"]) != (was[v["key"]]["sha256"], was[v["key"]]["clip_path"])]
    if args.keep_keys and not args.update_recordings:
        check(not moved, f"--keep-keys: {', '.join(v['key'] for v in moved)} changed recording; "
                         "take them with --update-recordings and rebuild the latents")
    withheld = config.get("withheld", {})
    kept = {k: manifests.get(k) for k in config["kept"] if k not in keys}
    no_manifest = sorted(k for k, m in kept.items() if m is None)
    check(not no_manifest, f"kept voices without a library manifest (their notice comes from it): {', '.join(no_manifest)}")
    copyleft_kept = sorted(f"{k} ({m['licence']})" for k, m in kept.items() if k not in withheld and restricted(m["licence"]))
    check(not copyleft_kept, f"kept voices under a share-alike/non-commercial/no-derivatives licence: {', '.join(copyleft_kept)}; "
                             "no such voice ships (#253, #254)")
    missing = sorted(k for k in list(keys) + list(kept) if k not in rows)
    check(not missing, f"no row in data-curator's {config['attribution_table']} for {', '.join(missing)}; "
                       "data-curator adds one (source link, change note) before the voice ships")
    shipped_notices = {k: rows[k] for k in sorted(list(keys) + list(kept))}
    # Changes whenever a shipped voice, a retirement or the ordering does: the app reseeds its voice rows on a new value.
    fingerprint = hashlib.sha256(json.dumps([voices, related, featured, retired, regions], sort_keys=True).encode()).hexdigest()[:16]

    JSON_OUT.write_text(json.dumps({
        "_generated": f"by scripts/voice-library/sync_library.py from data-curator {commit}; do not edit",
        "source_commit": commit,
        "voices": [{k: v[k] for k in ("key", "language", "sha256", "clip_path", "duration_s")} for v in voices],
    }, ensure_ascii=False, indent=2) + "\n")

    lines = [
        "// GENERATED by scripts/voice-library/sync_library.py from data-curator",
        f"// {commit} (library/voices/*.json, status ready). Don't edit: rerun the script.",
        "package app.marmalade.tts.data",
        "",
        "/** data-curator's consented voice library, as the app ships it (#175). */",
        "internal object VoiceLibraryData {",
        "",
        f"    const val SOURCE_COMMIT: String = {kt(commit)}",
        "",
        "    /** Changes with any shipped voice, retirement or the ordering; a new value reseeds the voice rows. */",
        f"    const val FINGERPRINT: String = {kt(fingerprint)}",
        "",
        "    /** The ready voices, by speaker language, then name. */",
        "    val voices: List<SharedVoice> = listOf(",
    ]
    for v in voices:
        c = v["credit"]
        credit = f"VoiceCredit(source = {kt(c['source'])}, license = {kt(c['license'])}, donor = {'true' if c['donor'] else 'false'})"
        lines.append(
            f"        SharedVoice({kt(v['key'])}, {kt(v['name'])}, {kt(v['gender'])}, {kt(v['language'])}, "
            f"{kt(v['accent'])}, {credit}, {kt(v['attribution'])}, {kt(v['licence_id'])}, {kt(v['sha256'])}),"
        )
    lines += [
        "    )",
        "",
        "    /** For each language, the related languages whose speakers come after its natives, in order. */",
        "    val relatedLanguages: Map<String, List<String>> = mapOf(",
    ]
    for lang in sorted(related):
        lines.append(f"        {kt(lang)} to listOf({', '.join(kt(x) for x in related[lang])}),")
    lines += [
        "    )",
        "",
        "    /**",
        "     * Accent region -> the language whose engines list a speaker with that accent",
        "     * region right after their natives (`en-DE` -> German), then other languages",
        "     * native to the region, whose speakers keep their usual place ([SharedVoices]).",
        "     */",
        "    val accentRegions: Map<String, List<String>> = mapOf(",
    ]
    for region in sorted(regions):
        lines.append(f"        {kt(region)} to listOf({', '.join(kt(x) for x in regions[region])}),")
    lines += [
        "    )",
        "",
        "    /** Per speaker language, the voice that leads its natives (provisional until Max picks). */",
        "    val featured: Map<String, String> = mapOf(",
    ]
    for lang in sorted(featured):
        lines.append(f"        {kt(lang)} to {kt(featured[lang])},")
    lines += [
        "    )",
        "",
        "    /**",
        "     * Voices that left the library (key -> the key replacing it, null: each",
        "     * engine's default voice): their rows go and their aliases move ([SharedVoices.retiredVoices]).",
        "     */",
        "    val retired: Map<String, String?> = mapOf(",
    ]
    for key in sorted(retired):
        lines.append(f"        {kt(key)} to {kt(retired[key])},")
    lines += [
        "    )",
        "",
        "    /**",
        "     * Every shipped voice's public source and the change Marmalade made to its clip (null: none",
        "     * to note, CC0), library and kept voices alike: the licence screen shows them (#203).",
        "     */",
        "    val notices: Map<String, VoiceNotice> = mapOf(",
    ]
    for key, n in shipped_notices.items():
        lines.append(f"        {kt(key)} to VoiceNotice({kt(n['source'])}, {kt(n['change'])}),")
    lines += ["    )", "}", ""]
    KT_OUT.write_text("\n".join(lines))

    md = [
        "# Shared Pocket voices",
        "",
        f"Generated by `scripts/voice-library/sync_library.py` from data-curator's voice",
        f"library at `{commit}`; don't edit by hand.",
        "",
        "Pocket engines speak with these voices. A voice is a short reference recording",
        "of the speaker, encoded by Pocket's Mimi encoder into a latent; the app (APK)",
        "carries every voice's latent (`assets/pocket-voices/latents.bin`, since #203),",
        "and each language turns it into its own voice embedding with its speaker",
        "projection. Earlier engine downloads (before engines release v35) carried each",
        "voice's embedding (`voice_cache/<key>.emb`) instead. A latent or embedding",
        "decodes back to a recognisable copy of the recording, so it is under the",
        "recording's licence. Full licence texts: [full-texts/](full-texts/).",
        "",
        "Every voice below is offered by every Pocket engine, except the kept voices",
        "(marked *), which their own engines offer (see [pocket-tts.md](pocket-tts.md)).",
        "",
        "| Key | Name | Speaker's language | Licence | Credit | Source | Changes | Recording sha256 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    rows_md = [(v["key"], v["name"], v["accent"] or v["language"], v["licence"], v["attribution"], v["sha256"]) for v in voices]
    for key, m in kept.items():
        lic = config["licences"].get(m["licence"], {"short": None})
        rows_md.append((key, m["display_name_proposed"] + " *", m["accent"] or m["language"], m["licence"],
                        strip_licence(m["credit"], m["licence"], lic["short"]), config["kept"][key]["sha256"]))
    for key, name, lang, licence, credit, sha in [r for r in rows_md if r[0] not in withheld]:
        n = shipped_notices[key]
        md.append(f"| `{key}` | {name} | {lang} | {licence} | {credit} | {n['source']} | "
                  f"{n['change'] or ''} | `{sha[:16]}…` |")
    md.append("")
    MD_OUT.write_text("\n".join(md))

    print(f"data-curator {commit}: {len(voices)} voices")
    for key, library_sha, pin in pins:
        same = " (the library's own recording: the pin can go)" if pin["sha256"] == library_sha else ""
        print(f"  pinned {key}: {pin['sha256'][:12]} instead of the library's {library_sha[:12]}{same}: {pin['note']}")
    for v in moved:
        before = was[v["key"]]
        path = "" if v["clip_path"] == before["clip_path"] else f", {before['clip_path']} -> {v['clip_path']}"
        print(f"  recording changed: {v['key']} {before['sha256'][:12]} -> {v['sha256'][:12]}{path}")
    if moved:
        print(f"  {len(moved)} recording(s) changed: rebuild the latents (build_latents.py) before committing")
    for key, why in skipped:
        print(f"  skipped {key}: {why}")


if __name__ == "__main__":
    main()
