#!/bin/bash
# #261 on the heavy-work box: the German Pocket download from data-curator #192's Thorsten fine-tune (run rnew,
# checkpoint 1000, Max's pick 2026-11-27), and its checks. #258's recipe (scripts/pocket-ja-finetune/: build_bundle.py,
# ckpt_to_safetensors.py, edit_cache.py, the exporter venv) with German's inputs.
# Run the whole file inside the house rules: flock -o ~/.cache/tts-heavy.lock, after the gatekeeper's GO.
#   run.sh all | <stage> [<stage> ...]   (setup base convert ft parity score)
# Stages:
#   setup    the exporter venv (python 3.11, ../pocket-ja-finetune/exporter-requirements.txt) and KevinAHM's exporter
#            @ b25d4a7 + our diff; input checks (shipped archive, base weights, tokenizer, v27's decoder and encoder)
#   base     export the released German 6L and rebuild the shipped pocket-tts-de-v2026_11b archive byte for byte (v27's
#            decoder, as #68 built it); also the same with the export's own decoder ($W/base-own, parity only)
#   convert  checkpoint STEP's EMA weights -> safetensors (#192's trainer venv; checks in ckpt_to_safetensors.py)
#   ft       export them and build $ARCHIVE (root pocket-tts-de) in $OUT, with a component diff vs the shipped one: the
#            export's own decoder, which carries German's latent stats (emb_mean/emb_std; v27's are English Pocket's);
#            also the same with v27's decoder ($W/ft-v27dec, parity only)
#   parity   #192's lab lines x Thorsten and Kerstin, seeds 0-2, all with the app's end rule: ONNX (CPU, 2 workers) ft and
#            shipped, voice from the clip and from the APK latent, and each with the other decoder (clip); PyTorch
#            base and ft (GPU, #192's render192.py)
#   score    ECAPA + WavLM (CPU, data-curator's eval_score.py), parity_table.py, endings.py
# Every CPU step: game check first (stops if one starts), choom 500, half the cores, nice 19. GPU steps: #192's ROCm
# settings and its GPU-memory guard. data-curator's checkout and scratch are only read.
set -u
STEP=${STEP:-1000}
SHA=${SHA:-e556a7a876eb4b4486fd255c05e60f284da7ccc20b3da000cd06d32bfb35481c}
ARCHIVE=${ARCHIVE:-pocket-tts-de-v2026_11c.tar.gz}
W=$HOME/build/tts/c261-work; OUT=$HOME/build/tts/c261-out; EVAL=$HOME/build/tts/c261-eval
R=$W/repo/scripts; P=$R/pocket-de-finetune; J=$R/pocket-ja-finetune; PY=$W/venv/bin/python
DCW=$HOME/coding/scratch/c192-thorsten-train; DCPY=$DCW/.venv/bin/python; RUN=$DCW/runs/rnew
S192=$DCW/repo/research/thorsten-train-2026-11
BASE_W=$HOME/.cache/huggingface/hub/models--kyutai--pocket-tts-without-voice-cloning/snapshots/1e08e6a23401048648a9fdcfde2f89348215c2a7/languages/german/model.safetensors
START_W=$HOME/coding/scratch/c147-german/weights/kyutai-german-6l-1e08e6a2+silencio2-enc   # what #192 trained from
TOK=$W/configs/tokenizer.model   # a writable copy (mode 664, as the shipped archive records it)
SHIPPED_TGZ=$W/pocket-tts-de-v2026_11b.tar.gz; SHIPPED_SHA=83587c5959f321e4c0794edbbec31568c98c0b357fab8838c2dec002ce0f4ef0
V27=$W/v27   # v27's mimi_decoder_dyncache.onnx (German ships it byte for byte, #68) and mimi_encoder.onnx (the APK latents')
CREDIT="\"Pocket TTS\" by Kyutai (https://huggingface.co/kyutai/pocket-tts), fine-tuned by Marmalade on Thorsten-Voice recordings by Thorsten Müller (CC0) and CML-TTS (Oliveira et al., 2023, CC BY 4.0)."
export PATH=$HOME/.local/bin:$PATH PYTHONDONTWRITEBYTECODE=1 HF_HUB_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1
LOG=$W/run.log
step() { echo "== $1 $(date -Is)" | tee -a "$LOG"; }
die() { local rc=$?; step "FAILED: $1"; [ "$rc" -ge 3 ] && [ "$rc" -le 5 ] && exit "$rc"; exit 1; }   # keep the stops' codes
game() { ~/.local/bin/game-running; [ $? -ne 1 ]; }   # exit 0 = a game; an error (or no script) counts as one
gate() {
  if game; then step "GAME-RUNNING-stop"; exit 3; fi
  local a; a=$(free -g | awk '/^Mem:/{print $7}'); [ "$a" -lt 20 ] && { step "LOW-MEMORY-stop ($a GB)"; exit 4; }
  return 0
}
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

