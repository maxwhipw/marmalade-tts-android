#!/usr/bin/env python3
"""Rebuild the Pocket engine bundles without voices (#203, #202's option A). Build machine only.

Since #203 the voices ride in the APK as one shared latent each
(build_latents.py), and a language download carries only what turns a latent
into that language's voice embedding: the speaker projection at the end of its
`mimi_encoder` (`[32, 1024]` float32, `speaker_proj.npy`, 128 KB). So a voice
change never touches a download, and nothing on the phone runs the encoder.

For each extracted bundle in --src (pocket-tts-en, pocket-tts-de, ...; a v34
bundle, with its encoder):
  1. copies it to --out;
  2. writes `speaker_proj.npy` from its `mimi_encoder` (the weight of the
     graph's final MatMul, build_latents.projection) and checks it: shape
     [32, conditioning_dim], and the encoder carries the first bundle's
     weights beyond it (so the APK's latents, cut from one encoder, fit every
     language; build_latents.py checks that on every voice);
  3. deletes the encoder, `voices/` and `voice_cache/`;
  4. rewrites bundle.json: no `mimi_encoder` in `onnx_files`, no
     `predefined_voices` or `voice_sha256`, `speaker_projection` names the file;
  5. writes NOTICE.md: what the download holds, its model's credit and licence,
     and that it has no voice recordings or embeddings in it;
  6. packs <bundle>-v<date>.tar.gz reproducibly and writes sizes.json (archive
     size and sha256, installed size, the projection's sha256) and SHA256SUMS.
     Copied to bundles.json, it is what write_catalog.py reads.

usage: build_bundles.py --src DIR --out DIR --date 2026_11 [--jobs N] [bundle ...]
"""
import argparse, hashlib, json, os, shutil, subprocess, sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROJECTION = "speaker_proj.npy"

# The model credit each download's NOTICE.md gives (LicenseCatalog's pocket-*-weights entries say the same).
MODELS = {
    "pocket-tts-hi": ("Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS and trained with AI4Bharat "
                      "IndicVoices and Kathbath data (https://huggingface.co/saryps-labs/pocket-tts-hindi); "
                      "Mimi codec: \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)"),
    "pocket-tts-ja": ("Pocket TTS Japanese by takuma104 (https://huggingface.co/takuma104/pocket-tts-ja-cc), "
                      "based on \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)"),
}
KYUTAI = "\"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts)"
APP_NOTICES = "https://github.com/maxwhipw/marmalade-tts-android/blob/main/LICENSES/pocket-voices.md"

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
    check(host == "build-host", f"clip_path {clip_path!r} isn't on the build machine (build-host:)")
    return Path(os.path.expanduser(path))


def notice(name, spec):
    model = MODELS.get(name, KYUTAI)
    return "\n".join([
        f"# {name}",
        "",
        "A Pocket TTS language download for Marmalade TTS (https://github.com/maxwhipw/marmalade-tts-android).",
        "",
        f"- Model weights (`{spec['bundle_name']}`): {model}. Licence: CC BY 4.0",
        "  (https://creativecommons.org/licenses/by/4.0/). Converted to ONNX by Marmalade; parts are",
        "  quantized to 8-bit integers. Kyutai's Pocket TTS code is MIT.",
        f"- `{PROJECTION}`: this model's speaker projection (the last layer of its Mimi encoder), a",
        "  part of the same weights.",
        "",
        "This download contains no voice recordings and no voice embeddings. The app carries its",
        "voices; their speakers, credits, licences and sources are listed at",
        f"{APP_NOTICES}.",
        "",
    ])


def build(name, a, reference_fp):
    import numpy as np
    import onnx
    from build_latents import fingerprint, projection
    src, out = a.src / name, a.out / name
    if out.exists():
        shutil.rmtree(out)
    shutil.copytree(src, out)
    spec_path = out / "bundle.json"
    spec = json.loads(spec_path.read_text())
    encoder = out / spec["onnx_files"]["mimi_encoder"]
    model = onnx.load(str(encoder))
    node, w = projection(model)
    check(w.shape == (32, spec["conditioning_dim"]), f"{name}: speaker projection {w.shape}")
    check(fingerprint(model, node.input[1]) == reference_fp, f"{name}: encoder weights differ beyond the speaker projection")
    np.save(out / PROJECTION, w.astype("<f4"))

    encoder.unlink()
    for d in ("voices", "voice_cache"):
        shutil.rmtree(out / d, ignore_errors=True)
    del spec["onnx_files"]["mimi_encoder"]
    spec.pop("predefined_voices", None)
    spec.pop("voice_sha256", None)
    spec["speaker_projection"] = PROJECTION
    spec_path.write_text(json.dumps(spec, ensure_ascii=False, indent=2) + "\n")
    (out / "NOTICE.md").write_text(notice(name, spec))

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
        "speaker_projection_sha256": hashlib.sha256(w.astype("<f4").tobytes()).hexdigest(),
    }


def main():
    import onnx
    from build_latents import fingerprint, projection
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--date", required=True)
    ap.add_argument("--jobs", type=int, default=2)
    ap.add_argument("bundles", nargs="*")
    a = ap.parse_args()
    names = a.bundles or sorted(p.name for p in a.src.iterdir() if (p / "bundle.json").exists())
    first = sorted(p for p in a.src.iterdir() if (p / "bundle.json").exists())[0]
    spec = json.loads((first / "bundle.json").read_text())
    model = onnx.load(str(first / spec["onnx_files"]["mimi_encoder"]))
    reference_fp = fingerprint(model, projection(model)[0].input[1])
    a.out.mkdir(parents=True, exist_ok=True)
    with ProcessPoolExecutor(a.jobs) as pool:
        results = dict(pool.map(build, names, [a] * len(names), [reference_fp] * len(names)))
    sizes_path = a.out / "sizes.json"
    sizes = json.loads(sizes_path.read_text()) if sizes_path.exists() else {}
    sizes.update(results)
    sizes_path.write_text(json.dumps(sizes, indent=2) + "\n")
    (a.out / "SHA256SUMS").write_text("".join(f"{v['sha256']}  {v['archive']}\n" for _, v in sorted(sizes.items())))
    for name, r in sorted(results.items()):
        print(f"{name}: {r['size']:,} B archive, {r['installed']:,} B installed")


if __name__ == "__main__":
    main()
