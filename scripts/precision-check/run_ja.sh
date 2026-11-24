#!/bin/bash
# #257 g611 steps 3-5 on the heavy-work box (inside flock ~/.cache/tts-heavy.lock, choom 500, half the cores, nice 19).
set -u
W=$HOME/build/tts/c257-work; P=$W/repo/scripts/precision-check; O=$W/out/ja
DC=$HOME/coding/scratch/c154-japanese; DATA=$HOME/datasets/derived/data-curator-154-japanese
V=kurage,mahiro,ei,ritsu,fm44,matsukaze
CLIPS=$(tail -n +2 $DC/scripts/eval_voices.tsv | awk -F'\t' -v vs=",$V," 'index(vs, ","$1",") {printf "%s=%s,", $1, $2}' | sed "s#~#$HOME#g; s/,$//")
export JA_TRAIN=$DC/scripts/ja_train PYTHONDONTWRITEBYTECODE=1 HF_HUB_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 OMP_NUM_THREADS=4
step() { echo "== $1 $(date -Is)"; }
step enc
$W/venv/bin/python $P/enc_latents.py $W/onnx/japanese/mimi_encoder.onnx $W/repo/assets/latents.bin \
  $W/repo/scripts/voice-library/latents.json $O/enc_latents.npz ${CLIPS//,/ } || exit 5
for tag in current partial fp32; do
  step "onnx $tag"
  for s in 0 1; do
    $W/venv/bin/python $P/render_onnx.py --bundle $W/variants/ja/$tag --tag $tag --out $O \
      --latents $W/repo/assets/latents.bin --latents-json $W/repo/scripts/voice-library/latents.json \
      --voices $V --clips "$CLIPS" --encoder $W/onnx/japanese/mimi_encoder.onnx --sentences $DATA/render.tsv \
      --seeds 0,1,2 --text $P/textja.py --threads 4 --shard $s/2 > $O/log_${tag}_$s.txt 2>&1 &
  done
  wait
  grep -h "^OK" $O/log_${tag}_*.txt | wc -l | grep -q 2 || { echo "onnx $tag FAILED"; tail -5 $O/log_${tag}_*.txt; exit 6; }
done
step pt
OMP_NUM_THREADS=8 PYTHONPATH=$DC/pocket-tts:$DC/scripts $DC/.venv/bin/python $P/render_pt.py --config $W/configs/dc_base.yaml \
  --out $O --voices-tsv $DC/scripts/eval_voices.tsv --voices $V --sentences $DATA/render.tsv --seeds 0,1,2 \
  --latents $W/repo/assets/latents.bin --latents-json $W/repo/scripts/voice-library/latents.json \
  --bundle $W/release/pocket-tts-ja --encoder-latents $O/enc_latents.npz --threads 8 > $O/log_pt.txt 2>&1
grep -q "^OK" $O/log_pt.txt || { echo "pt FAILED"; tail -20 $O/log_pt.txt; exit 7; }
step ecapa
OMP_NUM_THREADS=8 $HOME/coding/scratch/c126-accent/accentid/.venv/bin/python -I $DC/scripts/eval_score.py $O ecapa --threads 8 || exit 8
step wavlm
OMP_NUM_THREADS=8 CUDA_VISIBLE_DEVICES= HIP_VISIBLE_DEVICES= $DC/.venv/bin/python -I $DC/scripts/eval_score.py $O wavlm --threads 8 || exit 9
step done
echo "OK run_ja"
