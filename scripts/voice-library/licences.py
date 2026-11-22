"""Which voice licences may ship (#254).

Three reasons keep a licence out, each from a different source:
  - Share-alike and other copyleft (CC BY-SA, NC-SA, GPL, ODbL): Max's ruling,
    2026-11-21 (#253). No such voice ships, as a reference recording or as a
    cloned voice: cloning one donor isn't transformative, so the licence
    follows the voice and its speech. data-curator blocked those 190 voices.
  - Non-commercial and research-only terms (CC BY-NC, ...): not that ruling,
    but the project's long-standing practice of shipping only material that
    allows commercial use (MMS-TTS and the NC Piper bases were left out for
    it). data-curator lists its NC voices as pending-max with commercial=false;
    this rule keeps them out until Max says otherwise.
  - No-derivatives (CC BY-ND, #254): every shipped clip is edited (trimmed,
    level-adjusted, resampled, encoded into a latent), which ND forbids.

Used by sync_library.py (it refuses to ship such a voice, #253), pre_upload_check.py
and release-smoke (both fail while one ships, #254). The app's unit gate mirrors
it in ShareAlikeVoicesTest; change both together. Standard library only.
"""
import re
from pathlib import Path

# Licence-name tokens that keep a voice out: CC's SA, NC and ND elements, the GPL
# family, ODbL (a share-alike database licence).
_TOKENS = {"SA", "NC", "ND", "GPL", "LGPL", "AGPL", "ODBL"}
_WORDS = re.compile(r"(?i)share[- ]?alike|\bnon[- ]?commercial|\bno[- ]?deriv|copyleft|research[- ](use[- ])?only")


def restricted(licence):
    """True when a voice under `licence` (a licence name or id as data-curator's manifests, config.json,
    VoiceLibraryData.kt or LICENSES/pocket-voices.md write it) may not ship: share-alike or copyleft,
    non-commercial or research-only, or no-derivatives. "CC BY-SA 4.0", "CC-BY-NC-SA-4.0", "CC BY-ND 4.0",
    "GPL-3.0-or-later" are; "CC BY 4.0", "CC0 1.0" and "Apache-2.0" aren't."""
    if not licence:
        return False
    tokens = {t.upper() for t in re.split(r"[^A-Za-z0-9]+", licence) if t}
    return bool(tokens & _TOKENS) or bool(_WORDS.search(licence))


def restricted_voices(licences):
    """key -> licence, for the voices in `licences` (key -> licence) whose licence may not ship."""
    return {k: v for k, v in sorted(licences.items()) if restricted(v)}


_MD_ROW = re.compile(r"(?m)^\| `([a-z0-9_]+)` \| [^|]* \| [^|]* \| ([^|]+) \|")
_KT_STR = r'("(?:[^"\\]|\\.)*"|null)'
_KT_VOICE = re.compile(r'SharedVoice\("([a-z0-9_]+)", .*license = ' + _KT_STR + r', donor = \w+\), ' + _KT_STR + ', ' + _KT_STR + r', "')


def licence_table(text):
    """LICENSES/pocket-voices.md (sync_library.py's licence table: every voice whose latent the APK
    carries, library and kept) -> key -> its Licence column. Raises ValueError on a row it can't read."""
    found = {key: licence.strip() for key, licence in _MD_ROW.findall(text)}
    rows = re.findall(r"(?m)^\| `([a-z0-9_]+)` \|", text)
    if len(rows) != len(found):
        raise ValueError(f"pocket-voices.md: unparsed rows {sorted(set(rows) - set(found))}")
    return found


def kotlin_licences(text):
    """VoiceLibraryData.kt (what the in-app licence screen lists) -> key -> "<licence id> / <short name>".
    Raises ValueError when a voice line doesn't parse, so a format change can't hide a voice."""
    found = {key: f"{lic_id.strip(chr(34))} / {short.strip(chr(34))}"
             for key, short, _attribution, lic_id in _KT_VOICE.findall(text)}
    lines = re.findall(r'SharedVoice\("([a-z0-9_]+)"', text)
    if len(lines) != len(found):
        raise ValueError(f"VoiceLibraryData.kt: unparsed voice lines {sorted(set(lines) - set(found))}")
    return found


KOTLIN_DATA = "app/src/main/java/app/marmalade/tts/data/VoiceLibraryData.kt"
LICENCE_TABLE = "LICENSES/pocket-voices.md"


def shipped_restricted(root):
    """key -> "<file>: <licence>" for every voice the app at `root` ships under a licence that may not
    ship, read from both places the licences are listed: LICENSES/pocket-voices.md (every voice whose
    latent the APK carries, kept ones included) and VoiceLibraryData.kt (the in-app licence screen).
    Empty when the build is clean."""
    root = Path(root)
    out = {}
    for name, read in ((LICENCE_TABLE, licence_table), (KOTLIN_DATA, kotlin_licences)):
        for key, licence in restricted_voices(read((root / name).read_text())).items():
            out.setdefault(key, []).append(f"{Path(name).name}: {licence}")
    return {k: "; ".join(v) for k, v in sorted(out.items())}
