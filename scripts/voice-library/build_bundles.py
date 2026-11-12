#!/usr/bin/env python3
"""Rebuild Pocket engine bundles with the shared voice set (#175). Build machine only.

For each extracted bundle in --src (pocket-tts-en, pocket-tts-de, ...):
  1. copies it to --out;
  2. keeps the voices the app offers on that engine: config.json's `kept`
     voices for this bundle (Alba, #172's own) and every library voice
     (library.json, written by sync_library.py); deletes every other
     voices/*.wav and voice_cache/*.emb (the unconsented VCTK three);
  3. **the guard**: every kept WAV and every library clip must match its
     recorded sha256, or the build stops (Kyutai's language-folder "mary" is a
     VCTK speaker, p333; ours is donor 3973); a library voice's WAV in the
     source bundle is replaced by its clip, whatever recording it was;
  4. rewrites bundle.json's predefined_voices (the default voice first: the
     engine warms up with it) and records each voice's sha256 in `voice_sha256`;
  5. writes every voice's embedding with make_voice_cache.py from the bundle's
     own encoder, comparing the voices the old bundle had against their old
     embeddings where the old bundle's WAV is the same recording. Clips come
     at any rate (16, 22.05, 24, 44.1 and 48 kHz in the library today);
     make_voice_cache.py resamples them to 24 kHz exactly as PocketAudio does
     on the phone (2:1 averaging from 48 kHz, else linear),
     pinned by scripts/pocket-bundle/test_make_voice_cache.py and its Kotlin
     twin, PocketReferenceTest.resampleMatchesTheBundleBuilder;
  6. keeps a WAV only for the default voice (what the app's install check
     reads; --wavs all keeps every one), the rest ship as embeddings;
  7. packs <bundle>-v<date>.tar.gz reproducibly and writes sizes.json
     (archive size and sha256, installed size, each voice's recording sha256
     and bytes) and SHA256SUMS. Copied to bundles.json, it is what
     write_catalog.py and SharedVoicesTest read: the test fails when the app's
     voices or their recordings no longer match the built bundles (a resync
     without a rebuild).

usage: build_bundles.py --src DIR --out DIR --date 2026_11 [--wavs default|all] [--jobs N] [bundle ...]
"""
import argparse, hashlib, json, os, shutil, subprocess, sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
MAKE_CACHE = HERE.parent / "pocket-bundle/make_voice_cache.py"
DEFAULT_VOICE = {"pocket-tts-hi": "rasa_female", "pocket-tts-ja": "kurage"}  # else alba

# kyutai/tts-voices vctk/ clips behind Kyutai's language-folder presets (p333 is its
# "mary"; p303/p262/p244 the azelma/eponine/fantine older bundles carried). Never ship.
FORBIDDEN = {
    "a35b0468382218e9f37a9a7494d1e4b74deaf18d7ced22265b4e325bb55c183f": "VCTK p333 (Kyutai's 'mary')",
    "60e3d26cdf2efdec5df712152c839928f4d5522821e6554ae11fd96c57ab1026": "VCTK p303 (azelma)",
    "a13c27fb47627b05223691a0ef2974358a18c886e6c2f9d2762ff1d02c20926b": "VCTK p262 (eponine)",
    "5f07d4e2a3f20a15572aae885156b43ef3fc12ef3812996fd135680d9956448b": "VCTK p244 (fantine)",
}


