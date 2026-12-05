#!/bin/bash
# #258, #275 on the heavy-work box: the Japanese Pocket download 2.0.0 ships (#275), from data-curator #154's
# fine-tune at step 1,250 (Max's pick, 2026-11-23), and its checks. #258 built it lab-only as pocket-tts-ja-ft1250.
# Run the whole file inside the house rules: flock -o ~/.cache/tts-heavy.lock, after the gatekeeper's GO.
#   run.sh all | <stage> [<stage> ...]   (setup base convert ft parity guard score)
# Stages:
#   setup    the exporter venv (python 3.11, exporter-requirements.txt) and KevinAHM's exporter @ b25d4a7 + our diff
#   base     export the takuma104 weights and rebuild the shipped pocket-tts-ja-v2026_11b archive byte for byte
#   convert  checkpoint STEP's EMA weights -> safetensors (data-curator's venv; checks in ckpt_to_safetensors.py)
#   ft       export them and build $ARCHIVE (root pocket-tts-ja) in $OUT, with a component diff vs the shipped one
#   parity   lab2 + gaijin: ONNX ft / ONNX shipped (CPU, 2 workers) and PyTorch ft / base (GPU), seeds 0-2
#   guard    the kanji/reading sets (JSUT 1k, short 174, JKYB-mini 1,500): ONNX ft (CPU) and PyTorch ft (GPU), seed 0
#   score    kana-whisper (GPU), ECAPA + WavLM (CPU), data-curator's score.py on the guard sets, parity_table.py
# Every CPU step: game check first (stops if one starts), choom 500, half the cores, nice 19. GPU steps: data-curator's
# ROCm settings and its GPU-memory guard. data-curator's checkout and scratch are only read.
set -u
STEP=${STEP:-1250}
SHA=${SHA:-656b774cf1f916eb002125d797005149d71739070a9674febc1d2300976fe63f}
ARCHIVE=${ARCHIVE:-pocket-tts-ja-v2026_11c.tar.gz}
S=${SCRATCH:-$HOME/build/tts/c275}   # #258 ran with SCRATCH=~/build/tts/c258
W=$S-work; OUT=$S-out; EVAL=$S-eval; GUARD=$S-guard
R=$W/repo/scripts; P=$R/pocket-ja-finetune; PY=$W/venv/bin/python
DCW=$HOME/coding/scratch/c154-japanese; DCPY=$DCW/.venv/bin/python
HF=$HOME/.cache/huggingface/hub/models--takuma104--pocket-tts-ja-cc/snapshots/be230e44b52819d541c023b2bce01ae866ce162c
BASE_W=$HF/japanese/model.safetensors; HF_TOK=$HF/tokenizer.model
TOK=$W/configs/tokenizer.model   # a writable copy: the exporter copies it twice, and the HF cache's file is read-only
SHIPPED_TGZ=$W/pocket-tts-ja-v2026_11b.tar.gz; SHIPPED_SHA=a46b1dbed01ba6400bd805da832e7645a433a6fb6a3aa202b995b6fee6168b47
# The training data (data-curator research/pocket-japanese-finetune-2026-11.md, "Data"), credited per its records.
CREDIT="Pocket TTS Japanese by takuma104 (https://huggingface.co/takuma104/pocket-tts-ja-cc), based on \"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts), fine-tuned by Marmalade on 黄琴まひろ・黄琴海月・黄琴影 ITA/MANAコーパス読み上げ音声 (れぷりかどーる, CV.黄鏡博人; CC BY 4.0), 松風 ITA/MANAコーパス読み上げ音声 (CC BY), FM44 CORPUS by f-matano44 (CC BY 4.0), 波音リツ (カノン) ITAコーパス読み上げ音声, 声：ルナイトネイル(ITAコーパス), and the base model's own voices reading public-domain Aozora Bunko (青空文庫) texts."
export PATH=$HOME/.local/bin:$PATH PYTHONDONTWRITEBYTECODE=1 HF_HUB_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 JA_TRAIN=$DCW/scripts/ja_train
LOG=$W/run.log
step() { echo "== $1 $(date -Is)" | tee -a "$LOG"; }
die() { local rc=$?; step "FAILED: $1"; [ "$rc" -ge 3 ] && [ "$rc" -le 5 ] && exit "$rc"; exit 1; }   # keep the stops' codes
game() { ~/.local/bin/game-running; [ $? -ne 1 ]; }   # exit 0 = a game; an error (or no script) counts as one
gate() {
  if game; then step "GAME-RUNNING-stop"; exit 3; fi
  local a; a=$(free -g | awk '/^Mem:/{print $7}'); [ "$a" -lt 20 ] && { step "LOW-MEMORY-stop ($a GB)"; exit 4; }
  return 0
}
# cpu/gpu <log> <cmd...>: one step under the rules; a game starting kills it (exit 3).
watch() { local p=$1 guard=${2:-}
  while kill -0 "$p" 2>/dev/null; do
    game && { step "GAME started, stopping"; kill -9 -- -"$p"; exit 3; }
    if [ -n "$guard" ]; then
      local g=$(( ($(cat /sys/class/drm/card1/device/mem_info_vram_used) + $(cat /sys/class/drm/card1/device/mem_info_gtt_used)) / 1073741824 ))
      [ "$g" -ge 38 ] && { step "GPU guard ${g}G, stopping"; kill -9 -- -"$p"; exit 5; }
    fi
    sleep 5
  done; wait "$p"; }
