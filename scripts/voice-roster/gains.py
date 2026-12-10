#!/usr/bin/env python3
"""Pocket's output gain per engine x voice (#228, #285), solved so every voice plays at one loudness AFTER the
app's chain.

Writes app/.../engine/pocket/PocketVoiceGainData.kt, which PocketEngine applies to every sample, before the voice's
EQ, PocketLimiter and PCM16. Never edit that file by hand: rerun scripts/voice-roster/run.sh (which ends with this
script) after any change to the voices, the engines, the EQ or the limiter.

The rule, per voice x engine (#285): the gain, in 0.1 dB steps, whose output through the app's whole chain
(pocketpcm.render: gain, EQ, PocketLimiter, PCM16) measures at TARGET_LUFS within TOLERANCE_LU, on the roster's
cached renders: the median of the pair's 3 takes, each its own request, as limited.py measures them.
  The renders are at the voice's locked temperature (#284: PocketVoiceTemperatureData.kt, else 0.3, as the app plays
  it; Youfied at 1.0 is 0-3 LU louder than at 0.3) and the pair's EQ is the app's (#237).
  Before #285 the gain aimed the renders' level BEFORE the limiter at the target, so the limiter took 0-4 LU off
  some voices and the output spread 2.7 LU; solved after it, every offered pair lands within 0.1 LU.
  The solver starts from that old rule's gain (target minus the render's LUFS) and steps by secant: the limiter only
  takes loudness away, so the output rises with the gain, at most 1:1.
  A gain never passes MAX_BOOST_DB (a near-silent render is broken, not quiet); such a pair stays under the target.
A voice x engine without a whole measurement gets no entry, and so no gain.
PICKED_GAINS_DB replaces a solved gain where Max picked another by ear (#385): it wins over solved.json in the table.

TARGET_LUFS is the one place the level is chosen (Max picks it by ear, #285). --target overrides it for one run;
the generated Kotlin says which target it was solved at.

Two steps, because the solve needs the render cache (heavy-work box) and the table needs this checkout (hub):
  gains.py solve --results results.json --loudness loudness.json --cache CACHE --out solved.json [--target T]
                 [--workers 8]      (heavy-work box, the roster venv: numpy, scipy, pyloudnorm, soundfile)
  gains.py table --results results.json --loudness loudness.json --solved solved.json [--target T]
                 [--out PocketVoiceGainData.kt]      (hub)
`table` refuses a solved.json made at another target, from another loudness.json or with another limiter, and a
roster measured on other latents, downloads, EQ or temperatures than this checkout ships (a stale roster run):
rerun the roster first. PocketVoiceGainTest checks the latents and downloads in the unit tests.
"""
import argparse
import hashlib
import json
import math
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import pocketpcm  # noqa: E402

TARGET_LUFS = -15.0           # after the chain; Max picks the level by ear (#285)
TOLERANCE_LU = 0.1            # how close to the target the solved output must measure
CEILING_DBTP = -1.0           # what the limiter holds the output's true peak under
MAX_BOOST_DB = 24.0
# Max's picks of a gain other than the solved one: voice key -> {roster engine id: gain dB}.
PICKED_GAINS_DB = {
    # Final 2.0.0 listening pass, round 2 (#383, #385; ~/labs/_state/final200-r2.json, 2026-12-10, "gentle"): the
    # limiter took 2.6 LU off his solved 12.2 dB and he wasn't clear enough; 7.3 dB, the highest gain at which it
    # takes off at most 0.5 LU (final200_r2.py gentle_gain), plays him at about -18.3 LUFS instead of -15.
    "chujus": {"es": 7.3},
}
OUT = HERE.parents[1] / "app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceGainData.kt"
# pocketpcm's limiter settings: a solved.json made with others is stale (the output's loudness depends on them).
LIMITER = {"ceiling_dbfs": pocketpcm.CEILING_DBFS, "lookahead_ms": pocketpcm.LOOKAHEAD_MS,
           "release_ms": pocketpcm.RELEASE_MS, "detector_lag": pocketpcm.DETECTOR_LAG, "taps": pocketpcm.TAPS,
           "phases": list(pocketpcm.PHASES), "hann_half_width": pocketpcm.HANN_HALF_WIDTH}


