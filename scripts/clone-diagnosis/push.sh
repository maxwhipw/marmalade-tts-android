#!/bin/bash
# Run push.py (#242) on the heavy-work box from the hub. Clear it with the heavy-work box's gatekeeper first.
#
#   scripts/clone-diagnosis/push.sh PLAN_JSON HUB_OUT [STEPS]      STEPS default: render score export
#
# Copies the scripts, the plan, the APK's latents.bin, the plan's downloads (checked against
# PocketBundleReleases.kt) plus the v34 English download (the encoder, for clip voices) and the
# native voices lab's original recordings to WORK; sets up the roster venv (requirements.lock); runs
# each step under the box's heavy-job lock, pinned to half the cores at nice 19; copies results.json
# and audio/ back to HUB_OUT. Delete WORK when done.
set -euo pipefail
PLAN=$(realpath "$1"); HUB_OUT=$(realpath -m "$2"); shift 2
STEPS=${*:-render score export}
REPO=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
HOST=${C242_HOST:-${BUILD_HOST:?set BUILD_HOST to the heavy-work box ssh name}}
WORK=${C242_WORK:-build/tts/c242-work}          # relative to the box's home
BUNDLES=${VOICE_ROSTER_BUNDLES:-$HOME/coding/scratch/c203/release}
ENCODER=${C242_ENCODER:-$HOME/coding/scratch/c187/release/pocket-tts-en-v2026_11.tar.gz}
ENCODER_SHA=852030918e0cd64c6a43cb8fb876f0e59747f0f13346651a70016dfa3a9fb2f6   # v34 English, the roster's encoder
LAB=${C242_LAB:-$HOME/coding/marmalade-tts-android/docs/design/native-voices-lab}

ssh "$HOST" "mkdir -p $WORK/dl $WORK/bundles $WORK/out $WORK/originals"
rsync -a --delete "$REPO/scripts/voice-roster" "$REPO/scripts/voice-library" "$REPO/scripts/pocket-bundle" \
  "$REPO/scripts/clone-diagnosis" "$HOST:$WORK/scripts/"
rsync -a "$PLAN" "$HOST:$WORK/plan.json"
rsync -a "$REPO/app/src/main/assets/pocket-voices/latents.bin" "$HOST:$WORK/"
python3 - "$PLAN" "$LAB" > /tmp/c242-originals.txt <<'EOF'
import json, sys
from pathlib import Path
for v in json.loads(Path(sys.argv[1]).read_text())["voices"]:
    print(Path(sys.argv[2]) / v["original"])
EOF
rsync -a --files-from=<(sed "s#^$LAB/##" /tmp/c242-originals.txt) "$LAB/" "$HOST:$WORK/originals/"
rm -f /tmp/c242-originals.txt
engines=$(python3 -c "import json,sys; print(' '.join(sorted({v['engine'] for v in json.load(open(sys.argv[1]))['voices']})))" "$PLAN")
: > /tmp/c242-want.txt
for e in $engines; do
  grep -o "\"$e-v[0-9_a-z]*\.tar\.gz\", \"[0-9a-f]\{64\}\"" \
    "$REPO/app/src/main/java/app/marmalade/tts/install/PocketBundleReleases.kt" | tr -d '",' >> /tmp/c242-want.txt
done
echo "$(basename "$ENCODER") $ENCODER_SHA encoder" >> /tmp/c242-want.txt
while read -r f _ _; do
  src="$BUNDLES/$f"; [ "$f" = "$(basename "$ENCODER")" ] && src="$ENCODER"
  rsync -a "$src" "$HOST:$WORK/dl/"
done < /tmp/c242-want.txt
rsync -a /tmp/c242-want.txt "$HOST:$WORK/want.txt"; rm -f /tmp/c242-want.txt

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
for step in $STEPS; do
  $HEAVY $PIN "$PY" scripts/clone-diagnosis/push.py "$step" plan.json out --bundles bundles \
    --latents latents.bin --lab-originals originals --threads 8 > "$step.log" 2>&1 || { tail -n 20 "$step.log"; exit 1; }
  tail -n 4 "$step.log"
done
EOF
mkdir -p "$HUB_OUT"
rsync -a "$HOST:$WORK/out/results.json" "$HOST:$WORK/out/scores.json" "$HUB_OUT/"
rsync -a --delete "$HOST:$WORK/out/audio/" "$HUB_OUT/audio/"
echo "results in $HUB_OUT"
