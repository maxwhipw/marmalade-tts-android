#!/usr/bin/env python3
"""Build the small English Pocket downloads (#219): english_18m / 7m / 2m in the app's v35 layout. Build machine only.

Kyutai's small English models (pocket-tts 4.x, `kyutai/pocket-tts-without-voice-cloning` languages/english_{18m,7m,2m}_2026-10,
CC BY 4.0) were exported to ONNX for #174 (`~/scratch/ec166/small-pocket/bundles/`: tools/export_small.py, ONNX
matching PyTorch to ~2e-6). This turns those exports into downloads the app's PocketEngine reads, one per size; the
app picks a size with one value (`SmallPocket.SIZE`), so a size is only ever a different download.

For each size:
  1. reads the model's `speaker_proj_weight` and `bos_before_voice` from Kyutai's safetensors at the pinned revision
     by HTTP range reads (a few hundred KB, no full download; User-Agent marmalade-research-bot), and checks the
     export's bos_before_voice.npy equals Kyutai's exactly, so the graphs and the projection are the same weights;
  2. copies the graphs: tokenizer, text conditioner, flow_lm_main (int8 for 18m, fp32 for 7m and 2m: #174's
     precision choice), flow head and Mimi decoder (fp32), and writes `speaker_proj.npy` (float32 [32, d]): the
     APK's shared voice latents times it are this model's voices (#203);
  3. writes the app's bundle.json: width d as `conditioning_dim`, the 64-wide flow conditioning as
     `flow_conditioning_dim`, pocket-tts 4.x's stop rule (`eos_threshold` -1, `min_frames_before_eos` 6), no space
     padding, the decoder's ring axis (`mimi_ring_axis`: 2 here, its caches are [2,1,1000,heads,32]), the state
     manifests;
  4. refuses any voice encoder (Max on #174, 2026-11-10: Kyutai left cloning out of the small models, so their
     downloads carry finished voice data only): no `*encoder*` file, no graph that takes audio, no `mimi_encoder`
     in onnx_files;
  5. writes NOTICE.md, packs <name>-v<date>.tar.gz reproducibly, and records sizes in sizes.json and SHA256SUMS.

The archives are staged, never uploaded here.

usage: build_small_bundles.py --src ~/scratch/ec166/small-pocket/bundles --out DIR --date 2026_11 [18m 7m 2m]
needs: numpy, onnx
"""
import argparse, hashlib, json, shutil, struct, subprocess, sys, urllib.request
from pathlib import Path

import numpy as np

REVISION = "a7056f505a4a8ca72d8b5fb1440071d6f1a35739"
WEIGHTS = "https://huggingface.co/kyutai/pocket-tts-without-voice-cloning/resolve/{rev}/languages/{model}/model.safetensors"
UA = "marmalade-research-bot"
PROJECTION = "speaker_proj.npy"
# size -> (Kyutai model, flow_lm_main file in the export); #174's REPORT: an int8 main costs 7m/2m speaker similarity
SIZES = {
    "18m": ("english_18m_2026-10", "flow_lm_main_int8.onnx"),
    "7m": ("english_7m_2026-10", "flow_lm_main.onnx"),
    "2m": ("english_2m_2026-10", "flow_lm_main.onnx"),
}
APP_NOTICES = "https://github.com/maxwhipw/marmalade-tts-android/blob/main/LICENSES/pocket-voices.md"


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


def tensors(model, names):
    """The named float32 tensors of Kyutai's safetensors for [model], by range reads."""
    url = WEIGHTS.format(rev=REVISION, model=model)

    def read(a, b):
        req = urllib.request.Request(url, headers={"User-Agent": UA, "Range": f"bytes={a}-{b}"})
        with urllib.request.urlopen(req, timeout=60) as r:
            data = r.read()
        check(len(data) == b - a + 1, f"{model}: short read {a}-{b}")
        return data

    n = struct.unpack("<Q", read(0, 7))[0]
    header = json.loads(read(8, 8 + n - 1))
    out = {}
    for name in names:
        t = header[name]
        check(t["dtype"] == "F32", f"{model}: {name} is {t['dtype']}")
        a, b = t["data_offsets"]
        out[name] = np.frombuffer(read(8 + n + a, 8 + n + b - 1), "<f4").reshape(t["shape"])
    return out


def refuse_encoders(out, spec):
    import onnx
    check("mimi_encoder" not in spec["onnx_files"], "onnx_files names a mimi_encoder")
    for f in out.rglob("*"):
        check("encoder" not in f.name.lower(), f"{f.name}: no voice encoder may ship with a small model")
        if f.suffix == ".onnx":
            inputs = [i.name for i in onnx.load(str(f), load_external_data=False).graph.input]
            check("audio" not in inputs, f"{f.name} takes audio: an encoder")