def _plan():
    """plan.py reads this checkout's Kotlin when imported, so only `table` loads it (`solve` runs without the
    checkout, next to the render cache)."""
    import plan
    return plan


def start_gain(lufs, target=TARGET_LUFS):
    """The solver's first guess (and #233's whole rule): the gain that brings the render's own level to the target,
    as if nothing after it took loudness away."""
    return target - lufs


def solve_gain(measure, start_db, target=TARGET_LUFS, tol=TOLERANCE_LU, max_steps=16):
    """The table gain (a multiple of 0.1 dB, at most MAX_BOOST_DB) whose output loudness measure(gain_db) -> LUFS
    lands within tol of target. Returns (gain_db, its LUFS, how many gains it measured).

    Works in tenths of a dB, so the gain it measures last is exactly the table's. Every measured gain is under the
    target (lo) or over it (hi); the next guess is a secant step from the current one, kept strictly between the
    two. If no tenth lands within tol (two neighbours straddle the target), the nearer one wins; if the cap stays
    under the target, the cap."""
    cap = round(MAX_BOOST_DB * 10)
    seen = {}
    n = min(round(start_db * 10), cap)
    lo = hi = None
    for _ in range(max_steps):
        if n not in seen:
            seen[n] = measure(n / 10)
        got = seen[n]
        if abs(got - target) <= tol:
            break
        if got < target:
            lo = n if lo is None else max(lo, n)
            if n >= cap:
                break
        else:
            hi = n if hi is None else min(hi, n)
        if lo is not None and hi is not None and hi - lo <= 1:
            n = min((lo, hi), key=lambda k: abs(seen[k] - target))
            break
        near = sorted(seen, key=lambda k: abs(seen[k] - target))[:2]
        slope = 1.0
        if len(near) == 2 and seen[near[0]] != seen[near[1]]:
            slope = min(max((seen[near[0]] - seen[near[1]]) / ((near[0] - near[1]) / 10), 0.05), 1.0)
        nxt = min(round(n + (target - got) / slope * 10), cap)
        if lo is not None:
            nxt = max(nxt, lo + 1)
        if hi is not None:
            nxt = min(nxt, hi - 1)
        n = nxt
    return n / 10, seen[n], len(seen)


def gain_db(lufs, target=TARGET_LUFS):
    """#233's rule, kept for the start of the solve and for comparison: the render's level brought to the target
    before the limiter, at most MAX_BOOST_DB, rounded down to 0.1 dB."""
    g = min(start_gain(lufs, target), MAX_BOOST_DB)
    return math.floor(g * 10 + 1e-9) / 10


def whole(m):
    """A loudness.json entry the table can use: every take measured, LUFS and true peak known."""
    return bool(m) and m.get("lufs") is not None and m.get("true_peak") is not None and m.get("measured") == m.get("of")


def file_sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


# -- solve (heavy-work box) ---------------------------------------------------------------------------------------
CACHE = None


def _init(cache_dir):
    global CACHE
    CACHE = cache_dir


def pair_measure(takes, sr, shelf):
    """measure(gain_db) for one pair: the median LUFS of its takes through the app's chain, each its own request."""
    import loudness as L

    def measure(g):
        return L.pair_loudness([L.measure_pcm(pocketpcm.render(x, sr, g, shelf=shelf), sr) for x in takes])["lufs"]
    return measure


def _solve_pair(job):
    import soundfile as sf
    voice, engine, keys, lufs, shelf, target = job
    takes, sr = [], None
    for k in keys:
        pcm, sr = sf.read(str(Path(CACHE) / "renders" / f"{k}.wav"), dtype="float64", always_2d=True)
        takes.append(pcm.mean(axis=1).tolist())
    g, got, steps = solve_gain(pair_measure(takes, sr, tuple(shelf) if shelf else None), start_gain(lufs, target),
                               target)
    return voice, engine, {"gain_db": g, "lufs": got, "steps": steps,
                           "capped": g >= MAX_BOOST_DB and got < target - TOLERANCE_LU}


