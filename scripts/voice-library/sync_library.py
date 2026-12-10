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

What ships (#256): the voices library.json ships now, plus config.json's `add`
(a list of keys). data-curator's ready set is far larger than the app's, so a
ready voice in neither is left out. Adding voices is a data change: list them
in `add`, run this with --dry-run (it writes nothing: it lists what would be
added, every listed voice that can't ship and why, each already shipped voice
whose generated line would change, and the APK latents estimate), then without,
then build_latents.py on the build machine (the voices ride in the APK since
#203; the engine downloads don't change) and the voice roster's gains, then
commit what they wrote. A listed voice that can't ship (not ready, no manifest,
excluded or withheld, a licence config.json lacks or licences.py refuses, no
consent.json entry, no redistribution-table row) stops the sync, which names
them all. A key already shipped may stay in `add`.

config.json's `held` (#256): a voice the app ships that data-curator no longer
marks ready (pending-max, or blocked) -> its status and the reason. Since #274
(Max, 2026-11-27: a release carries only the voices he has cleared) a held voice
must also be `withheld`: it stays in the generated files (no consent.json entry
needed; the licence rule still applies) but leaves the build, offered nowhere
and with no latent, until Max clears it. The sync stops when data-curator's
status moves (ready again: drop its held and withheld entries and rebuild the
latents; another status: update the entry, or retire the voice if Max ruled it
out), and when a held key isn't shipped (held never adds a voice). A kept voice
whose manifest isn't ready must be withheld too.
config.json maps licence strings to the app's licence ids and lists ready
voices the app can't ship yet (the app must carry every voice's licence text);
an unknown licence stops the sync, and so does a share-alike or copyleft one
(#253, Max's ruling), a non-commercial one (the project ships commercial-use
material only) or a no-derivatives one (#254); the rule is licences.py. It
applies to a library voice, a kept voice and a config.json `licences` entry.

Every voice that ships needs an entry in data-curator's library/consent.json
(by its record, or a per-voice override; the curator's rule, 2026-11-11): the
sync stops on a ready voice without one.

A voice that leaves the library (a donor withdraws, or it's excluded) and isn't
held must be listed in config.json's `retired` (key -> the key that replaces it, or null
for each engine's first man, else its default): the app deletes its rows and moves every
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

config.json's name_overrides (#283, #381) gives a library voice a display name other than its
manifest's `display_name_proposed` (key -> name): Max's human names for donors published under a handle or a
code (#381), and Robert's capital letter. The pickers show it; the credits keep the published name.
config.json's published_names (#381) gives the published name where data-curator's `display_name_proposed`
already shortened it (ssa150803 -> SSA150803); otherwise the published name is `display_name_proposed`. The
lists are sorted by the published name, so a rename moves no voice and no fallback (the first man of a
language is its men's fallback, #381 q2). A voice whose shown name differs from its published one gets
`publishedName` in the Kotlin; the licence screen prints the published name, as "<published> (shown as
<name>)" when they differ beyond letter case (Max, #381 q3), and pocket-voices.md does the same.
config.json's sort_names (#385) keeps a voice's place when its published name changed after it shipped: ramone,
shown as Ramone since 1.x, is now Lukas, published as floyd2026, and still sorts as Ramone (q2: a rename moves
nothing). An override of any of the three kinds for a voice the sync doesn't ship, or an empty one, stops it.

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
config.json's `withheld` voices: no latent of theirs ships. The Kotlin lists
them as `VoiceLibraryData.withheld`, which no engine offers (#274,
`SharedVoices.offers`), so start-up moves what named one; neither config.json's
`featured` voice nor a `retired` replacement may be withheld.

The consent trail (#276, Max 2026-11-27: data-curator curates the voices, and
the app makes no consent or clearance judgment): every voice that ships, i.e.
every library or kept voice not in config.json's `withheld`, needs a ready
manifest and a `ship` row in data-curator's release list (config.json's
`release_list`, a TSV in its repo read at HEAD: language, key, release, record,
note), or the sync stops and names it. The row's record is the voice's trail,
which the Kotlin lists as `VoiceLibraryData.consentRecords` (ConsentTrailTest
checks every voice an engine offers has one). config.json's
`consent_exceptions` (key -> the trail in words) is for a documented exception
without a data-curator record; one for a voice the app doesn't ship, or that has
a release-list row, stops the sync.

--keep-keys ignores `add`.

Each voice is offered only by the Pocket engine of the language its clip is
recorded in (#259, Max 2026-11-23, for 2.0.0; the app's rule is
`SharedVoices.offers`). So `add` refuses a voice whose language has no Pocket
engine (the languages are read from PocketLanguages.kt, plus English): no
engine would offer it. A voice already shipped in such a language stays
until a sync drops it (offered nowhere, but its latent and credit ship).

usage: sync_library.py [--library ~/coding/data-curator/library] [--keep-keys [--update-recordings]] [--dry-run]
"""
import argparse, csv, hashlib, io, json, re, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from licences import restricted  # noqa: E402  (#254: the rule pre_upload_check and release-smoke use too)
KT_OUT = ROOT / "app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt"
JSON_OUT = HERE / "library.json"
MD_OUT = ROOT / "LICENSES/pocket-voices.md"
POCKET_LANGUAGES_KT = ROOT / "app/src/main/java/app/marmalade/tts/data/PocketLanguages.kt"

KEY = re.compile(r"^[a-z0-9_]+$")
SHA = re.compile(r"^[0-9a-f]{64}$")
LANG = re.compile(r"^[a-z]{2,3}$")
REGION = re.compile(r"^([A-Z]{2}|[0-9]{3})$")
# A clip path names the machine its file is on: "<host>:~/datasets/...". data-curator writes the heavy-work box's
# own name; the repo writes the neutral BUILD_HOST in its place (library.json, config.json).
HOST_PATH = re.compile(r"^[a-z][a-z0-9-]*:(?=~?/)")
BUILD_HOST = "build-host:"


def check(ok, message):
    """A guard that `python -O` can't skip, unlike assert."""
    if not ok:
        sys.exit(message)


def on_build_host(clip_path):
    """data-curator's '<its host>:~/datasets/...' as the repo writes it: 'build-host:~/datasets/...'."""
    return HOST_PATH.sub(BUILD_HOST, clip_path, count=1) if isinstance(clip_path, str) else clip_path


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


def engine_languages(text):
    """The languages a Pocket engine speaks, from PocketLanguages.kt's source: English Pocket's, plus
    every `PocketLanguage("de", ...)` (#259: a voice is offered only by its own language's engine)."""
    return {"en"} | set(re.findall(r'PocketLanguage\(\s*"([a-z]{2,3})"', text))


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


def refusals(m, config, consent, rows, held=False):
    """Why the manifest's voice (recording pin in place) can't ship; empty when it can. A held voice
    (config.json's `held`) needs no consent.json entry: data-curator's strict pass holds it for Max."""
    key, out = m["key"], []
    if not KEY.match(key):
        return [f"bad key {key!r}"]
    if not held and consent_entry(m, consent) is None:
        out.append(f"{key}: no entry in library/consent.json for its record {m['record']}; data-curator adds one before it ships")
    if not SHA.match(m.get("sha256") or ""):
        out.append(f"{key}: bad sha256")
    if not str(m.get("clip_path")).startswith(BUILD_HOST):
        out.append(f"{key}: clip_path {m.get('clip_path')!r}")
    if not isinstance(m.get("duration_s"), (int, float)):
        out.append(f"{key}: no duration_s")
    if not LANG.match(m["language"] or ""):
        out.append(f"{key}: language {m['language']!r}")
    if m["gender"] not in ("female", "male", "unknown"):
        out.append(f"{key}: gender {m['gender']!r}")
    if restricted(m["licence"]):
        out.append(f"{key}: licence {m['licence']!r} is share-alike, non-commercial or no-derivatives, and no such voice "
                   "ships (#253, #254); data-curator blocks it")
    elif m["licence"] not in config["licences"]:
        out.append(f"{key}: licence {m['licence']!r} isn't in config.json; add it or exclude the voice")
    if key not in rows:
        out.append(f"no row in data-curator's {config['attribution_table']} for {key}; "
                   "data-curator adds one (source link, change note) before the voice ships")
    return out


def entry(m, config):
    """The voice as the generated files carry it."""
    lic = config["licences"][m["licence"]]
    attribution = strip_licence(m["credit"], m["licence"], lic["short"])
    if m["record"] in config["donor_records"]:
        credit = {"source": None, "license": lic["short"], "donor": True}
    else:
        credit = {"source": attribution, "license": lic["short"], "donor": False}
    credit.update(config["credit_overrides"].get(m["key"], {}))
    return {
        "key": m["key"],
        "name": config.get("name_overrides", {}).get(m["key"], m["display_name_proposed"]),
        "published": config.get("published_names", {}).get(m["key"], m["display_name_proposed"]),
        "sort_name": config.get("sort_names", {}).get(m["key"]) or config.get("published_names", {}).get(m["key"], m["display_name_proposed"]),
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
    }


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


def release_list(tsv):
    """data-curator's release list (#276: language, key, release, record, note; one row per ready voice) -> key -> row."""
    return {r["key"]: r for r in csv.DictReader(io.StringIO(tsv), delimiter="\t")}


def renamed(v):
    """True when the voice shows a name other than its published one (letter case aside: robert -> Robert)."""
    return v["name"].lower() != v["published"].lower()


def credit_name(v):
    """The voice's name in the credits (#381 q3): the published name, and the shown one when it differs."""
    return f"{v['published']} (shown as {v['name']})" if renamed(v) else v["published"]


def kt_voice_line(v):
    """The voice's line in VoiceLibraryData.voices."""
    c = v["credit"]
    credit = f"VoiceCredit(source = {kt(c['source'])}, license = {kt(c['license'])}, donor = {'true' if c['donor'] else 'false'})"
    published = f", publishedName = {kt(v['published'])}" if v["published"] != v["name"] else ""
    return (f"        SharedVoice({kt(v['key'])}, {kt(v['name'])}, {kt(v['gender'])}, {kt(v['language'])}, "
            f"{kt(v['accent'])}, {credit}, {kt(v['attribution'])}, {kt(v['licence_id'])}, {kt(v['sha256'])}{published}),")


LINE_KEY = {
    "VoiceLibraryData.kt": re.compile(r'^\s*(?:SharedVoice\("(?P<voice>[a-z0-9_]+)"|"(?P<notice>[a-z0-9_]+)" to VoiceNotice\()'),
    "pocket-voices.md": re.compile(r"^\| `(?P<row>[a-z0-9_]+)` \|"),
}


def changed_lines(outputs, shipped):
    """For the dry run: each already shipped voice whose line in a generated file would change (name, gender,
    accent, credit, attribution, licence, recording, source link, change note), and any that would vanish."""
    report = []
    for path, text in outputs:
        pattern = LINE_KEY.get(path.name)
        if pattern is None:
            continue
        def lines(t):
            out = {}
            for line in t.splitlines():
                m = pattern.match(line)
                if m:
                    kind = m.lastgroup
                    out[(kind, m[kind])] = line.strip()
            return out
        old, new = lines(path.read_text() if path.exists() else ""), lines(text)
        for kind, key in sorted(set(old) & set(new)):
            if key in shipped and old[(kind, key)] != new[(kind, key)]:
                report += [f"  CHANGED {path.name} {kind} {key}:", f"    - {old[(kind, key)]}", f"    + {new[(kind, key)]}"]
        for kind, key in sorted(set(old) - set(new)):
            report.append(f"  GONE from {path.name}: {kind} {key}")
    return report or ["  no already shipped voice's line in the generated files changes"]


def diff_stat(outputs):
    """(file, "+added/-removed lines") against what the repo holds now."""
    import difflib
    for path, text in outputs:
        old = path.read_text().splitlines() if path.exists() else []
        d = list(difflib.unified_diff(old, text.splitlines(), lineterm="", n=0))
        plus = sum(1 for x in d if x.startswith("+") and not x.startswith("+++"))
        minus = sum(1 for x in d if x.startswith("-") and not x.startswith("---"))
        yield path, f"+{plus}/-{minus}"


def latents_estimate(voices, config, shipped_before):
    """The APK latents asset after build_latents.py with these voices (resync_dry_run.py's arithmetic)."""
    from resync_dry_run import scenario, mb, delta
    s = scenario(voices, json.loads((HERE / "latents.json").read_text()), config, shipped_before, config["featured"])
    return (f"  APK latents: {s['voices_before']} -> {s['voices_after']} voices, {mb(s['asset_before'])} -> "
            f"{mb(s['asset_after'])}; the APK grows {delta(s['apk_delta'])} (estimate; build_latents.py on the build machine "
            "writes the real asset)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--library", type=Path, default=Path.home() / "coding/data-curator/library")
    ap.add_argument("--keep-keys", action="store_true",
                    help="metadata only: keep exactly the voices library.json ships, recordings unchanged")
    ap.add_argument("--update-recordings", action="store_true",
                    help="with --keep-keys: also take the library's new recordings for those voices (needs a bundle rebuild)")
    ap.add_argument("--dry-run", action="store_true",
                    help="write nothing: print what the sync would ship, what in config.json's add can't ship and why, "
                         "and each already shipped voice whose generated line would change")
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
    listed_tsv = subprocess.run(["git", "-C", top, "show", f"HEAD:{config['release_list']}"], capture_output=True, text=True)
    check(listed_tsv.returncode == 0, f"no {config['release_list']} at data-curator HEAD: {listed_tsv.stderr.strip()}")
    release = release_list(listed_tsv.stdout)
    related = json.loads((lib / "related-languages.json").read_text())
    related = {k: v for k, v in related.items() if not k.startswith("_")}
    regions = config["accent_regions"]
    for region, langs in regions.items():
        check(REGION.match(region), f"accent_regions: bad region {region!r}")
        check(langs and all(LANG.match(x) for x in langs), f"accent_regions {region}: bad languages {langs!r}")
    previous = json.loads(JSON_OUT.read_text())["voices"] if JSON_OUT.exists() else []
    if args.keep_keys:
        check(previous, f"--keep-keys needs {JSON_OUT}")
    previous_keys = {v["key"] for v in previous}
    consent = json.loads((lib / "consent.json").read_text())
    overrides = config["recording_overrides"]
    for key, pin in overrides.items():
        check(set(pin) == {"clip_path", "sha256", "duration_s", "note"},
              f"recording_overrides {key}: needs exactly clip_path, sha256, duration_s and note")
        check(SHA.match(pin["sha256"]), f"recording_overrides {key}: bad sha256")
        check(pin["clip_path"].startswith(BUILD_HOST), f"recording_overrides {key}: clip_path {pin['clip_path']!r}")
        check(isinstance(pin["duration_s"], (int, float)) and pin["duration_s"] > 0, f"recording_overrides {key}: bad duration_s")
        check(pin["note"].strip(), f"recording_overrides {key}: say in note why the pin exists")
    held = config.get("held", {})
    withheld = config.get("withheld", {})
    for key, h in held.items():
        check(set(h) == {"status", "reason"} and h["status"] != "ready" and h["reason"].strip(),
              f"held {key}: needs exactly status (data-curator's, not ready) and reason")
        check(key in previous_keys,
              f"held {key}: the app doesn't ship it; held keeps a shipped voice, it never adds one (use add)")
        check(key in withheld,
              f"held {key}: a held voice leaves the build until Max clears it (#274): add it to config.json's withheld too")
    spoken = engine_languages(POCKET_LANGUAGES_KT.read_text())
    add = config.get("add", [])
    check(isinstance(add, list) and all(isinstance(k, str) for k in add), "add: a list of voice keys")
    check(len(add) == len(set(add)), "add: a key is listed twice")
    # The voices this sync ships: the ones the app ships now, plus config.json's `add` (not with --keep-keys).
    # A ready voice that is neither is left out (data-curator's ready set is far larger than the app's).
    wanted = previous_keys | (set() if args.keep_keys else set(add))
    new = set() if args.keep_keys else set(add) - previous_keys

    voices, skipped, pins, genders, manifests = [], [], [], {}, {}
    failed, held_now, unchosen, refused = [], [], 0, []   # failed: reasons; refused: the manifests behind them
    for f in sorted((lib / "voices").glob("*.json")):
        m = json.loads(f.read_text())
        if "clip_path" in m:
            m["clip_path"] = on_build_host(m["clip_path"])
        genders[m["key"]] = m["gender"]
        manifests[m["key"]] = m
    for key in sorted(new - set(manifests)):
        failed.append(f"{key}: no manifest in data-curator's library/voices at {commit}")
    lost = sorted(k for k in held if k in wanted and k not in manifests)
    check(not lost, f"held voices without a manifest at data-curator {commit} (ask data-curator): {', '.join(lost)}")
    for key, m in manifests.items():
        if key in held and key in wanted:
            check(m["status"] != "ready",
                  f"held {key} is ready again at data-curator {commit}: delete its held and withheld entries (it then ships "
                  "as a library voice) and rebuild the latents")
            check(m["status"] == held[key]["status"],
                  f"held {key}: data-curator {commit} says {m['status']!r}, held says {held[key]['status']!r}; "
                  "Max may have ruled: update the entry, or retire the voice if he ruled it out")
            held_now.append(key)
        elif m["status"] != "ready":
            if key in new:
                failed.append(f"{key}: {m['status']} at data-curator {commit}, not ready ({m.get('status_note', '')[:160]})")
            continue
        elif key not in wanted:
            unchosen += 1
            if args.keep_keys and key in add:
                skipped.append((key, "not shipped yet (--keep-keys)"))
            continue
        if key in config["exclude"]:
            check(key not in held, f"held {key} is also excluded in config.json: keep one of the two")
            if key in new:
                failed.append(f"{key}: excluded in config.json ({config['exclude'][key]})")
            else:
                skipped.append((key, config["exclude"][key]))
            continue
        if key in new and key in config.get("withheld", {}):
            failed.append(f"{key}: withheld in config.json ({config['withheld'][key]})")
            continue
        if key in new and m["language"] not in spoken:
            failed.append(f"{key}: recorded in {m['language']!r}, which no Pocket engine speaks, so no engine would offer it (#259)")
            continue
        if key in overrides:
            pins.append((key, m["sha256"], overrides[key]))
            m = pinned(m, overrides)
        problems = refusals(m, config, consent, rows, held=key in held)
        if problems and key in new:
            failed += problems
            refused.append(m)
            continue
        check(not problems, "\n".join(problems))
        voices.append(entry(m, config))
    if failed and not args.dry_run:
        sys.exit("config.json add: these voices can't ship (fix the list, or ask data-curator):\n  " + "\n  ".join(failed))
    # By the published name, so a display-name override moves nothing (#381 q2), or the sort name that keeps
    # a renamed voice's old place (#385).
    voices.sort(key=lambda v: (v["language"], v["sort_name"].lower(), v["key"]))
    keys = [v["key"] for v in voices]
    # A dry run goes on without the add voices that can't ship; the checks below leave out what got a WOULD FAIL line.
    listed = new - set(keys)
    check(len(keys) == len(set(keys)), "duplicate keys")
    stray = sorted(set(overrides) - set(keys) - listed)
    check(not stray, f"recording_overrides for voices the sync doesn't ship: {', '.join(stray)}")
    names = config.get("name_overrides", {})
    stray_names = sorted(k for k, n in names.items() if k not in keys and k not in listed or not str(n).strip())
    check(not stray_names, f"name_overrides for voices the sync doesn't ship, or empty: {', '.join(stray_names)}")
    published = config.get("published_names", {})
    stray_published = sorted(k for k, n in published.items() if k not in keys and k not in listed or not str(n).strip())
    check(not stray_published, f"published_names for voices the sync doesn't ship, or empty: {', '.join(stray_published)}")
    sort_names = config.get("sort_names", {})
    stray_sort = sorted(k for k, n in sort_names.items() if k not in keys and k not in listed or not str(n).strip())
    check(not stray_sort, f"sort_names for voices the sync doesn't ship, or empty: {', '.join(stray_sort)}")
    featured = config["featured"]
    for lang, key in featured.items():
        check(key in listed or any(v["key"] == key and v["language"] == lang for v in voices), f"featured {lang}: {key} isn't a ready {lang} voice")
        check(key not in withheld, f"featured {lang}: {key} is withheld, so no engine offers it; feature another voice or none")
    retired = config["retired"]
    live = set(keys) | set(config["kept"])
    for key, to in retired.items():
        check(key not in live, f"retired {key} is still shipped (library or kept)")
        check(to is None or to in keys or to in listed, f"retired {key}: replacement {to!r} isn't a shipped library voice")
        check(to not in withheld, f"retired {key}: replacement {to!r} is withheld, so no engine offers it")
        check(to is not None or genders.get(key) == "male",
              f"retired {key}: name a replacement; null (each engine's first man, else its default) is for a man's voice only")
        check(genders.get(key) != "female" or genders[to] != "male", f"retired {key} is a woman's voice: {to} is a man's")
    gone = sorted({v["key"] for v in previous} - live - set(retired))
    check(not gone, f"{', '.join(gone)} left the library; add each to config.json's held (status, reason: it stays until Max rules) "
                    "or retired (key -> replacement or null)")
    was = {v["key"]: v for v in previous}
    moved = [v for v in voices if v["key"] in was and (v["sha256"], v["clip_path"]) != (was[v["key"]]["sha256"], was[v["key"]]["clip_path"])]
    if args.keep_keys and not args.update_recordings:
        check(not moved, f"--keep-keys: {', '.join(v['key'] for v in moved)} changed recording; "
                         "take them with --update-recordings and rebuild the latents")
    kept = {k: manifests.get(k) for k in config["kept"] if k not in keys}
    no_manifest = sorted(k for k, m in kept.items() if m is None)
    check(not no_manifest, f"kept voices without a library manifest (their notice comes from it): {', '.join(no_manifest)}")
    stray_withheld = sorted(set(withheld) - set(keys) - set(kept))
    check(not stray_withheld, f"withheld voices the app doesn't carry (library or kept): {', '.join(stray_withheld)}")
    app_withheld = sorted(withheld)
    copyleft_kept = sorted(f"{k} ({m['licence']})" for k, m in kept.items() if k not in withheld and restricted(m["licence"]))
    check(not copyleft_kept, f"kept voices under a share-alike/non-commercial/no-derivatives licence: {', '.join(copyleft_kept)}; "
                             "no such voice ships (#253, #254)")
    # #259: a voice is offered by its clip's language's engine, the app's and plan.py's rule; the samples' prune reads it here.
    wrong = sorted(f"{k} (config.json {config['kept'][k].get('language')!r}, manifest {m['language']!r})"
                   for k, m in kept.items() if config["kept"][k].get("language") != m["language"])
    check(not wrong, f"kept voices whose language isn't their manifest's: {', '.join(wrong)}")
    # The consent trail (#276, Max 2026-11-27): data-curator curates the voices; the app ships exactly the `ship`
    # rows of its release list and judges no consent here. Every voice that ships (not withheld: a latent, offered
    # by its engine), library or kept, needs a ready manifest and a `ship` row, whose record is its trail
    # (VoiceLibraryData.consentRecords); config.json's consent_exceptions names the documented exceptions by key.
    # A kept voice that isn't ready (fm44, #274) must be withheld.
    exceptions = config.get("consent_exceptions", {})
    carried = set(keys) | set(kept)
    stray_exceptions = sorted(k for k in exceptions if k not in carried or k in withheld or k in release)
    check(not stray_exceptions, f"consent_exceptions for voices the app doesn't ship, or that have a release-list row "
                                f"(drop the exception): {', '.join(stray_exceptions)}")
    def untraced(k):
        if k in exceptions:
            return None
        status = manifests[k]["status"] if k in manifests else "no record"
        if status != "ready":
            return status
        row = release.get(k)
        return None if row and row["release"] == "ship" and row["record"].strip() else f"release list: {row['release'] if row else 'no row'}"
    missing_trail = sorted(f"{k} ({untraced(k)})" for k in carried if k not in withheld and untraced(k))
    check(not missing_trail, f"consent trail: these shipped voices have no ready data-curator record with a `ship` row in "
                             f"{config['release_list']} at {commit}: {', '.join(missing_trail)}; data-curator decides, not "
                             "the app (withhold them meanwhile)")
    trail = {k: exceptions[k] if k in exceptions else release[k]["record"] for k in sorted(carried) if k not in withheld}
    missing = sorted(k for k in list(keys) + list(kept) if k not in rows)
    check(not missing, f"no row in data-curator's {config['attribution_table']} for {', '.join(missing)}; "
                       "data-curator adds one (source link, change note) before the voice ships")
    shipped_notices = {k: rows[k] for k in sorted(list(keys) + list(kept))}
    # Changes whenever a shipped voice, a retirement or the ordering does: the app reseeds its voice rows on a new value.
    fingerprint = hashlib.sha256(json.dumps([voices, related, featured, retired, regions, app_withheld],
                                            sort_keys=True).encode()).hexdigest()[:16]

    json_text = (json.dumps({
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
        lines.append(kt_voice_line(v))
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
        "     * config.json's withheld voices (#203, #274): carried in code, offered by no engine, no latent in the",
        "     * APK. Data-curator doesn't mark most of them ready (Max clears them first); start-up moves what named",
        "     * one ([SharedVoices.offers]). Clearing one is a data flip: drop it from config.json, resync, rebuild the latents.",
        "     */",
        f"    val withheld: Set<String> = setOf({', '.join(kt(k) for k in app_withheld)})",
        "",
        "    /**",
        "     * The consent trail (#276, Max 2026-11-27: data-curator curates the voices): every voice that ships",
        "     * (not [withheld]) -> its record in data-curator's release list (a `ship` row of a ready voice at",
        "     * [SOURCE_COMMIT]), or its documented exception (config.json's consent_exceptions). The sync stops on",
        "     * a shipped voice without one; ConsentTrailTest checks every offered voice has an entry.",
        "     */",
        "    val consentRecords: Map<String, String> = mapOf(",
    ]
    for key, record in trail.items():
        lines.append(f"        {kt(key)} to {kt(record)},")
    lines += [
        "    )",
        "",
        "    /**",
        "     * Voices that left the library (key -> the key replacing it, null: each",
        "     * engine's first man, else its default; a man's voice only): their rows go and their aliases move",
        "     * ([SharedVoices.retiredVoices]).",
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
    kt_text = "\n".join(lines)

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
        "Each voice below is offered only by the Pocket engine of the language its",
        "recording is in (#259); one whose language has no Pocket engine is offered",
        "nowhere for now, but its latent ships, so its licence applies. Kept voices",
        "are marked * (see [pocket-tts.md](pocket-tts.md)).",
        "",
        "| Key | Name | Speaker's language | Licence | Credit | Source | Changes | Recording sha256 |",
        "|---|---|---|---|---|---|---|---|",
    ]
    rows_md = [(v["key"], credit_name(v), v["accent"] or v["language"], v["licence"], v["attribution"], v["sha256"]) for v in voices]
    for key, m in kept.items():
        lic = config["licences"].get(m["licence"], {"short": None})
        rows_md.append((key, m["display_name_proposed"] + " *", m["accent"] or m["language"], m["licence"],
                        strip_licence(m["credit"], m["licence"], lic["short"]), config["kept"][key]["sha256"]))
    for key, name, lang, licence, credit, sha in [r for r in rows_md if r[0] not in withheld]:
        n = shipped_notices[key]
        md.append(f"| `{key}` | {name} | {lang} | {licence} | {credit} | {n['source']} | "
                  f"{n['change'] or ''} | `{sha[:16]}…` |")
    md.append("")
    md_text = "\n".join(md)

    if args.dry_run:
        print(f"DRY RUN (nothing written): data-curator {commit}: {len(voices)} voices")
    else:
        for path, text in ((JSON_OUT, json_text), (KT_OUT, kt_text), (MD_OUT, md_text)):
            path.write_text(text)
        print(f"data-curator {commit}: {len(voices)} voices")
    added = [v for v in voices if v["key"] not in was]
    if added:
        promoted = [v["key"] for v in added if v["key"] in config["kept"]]
        print(f"  added {len(added)}: {', '.join(v['key'] for v in added)}")
        if promoted:
            print(f"    of them kept voices the library now lists, with the manifest's name and credit: {', '.join(promoted)}")
    groups = {}
    for key in sorted(held_now):
        groups.setdefault((held[key]["status"], held[key]["reason"]), []).append(key)
    for (status, reason), group in groups.items():
        print(f"  held ({status}) {', '.join(group)}: {reason}")
    if unchosen:
        print(f"  {unchosen} other ready voice(s) left out: not shipped and not in config.json's add")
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
    if args.dry_run:
        for why in failed:
            print(f"  WOULD FAIL {why}")
        outputs = ((JSON_OUT, json_text), (KT_OUT, kt_text), (MD_OUT, md_text))
        for line in changed_lines(outputs, set(was)):
            print(line)
        for v in added:
            print(f"  NEW {kt_voice_line(v).strip()}")
        if (HERE / "latents.json").exists():
            print(latents_estimate(voices, config, previous_keys))
            sized = [m for m in refused if SHA.match(m.get("sha256") or "") and isinstance(m.get("duration_s"), (int, float))]
            if sized:
                print(f"  if the {len(sized)} WOULD FAIL voice(s) with a clip were fixed too:")
                print(latents_estimate(voices + sized, config, previous_keys))
        print(f"  generated-file diff stat: {', '.join(f'{p.name} {n}' for p, n in diff_stat(outputs))}")

if __name__ == "__main__":
    main()
