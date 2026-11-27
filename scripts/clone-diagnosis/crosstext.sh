#!/bin/bash
# Run crosstext.py (#239) on the heavy-work box from the hub. Clear it with the heavy-work box's gatekeeper first.
#
#   scripts/clone-diagnosis/crosstext.sh VOICES_JSON HUB_OUT [STEPS]     STEPS default: render prefill score
#
# Copies the scripts, the voice list, the roster's sentences, the APK's latents.bin and the downloads
# (checked against PocketBundleReleases.kt; the v34 English download for the encoder) to WORK, sets up
# the roster venv there (requirements.lock), runs each step under the box's heavy-job lock pinned to
# half the cores at nice 19, and copies prefill.json, emb/ and the render metadata back to HUB_OUT.
# The renders stay in WORK/out/renders. Delete WORK when done.
set -euo pipefail
VOICES=$(realpath "$1"); HUB_OUT=$(realpath -m "$2"); shift 2
STEPS=${*:-render prefill score}
REPO=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
HOST=${C239_HOST:-${BUILD_HOST:?set BUILD_HOST to the heavy-work box ssh name}}
WORK=${C239_WORK:-build/tts/c239-work}          # relative to the box's home
BUNDLES=${VOICE_ROSTER_BUNDLES:-$HOME/coding/scratch/c203/release}
ENCODER=${C239_ENCODER:-$HOME/coding/scratch/c187/release/pocket-tts-en-v2026_11.tar.gz}
ENCODER_SHA=852030918e0cd64c6a43cb8fb876f0e59747f0f13346651a70016dfa3a9fb2f6   # v34 English, the roster's encoder

ssh "$HOST" "mkdir -p $WORK/dl $WORK/bundles $WORK/out"
rsync -a --delete "$REPO/scripts/voice-roster" "$REPO/scripts/voice-library" "$REPO/scripts/pocket-bundle" \
  "$REPO/scripts/clone-diagnosis" "$HOST:$WORK/scripts/"
rsync -a "$VOICES" "$HOST:$WORK/voices.json"
rsync -a "$REPO/scripts/voice-roster/sentences.json" "$REPO/app/src/main/assets/pocket-voices/latents.bin" "$HOST:$WORK/"
# shellcheck disable=SC2016
grep -o '"pocket-tts-[a-z]*-v[0-9_a-z]*\.tar\.gz", "[0-9a-f]\{64\}"' \
  "$REPO/app/src/main/java/app/marmalade/tts/install/PocketBundleReleases.kt" | tr -d '",' > /tmp/c239-want.txt
echo "$(basename "$ENCODER") $ENCODER_SHA encoder" >> /tmp/c239-want.txt
while read -r f sha _; do
  src="$BUNDLES/$f"; [ "$f" = "$(basename "$ENCODER")" ] && src="$ENCODER"
  rsync -a "$src" "$HOST:$WORK/dl/"
done < /tmp/c239-want.txt
rsync -a /tmp/c239-want.txt "$HOST:$WORK/want.txt"; rm -f /tmp/c239-want.txt

ssh "$HOST" "WORK=\$HOME/$WORK STEPS='$STEPS' bash -s" <<'EOF'
set -euo pipefail
cd "$WORK"
PY="$WORK/venv/bin/python"
PIN="taskset -c 0-7,16-23 nice -n 19"
HEAVY="flock -o $HOME/.cache/tts-heavy.lock choom -n 500 --"
avail=$(free -g | awk '/^Mem:/{print $7}')
[ "$avail" -ge 20 ] || { echo "only ${avail} GB available, need 20: stopping"; exit 1; }
while read -r f sha kind; do      # unpack each download once, checked against its sha256
  name=${kind:-$(echo "$f" | sed 's/-v[0-9_a-z]*\.tar\.gz$//')}
  [ -f "bundles/$name/.sha256" ] && [ "$(cat "bundles/$name/.sha256")" = "$sha" ] && continue
  echo "$sha  dl/$f" | sha256sum -c --quiet
  rm -rf "bundles/$name" bundles/.tmp && mkdir bundles/.tmp && tar xzf "dl/$f" -C bundles/.tmp
  mv bundles/.tmp/* "bundles/$name" && rmdir bundles/.tmp && echo "$sha" > "bundles/$name/.sha256"
done < want.txt
if [ ! -x "$PY" ]; then
  ~/.local/bin/uv venv -q --python 3.12 venv
  ~/.local/bin/uv pip install -q --python "$PY" -r scripts/voice-roster/requirements.lock \
    --index-strategy unsafe-best-match --extra-index-url https://download.pytorch.org/whl/cpu
fi
CT="$PY scripts/clone-diagnosis/crosstext.py voices.json sentences.json out --bundles bundles --latents latents.bin"
for step in $STEPS; do
  case $step in
    render)   # two workers, each its own engines, 6 threads each
      $HEAVY bash -c "$PIN $CT --steps render --shard 0/2 --threads 6 > render0.log 2>&1 &
        $PIN $CT --steps render --shard 1/2 --threads 6 > render1.log 2>&1 &
        wait -n; a=\$?; wait -n; b=\$?; exit \$((a|b))" || { tail -n 20 render?.log; exit 1; }
      tail -n 12 render?.log ;;
    prefill|score)
      $HEAVY $PIN $CT --steps "$step" --threads 8 > "$step.log" 2>&1 || { tail -n 20 "$step.log"; exit 1; }
      tail -n 12 "$step.log" ;;
  esac
done
EOF
mkdir -p "$HUB_OUT"
rsync -a --include='*/' --include='*.json' --exclude='*' "$HOST:$WORK/out/" "$HUB_OUT/"
echo "results in $HUB_OUT"