def solve(results, loudness, cache_dir, target, workers):
    """Every pair with a whole measurement -> solved.json's pairs."""
    from multiprocessing import Pool
    jobs = []
    for p in results["pairs"]:
        m = loudness["voices"].get(p["voice"], {}).get(p["engine"])
        if whole(m):
            jobs.append((p["voice"], p["engine"], p["keys"], m["lufs"], m.get("eq"), target))
    pairs = {}
    with Pool(workers, initializer=_init, initargs=(cache_dir,)) as pool:
        for i, (voice, engine, r) in enumerate(pool.imap_unordered(_solve_pair, jobs), 1):
            pairs.setdefault(voice, {})[engine] = r
            if i % 50 == 0:
                print(f"  {i}/{len(jobs)} pairs", flush=True)
    return pairs


# -- table (hub) --------------------------------------------------------------------------------------------------
def app_engine_names():
    return _plan().app_engine_names()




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


def solved_problems(solved, loudness_sha256, target):
    """Why solved.json doesn't fit this table (empty = it does): another target, loudness.json or limiter."""
    problems = []
    if solved.get("target_lufs") != target:
        problems.append(f"solved at {solved.get('target_lufs')} LUFS, the table wants {target}: rerun `gains.py solve --target {target:g}`")
    if solved.get("loudness_sha256") != loudness_sha256:
        problems.append("solved from another loudness.json than this one: rerun `gains.py solve`")
    if solved.get("limiter") != LIMITER:
        problems.append(f"solved with limiter {solved.get('limiter')}, pocketpcm's is {LIMITER}: rerun `gains.py solve`")
    return problems


def build_table(loudness, solved, results, latents, names):
    """engine name -> {voice key: gain dB}, for the voices the APK has a latent for, and the pairs whole() but not
    in solved.json (a problem: the solve missed them)."""
    table, missing = {}, []
    for e in results["engines"]:
        rows = {}
        for key in sorted(latents["voices"]):
            if not whole(loudness["voices"].get(key, {}).get(e["id"])):
                continue
            r = solved["pairs"].get(key, {}).get(e["id"])
            if r is None:
                missing.append(f"{key} on {e['id']}")
            else:
                rows[key] = PICKED_GAINS_DB.get(key, {}).get(e["id"], r["gain_db"])
        table[names[e["id"]]] = rows
    return table, missing


def spread_after(loudness, solved, table, results, names, target):
    """Per engine id, over the pairs the app offers: (LUFS range before any gain, range after the chain as solved,
    pairs off the target by more than TOLERANCE_LU, pairs held under it by the cap)."""
    out = {}
    for e in results["engines"]:
        before, after = [], []
        for key in table[names[e["id"]]]:
            if loudness["voices"][key][e["id"]].get("offered"):
                before.append(loudness["voices"][key][e["id"]]["lufs"])
                after.append(solved["pairs"][key][e["id"]])
        if before:
            lufs = [r["lufs"] for r in after]
            out[e["id"]] = (max(before) - min(before), max(lufs) - min(lufs),
                            sum(1 for x in lufs if abs(x - target) > TOLERANCE_LU), sum(1 for r in after if r["capped"]))
    return out


