#!/usr/bin/env python3
"""Pocket's output gain per engine x voice (#228), from the voice roster's loudness measurements.

Reads the roster's results.json (which latents and download archives the renders used) and
loudness.json (each voice x engine's median LUFS and highest true peak, before any gain), and
writes app/.../engine/pocket/PocketVoiceGainData.kt, which PocketEngine applies to every sample
before it becomes PCM16. Never edit that file by hand: rerun scripts/voice-roster/run.sh (which
ends with this script) after any change to the voices or the engines.

The rule, per voice x engine (gain_db):
  measured at the voice's locked temperature (#284: PocketVoiceTemperatureData.kt, else 0.3, as the app plays it;
  a take at another temperature has another loudness: Youfied's at 1.0 is 0-3 LU louder than at 0.3);
  measured with the voice's EQ on where it has one (#237: export.py runs those takes through pocketpcm's high
  shelf, so a brighter voice isn't left louder than the rest);
  aim at TARGET_LUFS (-14, YouTube's and Spotify's playback level; Max picked it by ear in #233's
  A/B over -16; #228 used EBU R128's -23, too quiet next to other apps), but never boost more than MAX_BOOST_DB (a near-silent render is broken, not quiet);
  rounded down to 0.1 dB. Peaks don't hold the gain back any more: the app's look-ahead limiter
  (PocketLimiter, ported in pocketpcm.py) keeps every sample under CEILING_DBTP's -1 dBTP.
  MAX_BOOST_DB lets every offered pair reach the target (the quietest, iago on hi, needs +24.08, which rounds down to 24.0).
A voice x engine without a whole measurement gets no entry, and so no gain.

It refuses to write a table measured on other latents or other downloads than this checkout ships
(a stale roster run): rerun the roster first. PocketVoiceGainTest checks the same in the unit tests.

usage: gains.py --results results.json --loudness loudness.json [--out PocketVoiceGainData.kt]
"""
import argparse
import json
import math
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import plan as P  # noqa: E402
import pocketpcm  # noqa: E402

TARGET_LUFS = -14.0
CEILING_DBTP = -1.0           # what the limiter holds the output's true peak under
MAX_BOOST_DB = 24.0
OUT = P.KOTLIN / "engine/pocket/PocketVoiceGainData.kt"


def gain_db(lufs, target=TARGET_LUFS):
    """The gain for one voice x engine, in dB (see the module docstring)."""
    g = min(target - lufs, MAX_BOOST_DB)
    return math.floor(g * 10 + 1e-9) / 10


app_engine_names = P.app_engine_names


def check_current(results, latents, engines):
    """Problems that make the measurements stale for this checkout (empty = current)."""
    problems = []
    if results["plan"]["latents"]["sha256"] != latents["sha256"]:
        problems.append(f"latents.bin is {latents['sha256'][:12]}, the roster rendered {results['plan']['latents']['sha256'][:12]}")
    now = {e["id"]: e["sha256"] for e in engines}
    for e in results["engines"]:
        if now.get(e["id"]) != e["sha256"]:
            problems.append(f"{e['id']}: the catalog's download is {str(now.get(e['id']))[:12]}, the roster rendered {e['sha256'][:12]}")
    missing = set(now) - {e["id"] for e in results["engines"]}
    if missing:
        problems.append(f"the roster has no renders on {sorted(missing)}")
    return problems


def eq_problems(loudness, results, names):
    """Pairs measured with another EQ than the app gives them (pocketpcm.VOICE_EQ, mirrored in PocketVoiceEq.kt):
    their loudness is stale for this checkout (empty = current). #237: a voice with a shelf is measured through it."""
    problems = []
    for e in results["engines"]:
        for key, by_engine in loudness["voices"].items():
            m = by_engine.get(e["id"])
            if not m:
                continue
            want = list(pocketpcm.shelf_for(names[e["id"]], key) or []) or None
            if (m.get("eq") or None) != want:
                problems.append(f"{key} on {e['id']}: measured with EQ {m.get('eq')}, the app gives it {want}")
    return problems


def temperature_problems(loudness, locks, default):
    """Pairs measured at another temperature than the app samples the voice at (its lock, else default): their
    loudness is stale for this checkout (empty = current). A pair without its own records loudness.json's."""
    problems = []
    for key, by_engine in loudness["voices"].items():
        want = locks.get(key, default)
        for eid, m in by_engine.items():
            got = m.get("temperature", loudness.get("temperature"))
            if got != want:
                problems.append(f"{key} on {eid}: measured at temperature {got}, the app samples it at {want}")
    return problems


