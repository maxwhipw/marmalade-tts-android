# German Pocket download from data-curator's Thorsten fine-tune (#261)

Builds the German Pocket engine download that ships in 2.0.0 from data-curator #192's fine-tune: run 2 (`rnew`, 30 %
Thorsten, 70 % CML-TTS German replay), **checkpoint 1000** (Max's pick, 2026-11-27), with the **EMA** weights every
lab render used. Same recipe as the shipped `pocket-tts-de-v2026_11b` (#68's build, #203's layout), which `run.sh base`
rebuilds byte for byte from Kyutai's released German 6L: the recipe check. The German twin of
[`../pocket-ja-finetune/`](../pocket-ja-finetune/README.md) (#258); `build_bundle.py`, `ckpt_to_safetensors.py`,
`edit_cache.py` and the exporter venv are shared from there.

Heavy-work box only, after the gatekeeper's GO, inside `flock -o ~/.cache/tts-heavy.lock`:

```
rsync scripts/ to the heavy-work box's ~/build/tts/c261-work/repo/scripts/, and app/src/main/assets/pocket-voices/latents.bin to
      the same path under repo/ (the APK voices)
rsync the shipped pocket-tts-de-v2026_11b.tar.gz (hub: ~/coding/scratch/c203/release/) to c261-work/
rsync v27's mimi_decoder_dyncache.onnx and mimi_encoder.onnx (hub: ~/coding/scratch/pocket-v27-38/v27-tree/pocket-tts-en/)
      to c261-work/v27/
rsync a pocket-tts-onnx-export clone at b25d4a7 + the diff (hub: ~/coding/scratch/pocket-langs-68/tools/) to c261-work/exporter/
run.sh all          # or stages in order: run.sh setup base convert ft parity score
```

| stage | what |
|---|---|
| setup | exporter venv and exporter checks as #258; sha256 of the shipped archive, Kyutai's German 6L (`9fe42605…`, rev 1e08e6a2), #192's starting weights (`42b96797…`: that 6L with Silencio-2's Mimi encoder, #147), the tokenizer (`b3d6fb75…`) and v27's decoder and encoder |
| base | exports the released German 6L and rebuilds the shipped archive (`83587c59…`) with v27's decoder; also the same with the export's own decoder (`base-own/`, parity only) |
| convert | `ckpt_to_safetensors.py` with #192's trainer venv: checkpoint sha256, tensor equality with the model #192's renderer loads, per-module change vs the starting weights, and that the same export of step 2000 equals the run's own `model.safetensors` |
| ft | exports those weights; `build_bundle.py` builds `pocket-tts-de-v2026_11c.tar.gz` (root `pocket-tts-de`) in `~/build/tts/c261-out/` (+ `.sha256`, `.diff.json`); also the same with v27's decoder (`ft-v27dec/`, parity only) |
| parity | #192's lab lines (`items.py`: 12 Thorsten lines, 4 Kerstin lines, both voices on all 16), seeds 0–2, every renderer with the app's end rule: ONNX through the voice roster's port of the app's engine (CPU; the fine-tune and the shipped download, voice from the clip through v27's cut encoder and from the APK latent, and each with the other decoder) and PyTorch through #192's own `render192.py` (GPU; base and checkpoint 1000) |
| score | ECAPA + WavLM (data-curator's `eval_score.py`) → `parity_table.py`; `endings.py` on every render dir |

**The decoder carries the flow model's latent statistics.** KevinAHM's exporter bakes `flow_lm.emb_mean` and
`emb_std` (the model's output is `latent * std + mean` before Mimi decodes it) into `mimi_decoder.onnx`. #68 shipped
v27's decoder byte for byte in every Kyutai language, so the shipped German decodes with **English Pocket's**
statistics (German's own differ by up to 0.22 in the mean and 0.27 in the std); its codec weights are the same.
The fine-tune's download uses the export's own decoder, German's statistics, which is what #192's PyTorch renders
(and so everything Max heard) used; `ft-v27dec/` and `base-own/` measure the difference.

Recipe otherwise as #258: main = every MatMul dynamic int8 (26 nodes) then `edit_cache.py main`; flow head, text
conditioner, BOS and tokenizer = the export's files; `speaker_proj.npy` = the export's encoder's last MatMul (the
rest of the encoder must equal v27's, so the APK's shared latents still apply); `bundle.json` = the shipped one;
`NOTICE.md` = the shipped one with the model line naming the fine-tune and its training data.

`endings.py DIR...` is the end-of-clip measure (last 50 ms against the clip, dB; "ends loud" above −30 dB), also used
on the Pixel 6a renders: `device_endings.py` sends `device_endings_lines.tsv` (50 German lines: #192's lab lines, the
roster's and the release gate's, short lines, questions, consonant endings) through the release gate's probe to the
app, at `--rate 1.0` (the shared 6a's system speech rate is 1.82, which the app would otherwise apply), inside one
phone lock. #261 ran it on a throwaway debug build (local `applicationIdSuffix ".c261"`, never committed) with the
download sideloaded by `run-as` into `files/engines/pocket-tts-de` (the catalog names its sha256, so it counts as
installed): 100 fine-tune renders and 50 on the shipped download, none ending loud (worst −38.1 and −42.2 dB).

Inputs (read in place, never edited): #192's run dir `~/coding/scratch/c192-thorsten-train/runs/rnew/`, its venv,
trainer checkout, `repo/research/thorsten-train-2026-11/` (`render192.py`, `voices.tsv`), its app-rule renders
`renders/rbase/` (the model text and real readings) and `~/datasets/derived/data-curator-192-thorsten-train/lab_lines/`.
Scratch: `~/build/tts/c261-{work,eval}` (delete when done); output: `~/build/tts/c261-out/`.
