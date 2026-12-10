#!/usr/bin/env python3
"""Build the shared Pocket voice latents the APK carries (#203, #202's option A). Build machine only.

Every Pocket language's `mimi_encoder` is one graph that ends in a bias-free
`MatMul(latent, W)`, where W is the language's `[32, 1024]` speaker projection
(`val_419`). So a voice's embedding in any language is one shared `[frames, 32]`
latent times that language's W: the APK ships the latents once (~16 KB a voice),
and each language download ships only its W (`speaker_proj.npy`, build_bundles.py).

For every voice the app ships (library.json, plus config.json's `kept` voices on
any engine, minus `withheld`, which the app may still list but can't speak):
  1. the guard: its clip's sha256 must match the recorded one, and no VCTK clip
     (build_bundles.FORBIDDEN);
  2. the clip is prepared exactly as the app prepares a reference
     (make_voice_cache.preprocess) and run through the encoder graph cut just
     before that last MatMul, twice (the two runs must be bit-identical);
  3. **the check, every voice x every language in --src**: latent x that
     language's W must equal the language's embedding, either the source
     bundle's shipped `voice_cache/<key>.emb` (when its bundle.json records the
     same recording) or that language's whole encoder run on the clip, to
     --tolerance (max abs difference over the embedding's peak; #202 measured
     4.7e-7). A clip not at the model's rate is checked against the whole
     encoder: the shipped .embs were baked with the resampler before #229's.
     Before that, every language's encoder must carry the same weights
     as the first one, W aside, so cutting one encoder fits them all.

Writes (all generated, commit them):
  app/src/main/assets/pocket-voices/latents.bin
      every latent, float32 little-endian, [frames, 32] each, keys in sorted order
  app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceLatentsData.kt
      key -> byte offset and frames (what the app reads)
  scripts/voice-library/latents.json
      the same plus each latent's sha256 and recording sha256, and the check's
      worst difference per language (what the tests and pre_upload_check read)
  app/src/test/resources/pocket/latent-golden.json
      a few real embedding values (a shipped .emb, or the whole encoder's output
      when the clip isn't at the model's rate) and the W columns behind them, so a
      JVM test checks the APK's latents against real embeddings

Rerun it with every voice change (after sync_library.py); bundles don't change.

usage: build_latents.py --src DIR [--tolerance 1e-5]
needs: numpy, onnx, onnxruntime
"""
import argparse, hashlib, json, os, struct, sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
from onnx import numpy_helper

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "pocket-bundle"))
sys.path.insert(0, str(HERE))
from make_voice_cache import preprocess, read_emb, read_wav  # noqa: E402
from build_bundles import FORBIDDEN, check, local, sha256  # noqa: E402

ASSET = "pocket-voices/latents.bin"
BIN_OUT = ROOT / "app/src/main/assets" / ASSET
KT_OUT = ROOT / "app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceLatentsData.kt"
JSON_OUT = HERE / "latents.json"
GOLDEN_OUT = ROOT / "app/src/test/resources/pocket/latent-golden.json"
GOLDEN = {"voices": ["alba", "kurage", "mahiro"], "columns": 8}   # matsukaze left with his latent (#385)


def shipped_voices(library, config):
    """key -> (clip path on this machine, recording sha256): library voices, then kept ones, minus withheld."""
    withheld = config.get("withheld", {})
    voices = {v["key"]: (v["clip_path"], v["sha256"]) for v in library if v["key"] not in withheld}
    for key, k in config["kept"].items():
        if key in voices or key in withheld:
            continue
        check("clip_path" in k, f"kept {key}: needs a clip_path (or a withheld entry)")
        voices[key] = (k["clip_path"], k["sha256"])
    return dict(sorted(voices.items()))


def projection(model):
    """(the final MatMul node, its [32, D] weight) of an encoder whose output is `latents`."""
    g = model.graph
    out = g.output[0].name
    node = next(n for n in g.node if out in n.output)
    check(node.op_type == "MatMul", f"encoder output {out} comes from {node.op_type}, not MatMul")
    inits = {i.name: i for i in g.initializer}
    check(node.input[1] in inits, "the last MatMul's weight isn't an initializer")
    w = numpy_helper.to_array(inits[node.input[1]]).astype(np.float32)
    check(w.ndim == 2 and w.shape[0] == 32, f"speaker projection shape {w.shape}")
    return node, w


