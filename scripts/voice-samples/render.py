#!/usr/bin/env python3
"""Render the APK's voice audition samples (#204). Runs on the build machine.

  render.py emulator --apk app-fdroid-debug.apk --run <name> --out <dir> [--only <regex>] [--keep]
                     [--sideload <staged archive>=<engine dir>]...
  render.py encode --wavs <dir>/<name> --detector audioseal-det16.onnx [--assets <dir>] [--only <regex>]
  render.py prune [--assets <dir>]
  render.py level [--assets <dir>]

`emulator` boots this repo's headless emulator (scripts/emulator/emulator.sh,
its own AVD from config.json), installs the debug APK, and has the app render
every sampled voice's preview line through its own system TTS path
(VoiceSampleService: the engines at their defaults, Pocket at each voice's
locked temperature, #232, AudioSeal mark included),
then copies the WAVs and voices.json to <out>/<run>/. A run name already
rendered on a kept AVD renders only what is missing.

`encode` trims each WAV's edge silence (the head on AudioSeal's 20 ms grid,
and not at all where that weakens the mark), encodes it as Ogg Opus (config.json),
checks that the AudioSeal detector still finds the mark in the decoded Opus,
and writes app/src/main/assets/voice-samples/<engine>/<key>.opus plus
manifest.json. Any voice without a WAV, or a file the detector misses, fails
the run before anything is written. Files of voices no longer in the set are
deleted. With --only (#283) it encodes just the voices whose id matches (from an
`emulator --only` run) and adds them to the existing clips: every other file and
manifest row stays byte for byte, so adding a voice doesn't re-take the rest.
It ends with `level` over every clip.

`level` (#330) writes each clip's playback gain into the manifest (`gainDb`,
with the clip's own `lufs` and its `lufsPlayed`, and the top-level `level`): the
gain that brings the clip, through the app's preview chain (VoiceSampleLevel:
gain, PocketLimiter, PCM16, at 48 kHz; pocketpcm.py's exact port), to the level
live Pocket speech is solved at (PocketVoiceGainData.TARGET_LUFS), with gains.py's
solver. The clips stay byte for byte. Rerun it when that target moves
(VoiceSamplesTest fails until then); it is light (seconds a clip, on the hub).

`prune` (#259) drops the clips of voices an engine stopped offering because
the voice isn't recorded in that engine's language, or because the language
offers only some of its voices for now (#261, PocketLanguages.ONLY_VOICE_KEYS;
both the app's SharedVoices.offers), or because the language is hidden for now
(#264, HiddenLanguages.kt: Hindi, Chinese's Chaowen), or because the voice left
the app (#269, scripts/voice-library/config.json `retired`: Mary, Stephen), or because it is withheld from the build
(#274, config.json `withheld`: the voices Max hasn't cleared, which no engine offers), and nothing else: every other file and manifest row
stays byte for byte, so a removal needs no emulator. It reads each voice's
language from scripts/voice-library/library.json and config.json's `kept`,
and stops on a Pocket voice it has no language for. Standard library only.

Needs ffmpeg (libopus) on the PATH, numpy + onnxruntime for the detector, and
pyloudnorm for `level` (README.md).
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE.parent))
import hidden_languages  # noqa: E402
ASSETS = REPO / "app/src/main/assets/voice-samples"
PACKAGE = "app.marmalade.tts.debug"
SERVICE = f"{PACKAGE}/app.marmalade.tts.devbench.VoiceSampleService"


def load_config():
    return json.loads((HERE / "config.json").read_text())


# -- the emulator render --------------------------------------------------------------


def emulator(args, cfg):
    emu = cfg["emulator"]
    env = dict(os.environ, EMU_AVD=emu["avd"], EMU_PORT=str(emu["port"]))
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
    adb = [str(sdk / "platform-tools/adb"), "-s", f"emulator-{emu['port']}"]
    script = str(REPO / "scripts/emulator/emulator.sh")

    def sh(*cmd, **kw):
        return subprocess.run(cmd, check=True, text=True, env=env, **kw)

    if not (Path.home() / f".android/avd/{emu['avd']}.avd/config.ini").exists():
        sh("bash", script, "provision")
    sh("bash", script, "start")
    try:
        sh(*adb, "install", "-r", args.apk, stdout=subprocess.DEVNULL)
        for pair in args.sideload or []:
            sideload(adb, *pair.split("=", 1))
        sh(*adb, "logcat", "-c")
        start = [*adb, "shell", "am", "start-foreground-service", "-n", SERVICE, "--es", "run", args.run]
        if args.only:
            start += ["--es", "only", f"'{args.only}'"]
        sh(*start, stdout=subprocess.DEVNULL)
        done = wait_done(adb, emu["renderTimeoutMin"] * 60)
        print(done)
        out = Path(args.out) / args.run
        if out.exists():
            shutil.rmtree(out)
        out.mkdir(parents=True)
        tar = subprocess.run(
            [*adb, "exec-out", "run-as", PACKAGE, "tar", "c", "-C", f"files/bench/voice-samples/{args.run}", "."],
            check=True, capture_output=True,
        ).stdout
        subprocess.run(["tar", "x", "-C", str(out)], input=tar, check=True)
        print(f"copied {sum(1 for _ in out.rglob('*.wav'))} WAVs to {out}")
        if " failed=0 " not in done + " " or "error=" in done:
            sys.exit(f"the render reported failures: {done}")
    finally:
        if not args.keep:
            sh("bash", script, "stop")


def sideload(adb, archive, dest):
    """Extract a staged (not yet uploaded) archive into the debug app's `files/engines/<dest>`.

    Only an archive the app's catalog names by sha256: the installer then treats
    the directory as installed from the catalog (scripts/emulator/README.md).
    """
    if not re.fullmatch(r"[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*", dest or ""):
        sys.exit(f"--sideload {archive}={dest}: not an engine directory name")
    digest = hashlib.sha256(Path(archive).read_bytes()).hexdigest()
    catalog = "".join(p.read_text() for p in (REPO / "app/src/main/java/app/marmalade/tts/install").glob("*.kt"))
    if digest not in catalog:
        sys.exit(f"{archive}: sha256 {digest} is not in the app's install catalog")
    root = subprocess.run(["tar", "tzf", archive], check=True, capture_output=True, text=True).stdout.split("/", 1)[0]
    tmp = "/data/local/tmp/sideload.tar.gz"
    subprocess.run([*adb, "push", archive, tmp], check=True, stdout=subprocess.DEVNULL)
    subprocess.run([*adb, "shell", "chmod", "644", tmp], check=True)
    subprocess.run([*adb, "shell", "am", "force-stop", PACKAGE], check=True)
    script = (f"mkdir -p files/engines/{dest} && rm -rf files/engines/{dest} files/sideload && mkdir -p files/sideload "
              f"&& tar xzf {tmp} -C files/sideload && mv files/sideload/{root} files/engines/{dest} && rm -rf files/sideload")
    subprocess.run([*adb, "shell", f"run-as {PACKAGE} sh -c '{script}'"], check=True)
    subprocess.run([*adb, "shell", "rm", tmp], check=True)
    print(f"sideloaded {Path(archive).name} -> files/engines/{dest}", flush=True)


def wait_done(adb, timeout_s):
    """Echo the service's progress until its `done` line; that line."""
    deadline = time.time() + timeout_s
    seen = 0
    while time.time() < deadline:
        log = subprocess.run([*adb, "logcat", "-d", "-s", "VoiceSample:*"], capture_output=True, text=True).stdout
        lines = [l for l in log.splitlines() if "VoiceSample" in l]
        for line in lines[seen:]:
            if " ok " not in line:  # one line per voice is too much; installs, failures and totals aren't
                print(line, flush=True)
        seen = len(lines)
        for line in lines:
            if "VoiceSample: done" in line:
                return line.split("VoiceSample: ", 1)[1]
        time.sleep(10)
    sys.exit(f"no done line in {timeout_s // 60} min")


