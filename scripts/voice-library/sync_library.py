#!/usr/bin/env python3
"""Sync the app's shared Pocket voices from data-curator's voice library (#175).

Reads `library/voices/*.json` (one manifest per voice; only `status: ready`
ships) and `library/related-languages.json`, and writes:

  app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt
      the voices and the related-language table, as Kotlin (generated)
  scripts/voice-library/library.json
      what build_bundles.py needs: key, clip path, sha256 (generated)
  LICENSES/pocket-voices.md
      the per-voice licence table (generated)

Adding voices later is a data change: data-curator marks them ready, you run
this, then build_bundles.py on the build machine, then commit what both wrote.
config.json maps licence strings to the app's licence ids and lists ready
voices the app can't ship yet (the app must carry every voice's licence text);
an unknown licence stops the sync.

Every voice that ships needs an entry in data-curator's library/consent.json
(by its record, or a per-voice override; the curator's rule, 2026-11-11): the
sync stops on a ready voice without one.

A voice that leaves the library (a donor withdraws, or it's excluded) must be
listed in config.json's `retired` (key -> the key that replaces it, or null
for each engine's default voice): the app deletes its rows and moves every
alias on it to the replacement. The sync stops if a voice the last sync
shipped is gone and not retired.

--keep-keys syncs metadata only (#184): the voices library.json already ships,
with their accents, names and credits as the library has them now, and none of
the newly ready voices. It stops if any of them changed its recording (sha256
or clip path), so the built bundles stay valid without a rebuild.

config.json's accent_regions is the table the app's accent-region tier reads
(`SharedVoices`, #184): a speaker whose accent region belongs to an engine's
language comes right after that engine's natives.

usage: sync_library.py [--library ~/coding/data-curator/library] [--keep-keys]
"""
import argparse, hashlib, json, re, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--library", type=Path, default=Path.home() / "coding/data-curator/library")
    ap.add_argument("--keep-keys", action="store_true",
                    help="metadata only: keep exactly the voices library.json ships, recordings unchanged")
    args = ap.parse_args()
    lib = args.library
    config = json.loads((HERE / "config.json").read_text())
    commit = subprocess.run(["git", "-C", str(lib), "rev-parse", "--short", "HEAD"],
                            capture_output=True, text=True, check=True).stdout.strip()
    dirty = subprocess.run(["git", "-C", str(lib), "status", "--porcelain", "--", "."],
                           capture_output=True, text=True, check=True).stdout.strip()
    if dirty:
        sys.exit(f"{lib} has uncommitted changes; sync from a commit")

    related = json.loads((lib / "related-languages.json").read_text())
    related = {k: v for k, v in related.items() if not k.startswith("_")}
    regions = config["accent_regions"]
    for region, langs in regions.items():
        check(REGION.match(region), f"accent_regions: bad region {region!r}")
        check(langs and all(LANG.match(x) for x in langs), f"accent_regions {region}: bad languages {langs!r}")
    previous = json.loads(JSON_OUT.read_text())["voices"] if JSON_OUT.exists() else []
    if args.keep_keys:
        check(previous, f"--keep-keys needs {JSON_OUT}")
        kept_recordings = {v["key"]: (v["sha256"], v["clip_path"]) for v in previous}
    consent = json.loads((lib / "consent.json").read_text())

    voices, skipped = [], []
    for f in sorted((lib / "voices").glob("*.json")):
        m = json.loads(f.read_text())
        if m["status"] != "ready":
            continue
        key = m["key"]
        if args.keep_keys and key not in kept_recordings:
            skipped.append((key, "not shipped yet (--keep-keys)"))
            continue
        if key in config["exclude"]:
            skipped.append((key, config["exclude"][key]))
            continue
        check(KEY.match(key), f"{f}: bad key {key!r}")
        check(consent_entry(m, consent) is not None,
              f"{key}: no entry in library/consent.json for its record {m['record']}; data-curator adds one before it ships")
        check(SHA.match(m["sha256"]), f"{key}: bad sha256")
        check(m["clip_path"].startswith("build-host:"), f"{key}: clip_path {m['clip_path']!r}")
        check(LANG.match(m["language"]), f"{key}: language {m['language']!r}")
        check(m["gender"] in ("female", "male", "unknown"), f"{key}: gender {m['gender']!r}")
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
    featured = config["featured"]
    for lang, key in featured.items():
        check(any(v["key"] == key and v["language"] == lang for v in voices), f"featured {lang}: {key} isn't a ready {lang} voice")
    retired = config["retired"]
    live = set(keys) | set(config["kept"])
    for key, to in retired.items():
        check(key not in live, f"retired {key} is still shipped (library or kept)")
        check(to is None or to in keys, f"retired {key}: replacement {to!r} isn't a shipped library voice")
    gone = sorted({v["key"] for v in previous} - live - set(retired))
    check(not gone, f"{', '.join(gone)} left the library; add each to config.json's retired (key -> replacement or null)")
    if args.keep_keys:
        moved = [v["key"] for v in voices if (v["sha256"], v["clip_path"]) != kept_recordings[v["key"]]]
        check(not moved, f"--keep-keys: {', '.join(moved)} changed recording; that needs a full sync and a bundle rebuild")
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
    lines += ["    )", "}", ""]
    KT_OUT.write_text("\n".join(lines))

    md = [
        "# Shared Pocket voices",
        "",
        f"Generated by `scripts/voice-library/sync_library.py` from data-curator's voice",
        f"library at `{commit}`; don't edit by hand.",
        "",
        "Every Pocket engine can speak with each of these voices. A voice is a short",
        "reference recording of the speaker; each engine bundle carries the voice's",
        "embedding (`voice_cache/<key>.emb`), which that engine's encoder computes from",
        "the recording, so the embedding is an adaptation of the recording and is under",
        "the recording's licence. Full licence texts: [full-texts/](full-texts/).",
        "",
        "| Key | Name | Speaker's language | Licence | Credit | Source record (data-curator) | Recording sha256 |",
        "|---|---|---|---|---|---|---|",
    ]
    for v in voices:
        md.append(f"| `{v['key']}` | {v['name']} | {v['accent'] or v['language']} | {v['licence']} | "
                  f"{v['attribution']} | `{v['record']}` | `{v['sha256'][:16]}…` |")
    md.append("")
    MD_OUT.write_text("\n".join(md))

    print(f"data-curator {commit}: {len(voices)} voices")
    for key, why in skipped:
        print(f"  skipped {key}: {why}")


if __name__ == "__main__":
    main()
