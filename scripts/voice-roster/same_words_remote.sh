#!/bin/bash
# Same-words clones (#231), heavy-work box side. same_words.sh copies this folder, the plan, the APK's
# latents.bin and the character takes to WORK and calls it; clear the run with the heavy-work box's gatekeeper.
#
#   same_words_remote.sh WORK CACHE STEP...   STEP: setup | transcribe | render | verify | ecapa | export
#
# WORK  scratch (~/build/tts/c231-work): venv/, dl/ + bundles/ (downloads), inputs/ (character takes), out/
# CACHE the roster's shared render and score cache (keep it; never delete from it)
# Heavy steps run under the box's shared heavy-job lock, pinned to half the cores at nice 19, two workers.
set -euo pipefail
WORK=$(realpath -m "$1"); CACHE=$(realpath -m "$2"); shift 2
HERE=$(cd "$(dirname "$0")" && pwd)
PY="$WORK/venv/bin/python"
PIN="taskset -c 0-7,16-23 nice -n 19"
# A small job the gatekeeper clears to skip the shared lock (Max's rule) sets SAME_WORDS_NO_LOCK=1.
if [ "${SAME_WORDS_NO_LOCK:-0}" = 1 ]; then HEAVY="choom -n 500 --"; else HEAVY="flock -o $HOME/.cache/tts-heavy.lock choom -n 500 --"; fi
SW="$HERE/same_words_remote.py"
mkdir -p "$CACHE" "$WORK/out"
[ -s "$WORK/run.pid" ] || echo $$ > "$WORK/run.pid"   # same_words.sh waits on this process

memory_ok() {
  local avail; avail=$(free -g | awk '/^Mem:/{print $7}')
  if [ "$avail" -lt 20 ]; then echo "only ${avail} GB available, need 20: stopping"; exit 1; fi
}

two() {  # STEP [extra args]: two shards of one step, 6 threads each, under the heavy lock
  local step=$1; shift
  memory_ok
  $HEAVY bash -c "$PIN $PY '$SW' '$WORK/plan.json' '$CACHE' '$WORK/out' --steps $step --threads 6 --shard 0/2 $* > '$WORK/$step-0.log' 2>&1 &
    $PIN $PY '$SW' '$WORK/plan.json' '$CACHE' '$WORK/out' --steps $step --threads 6 --shard 1/2 $* > '$WORK/$step-1.log' 2>&1 &
    wait -n; a=\$?; wait -n; b=\$?; exit \$((a|b))" || { tail -n 15 "$WORK/$step"-?.log; exit 1; }
  tail -n 2 "$WORK/$step"-?.log
}

for step in "$@"; do
  case $step in
    setup) bash "$HERE/remote.sh" "$WORK" "$CACHE" setup ;;
    transcribe)
      two transcribe
      $PIN "$PY" "$SW" "$WORK/plan.json" "$CACHE" "$WORK/out" --steps transcripts ;;
    render)   # each worker then verifies its new main clones (#247)
      bash "$HERE/remote.sh" "$WORK" "$CACHE" unpack
      two render --bundles "'$WORK/bundles'" --latents "'$WORK/latents.bin'" ;;
    verify) two verify ;;   # the held-out pairs (#247)
    ecapa) two ecapa ;;     # likeness: every main clone and held-out original (Max, 2026-11-23)
    export)
      rm -rf "$WORK/out/same-words"
      $PIN "$PY" "$SW" "$WORK/plan.json" "$CACHE" "$WORK/out" --steps transcripts,export ;;
    *) echo "unknown step $step"; exit 2 ;;
  esac
done
echo "same-words: done"