def kotlin(table, latents, engines, loudness, target):
    sha = {e["id"]: e["sha256"] for e in engines}
    names = app_engine_names()
    by_name = {names[i]: s for i, s in sha.items()}
    lines = [
        f"// GENERATED by scripts/voice-roster/gains.py from the voice roster's loudness.json",
        f"// (roster at {loudness.get('repo_commit')}, each voice at its locked temperature, else {loudness.get('temperature')}, "
        f"seed {loudness.get('seed')}).",
        f"// Solved at {target:g} LUFS after the chain (gain, EQ, PocketLimiter, PCM16), within {TOLERANCE_LU:g} LU:"
        " change gains.TARGET_LUFS (or --target).",
        "// Don't edit: rerun scripts/voice-roster/run.sh.",
        "package app.marmalade.tts.engine.pocket",
        "",
        "/**",
        " * Pocket's output gain per engine and voice, in dB (#228): the reference recordings' levels",
        " * carry into the clones, so without it voices differ by 10-17 LU. Each gain is solved so the",
        f" * voice's output after PocketLimiter measures {target:g} LUFS (#285), at most +{MAX_BOOST_DB} dB;",
        f" * PocketLimiter keeps the peaks under {CEILING_DBTP} dBTP. Where Max picked another gain by ear,",
        " * his pick replaces the solved one (gains.PICKED_GAINS_DB, #385: Chujus on Spanish).",
        " */",
        "internal object PocketVoiceGainData {",
        "",
        "    /** The loudness every voice measures at after the chain (#285). */",
        f"    const val TARGET_LUFS: Float = {target}f",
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


def main_solve(a):
    results = json.loads(Path(a.results).read_text())
    loudness = json.loads(Path(a.loudness).read_text())
    pairs = solve(results, loudness, a.cache, a.target, a.workers)
    doc = {"_generated": "by scripts/voice-roster/gains.py solve (#285): each pair's gain, solved through pocketpcm "
                         "so its output measures at target_lufs (median of its takes)",
           "target_lufs": a.target, "tolerance_lu": TOLERANCE_LU, "max_boost_db": MAX_BOOST_DB,
           "loudness_sha256": file_sha256(a.loudness), "limiter": LIMITER, "pairs": pairs}
    cache.write_atomic(a.out, json.dumps(doc, indent=1))
    rs = [r for by_engine in pairs.values() for r in by_engine.values()]
    off = [r for r in rs if abs(r["lufs"] - a.target) > TOLERANCE_LU]
    print(f"{len(rs)} pairs solved at {a.target:g} LUFS -> {a.out}; {sum(r['steps'] for r in rs)} measurements, "
          f"{len(off)} off by > {TOLERANCE_LU:g} LU ({sum(1 for r in rs if r['capped'])} at the +{MAX_BOOST_DB:g} dB cap)")


def main_table(a):
    P = _plan()
    results = json.loads(Path(a.results).read_text())
    loudness = json.loads(Path(a.loudness).read_text())
    solved = json.loads(Path(a.solved).read_text())
    latents = json.loads((HERE.parent / "voice-library/latents.json").read_text())
    engines = P.build_engines()
    names = app_engine_names()
    problems = (check_current(results, latents, engines) + eq_problems(loudness, results, names)
                + temperature_problems(loudness, P.locked_temperatures(), P.TEMPERATURE)
                + solved_problems(solved, file_sha256(a.loudness), a.target))
    table, missing = build_table(loudness, solved, results, latents, names)
    problems += [f"{m}: not in solved.json" for m in missing]
    if problems:
        raise SystemExit("gains.py: the measurements are stale; rerun scripts/voice-roster/run.sh first:\n  "
                         + "\n  ".join(problems))
    cache.write_atomic(a.out, kotlin(table, latents, engines, loudness, a.target))
    n = sum(len(r) for r in table.values())
    print(f"{n} voice x engine gains on {len(table)} engines, solved at {a.target:g} LUFS -> {a.out}")
    print(f"offered voices' loudness range per engine, renders -> after the chain "
          f"(pairs off the target by > {TOLERANCE_LU:g} LU, at the cap):")
    for eid, (b, aft, off, capped) in spread_after(loudness, solved, table, results, names, a.target).items():
        print(f"  {eid:9s} {b:5.1f} -> {aft:4.2f} LU  ({off}, {capped})")


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="step", required=True)
    for name in ("solve", "table"):
        sp = sub.add_parser(name)
        sp.add_argument("--results", required=True)
        sp.add_argument("--loudness", required=True)
        sp.add_argument("--target", type=float, default=TARGET_LUFS, help=f"LUFS after the chain (default {TARGET_LUFS:g})")
        if name == "solve":
            sp.add_argument("--cache", required=True, help="the roster's render cache")
            sp.add_argument("--out", required=True, help="solved.json")
            sp.add_argument("--workers", type=int, default=8)
        else:
            sp.add_argument("--solved", required=True, help="gains.py solve's output")
            sp.add_argument("--out", default=str(OUT))
    a = ap.parse_args()
    (main_solve if a.step == "solve" else main_table)(a)


if __name__ == "__main__":
    main()