cpu() { local log=$1; shift; gate
  setsid timeout --kill-after=30 10800 choom -n 500 -- taskset -c 0-7,16-23 nice -n 19 "$@" >>"$log" 2>&1 & watch $!; }
cpu2() { local log=$1; shift; gate   # two ONNX workers, 4 threads each, both under one watch
  : > "$log.0"; : > "$log.1"   # fresh logs: the OK check below must not see an earlier run's
  setsid timeout --kill-after=30 10800 bash -c "choom -n 500 -- taskset -c 0-7,16-23 nice -n 19 $* --threads 4 --shard 0/2 >>$log.0 2>&1 &
                  choom -n 500 -- taskset -c 0-7,16-23 nice -n 19 $* --threads 4 --shard 1/2 >>$log.1 2>&1 & wait" & watch $!
  grep -q "^OK" "$log.0" && grep -q "^OK" "$log.1"; }
gpu() { local log=$1; shift; gate
  local L=$DCW/.venv/lib/python3.12/site-packages/_rocm_sdk_core/lib
  LD_LIBRARY_PATH=$L/host-math/lib:$L MIOPEN_FIND_MODE=FAST TORCH_ROCM_AOTRITON_ENABLE_EXPERIMENTAL=1 \
    setsid timeout --kill-after=30 10800 choom -n 500 -- taskset -c 0-7,16-23 nice -n 19 "$@" >>"$log" 2>&1 & watch $! guard; }
DCPATH=$DCW/pocket-tts:$DCW/scripts