def fingerprint(model, skip):
    """The encoder's weights minus `skip`: the multiset of its float initializers' contents. Names and
    shape constants may differ (the Hindi and Japanese exports fold a few reshape shapes into
    constants); the per-voice check against each language's embeddings covers the computation."""
    return sorted(hashlib.sha256(numpy_helper.to_array(i).tobytes()).hexdigest()
                  for i in model.graph.initializer
                  if i.name != skip and i.data_type == onnx.TensorProto.FLOAT)


def cut(model):
    """The encoder ending at the latent (the last MatMul's input), as serialized bytes."""
    m = onnx.ModelProto()
    m.CopyFrom(model)
    node, _ = projection(m)
    latent = node.input[0]
    m.graph.node.remove(node)
    weight = next(i for i in m.graph.initializer if i.name == node.input[1])
    m.graph.initializer.remove(weight)
    del m.graph.output[:]
    m.graph.output.append(onnx.helper.make_tensor_value_info(latent, onnx.TensorProto.FLOAT, None))
    return m.SerializeToString()


def session(model_bytes):
    so = ort.SessionOptions()
    so.intra_op_num_threads = so.inter_op_num_threads = 1
    so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    return ort.InferenceSession(model_bytes, so, providers=["CPUExecutionProvider"])


def run(sess, pcm):
    out = sess.run(None, {"audio": pcm.reshape(1, 1, -1).astype(np.float32)})[0]
    return np.ascontiguousarray(out[0], dtype=np.float32)