def check(ok, message):
    """A guard that `python -O` can't skip, unlike assert."""
    if not ok:
        sys.exit(message)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def local(clip_path):
    host, _, path = clip_path.partition(":")
    check(host == \"build-host\", f"clip_path {clip_path!r} isn't on the build machine")
    return Path(os.path.expanduser(path))


def build(name, a, library, kept):
    src, out = a.src / name, a.out / name
    if out.exists():
        shutil.rmtree(out)
    shutil.copytree(src, out)
    old_cache = a.out / f".old-cache-{name}"
    if old_cache.exists():
        shutil.rmtree(old_cache)
    shutil.copytree(src / "voice_cache", old_cache)
    # An old embedding checks the new one only if it came from the same recording: drop those of
    # library voices whose source WAV is missing or another file (#187: the enhanced donor clips).
    for v in library:
        old_wav = src / "voices" / f"{v['key']}.wav"
        if not (old_wav.exists() and sha256(old_wav) == v["sha256"]):
            (old_cache / f"{v['key']}.emb").unlink(missing_ok=True)
    default = DEFAULT_VOICE.get(name, "alba")

    keep = {k: v["sha256"] for k, v in kept.items() if name in v["bundles"]}
    for v in library:
        keep[v["key"]] = v["sha256"]
    check(default in keep, f"{name}: default voice {default} not kept")
    for key, sha in keep.items():
        check(sha not in FORBIDDEN, f"{key}: recorded sha256 is {FORBIDDEN.get(sha)}")

    for f in list((out / "voices").glob("*.wav")) + list((out / "voice_cache").glob("*.emb")):
        if f.stem not in keep:
            f.unlink()
    # A kept voice ships the source bundle's WAV; a library voice's WAV is replaced by its
    # checked clip, so the source's copy (an older recording, #187) doesn't matter.
    for key in keep.keys() & kept.keys():
        wav = out / "voices" / f"{key}.wav"
        check(wav.exists(), f"{name}: kept voice {key} has no WAV in the source bundle")
        got = sha256(wav)
        check(got == keep[key], f"{name}/{key}.wav: sha256 {got} isn't the recorded {keep[key]}")
    for v in library:
        clip = local(v["clip_path"])
        got = sha256(clip)
        check(got == v["sha256"], f"{v['key']}: {clip} sha256 {got} isn't the manifest's {v['sha256']}")
        shutil.copyfile(clip, out / "voices" / f"{v['key']}.wav")
    for emb in (out / "voice_cache").glob("*.emb"):
        emb.unlink()

    spec_path = out / "bundle.json"
    spec = json.loads(spec_path.read_text())
    order = [default] + sorted(k for k in keep if k != default)
    spec["predefined_voices"] = order
    spec["voice_sha256"] = {k: keep[k] for k in order}
    spec_path.write_text(json.dumps(spec, ensure_ascii=False, indent=2) + "\n")

    log = subprocess.run([sys.executable, str(MAKE_CACHE), str(out), "--compare", str(old_cache)],
                         capture_output=True, text=True)
    (a.out / f"{name}.voice_cache.log").write_text(log.stdout + log.stderr)
    if log.returncode != 0:
        sys.exit(f"{name}: make_voice_cache failed, see {name}.voice_cache.log")
    shutil.rmtree(old_cache)

    per_voice = {}
    for key in order:
        wav, emb = out / "voices" / f"{key}.wav", out / "voice_cache" / f"{key}.emb"
        per_voice[key] = {"sha256": keep[key], "emb": emb.stat().st_size, "wav": wav.stat().st_size}
        if a.wavs == "default" and key != default:
            wav.unlink()

    archive = a.out / f"{name}-v{a.date}.tar.gz"
    tar = subprocess.Popen(["tar", "--sort=name", "--owner=0", "--group=0", "--numeric-owner", "--mtime=@0",
                            "-C", str(a.out), "-cf", "-", name], stdout=subprocess.PIPE)
    with open(archive, "wb") as f:
        subprocess.run(["gzip", "-n", "-9"], stdin=tar.stdout, stdout=f, check=True)
    check(tar.wait() == 0, f"{name}: tar failed")
    installed = sum(p.stat().st_size for p in out.rglob("*") if p.is_file())
    return name, {
        "archive": archive.name,
        "sha256": sha256(archive),
        "size": archive.stat().st_size,
        "installed": installed,
        "default_voice": default,
        "voices": per_voice,
        "wavs_shipped": [k for k in order if (out / "voices" / f"{k}.wav").exists()],
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--date", required=True)
    ap.add_argument("--wavs", choices=["default", "all"], default="default")
    ap.add_argument("--jobs", type=int, default=4)
    ap.add_argument("bundles", nargs="*")
    a = ap.parse_args()
    library = json.loads((HERE / "library.json").read_text())["voices"]
    kept = json.loads((HERE / "config.json").read_text())["kept"]
    names = a.bundles or sorted(p.name for p in a.src.iterdir() if (p / "bundle.json").exists())
    a.out.mkdir(parents=True, exist_ok=True)
    with ProcessPoolExecutor(a.jobs) as pool:
        results = dict(pool.map(build, names, [a] * len(names), [library] * len(names), [kept] * len(names)))
    sizes_path = a.out / "sizes.json"
    sizes = json.loads(sizes_path.read_text()) if sizes_path.exists() else {}
    sizes.update(results)
    sizes_path.write_text(json.dumps(sizes, indent=2) + "\n")
    (a.out / "SHA256SUMS").write_text("".join(f"{v['sha256']}  {v['archive']}\n" for _, v in sorted(sizes.items())))
    for name, r in sorted(results.items()):
        print(f"{name}: {r['size']:,} B archive, {r['installed']:,} B installed, {len(r['voices'])} voices")


if __name__ == "__main__":
    main()
