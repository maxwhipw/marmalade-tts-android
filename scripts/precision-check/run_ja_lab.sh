#!/bin/bash
# #257 follow-up: the native voices lab's own Japanese words (per-voice TSVs) through PyTorch (fresh latent),
# the shipped ONNX and fp32 ONNX, 3 seeds; the lab's own clone files decoded as condition lab-s1; scored.
set -u
W=$HOME/build/tts/c257-work; P=$W/repo/scripts/precision-check; O=$W/out/ja-lab; J=$W/out/ja
DC=$HOME/coding/scratch/c154-japanese
V=kurage,mahiro,ei,ritsu,fm44,matsukaze
CLIPS=$(tail -n +2 $DC/scripts/eval_voices.tsv | awk -F'\t' -v vs=",$V," 'index(vs, ","$1",") {printf "%s=%s,", $1, $2}' | sed "s#~#$HOME#g; s/,$//")
export JA_TRAIN=$DC/scripts/ja_train PYTHONDONTWRITEBYTECODE=1 HF_HUB_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 OMP_NUM_THREADS=8
step() { echo "== $1 $(date -Is)"; }
mkdir -p $O/real $O/scores $O/lab-s1/voices
cp -n $J/real/*.wav $O/real/; cp -n $J/scores/*.json $O/scores/
step decode
for v in ${V//,/ }; do
  n=0; for f in $O/opus/$v.clone.opus $O/opus/$v.pair2.clone.opus $O/opus/$v.pair3.clone.opus; do
    [ -e "$f" ] || continue; ffmpeg -loglevel error -y -i "$f" -ar 24000 -ac 1 $O/lab-s1/voices/${v}_$n.wav; n=$((n+1)); done
done
for tag in current fp32; do
  step "onnx $tag"
  $W/venv/bin/python $P/render_onnx.py --bundle $W/variants/ja/$tag --tag $tag --out $O \
    --latents $W/repo/assets/latents.bin --latents-json $W/repo/scripts/voice-library/latents.json \
    --voices $V --clips "$CLIPS" --encoder $W/onnx/japanese/mimi_encoder.onnx --sentences $O/labwords \
    --seeds 0,1,2 --text $P/textja.py --threads 8 > $O/log_$tag.txt 2>&1
  grep -q "^OK" $O/log_$tag.txt || { echo "onnx $tag FAILED"; tail -5 $O/log_$tag.txt; exit 6; }
done
step pt
PYTHONPATH=$DC/pocket-tts:$DC/scripts $DC/.venv/bin/python $P/render_pt.py --config $W/configs/dc_base.yaml \
  --out $O --voices-tsv $DC/scripts/eval_voices.tsv --voices $V --sentences $O/labwords --seeds 0,1,2 \
  --latents $W/repo/assets/latents.bin --latents-json $W/repo/scripts/voice-library/latents.json \
  --bundle $W/release/pocket-tts-ja --encoder-latents $J/enc_latents.npz --threads 8 --tags pt-fresh --skip-check > $O/log_pt.txt 2>&1
grep -q "^OK" $O/log_pt.txt || { echo "pt FAILED"; tail -20 $O/log_pt.txt; exit 7; }
step ecapa
$HOME/coding/scratch/c126-accent/accentid/.venv/bin/python -I $DC/scripts/eval_score.py $O ecapa --threads 8 || exit 8
step wavlm
CUDA_VISIBLE_DEVICES= HIP_VISIBLE_DEVICES= $DC/.venv/bin/python -I $DC/scripts/eval_score.py $O wavlm --threads 8 || exit 9
step done
echo "OK run_ja_lab"
