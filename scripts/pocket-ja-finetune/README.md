# Japanese Pocket download from data-curator's fine-tune (#258, #275)

Builds the Japanese Pocket engine download 1.4.0 ships (#275: `pocket-tts-ja-v2026_11c.tar.gz`, root `pocket-tts-ja`,
engines v35) from data-curator #154's fine-tune checkpoint (default: step 1,250, Max's pick on 2026-11-23), exactly the
way the previous `pocket-tts-ja-v2026_11b` was built, and checks it. #258 built the same weights lab-only as
`pocket-tts-ja-ft1250.tar.gz` (root `pocket-tts-ja-ft1250`, a "lab build" NOTICE); #275's archive differs from it only
in the root directory's name and the NOTICE's model line. Uploading is the head's, after Max's yes.

Heavy-work box only, after the gatekeeper's GO, inside `flock -o ~/.cache/tts-heavy.lock`:

```
rsync scripts/ to the heavy-work box's ~/build/tts/c275-work/repo/scripts/   # and the shipped archive to c275-work/
rsync <a pocket-tts-onnx-export clone at b25d4a7 + the diff> to c275-work/exporter/
                    # GitHub asked for credentials on 2026-11-23; the hub's ~/coding/scratch/pocket-langs-68/tools/ clone was used
run.sh all          # or stages in order: run.sh setup base convert ft parity guard score
```

| stage | what |
|---|---|
| setup | exporter venv (python 3.11, `exporter-requirements.txt`, checked by freeze); checks the exporter copy is KevinAHM's `pocket-tts-onnx-export` @ b25d4a7 + `exporter-b25d4a7.diff` (MIT; the diff only lets `--config` work without `--language`); a writable tokenizer copy (mode 664, as the shipped archive records it) |
| base | exports the takuma104 weights (sha256 308ed24b…) and rebuilds the shipped archive; the recipe check is the archive's sha256 (a46b1dbe…) |
| convert | `ckpt_to_safetensors.py`: the checkpoint's **EMA** weights (what every render Max heard used) through the trainer's own `export_pocket_safetensors`; checks the checkpoint sha256, equality with the model data-curator's `gen.load` renders, per-module change vs the base, and that the same export of step 2000 equals the run's own `model.safetensors` |
| ft | exports those weights and `build_bundle.py` builds `$ARCHIVE` (default `pocket-tts-ja-v2026_11c.tar.gz`, root `pocket-tts-ja`) in `~/build/tts/c275-out/` (+ `.sha256`, `.bundle.json`, `.diff.json`: each file vs the v2026_11b download) |
| parity | data-curator's lab lines (6 voices × 8 held-out lines) and Gaijin × 10 sentences: ONNX fine-tune, ONNX shipped (CPU, the voice roster's port of the app's engine), PyTorch fine-tune and base (GPU, data-curator's `gen.py`), seeds 0–2; plus data-curator's own seed-0 renders of the checkpoint |
| guard | the kanji/reading sets (JSUT 1k, 174 short texts, JKYB-mini 1,500): ONNX fine-tune and PyTorch fine-tune, seed 0 |
| score | kana-whisper → data-curator's `score.py` (JKYB accuracy, JSUT Kana-CER, short-text no-EOS/extra speech) on the guard sets; ECAPA + WavLM → `parity_table.py` |

Recipe (same as the shipped download, `build_bundle.py`): main = every MatMul dynamic int8 (26 nodes) then
`edit_cache.py main`; flow head, text conditioner, BOS, tokenizer = the export's files (fp32); decoder = the
export's Japanese Mimi decoder through `edit_cache.py mimi` (fp32); `speaker_proj.npy` = the export's encoder's
last MatMul (the rest of the encoder must equal the base export's, so the APK's shared latents still apply);
`bundle.json` = the shipped one; `NOTICE.md` = the shipped one with the model line naming the fine-tune and its
training data (run.sh's `CREDIT`, from data-curator's records).
`edit_cache.py` is a copy of #68's tool.

Inputs (read in place, never edited): data-curator's run dir
`~/coding/scratch/c154-japanese/runs/full/`, its venv and pocket-tts checkout, its scripts (`gen.py`, `asr.py`,
`eval_score.py`, `score.py`, the lab and eval TSVs) and `~/datasets/derived/data-curator-154-japanese/`.
Scratch: `~/build/tts/c275-{work,eval,guard}` (`SCRATCH=` sets the prefix; #258 used `c258`; delete when done);
output: `~/build/tts/c275-out/`.
Another step: `STEP=1500 SHA=<its sha256> run.sh convert ft ...`.
