#!/bin/bash
# Voice roster lab (#225): rebuild it after any voice, engine or sentence change. Run on the hub
# from a checkout of main; the heavy steps run on the heavy-work box over ssh.
# Clear the run with the heavy-work box's gatekeeper first (say how many renders `--dry-run` reports).
#
#   scripts/voice-roster/run.sh [--dry-run] [--voices k1,k2] [--steps "setup render score export"]
#
# Hub:    plan.json (plan.py), then the lab page (page.py) into the main checkout's docs/design,
#         and Pocket's gain table (gains.py, #228) into this checkout.
# Remote: WORK (scratch; the archives, unpacked downloads, venv) and CACHE (renders and scores:
#         keep it, it is what makes a rerun render only new pairs).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
HOST=${VOICE_ROSTER_HOST:-${BUILD_HOST:?set BUILD_HOST to the heavy-work box ssh name}}
WORK=${VOICE_ROSTER_WORK:-build/tts/voice-roster-work}      # relative to the remote home; scratch, delete after
CACHE=${VOICE_ROSTER_CACHE:-build/tts/voice-roster-cache}
LOCAL=${VOICE_ROSTER_LOCAL:-$HOME/.cache/voice-roster}
LAB=${VOICE_ROSTER_LAB:-$HOME/coding/marmalade-tts-android/docs/design}
BUNDLES=${VOICE_ROSTER_BUNDLES:-$HOME/coding/scratch/c203/release:$HOME/coding/scratch/c219/bundles:$HOME/coding/scratch/c187/release}
STEPS="setup render score export"
DRY=0; VOICES=()
while [ $# -gt 0 ]; do
  case $1 in
    --dry-run) DRY=1 ;;
    --voices) VOICES=(--voices "$2"); shift ;;
    --steps) STEPS=$2; shift ;;
    *) echo "unknown option $1"; exit 2 ;;
  esac
  shift
done
mkdir -p "$LOCAL"
python3 "$HERE/plan.py" --out "$LOCAL/plan.json" "${VOICES[@]}"

# What is already cached remotely: a render needs its .wav and .json.
ssh "$HOST" "mkdir -p '$CACHE/renders' '$WORK/dl' '$WORK/scripts/voice-roster' '$WORK/scripts/voice-library' '$WORK/scripts/pocket-bundle' && cd '$CACHE/renders' && ls" > "$LOCAL/cached.txt"
python3 - "$LOCAL/plan.json" "$LOCAL/cached.txt" <<'EOF'
import json, sys
plan = json.load(open(sys.argv[1]))
have = set(open(sys.argv[2]).read().split())
todo = [j for j in plan["jobs"] if f"{j['key']}.wav" not in have or f"{j['key']}.json" not in have]
print(f"{len(plan['jobs'])} renders in the plan, {len(todo)} to render")
EOF
[ $DRY = 1 ] && exit 0

# Inputs: this folder, the plan, the APK's latents, and (to render) any download archive the box lacks.
rsync -a --delete --exclude __pycache__ "$HERE/" "$HOST:$WORK/scripts/voice-roster/"
rsync -a "$ROOT/scripts/voice-library/build_latents.py" "$ROOT/scripts/voice-library/build_bundles.py" "$ROOT/scripts/voice-library/licences.py" \
  "$HOST:$WORK/scripts/voice-library/"
rsync -a "$ROOT/scripts/pocket-bundle/make_voice_cache.py" "$HOST:$WORK/scripts/pocket-bundle/"
rsync -a "$LOCAL/plan.json" "$HOST:$WORK/plan.json"
rsync -a "$ROOT/app/src/main/assets/pocket-voices/latents.bin" "$HOST:$WORK/latents.bin"
case " $STEPS " in *" render "*)
for f in $(python3 -c "import json,sys; p=json.load(open(sys.argv[1])); print(' '.join([e['file'] for e in p['engines']] + [p['encoder']['file']]))" "$LOCAL/plan.json"); do
  if ! ssh "$HOST" "test -f '$WORK/dl/$f'"; then
    src=$(IFS=:; for d in $BUNDLES; do [ -f "$d/$f" ] && echo "$d/$f" && break; done || true)
    [ -n "$src" ] || { echo "no $f in $BUNDLES"; exit 1; }
    rsync -a "$src" "$HOST:$WORK/dl/"
  fi
done ;;
esac

# Detached on the box (setsid + nohup), so a dropped ssh doesn't stop a long run; this waits for it.
ssh "$HOST" "cd && rm -f '$WORK/run.pid' && setsid -f bash '$WORK/scripts/voice-roster/remote.sh' '$WORK' '$CACHE' $STEPS \
  > '$WORK/run.log' 2>&1 < /dev/null"
until ssh "$HOST" "test -s '$WORK/run.pid'"; do sleep 2; done
echo "running on $HOST; log: $WORK/run.log"
while ssh "$HOST" "kill -0 \$(cat '$WORK/run.pid') 2>/dev/null"; do sleep 60; done
ssh "$HOST" "tail -n 25 '$WORK/run.log'; grep -q '^voice-roster: done$' '$WORK/run.log'" || { echo "remote run failed"; exit 1; }

# Results and audio back to the lab folder (the page and its audio are gitignored).
case " $STEPS " in *" export "*) ;; *) exit 0 ;; esac
mkdir -p "$LAB/voice-roster-lab"
rsync -a --delete "$HOST:$WORK/out/audio/" "$LAB/voice-roster-lab/audio/"
rsync -a "$HOST:$WORK/out/results.json" "$HOST:$WORK/out/loudness.json" "$LAB/voice-roster-lab/"
python3 "$HERE/page.py" "$LAB/voice-roster-lab/results.json" "$LAB/voice-roster-lab.html"

# Pocket's output gain per voice x engine (#228), into this checkout's Kotlin: commit the change.
# A pilot (--voices) measures only some voices, so it leaves the table alone.
if [ ${#VOICES[@]} = 0 ]; then
  python3 "$HERE/gains.py" --results "$LAB/voice-roster-lab/results.json" --loudness "$LAB/voice-roster-lab/loudness.json"
  git -C "$ROOT" status --short -- app/src/main/java/app/marmalade/tts/engine/pocket/PocketVoiceGainData.kt
fi