def app_spec(src, name, size, main_file, d):
    e = json.loads((src / "bundle.json").read_text())
    check(e["model_revision"] == REVISION, f"{size}: exported from {e['model_revision']}")
    check(e["text_embedding_dim"] == d and e["lsd_steps"] == 1, f"{size}: unexpected export")
    for key, want in (("eos_threshold", -1.0), ("min_frames_before_eos", 6), ("temperature", 0.3),
                      ("pad_with_spaces_for_short_inputs", False), ("max_token_per_chunk", 50)):
        check(e[key] == want, f"{size}: {key} = {e[key]}, the app's rules assume {want}")
    # The decoder's attention ring: the cache axis holding mimi_ring_slots (2 here, 3 in the 100M exports).
    rings = {tuple(x["shape"]) for x in e["mimi_state_manifest"] if len(x["shape"]) == 5}
    axes = {i for shape in rings for i, n in enumerate(shape) if n == e["mimi_ring_slots"]}
    check(len(axes) == 1, f"{size}: decoder ring axis {axes} in {rings}")
    return {
        "bundle_name": name,
        "language": e["bundle_name"],
        "model": e["model"],
        "model_revision": REVISION,
        "sample_rate": e["sample_rate"],
        "frame_rate": e["frame_rate"],
        "samples_per_frame": e["samples_per_frame"],
        "latent_dim": e["latent_dim"],
        # The app's conditioning_dim is the transformer width (text embeddings, BOS, voice embeddings).
        "conditioning_dim": d,
        "flow_conditioning_dim": e["conditioning_dim"],
        "max_token_per_chunk": e["max_token_per_chunk"],
        "insert_bos_before_voice": e["insert_bos_before_voice"],
        "remove_semicolons": e["remove_semicolons"],
        "pad_with_spaces_for_short_inputs": False,
        "model_recommended_frames_after_eos": e["model_recommended_frames_after_eos"],
        "eos_threshold": e["eos_threshold"],
        "min_frames_before_eos": e["min_frames_before_eos"],
        "mimi_ring_axis": axes.pop(),
        "speaker_projection": PROJECTION,
        "quantization_variant": "main-int8" if "int8" in main_file else "fp32",
        "onnx_files": {
            "text_conditioner": "text_conditioner.onnx",
            "flow_lm_main": main_file,
            "flow_lm_flow": "flow_lm_flow.onnx",
            "mimi_decoder": "mimi_decoder.onnx",
        },
        "flow_lm_state_manifest": e["flow_lm_state_manifest"],
        "mimi_state_manifest": e["mimi_state_manifest"],
    }


def notice(name, model):
    return "\n".join([
        f"# {name}",
        "",
        "A small English Pocket TTS download for Marmalade TTS (https://github.com/maxwhipw/marmalade-tts-android).",
        "",
        f"- Model weights (`{model}`): \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts),",
        f"  revision {REVISION[:8]} of kyutai/pocket-tts-without-voice-cloning. Licence: CC BY 4.0",
        "  (https://creativecommons.org/licenses/by/4.0/). Converted to ONNX by Marmalade. Kyutai's Pocket TTS code is MIT.",
        f"- `{PROJECTION}`: this model's speaker projection, a part of the same weights.",
        "",
        "This download contains no voice recordings, no voice embeddings and no voice encoder. The app carries",
        f"its voices; their speakers, credits, licences and sources are listed at {APP_NOTICES}.",
        "",
    ])


def build(size, a):
    model, main_file = SIZES[size]
    src, name = a.src / model, f"pocket-tts-en-small-{size}"
    out = a.out / name
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    w = tensors(model, ["flow_lm.speaker_proj_weight", "flow_lm.bos_before_voice"])
    proj, bos = w["flow_lm.speaker_proj_weight"], w["flow_lm.bos_before_voice"]
    d = proj.shape[0]
    check(proj.shape == (d, 32) and bos.shape == (1, 1, d), f"{size}: shapes {proj.shape} {bos.shape}")
    exported_bos = np.load(src / "bos_before_voice.npy")
    check(np.array_equal(exported_bos.reshape(-1), bos.reshape(-1)), f"{size}: the export's BOS isn't Kyutai's at {REVISION[:8]}")
    for f in ("tokenizer.model", "text_conditioner.onnx", main_file, "flow_lm_flow.onnx", "mimi_decoder.onnx", "bos_before_voice.npy"):
        shutil.copy2(src / f, out / f)
    np.save(out / PROJECTION, np.ascontiguousarray(proj.T, "<f4"))
    spec = app_spec(src, name, size, main_file, d)
    (out / "bundle.json").write_text(json.dumps(spec, ensure_ascii=False, indent=2) + "\n")
    (out / "NOTICE.md").write_text(notice(name, model))
    refuse_encoders(out, spec)

    archive = a.out / f"{name}-v{a.date}.tar.gz"
    tar = subprocess.Popen(["tar", "--sort=name", "--owner=0", "--group=0", "--numeric-owner", "--mtime=@0",
                            "-C", str(a.out), "-cf", "-", name], stdout=subprocess.PIPE)
    with open(archive, "wb") as f:
        subprocess.run(["gzip", "-n", "-9"], stdin=tar.stdout, stdout=f, check=True)
    check(tar.wait() == 0, f"{name}: tar failed")
    return name, {
        "archive": archive.name,
        "sha256": sha256(archive),
        "size": archive.stat().st_size,
        "installed": sum(p.stat().st_size for p in out.rglob("*") if p.is_file()),
        "width": d,
        "speaker_projection_sha256": hashlib.sha256(np.ascontiguousarray(proj.T, "<f4").tobytes()).hexdigest(),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--date", required=True)
    ap.add_argument("sizes", nargs="*", default=list(SIZES))
    a = ap.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    results = dict(build(s, a) for s in a.sizes)
    sizes_path = a.out / "sizes.json"
    sizes = json.loads(sizes_path.read_text()) if sizes_path.exists() else {}
    sizes.update(results)
    sizes_path.write_text(json.dumps(sizes, indent=2) + "\n")
    (a.out / "SHA256SUMS").write_text("".join(f"{v['sha256']}  {v['archive']}\n" for _, v in sorted(sizes.items())))
    for name, r in sorted(results.items()):
        print(f"{name}: width {r['width']}, {r['size']:,} B archive, {r['installed']:,} B installed, sha256 {r['sha256']}")


if __name__ == "__main__":
    main()