def build_table(loudness, results, latents, names):
    """engine name -> {voice key: gain dB}, for the voices the APK has a latent for."""
    table = {}
    for e in results["engines"]:
        rows = {}
        for key in sorted(latents["voices"]):
            m = loudness["voices"].get(key, {}).get(e["id"])
            if not m or m.get("lufs") is None or m.get("true_peak") is None or m.get("measured") != m.get("of"):
                continue
            rows[key] = gain_db(m["lufs"])
        table[names[e["id"]]] = rows
    return table


def spread_after(loudness, table, results, names):
    """Per engine id: (range before, range after, how many pairs stop short of the target by > 1 LU),
    over the pairs the app offers. LUFS and true peak move by exactly the gain."""
    out = {}
    for e in results["engines"]:
        gains = table[names[e["id"]]]
        before, after = [], []
        for key, g in gains.items():
            m = loudness["voices"][key][e["id"]]
            if m.get("offered"):
                before.append(m["lufs"])
                after.append(m["lufs"] + g)
        if before:
            out[e["id"]] = (max(before) - min(before), max(after) - min(after),
                            sum(1 for a in after if a < TARGET_LUFS - 1))
    return out


def kotlin(table, results, latents, engines, loudness):
    sha = {e["id"]: e["sha256"] for e in engines}
    names = app_engine_names()
    by_name = {names[i]: s for i, s in sha.items()}
    lines = [
        f"// GENERATED by scripts/voice-roster/gains.py from the voice roster's loudness.json",
        f"// (roster at {loudness.get('repo_commit')}, each voice at its locked temperature, else {loudness.get('temperature')}, "
        f"seed {loudness.get('seed')}). "
        "Don't edit: rerun scripts/voice-roster/run.sh.",
        "package app.marmalade.tts.engine.pocket",
        "",
        "/**",
        " * Pocket's output gain per engine and voice, in dB (#228): the reference recordings' levels",
        f" * carry into the clones, so without it voices differ by 10-17 LU. Aims at {TARGET_LUFS} LUFS",
        f" * (#233), at most +{MAX_BOOST_DB} dB; PocketLimiter keeps the peaks under {CEILING_DBTP} dBTP.",
        " */",
        "internal object PocketVoiceGainData {",
        "",
        f"    const val TARGET_LUFS: Float = {TARGET_LUFS}f",
        "",
        f"    const val CEILING_DBTP: Float = {CEILING_DBTP}f",
        "",
        "    /** latents.bin's sha256 when the voices were measured; PocketVoiceGainTest fails once it changes. */",
        f"    const val LATENTS_SHA256: String = \"{latents['sha256']}\"",
        "",
        "    /** Engine name -> sha256 of the download it was measured on. */",
        "    val measuredOn: Map<String, String> = mapOf(",
    ]
    lines += [f"        \"{n}\" to \"{by_name[n]}\"," for n in table]
    lines += ["    )", "", "    /** Engine name -> voice key -> gain in dB. A voice missing here plays at its own level. */",
              "    val gainsDb: Map<String, Map<String, Float>> = mapOf("]
    for name, rows in table.items():
        lines.append(f"        \"{name}\" to mapOf(")
        lines += [f"            \"{k}\" to {g:.1f}f," for k, g in rows.items()]
        lines.append("        ),")
    lines += ["    )", "}", ""]
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--results", required=True)
    ap.add_argument("--loudness", required=True)
    ap.add_argument("--out", default=str(OUT))
    a = ap.parse_args()
    results = json.loads(Path(a.results).read_text())
    loudness = json.loads(Path(a.loudness).read_text())
    latents = json.loads((HERE.parent / "voice-library/latents.json").read_text())
    engines = P.build_engines()
    problems = (check_current(results, latents, engines) + eq_problems(loudness, results, app_engine_names())
                + temperature_problems(loudness, P.locked_temperatures(), P.TEMPERATURE))
    if problems:
        raise SystemExit("gains.py: the roster's measurements are stale; rerun scripts/voice-roster/run.sh first:\n  "
                         + "\n  ".join(problems))
    names = app_engine_names()
    table = build_table(loudness, results, latents, names)
    cache.write_atomic(a.out, kotlin(table, results, latents, engines, loudness))
    n = sum(len(r) for r in table.values())
    print(f"{n} voice x engine gains on {len(table)} engines -> {a.out}")
    print(f"offered voices' loudness range per engine, before -> after (pairs > 1 LU under {TARGET_LUFS:g} LUFS):")
    for eid, (b, aft, short) in spread_after(loudness, table, results, names).items():
        print(f"  {eid:9s} {b:5.1f} -> {aft:4.1f} LU  ({short})")


if __name__ == "__main__":
    main()