# -- encode ------------------------------------------------------------------------------


def read_wav(path):
    with wave.open(str(path)) as w:
        assert w.getnchannels() == 1 and w.getsampwidth() == 2, f"{path}: not 16-bit mono"
        return w.readframes(w.getnframes()), w.getframerate()


def peak_dbfs(pcm, rate, cfg):
    """The loudest window's level: a take below config's minPeakDbfs is near-silent (a failed render)."""
    import numpy as np

    x = np.frombuffer(pcm, dtype="<i2").astype(np.float64) / 32768.0
    win = max(1, rate * cfg["windowMs"] // 1000)
    n = max(1, len(x) // win)
    rms = np.sqrt((x[: n * win].reshape(n, -1) ** 2).mean(axis=1))
    return float(20 * np.log10(max(rms.max(), 1e-9)))


def trim_bounds(pcm, rate, cfg):
    """[start, end) samples of the speech: windows above the floor, plus lead and tail.

    A sound shorter than maxBlipMs after a silence of maxGapMs or more is a
    stray blip, not more of the line (#204: Pocket Japanese, up to 3 s of
    silence and then a click), and is cut. A longer one is speech: some
    voices pause 1.5 s between the line's two sentences.
    """
    import numpy as np

    x = np.frombuffer(pcm, dtype="<i2").astype(np.float64) / 32768.0
    win = max(1, rate * cfg["windowMs"] // 1000)
    n = len(x) // win
    if n == 0:
        return 0, len(x)
    rms = np.sqrt((x[: n * win].reshape(n, win) ** 2).mean(axis=1))
    db = 20 * np.log10(np.maximum(rms, 1e-9))
    floor = max(cfg["floorDbfs"], db.max() - cfg["belowPeakDb"])
    loud = np.nonzero(db > floor)[0]
    if len(loud) == 0:
        return 0, len(x)
    while True:
        gaps = np.nonzero((np.diff(loud) - 1) * cfg["windowMs"] >= cfg["maxGapMs"])[0]
        if len(gaps) == 0 or (loud[-1] - loud[gaps[-1] + 1] + 1) * cfg["windowMs"] >= cfg["maxBlipMs"]:
            break
        loud = loud[: gaps[-1] + 1]
    start = max(0, loud[0] * win - rate * cfg["leadMs"] // 1000)
    end = min(len(x), (loud[-1] + 1) * win + rate * cfg["tailMs"] // 1000)
    return int(start), int(end)


def to_opus(pcm, rate, dest, cfg):
    """16-bit mono PCM to Ogg Opus. Bit-exact flags: the same input gives the same bytes."""
    with tempfile.TemporaryDirectory() as d:
        src = Path(d) / "in.wav"
        with wave.open(str(src), "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(rate)
            w.writeframes(pcm)
        subprocess.run(
            ["ffmpeg", "-loglevel", "error", "-y", "-i", str(src), "-ac", "1",
             "-c:a", "libopus", "-b:a", cfg["bitrate"], "-vbr", "on",
             "-frame_duration", str(cfg["frameMs"]), "-application", cfg["application"],
             "-map_metadata", "-1", "-fflags", "+bitexact", "-flags:a", "+bitexact",
             "-f", "ogg", str(dest)],
            check=True,
        )


def decode16k(path):
    import numpy as np

    raw = subprocess.run(
        ["ffmpeg", "-loglevel", "error", "-i", str(path), "-ar", "16000", "-ac", "1", "-f", "s16le", "-"],
        check=True, capture_output=True,
    ).stdout
    return np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0


class Detector:
    """AudioSeal's detector (tools/watermark: audioseal-det16.onnx): share of frames marked, message bits that match."""

    MESSAGE = [int(b) for b in format(0x4D54, "016b")]

    def __init__(self, path):
        import onnxruntime as ort

        self.session = ort.InferenceSession(path, providers=["CPUExecutionProvider"])

    def __call__(self, x16):
        prob, msg = self.session.run(None, {"audio": x16.reshape(1, 1, -1)})
        bits = sum(int(b > 0.5) == m for b, m in zip(msg[0], self.MESSAGE))
        return float((prob > 0.5).mean()), bits


def encode(args, cfg):
    wavs = Path(args.wavs)
    assets = Path(args.assets)
    voices = json.loads((wavs / "voices.json").read_text())
    kept = {}
    if args.only:
        voices = [v for v in voices if re.search(args.only, v["id"])]
        if not voices:
            sys.exit(f"--only {args.only!r} matches no voice in voices.json")
        old = json.loads((assets / "manifest.json").read_text())
        if (old["trim"], old["opus"]) != (cfg["trim"], cfg["opus"]):
            sys.exit("the existing clips were trimmed or encoded with other settings than config.json's: re-encode them all")
        kept = {k: v for k, v in old["samples"].items() if k not in {v["id"] for v in voices}}
    blocked = withheld([v["id"] for v in voices])
    if blocked:
        sys.exit(f"the app listed voices that must not ship (voice-library config.json withheld): {blocked}")
    missing = [v["id"] for v in voices if not (wavs / wav_name(v["file"])).exists()]
    if missing:
        sys.exit(f"{len(missing)} voices have no WAV, e.g. {missing[:5]}")
    detect = Detector(args.detector)
    threshold = cfg["watermark"]["minFramesDetected"]
    quiet = [v["id"] for v in voices if peak_dbfs(*read_wav(wavs / wav_name(v["file"])), cfg["trim"]) < cfg["trim"]["minPeakDbfs"]]
    if quiet:
        sys.exit(f"{len(quiet)} near-silent takes: re-render them (delete their WAVs, `emulator --only`): {quiet}")
    samples, weak = {}, []
    with tempfile.TemporaryDirectory() as staging:
        staging = Path(staging)
        for i, v in enumerate(voices):
            pcm, rate = read_wav(wavs / wav_name(v["file"]))
            start, end = trim_bounds(pcm, rate, cfg["trim"])
            # The head cut starts on AudioSeal's 20 ms grid. Even so, cutting
            # the marked lead-in can cost the detector frames on a short
            # clip (#204: English Alba 0.96 with it, 1.0 without); then the
            # clip keeps its lead-in. The tail cut never mattered.
            start -= start % (rate // 50)
            dest = staging / v["file"]
            dest.parent.mkdir(parents=True, exist_ok=True)
            for head in (start, 0):
                to_opus(pcm[head * 2: end * 2], rate, dest, cfg["opus"])
                frames, bits = detect(decode16k(dest))
                if frames >= threshold:
                    break
            start = head
            if frames < threshold:
                weak.append((v["id"], round(frames, 3), bits))
            data = dest.read_bytes()
            samples[v["id"]] = {
                "file": v["file"],
                "text": v["text"],
                "sha256": hashlib.sha256(data).hexdigest(),
                "durationMs": round((end - start) * 1000 / rate),
                "headCutMs": round(start * 1000 / rate),
                "bytes": len(data),
                "watermark": {"frames": round(frames, 3), "bits": bits},
            }
            if i % 50 == 0:
                print(f"{i + 1}/{len(voices)} {v['id']} {len(data)} B frames={frames:.3f} bits={bits}", flush=True)
        if weak:
            sys.exit(f"{len(weak)} samples below {threshold} of frames marked: {weak[:10]}")
        short = [s for s in short_takes({**kept, **samples}, cfg["trim"]["minShareOfMedian"]) if s[0] in samples]
        if short:
            sys.exit(f"{len(short)} takes much shorter than their engine's others (half a line?): listen, "
                     f"then re-render or exclude: {short}")
        if args.only:
            shutil.copytree(staging, assets, dirs_exist_ok=True)
        else:
            if assets.exists():
                shutil.rmtree(assets)
            shutil.copytree(staging, assets)
    samples = {**kept, **samples}
    manifest = {
        "version": 1,
        "about": "Voice audition samples (#204), rendered by scripts/voice-samples/render.py: "
                 "each voice's PreviewLines line through the app's own system TTS at the engines' "
                 "defaults (Pocket at the voice's locked temperature, #232, else 0.3), AudioSeal-marked "
                 "by the app (0x4D54), edge silence trimmed, Ogg Opus.",
        "trim": cfg["trim"],
        "opus": cfg["opus"],
        "samples": dict(sorted(samples.items())),
    }
    set_levels(manifest, assets)
    (assets / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n")
    total = sum(s["bytes"] for s in samples.values())
    frames = sorted(s["watermark"]["frames"] for s in samples.values())
    print(f"wrote {len(samples)} samples, {total / 1e6:.2f} MB, watermark frames min={frames[0]} "
          f"median={frames[len(frames) // 2]}, to {assets}")


# -- the playback level (#330) --------------------------------------------------------

# What the app does to a clip when it plays it (VoiceSampleLevel): decode to 48 kHz PCM16, the manifest's gain in
# Float (PocketPcm.scale), PocketLimiter, PCM16. The clip itself is left as encoded (a re-encode would be a second
# lossy generation, and each new target another one).
PLAY_RATE = 48_000
GAIN_DATA = REPO / "app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceGainData.kt"
CHAIN = "48 kHz PCM16 -> gainDb (PocketPcm.scale) -> PocketLimiter -> PCM16 (VoiceSampleLevel)"


def app_target_lufs(path=GAIN_DATA):
    """The level the app's live Pocket speech is solved at: PocketVoiceGainData.TARGET_LUFS, so a preview and the
    voice's live speech meet wherever gains.py put the table (its TARGET_LUFS, or a run's --target)."""
    m = re.search(r"const val TARGET_LUFS: Float = (-?[0-9.]+)f", path.read_text())
    if not m:
        sys.exit(f"no TARGET_LUFS in {path}")
    return float(m.group(1))


def decode48k(path):
    """The clip as the app decodes it: 48 kHz mono PCM16, as floats in [-1, 1) (PCM16 / 32768, VoiceSampleLevel)."""
    import numpy as np

    raw = subprocess.run(
        ["ffmpeg", "-loglevel", "error", "-i", str(path), "-ar", str(PLAY_RATE), "-ac", "1", "-f", "s16le", "-"],
        check=True, capture_output=True,
    ).stdout
    return np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0


def lufs(x):
    import numpy as np
    import pyloudnorm

    return float(pyloudnorm.Meter(PLAY_RATE).integrated_loudness(np.asarray(x, np.float64)))


def solve_level(x, target):
    """(gain dB, the clip's own LUFS, its LUFS as played): the gain that brings the clip, through the app's playback
    chain, to target. gains.py's solver: tenths of a dB, within its tolerance, at most +24 dB."""
    import gains
    import pocketpcm

    own = lufs(x)
    gain, played, _ = gains.solve_gain(lambda g: lufs(pocketpcm.render(x, PLAY_RATE, g)), gains.start_gain(own, target), target)
    return gain, round(own, 2), round(played, 2)


def set_levels(manifest, assets, target=None):
    """Writes each sample's playback gain into the manifest (in place) and the level it was solved at."""
    sys.path.insert(0, str(HERE.parent / "voice-roster"))
    target = app_target_lufs() if target is None else target
    for i, (voice_id, s) in enumerate(sorted(manifest["samples"].items())):
        gain, own, played = solve_level(decode48k(assets / s["file"]), target)
        s.update({"gainDb": gain, "lufs": own, "lufsPlayed": played})
        print(f"{i + 1}/{len(manifest['samples'])} {voice_id} {own} LUFS {gain:+} dB -> {played}", flush=True)
    manifest["level"] = {"targetLufs": target, "rate": PLAY_RATE, "chain": CHAIN}


def level(args, cfg):
    """`level`: solve every clip's playback gain again (a new TARGET_LUFS); the clips stay byte for byte."""
    assets = Path(args.assets)
    path = assets / "manifest.json"
    manifest = json.loads(path.read_text())
    set_levels(manifest, assets)
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n")


def short_takes(samples, share):
    """Voices whose clip is under [share] of its engine's median length: a take that dropped part of the line."""
    by_engine = {}
    for voice_id, sample in samples.items():
        by_engine.setdefault(voice_id.split(":")[0], []).append(sample["durationMs"])
    medians = {engine: sorted(d)[len(d) // 2] for engine, d in by_engine.items()}
    return sorted((voice_id, sample["durationMs"]) for voice_id, sample in samples.items()
                  if sample["durationMs"] < share * medians[voice_id.split(":")[0]])


def withheld(voice_ids):
    """The Pocket voices among [voice_ids] that scripts/voice-library/config.json withholds (#203)."""
    keys = json.loads((REPO / "scripts/voice-library/config.json").read_text())["withheld"]
    return [v for v in voice_ids if v.startswith("pocket-tts") and v.split(":", 1)[1] in keys]


POCKET_ENGINE = re.compile(r"^pocket-tts-([a-z]{2,3})(?:-|$)")


def clip_languages(library=None, config=None):
    """Voice key -> the language its clip is recorded in: library.json's voices and config.json's `kept`."""
    vl = REPO / "scripts/voice-library"
    library = library or json.loads((vl / "library.json").read_text())
    config = config or json.loads((vl / "config.json").read_text())
    return {**{k: v["language"] for k, v in config["kept"].items()}, **{v["key"]: v["language"] for v in library["voices"]}}


def only_voice_keys():
    """Language -> the only voice keys its engine offers for now: PocketLanguages.kt's ONLY_VOICE_KEYS (#261)."""
    src = (REPO / "app/src/main/java/app/marmalade/tts/data/PocketLanguages.kt").read_text()
    table = re.search(r"ONLY_VOICE_KEYS: Map<String, Set<String>> =(.*?)(?:\n\s*\n|\Z)", src, re.S)  # to the blank line: any layout, emptyMap() too
    if table is None:
        sys.exit("PocketLanguages.kt has no ONLY_VOICE_KEYS table")
    return {m[0]: set(re.findall(r'"(\w+)"', m[1])) for m in re.findall(r'"(\w+)" to setOf\(([^)]*)\)', table.group(1))}


def retired_keys(config=None):
    """The voice keys that left the app: config.json's `retired` (#269: Mary, Stephen)."""
    config = config or json.loads((REPO / "scripts/voice-library/config.json").read_text())
    return set(config["retired"])


def left_the_app(voice_ids, retired):
    """The Pocket voice ids among [voice_ids] whose voice left the app (config.json `retired`), on any engine."""
    return [v for v in voice_ids if POCKET_ENGINE.match(v.split(":", 1)[0]) and v.split(":", 1)[1] in retired]


def off_language(voice_ids, languages, only=None):
    """The Pocket voice ids among [voice_ids] whose engine doesn't offer them: the voice isn't recorded in its
    engine's language (#259), or that language offers only some of its voices for now (#261, [only])."""
    only = only or {}
    out = []
    for voice_id in voice_ids:
        engine, key = voice_id.split(":", 1)
        m = POCKET_ENGINE.match(engine)
        if m is None:
            continue
        if key not in languages:
            sys.exit(f"{voice_id}: no language on record for {key} (library.json, config.json kept)")
        if languages[key] != m.group(1) or key not in only.get(m.group(1), {key}):
            out.append(voice_id)
    return out


def prune(args, cfg):
    assets = Path(args.assets)
    path = assets / "manifest.json"
    text = path.read_text()
    manifest = json.loads(text)
    if json.dumps(manifest, ensure_ascii=False, indent=1) + "\n" != text:
        sys.exit(f"{path} isn't in encode's layout: rewriting it would change more than the dropped rows")
    drop = left_the_app(manifest["samples"], retired_keys())
    drop += [v for v in withheld(manifest["samples"]) if v not in drop]
    drop += off_language([v for v in manifest["samples"] if v not in drop], clip_languages(), only_voice_keys())
    hidden, packs = hidden_languages.codes(REPO), hidden_languages.pack_languages(REPO)
    drop += [v for v in manifest["samples"] if v not in drop and hidden_languages.hides_voice(v, hidden, packs)]
    for voice_id in drop:
        (assets / manifest["samples"].pop(voice_id)["file"]).unlink()
    for d in sorted((p for p in assets.iterdir() if p.is_dir()), reverse=True):
        if not any(d.iterdir()):
            d.rmdir()
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n")
    print(f"dropped {len(drop)} samples of voices their engine no longer offers, that are withheld or that left the app; {len(manifest['samples'])} left")


def wav_name(opus_file):
    return re.sub(r"\.opus$", ".wav", opus_file)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    e = sub.add_parser("emulator")
    e.add_argument("--apk", required=True)
    e.add_argument("--run", required=True)
    e.add_argument("--out", required=True)
    e.add_argument("--only", help="regex on voice ids: install and render just these (the rest must be on the kept AVD)")
    e.add_argument("--keep", action="store_true", help="leave the emulator running")
    e.add_argument("--sideload", action="append", metavar="ARCHIVE=DIR",
                   help="a staged archive the catalog names, extracted to files/engines/DIR (repeatable)")
    c = sub.add_parser("encode")
    c.add_argument("--wavs", required=True)
    c.add_argument("--detector", required=True)
    c.add_argument("--assets", default=str(ASSETS))
    c.add_argument("--only", help="regex on voice ids: encode just these and add them to the existing clips")
    r = sub.add_parser("prune")
    r.add_argument("--assets", default=str(ASSETS))
    lv = sub.add_parser("level")
    lv.add_argument("--assets", default=str(ASSETS))
    args = p.parse_args()
    cfg = load_config()
    {"emulator": emulator, "encode": encode, "prune": prune, "level": level}[args.cmd](args, cfg)


if __name__ == "__main__":
    main()