setup() {
  step setup
  [ -x "$PY" ] || { uv venv -q -p 3.11 "$W/venv" && uv pip install -q --python "$W/venv" -r "$P/exporter-requirements.txt" \
      --extra-index-url https://download.pytorch.org/whl/cpu --index-strategy unsafe-best-match; } || die "venv"
  norm() { grep -v "^#" | tr "A-Z_" "a-z-" | sort; }   # pip spellings: PyYAML / pyyaml, typing_extensions / -
  uv pip freeze --python "$W/venv" | norm > "$W/venv.freeze"
  [ -s "$W/venv.freeze" ] && diff <(norm < "$P/exporter-requirements.txt") "$W/venv.freeze" || die "venv differs from exporter-requirements.txt"
  # The exporter: a clone of KevinAHM/pocket-tts-onnx-export at b25d4a7 with our diff applied, copied in beforehand
  # (on 2026-11-23 the GitHub repo asked for credentials, so the hub's clone was used: pocket-langs-68/tools/).
  [ "$(git -C "$W/exporter" rev-parse HEAD 2>/dev/null)" = b25d4a7da07c5a96d1429102fcd9116f25d7ab5d ] || die "exporter missing or not at b25d4a7"
  diff <(git -C "$W/exporter" diff) "$P/exporter-b25d4a7.diff" >/dev/null || die "exporter's local changes aren't exporter-b25d4a7.diff"
  echo "$SHIPPED_SHA  $SHIPPED_TGZ" | sha256sum -c --quiet || die "shipped archive sha"
  rm -rf "$W/shipped"; mkdir -p "$W/shipped"; tar xzf "$SHIPPED_TGZ" -C "$W/shipped"
  echo "308ed24b21023046d89529e9e6148cae7d1532ba66fc426134c02c9d664d96af  $BASE_W" | sha256sum -c --quiet || die "base weights sha"
  mkdir -p "$W/configs"; cp "$HF_TOK" "$TOK"; chmod 664 "$TOK"   # the mode the shipped archive records
  echo "c30e3bc60da1f8bd0a320e518b945fe0e6195b7052dae09fcacb9b48c8c14841  $TOK" | sha256sum -c --quiet || die "tokenizer sha"
}

export_onnx() {  # <weights> <out dir>: the #172 export (tolerant: --exact fails at 2e-6 on the encoder)
  mkdir -p "$W/configs"; local cfg=$W/configs/japanese.yaml
  sed "s#@WEIGHTS@#$1#; s#@TOKENIZER@#$TOK#" "$P/exporter-japanese.yaml.in" > "$cfg"
  rm -rf "$2/japanese"
  ( cd "$W/exporter" && cpu "$W/export.log" env OMP_NUM_THREADS=8 PYTHONPATH=. "$PY" export.py --config "$cfg" --output_dir "$2" ) \
    || die "export $1"
}

base() {
  step "base export"; export_onnx "$BASE_W" "$W/onnx-base"
  step "base rebuild"
  cpu "$W/base.log" "$PY" "$P/build_bundle.py" --export "$W/onnx-base/japanese" --shipped "$W/shipped/pocket-tts-ja" \
    --out "$W/repro" --name pocket-tts-ja --edit-cache "$P/edit_cache.py" || die "base rebuild"
  tail -12 "$W/base.log" | tee -a "$LOG"
  [ "$(cut -d' ' -f1 "$W/repro/pocket-tts-ja.tar.gz.sha256")" = "$SHIPPED_SHA" ] && step "base: SHIPPED ARCHIVE REPRODUCED BYTE FOR BYTE" \
    || die "recipe check: the rebuild differs from the shipped archive (see $W/repro/pocket-tts-ja.diff.json)"
}

convert() {
  step "convert $STEP"; mkdir -p "$W/weights"
  ( cd "$DCW/pocket-tts" && cpu "$W/convert.log" env PYTHONPATH=$DCPATH OMP_NUM_THREADS=8 "$DCPY" -B "$P/ckpt_to_safetensors.py" \
      "$DCW/runs/full" "$STEP" "$W/weights/ft$STEP.safetensors" --sha "$SHA" --base "$BASE_W" \
      --reproduce 2000 "$DCW/runs/full/model.safetensors" ) || die "convert"
  sed -n '/^{/,/^}/p' "$W/convert.log" > "$W/weights/ft$STEP.check.json"
}

ft() {
  step "ft export"; export_onnx "$W/weights/ft$STEP.safetensors" "$W/onnx-ft$STEP"
  step "ft bundle"; mkdir -p "$OUT"
  cpu "$W/ft.log" "$PY" "$P/build_bundle.py" --export "$W/onnx-ft$STEP/japanese" --shipped "$W/shipped/pocket-tts-ja" \
    --out "$OUT" --name pocket-tts-ja --archive "$ARCHIVE" --edit-cache "$P/edit_cache.py" \
    --encoder-ref "$W/onnx-base/japanese/mimi_encoder.onnx" --model-credit "$CREDIT" || die "ft bundle"
  tail -12 "$W/ft.log" | tee -a "$LOG"
  cp "$OUT/pocket-tts-ja/bundle.json" "$OUT/${ARCHIVE%.tar.gz}.bundle.json"
  cp "$W/weights/ft$STEP.check.json" "$OUT/" 2>/dev/null
}

parity() {
  ENC=$W/onnx-base/japanese/mimi_encoder.onnx
  for s in 0 1 2; do
    step "parity onnx s$s"
    cpu2 "$W/p-onnx-ft-s$s.log" "$PY" "$P/onnx_render.py" --bundle "$OUT/pocket-tts-ja" --encoder "$ENC" \
      --out "$EVAL" --tag "onnx-ft$STEP-s$s" --sets lab2,gaijin --subdir voices --seed $s || die "onnx ft s$s"
    cpu2 "$W/p-onnx-sh-s$s.log" "$PY" "$P/onnx_render.py" --bundle "$W/shipped/pocket-tts-ja" --encoder "$ENC" \
      --out "$EVAL" --tag "onnx-shipped-s$s" --sets lab2,gaijin --subdir voices --seed $s || die "onnx shipped s$s"
  done
  step "parity pt"
  ( cd "$DCW/pocket-tts" && gpu "$W/p-pt.log" env PYTHONPATH=$DCPATH OMP_NUM_THREADS=8 "$DCPY" -B "$P/pt_render.py" \
      --weights "$W/weights/ft$STEP.safetensors" --work "$W/pt-ft" --out "$EVAL" --tag "pt-ft$STEP" \
      --sets lab2,gaijin --subdir voices --seeds 0,1,2 ) || die "pt ft"
  ( cd "$DCW/pocket-tts" && gpu "$W/p-pt.log" env PYTHONPATH=$DCPATH OMP_NUM_THREADS=8 "$DCPY" -B "$P/pt_render.py" \
      --weights "$BASE_W" --work "$W/pt-base" --out "$EVAL" --tag pt-base \
      --sets lab2,gaijin --subdir voices --seeds 0,1,2 ) || die "pt base"
  mkdir -p "$EVAL/dc-$STEP-s0/voices" "$EVAL/real"
  cp "$DCW/renders/lab2/raw/$STEP"/*.wav "$EVAL/dc-$STEP-s0/voices/"
  "$PY" -c "import sys, shutil; sys.path.insert(0, '$P'); import items
for n, p in items.real_files().items(): shutil.copy(p, '$EVAL/real/' + n)" || die "real files"
}

guard() {
  ENC=$W/onnx-base/japanese/mimi_encoder.onnx
  step "guard onnx"
  cpu2 "$W/g-onnx.log" "$PY" "$P/onnx_render.py" --bundle "$OUT/pocket-tts-ja" --encoder "$ENC" \
    --out "$GUARD" --tag "onnx-ft$STEP" --sets jsut,short,jkyb --seed 0 || die "guard onnx"
  step "guard pt"
  ( cd "$DCW/pocket-tts" && gpu "$W/g-pt.log" env PYTHONPATH=$DCPATH OMP_NUM_THREADS=8 "$DCPY" -B "$P/pt_render.py" \
      --weights "$W/weights/ft$STEP.safetensors" --work "$W/pt-ft" --out "$GUARD" --tag "pt-ft$STEP" \
      --sets jsut,short,jkyb --seeds 0 ) || die "guard pt"
  for t in "onnx-ft$STEP" "pt-ft$STEP"; do for s in jsut short jkyb; do cat "$GUARD/$t/${s}_gen."*.jsonl > "$GUARD/$t/${s}_gen.jsonl"; done; done
}

score() {
  step "asr"
  ( cd "$DCW/pocket-tts" && gpu "$W/asr.log" "$DCPY" -I -B "$DCW/scripts/asr.py" "$GUARD" ) || die "asr"
  step "ecapa"
  cpu "$W/score.log" env OMP_NUM_THREADS=8 "$HOME/coding/scratch/c126-accent/accentid/.venv/bin/python" -I -B \
    "$DCW/scripts/eval_score.py" "$EVAL" ecapa --threads 8 || die "ecapa"
  step "wavlm"
  cpu "$W/score.log" env CUDA_VISIBLE_DEVICES= HIP_VISIBLE_DEVICES= OMP_NUM_THREADS=8 "$DCPY" -I -B \
    "$DCW/scripts/eval_score.py" "$EVAL" wavlm --threads 8 || die "wavlm"
  step "tables"
  # score.py takes checkpoint dirs named base or a number: one view per renderer, its dir linked as $STEP and the
  # kana transcripts' keys renamed to match.
  : > "$GUARD/eval.md"
  for t in "onnx-ft$STEP" "pt-ft$STEP"; do
    rm -rf "$GUARD/view-$t"; mkdir -p "$GUARD/view-$t/scores"; ln -s "../$t" "$GUARD/view-$t/$STEP"
    "$PY" -c "import json, sys; k = json.load(open('$GUARD/scores/kana.json'))
json.dump({'$STEP/' + n.split('/', 1)[1]: v for n, v in k.items() if n.startswith('$t/')}, open('$GUARD/view-$t/scores/kana.json', 'w'), ensure_ascii=False)"
    { echo "### $t"; "$DCPY" -I -B "$DCW/scripts/score.py" "$GUARD/view-$t"; } >> "$GUARD/eval.md" 2>>"$W/score.log" || die "guard score.py $t"
  done
  "$PY" "$P/parity_table.py" "$EVAL" --json "$EVAL/parity.json" > "$EVAL/parity.md" || die "parity table"
  cat "$GUARD/eval.md" "$EVAL/parity.md" | tee -a "$LOG"
}

mkdir -p "$W"
case "${1:-all}" in
  all) setup && base && convert && ft && parity && guard && score ;;
  *) for s in "$@"; do "$s" || exit 1; done ;;
esac
step "done ${*:-all}"
