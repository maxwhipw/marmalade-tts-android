#!/bin/bash
# #257 g612 on the heavy-work box (inside flock ~/.cache/tts-heavy.lock, choom 500, half the cores, nice 19): for each
# engine, the precision variants from the fresh fp32 export, the real recordings, ONNX renders of every voice x
# sentence x seed per variant (Hindi ships MLP-only int8 already: current + fp32 only), then ECAPA + WavLM.
# Inputs: specs/<code>/{voices.json,sentences.tsv} (make_specs.py), onnx/<code>/flow_lm_main.onnx, release/.
set -u
W=$HOME/build/tts/c257-work; P=$W/repo/scripts/precision-check; DC=$HOME/coding/scratch/c154-japanese
export PYTHONDONTWRITEBYTECODE=1 HF_HUB_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 OMP_NUM_THREADS=4
step() { echo "== $1 $(date -Is)"; }
CODES=${CODES:-en de fr es it pt nl hi}
for c in $CODES; do
  O=$W/out/$c; S=$W/specs/$c; mkdir -p $O/real
  step "$c variants"
  $W/venv/bin/python $P/variants.py $W/onnx/$c $W/release/pocket-tts-$c $W/variants/$c $W/edit_cache.py > $O/variants.log 2>&1 \
    || { echo "$c variants FAILED"; tail -5 $O/variants.log; exit 5; }
  step "$c reals"
  CLIPS=$(python3 -c "import json;print(','.join(v['key']+'='+v['clip'].replace('~','$HOME') for v in json.load(open('$S/voices.json'))))")
  VOICES=$(python3 -c "import json;print(','.join(v['key'] for v in json.load(open('$S/voices.json'))))")
  python3 - "$S/voices.json" "$O/real" <<'PY' || exit 6
import json, os, subprocess, sys
vs, out = json.load(open(sys.argv[1])), sys.argv[2]
home = os.path.expanduser("~")
def wav(src, dst):
    if not os.path.exists(dst):
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", src.replace("~", home), "-ac", "1", "-c:a", "pcm_s16le", dst], check=True)
for v in vs:
    wav(v["clip"], f"{out}/{v['key']}_ref.wav")
    for h in v["held"]:
        wav(h["path"], f"{out}/{v['key']}__{h['id']}.wav")
print("reals", len(os.listdir(out)))
PY
  TAGS="current partial fp32"; [ $c = hi ] && TAGS="current fp32"
  for tag in $TAGS; do
    step "$c onnx $tag"
    for s in 0 1; do
      $W/venv/bin/python $P/render_onnx.py --bundle $W/variants/$c/$tag --tag $tag --out $O \
        --latents $W/repo/assets/latents.bin --latents-json $W/repo/scripts/voice-library/latents.json \
        --voices $VOICES --clips "$CLIPS" --encoder $W/onnx/japanese/mimi_encoder.onnx --sentences $S/sentences.tsv \
        --seeds 0,1,2 --threads 4 --shard $s/2 > $O/log_${tag}_$s.txt 2>&1 &
    done
    wait
    [ "$(grep -h '^OK' $O/log_${tag}_*.txt | wc -l)" = 2 ] || { echo "$c onnx $tag FAILED"; tail -5 $O/log_${tag}_*.txt; exit 7; }
  done
done
export OMP_NUM_THREADS=8
for c in $CODES; do
  step "$c ecapa"
  $HOME/coding/scratch/c126-accent/accentid/.venv/bin/python -I $DC/scripts/eval_score.py $W/out/$c ecapa --threads 8 || exit 8
  step "$c wavlm"
  CUDA_VISIBLE_DEVICES= HIP_VISIBLE_DEVICES= $DC/.venv/bin/python -I $DC/scripts/eval_score.py $W/out/$c wavlm --threads 8 || exit 9
done
step done
echo "OK run_langs"