setup() {
  step setup
  [ -x "$PY" ] || { uv venv -q -p 3.11 "$W/venv" && uv pip install -q --python "$W/venv" -r "$J/exporter-requirements.txt" \
      --extra-index-url https://download.pytorch.org/whl/cpu --index-strategy unsafe-best-match; } || die "venv"
  norm() { grep -v "^#" | tr "A-Z_" "a-z-" | sort; }
  uv pip freeze --python "$W/venv" | norm > "$W/venv.freeze"
  [ -s "$W/venv.freeze" ] && diff <(norm < "$J/exporter-requirements.txt") "$W/venv.freeze" || die "venv differs from exporter-requirements.txt"
  [ "$(git -C "$W/exporter" rev-parse HEAD 2>/dev/null)" = b25d4a7da07c5a96d1429102fcd9116f25d7ab5d ] || die "exporter missing or not at b25d4a7"
  diff <(git -C "$W/exporter" diff) "$J/exporter-b25d4a7.diff" >/dev/null || die "exporter's local changes aren't exporter-b25d4a7.diff"
  echo "$SHIPPED_SHA  $SHIPPED_TGZ" | sha256sum -c --quiet || die "shipped archive sha"
  rm -rf "$W/shipped"; mkdir -p "$W/shipped"; tar xzf "$SHIPPED_TGZ" -C "$W/shipped"
  echo "9fe42605604832349e3f495177bde56b77ae8fee73b2ed4b63236092ccde7621  $BASE_W" | sha256sum -c --quiet || die "base weights sha"
  echo "42b967978bab4d10b405b2ab6ec6b5224f5b54f759a0fc794efa99b1266f5ff2  $START_W/model.safetensors" | sha256sum -c --quiet || die "start weights sha"
  mkdir -p "$W/configs"; cp "$START_W/tokenizer.model" "$TOK"; chmod 664 "$TOK"
  echo "b3d6fb751a0bbc0b18df78687a03c11e4f2fbb0fa4b8f85e83064cd9d80ee34b  $TOK" | sha256sum -c --quiet || die "tokenizer sha"
  sha256sum -c --quiet <<EOF || die "v27 files"
8a52620cca57c905c027b36d55e781ede3ba9ead84598b5b0bdee82f18725434  $V27/mimi_decoder_dyncache.onnx
6904e6c6ca52fa902e77f6eea81791280d1dffd824a618e8c5fb2277013e3374  $V27/mimi_encoder.onnx
EOF
  chmod 664 "$V27/mimi_decoder_dyncache.onnx"
}

export_onnx() {  # <weights> <out dir>: the #68 export (tolerant: --exact fails at 2e-6 on the encoder)
  local cfg=$W/configs/german.yaml
  sed "s#@WEIGHTS@#$1#; s#@TOKENIZER@#$TOK#" "$P/exporter-german.yaml.in" > "$cfg"
  rm -rf "$2/german"
  ( cd "$W/exporter" && cpu "$W/export.log" env OMP_NUM_THREADS=8 PYTHONPATH=. "$PY" export.py --config "$cfg" --output_dir "$2" ) \
    || die "export $1"
}

base() {
  step "base export"; export_onnx "$BASE_W" "$W/onnx-base"
  step "base rebuild"
  cpu "$W/base.log" "$PY" "$J/build_bundle.py" --export "$W/onnx-base/german" --shipped "$W/shipped/pocket-tts-de" \
    --out "$W/repro" --name pocket-tts-de --edit-cache "$J/edit_cache.py" --decoder-ref "$V27/mimi_decoder_dyncache.onnx" \
    || die "base rebuild"
  tail -12 "$W/base.log" | tee -a "$LOG"
  cpu "$W/base.log" "$PY" "$J/build_bundle.py" --export "$W/onnx-base/german" --shipped "$W/shipped/pocket-tts-de" \
    --out "$W/base-own" --name pocket-tts-de --edit-cache "$J/edit_cache.py" || die "base, own decoder"
  [ "$(cut -d' ' -f1 "$W/repro/pocket-tts-de.tar.gz.sha256")" = "$SHIPPED_SHA" ] && step "base: SHIPPED ARCHIVE REPRODUCED BYTE FOR BYTE" \
    || die "recipe check: the rebuild differs from the shipped archive (see $W/repro/pocket-tts-de.diff.json)"
}

convert() {
  step "convert $STEP"; mkdir -p "$W/weights"
  ( cd "$DCW/pocket-tts" && cpu "$W/convert.log" env PYTHONPATH="$DCW/pocket-tts" OMP_NUM_THREADS=8 "$DCPY" -B "$J/ckpt_to_safetensors.py" \
      "$RUN" "$STEP" "$W/weights/ft$STEP.safetensors" --sha "$SHA" --base "$START_W/model.safetensors" \
      --reproduce 2000 "$RUN/model.safetensors" ) || die "convert"
  sed -n '/^{/,/^}/p' "$W/convert.log" > "$W/weights/ft$STEP.check.json"
}

ft() {
  step "ft export"; export_onnx "$W/weights/ft$STEP.safetensors" "$W/onnx-ft$STEP"
  step "ft bundle"; mkdir -p "$OUT"
  cpu "$W/ft.log" "$PY" "$J/build_bundle.py" --export "$W/onnx-ft$STEP/german" --shipped "$W/shipped/pocket-tts-de" \
    --out "$OUT" --name pocket-tts-de --archive "$ARCHIVE" --edit-cache "$J/edit_cache.py" \
    --encoder-ref "$V27/mimi_encoder.onnx" --model-credit "$CREDIT" || die "ft bundle"
  tail -12 "$W/ft.log" | tee -a "$LOG"
  cpu "$W/ft.log" "$PY" "$J/build_bundle.py" --export "$W/onnx-ft$STEP/german" --shipped "$W/shipped/pocket-tts-de" \
    --out "$W/ft-v27dec" --name pocket-tts-de --edit-cache "$J/edit_cache.py" --decoder-ref "$V27/mimi_decoder_dyncache.onnx" \
    --encoder-ref "$V27/mimi_encoder.onnx" --model-credit "$CREDIT" || die "ft bundle, v27 decoder"
  cp "$W/weights/ft$STEP.check.json" "$OUT/" || die "convert's check json"
}

parity() {
  for v in clip apk; do
    step "parity onnx $v"
    cpu2 "$W/p-onnx-ft-$v.log" "$PY" "$P/onnx_render.py" --bundle "$OUT/pocket-tts-de" --voice $v --encoder "$V27/mimi_encoder.onnx" \
      --out "$EVAL" --tag "onnx-ft-$v" --seeds 0,1,2 || die "onnx ft $v"
    cpu2 "$W/p-onnx-sh-$v.log" "$PY" "$P/onnx_render.py" --bundle "$W/shipped/pocket-tts-de" --voice $v --encoder "$V27/mimi_encoder.onnx" \
      --out "$EVAL" --tag "onnx-shipped-$v" --seeds 0,1,2 || die "onnx shipped $v"
  done
  ren() {  # <bundle> <tag>: one more decoder variant, voice from the clip
    cpu2 "$W/p-onnx-$2.log" "$PY" "$P/onnx_render.py" --bundle "$1" --voice clip --encoder "$V27/mimi_encoder.onnx" \
      --out "$EVAL" --tag "$2" --seeds 0,1,2 || die "onnx $2"
  }
  step "parity onnx other decoders"
  ren "$W/ft-v27dec/pocket-tts-de" onnx-ft-v27dec-clip
  ren "$W/base-own/pocket-tts-de" onnx-shipped-owndec-clip
  for c in base "$STEP"; do
    step "parity pt $c"
    ( cd "$DCW/pocket-tts" && gpu "$W/p-pt.log" env PYTHONPATH="$DCW/pocket-tts:$S192" OMP_NUM_THREADS=8 "$DCPY" -B "$P/pt_render.py" \
        --run "$RUN" --ckpt "$c" --out "$EVAL" --tag "pt-$([ "$c" = base ] && echo base || echo ft)" --seeds 0,1,2 ) || die "pt $c"
  done
  mkdir -p "$EVAL/real"; cp "$DCW/renders/rbase/real/"*.wav "$EVAL/real/" || die "real files"
}

score() {
  local G165=$DCW/repo/research/pocket-german-redo-2026-11
  step "ecapa"
  cpu "$W/score.log" env OMP_NUM_THREADS=8 "$HOME/coding/scratch/c126-accent/accentid/.venv/bin/python" -I -B \
    "$G165/eval_score.py" "$EVAL" ecapa --threads 8 || die "ecapa"
  step "wavlm"
  cpu "$W/score.log" env CUDA_VISIBLE_DEVICES= HIP_VISIBLE_DEVICES= OMP_NUM_THREADS=8 "$DCPY" -I -B \
    "$G165/eval_score.py" "$EVAL" wavlm --threads 8 || die "wavlm"
  step "tables"
  "$PY" "$P/parity_table.py" "$EVAL" --json "$EVAL/parity.json" > "$EVAL/parity.md" || die "parity table"
  "$PY" "$P/endings.py" "$EVAL"/*-s[0-9] "$DCW/renders/rbase/base" --json "$EVAL/endings.json" > "$EVAL/endings.md" || die "endings"
  cat "$EVAL/parity.md" "$EVAL/endings.md" | tee -a "$LOG"
}

mkdir -p "$W"
case "${1:-all}" in
  all) setup && base && convert && ft && parity && score ;;
  *) for s in "$@"; do "$s" || exit 1; done ;;
esac
step "done ${*:-all}"