def kt_file(voices, size):
    lines = [
        "// GENERATED by scripts/voice-library/build_latents.py. Don't edit: rerun the script.",
        "package app.marmalade.tts.engine.pocket",
        "",
        "/** Where each shared Pocket voice's latent sits in the APK's [ASSET] (#203). */",
        "internal object PocketVoiceLatentsData {",
        "",
        f'    const val ASSET: String = "{ASSET}"',
        "",
        f"    const val SIZE_BYTES: Long = {size}L",
        "",
        "    /** key -> byte offset and frames of its float32 `[frames, 32]` latent. */",
        "    val voices: Map<String, PocketVoiceLatent> = mapOf(",
    ]
    for key, v in voices.items():
        lines.append(f'        "{key}" to PocketVoiceLatent({v["offset"]}, {v["frames"]}),')
    lines += ["    )", "}", ""]
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--src", type=Path, required=True, help="extracted bundles with mimi_encoder.onnx (and voice_cache/)")
    ap.add_argument("--tolerance", type=float, default=1e-5)
    a = ap.parse_args()
    library_json = json.loads((HERE / "library.json").read_text())
    config = json.loads((HERE / "config.json").read_text())
    voices = shipped_voices(library_json["voices"], config)

    bundles = sorted(p for p in a.src.iterdir() if (p / "bundle.json").exists())
    check(bundles, f"no bundles in {a.src}")
    langs = {}
    for b in bundles:
        spec = json.loads((b / "bundle.json").read_text())
        model = onnx.load(str(b / spec["onnx_files"]["mimi_encoder"]))
        node, w = projection(model)
        langs[b.name] = {"dir": b, "spec": spec, "model": model, "w": w, "fp": fingerprint(model, node.input[1])}
    first = langs[bundles[0].name]
    for name, l in langs.items():
        check(l["fp"] == first["fp"], f"{name}'s encoder weights differ from {bundles[0].name}'s beyond the speaker projection")
        check(l["spec"]["sample_rate"] == first["spec"]["sample_rate"], f"{name}: another sample rate")
    print(f"{len(langs)} encoders: the same weights, only the speaker projection differs", flush=True)

    cut_sess = session(cut(first["model"]))
    full = {}  # whole encoders, opened only when a language has no shipped .emb to check against
    blob, entries, worst = bytearray(), {}, {name: 0.0 for name in langs}
    golden = {"columns": GOLDEN["columns"], "projections": {}, "embeddings": []}
    for key, (clip_path, rec_sha) in voices.items():
        check(rec_sha not in FORBIDDEN, f"{key}: recorded sha256 is {FORBIDDEN.get(rec_sha)}")
        clip = local(clip_path)
        got = sha256(clip)
        check(got == rec_sha, f"{key}: {clip} sha256 {got} isn't the recorded {rec_sha}")
        pcm = preprocess(clip, first["spec"])
        # A .emb baked before #229 resampled this clip another way; only a clip at the model's rate
        # (no resampling) still matches one.
        at_model_rate = read_wav(clip)[1] == first["spec"]["sample_rate"]
        lat, again = run(cut_sess, pcm), run(cut_sess, pcm)
        check(np.array_equal(lat, again), f"{key}: two encodes differ (not deterministic)")
        check(lat.ndim == 2 and lat.shape[1] == 32, f"{key}: latent shape {lat.shape}")
        line = []
        for name, l in langs.items():
            emb_file = l["dir"] / "voice_cache" / f"{key}.emb"
            if at_model_rate and emb_file.exists() and l["spec"].get("voice_sha256", {}).get(key) == rec_sha:
                ref, how = read_emb(emb_file, l["spec"]["conditioning_dim"]), "emb"
            else:
                if name not in full:
                    full[name] = session(l["model"].SerializeToString())
                ref, how = run(full[name], pcm), "enc"
            mine = lat @ l["w"]
            check(mine.shape == ref.shape, f"{key}/{name}: {mine.shape} vs {ref.shape}")
            rel = float(np.abs(mine - ref).max() / np.abs(ref).max())
            check(rel <= a.tolerance, f"{key}/{name}: latent x projection is {rel:.3g} off the {how} (tolerance {a.tolerance})")
            worst[name] = max(worst[name], rel)
            line.append(f"{name[-2:]} {rel:.1e}{'' if how == 'emb' else '*'}")
            if key in GOLDEN["voices"] and key in l["spec"].get("predefined_voices", []):
                cols = GOLDEN["columns"]
                golden["projections"].setdefault(name, l["w"][:, :cols].astype(float).tolist())
                for frame in (0, ref.shape[0] - 1):
                    golden["embeddings"].append({"voice": key, "engine": name, "frame": frame,
                                                 "values": ref[frame, :cols].astype(float).tolist()})
        raw = lat.astype("<f4").tobytes()
        entries[key] = {"offset": len(blob), "frames": int(lat.shape[0]),
                        "sha256": hashlib.sha256(raw).hexdigest(), "recording_sha256": rec_sha}
        blob += raw
        print(f"{key:14} {len(pcm) / first['spec']['sample_rate']:5.2f} s {lat.shape[0]:4d} frames  " + "  ".join(line), flush=True)

    BIN_OUT.parent.mkdir(parents=True, exist_ok=True)
    BIN_OUT.write_bytes(bytes(blob))
    KT_OUT.parent.mkdir(parents=True, exist_ok=True)
    KT_OUT.write_text(kt_file(entries, len(blob)))
    JSON_OUT.write_text(json.dumps({
        "_generated": "by scripts/voice-library/build_latents.py; do not edit",
        "library_commit": library_json["source_commit"],
        "asset": ASSET, "dim": 32, "dtype": "float32 little-endian",
        "size": len(blob), "sha256": hashlib.sha256(blob).hexdigest(),
        "withheld": sorted(config.get("withheld", {})),
        "checked_against": {name: {"weights": l["spec"].get("bundle_name", ""),
                                   "projection_sha256": hashlib.sha256(l["w"].astype("<f4").tobytes()).hexdigest(),
                                   "worst_relative_difference": worst[name]} for name, l in langs.items()},
        "voices": entries,
    }, indent=2) + "\n")
    GOLDEN_OUT.parent.mkdir(parents=True, exist_ok=True)
    GOLDEN_OUT.write_text(json.dumps(golden) + "\n")
    print(f"{len(entries)} voices, {len(blob):,} bytes -> {BIN_OUT.relative_to(ROOT)}; "
          f"worst difference {max(worst.values()):.2g} ({'*' if full else 'all'} checked against "
          f"{'shipped .emb' if not full else 'shipped .emb, * = a whole-encoder run'})")


if __name__ == "__main__":
    main()
