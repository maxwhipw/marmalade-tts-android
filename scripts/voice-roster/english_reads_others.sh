#!/bin/bash
# English voices reading other languages (#329): hub side. Plans here, renders, cuts the paragraph clips
# and transcribes them on the heavy-work box, then writes the table and the lab here.
# Clear the run with the heavy-work box's gatekeeper first (the plan step prints the counts).
#
#   scripts/voice-roster/english_reads_others.sh [--dry-run] [--steps "setup render clips score"]
#
# Box:   WORK (scratch: venv, downloads, render cache, clips; delete it after a run)
# Hub:   LOCAL (plan, transcripts, table) and the lab page with its audio beside it (gitignored).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
HOST=${C329_HOST:-${BUILD_HOST:?set BUILD_HOST to the heavy-work box ssh name}}
WORK=${C329_WORK:-c329}                                  # relative to the remote home
LOCAL=${C329_LOCAL:-$HOME/.cache/c329}
ARCHIVES=${C329_BUNDLES:-$HOME/labs/tts-rc-mirror/v35}  # the download archives the catalog names
LAB=${C329_LAB:-$HOME/coding/marmalade-tts-android/docs/design/english-reads-others-lab.html}
STEPS="setup render clips score"
DRY=0
while [ $# -gt 0 ]; do
  case $1 in
    --dry-run) DRY=1 ;;
    --steps) STEPS=$2; shift ;;
    *) echo "unknown option $1"; exit 2 ;;
  esac
  shift
done
mkdir -p "$LOCAL"
python3 "$HERE/english_reads_others.py" plan --out "$LOCAL/plan.json" --bundles "$ARCHIVES"
[ $DRY = 1 ] && exit 0

if [ -n "$STEPS" ]; then
  ssh "$HOST" "mkdir -p '$WORK/scripts/voice-roster' '$WORK/dl'"
  rsync -a --delete --exclude __pycache__ "$HERE/" "$HOST:$WORK/scripts/voice-roster/"
  rsync -a "$LOCAL/plan.json" "$HOST:$WORK/plan.json"
  rsync -a "$ROOT/app/src/main/assets/pocket-voices/latents.bin" "$HOST:$WORK/latents.bin"
  case " $STEPS " in *" render "*)
    for f in $(python3 -c "import json,sys; print(' '.join(e['file'] for e in json.load(open(sys.argv[1]))['engines']))" "$LOCAL/plan.json"); do
      rsync -a "$ARCHIVES/$f" "$HOST:$WORK/dl/"
    done ;;
  esac
  # Detached on the box, so a dropped ssh doesn't stop the run; this waits for it.
  ssh "$HOST" "cd && rm -f '$WORK/run.pid' && setsid -f bash '$WORK/scripts/voice-roster/english_reads_others_remote.sh' '$WORK' $STEPS \
    > '$WORK/run.log' 2>&1 < /dev/null"
  until ssh "$HOST" "test -s '$WORK/run.pid'"; do sleep 2; done
  echo "running on $HOST; log: $WORK/run.log"
  while ssh "$HOST" "kill -0 \$(cat '$WORK/run.pid') 2>/dev/null"; do sleep 30; done
  ssh "$HOST" "tail -n 15 '$WORK/run.log'; grep -q '^english-reads-others: done$' '$WORK/run.log'" || { echo "remote run failed"; exit 1; }
  audio="${LAB%.html}"
  mkdir -p "$audio"
  rsync -a --delete --include '*.opus' --exclude '*' "$HOST:$WORK/out/audio/" "$audio/"
  rsync -a "$HOST:$WORK/out/transcripts.json" "$HOST:$WORK/out/clips.json" "$LOCAL/"
fi
python3 "$HERE/english_reads_others.py" report "$LOCAL/plan.json" "$LOCAL" --lab "$LAB" \
  ${C329_SUMMARY:+--summary "$C329_SUMMARY"}
