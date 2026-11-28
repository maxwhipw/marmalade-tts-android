#!/bin/bash
# Same-words clones for the native voices lab (#231). Run on the hub; the heavy steps run on the
# heavy-work box over ssh. Clear each run with the heavy-work box's gatekeeper first.
#
#   scripts/voice-roster/same_words.sh [--dry-run] [--voices k1,k2] [--steps "setup transcribe render verify ecapa export"]
#
# Two passes the first time: --steps "setup transcribe", hand-check ~/.cache/voice-roster/transcripts.json
# (fix words in LAB/native-voices-lab/same-words-overrides.json), then --steps "render export".
# render also ASR-checks each new clone (#247); "verify" checks the held-out pairs already rendered.
# Export always takes the full set (no --voices): it replaces the lab's same-words files.
# Hub:    the plan (same_words.py) from this checkout, the lab's donors.json/characters.json and
#         data-curator's library/heldout.tsv and research/voice-search-candidates-2026-11.tsv; the results into LAB/native-voices-lab/same-words.json + same-words/.
# SAME_WORDS_NO_LOCK=1: skip the box's shared heavy-job lock, only when the gatekeeper says a small job may.
# Remote: WORK (scratch: venv, downloads, character takes; delete after) and the roster's CACHE (keep it).
# The character takes and the donors' audio stay in-house: the box, the hub's gitignored lab folder.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
HOST=${VOICE_ROSTER_HOST:-${BUILD_HOST:?set BUILD_HOST to the heavy-work box ssh name}}
WORK=${SAME_WORDS_WORK:-build/tts/c231-work}                # relative to the remote home; scratch
CACHE=${VOICE_ROSTER_CACHE:-build/tts/voice-roster-cache}
LOCAL=${VOICE_ROSTER_LOCAL:-$HOME/.cache/voice-roster}
LAB=${VOICE_ROSTER_LAB:-$HOME/coding/data-curator/labs/voice-curation}
# data-curator's held-out takes (library/heldout.tsv; until that is on its main, a copy of the branch's file)
HELDOUT=${SAME_WORDS_HELDOUT:-$HOME/coding/data-curator/library/heldout.tsv}
# #252: alternative reference clips ("<key>~refN" rows), same columns
REFS=${SAME_WORDS_REFS:-$HOME/coding/data-curator/library/ref-candidates.tsv}
BUNDLES=${VOICE_ROSTER_BUNDLES:-$HOME/coding/scratch/c203/release:$HOME/coding/scratch/c219/bundles:$HOME/coding/scratch/c187/release}
STEPS="setup transcribe render ecapa export"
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
# The export replaces the lab's same-words.json and same-words/ with this run's voices only, so a
# --voices run that exports wipes every other voice from the lab (it did on 2026-11-20). Renders are
# cached on the box: render the few with --voices if you like, then export the full set.
if [ ${#VOICES[@]} -gt 0 ] && [[ " $STEPS " == *" export "* ]]; then
  echo "export replaces the whole lab: run it without --voices"; exit 2
fi
mkdir -p "$LOCAL"
PLAN="$LOCAL/same-words-plan.json"
# SAME_WORDS_ENGINE_OVERRIDE="ja=/path/bundle.tar.gz=Label": a lab-only engine bundle (#258); its folder joins BUNDLES.
# Unset, the lab's own LAB/native-voices-lab/engine-override.txt (one such line) applies, so a run can't quietly
# fall back to the shipped engine's cached renders. SAME_WORDS_ENGINE_OVERRIDE=none renders the shipped engines.
if [ -z "${SAME_WORDS_ENGINE_OVERRIDE:-}" ] && [ -s "$LAB/native-voices-lab/engine-override.txt" ]; then
  SAME_WORDS_ENGINE_OVERRIDE=$(sed -e "s|^\([^=]*=\)~/|\1$HOME/|" "$LAB/native-voices-lab/engine-override.txt" | head -n 1)
  echo "engine override from the lab: $SAME_WORDS_ENGINE_OVERRIDE"
fi
[ "${SAME_WORDS_ENGINE_OVERRIDE:-}" = none ] && SAME_WORDS_ENGINE_OVERRIDE=
OVR=()
if [ -n "${SAME_WORDS_ENGINE_OVERRIDE:-}" ]; then
  OVR=(--engine-override "$SAME_WORDS_ENGINE_OVERRIDE")
  o=${SAME_WORDS_ENGINE_OVERRIDE#*=}; o=${o/#\~/$HOME}; BUNDLES="$(dirname "${o%%=*}"):$BUNDLES"
fi
python3 "$HERE/same_words.py" --out "$PLAN" --lab "$LAB" --remote-inputs "~/$WORK/inputs" --heldout "$HELDOUT" --refs "$REFS" "${VOICES[@]}" "${OVR[@]}"
[ $DRY = 1 ] && exit 0

ssh "$HOST" "mkdir -p '$WORK/dl' '$WORK/inputs' '$WORK/scripts/voice-roster' '$WORK/scripts/voice-library' '$WORK/scripts/pocket-bundle' '$WORK/scripts/clone-diagnosis' '$CACHE'"
rsync -a --delete --exclude __pycache__ "$HERE/" "$HOST:$WORK/scripts/voice-roster/"
rsync -a "$ROOT/scripts/voice-library/build_latents.py" "$ROOT/scripts/voice-library/build_bundles.py" "$ROOT/scripts/voice-library/licences.py" \
  "$HOST:$WORK/scripts/voice-library/"
rsync -a "$ROOT/scripts/pocket-bundle/make_voice_cache.py" "$HOST:$WORK/scripts/pocket-bundle/"
rsync -a "$ROOT/scripts/clone-diagnosis/push.py" "$HOST:$WORK/scripts/clone-diagnosis/"   # #252's push rows
rsync -a "$PLAN" "$HOST:$WORK/plan.json"
rsync -a "$ROOT/app/src/main/assets/pocket-voices/latents.bin" "$HOST:$WORK/latents.bin"
# Character takes (in-house only), named by voice key as the plan expects.
python3 -c "import json,sys; [print(e['key'], e['voice']['clip']['hub_path']) for e in json.load(open(sys.argv[1]))['voices'] if e['group'] == 'character']" "$PLAN" |
  while read -r key src; do rsync -a "$src" "$HOST:$WORK/inputs/$key.wav"; done
case " $STEPS " in *" render "*)
# Downloads: from another roster scratch on the box if one has it, else from the hub.
for f in $(python3 -c "import json,sys; p=json.load(open(sys.argv[1])); print(' '.join([e['file'] for e in p['engines']] + [p['encoder']['file']]))" "$PLAN"); do
  if ! ssh "$HOST" "test -f '$WORK/dl/$f' || { s=\$(ls build/tts/*/dl/'$f' 2>/dev/null | head -n 1); [ -n \"\$s\" ] && cp \"\$s\" '$WORK/dl/'; }"; then
    src=$(IFS=:; for d in $BUNDLES; do [ -f "$d/$f" ] && echo "$d/$f" && break; done || true)
    [ -n "$src" ] || { echo "no $f in $BUNDLES"; exit 1; }
    rsync -a "$src" "$HOST:$WORK/dl/"
  fi
done ;;
esac

# Detached on the box (setsid + nohup), so a dropped ssh doesn't stop a long run; this waits for it.
ssh "$HOST" "cd && rm -f '$WORK/run.pid' && SAME_WORDS_NO_LOCK=${SAME_WORDS_NO_LOCK:-0} setsid -f bash '$WORK/scripts/voice-roster/same_words_remote.sh' '$WORK' '$CACHE' $STEPS \
  > '$WORK/run.log' 2>&1 < /dev/null"
until ssh "$HOST" "test -s '$WORK/run.pid'"; do sleep 2; done
echo "running on $HOST; log: $WORK/run.log"
while ssh "$HOST" "kill -0 \$(cat '$WORK/run.pid') 2>/dev/null"; do sleep 30; done
ssh "$HOST" "tail -n 25 '$WORK/run.log'; grep -q '^same-words: done$' '$WORK/run.log'" || { echo "remote run failed"; exit 1; }

rsync -a "$HOST:$WORK/out/transcripts.json" "$LOCAL/transcripts.json" 2>/dev/null || true
case " $STEPS " in *" export "*) ;; *) echo "transcripts: $LOCAL/transcripts.json"; exit 0 ;; esac
# The export replaces the lab: refuse one with fewer cards or rendered voices than the lab has now
# (SAME_WORDS_ALLOW_SHRINK=1 when that is meant, e.g. a voice dropped on purpose).
rsync -a "$HOST:$WORK/out/same-words.json" "$LOCAL/same-words.new.json"
python3 "$HERE/same_words.py" --check-shrink "$LAB/native-voices-lab/same-words.json" "$LOCAL/same-words.new.json" \
  || [ "${SAME_WORDS_ALLOW_SHRINK:-0}" = 1 ] || exit 1
mkdir -p "$LAB/native-voices-lab/same-words"
rsync -a --delete "$HOST:$WORK/out/same-words/" "$LAB/native-voices-lab/same-words/"
# cp, not mv: in data-curator's lab same-words.json is a committed symlink into its audio dir, and mv
# would replace the link with a file (dirtying its git); cp writes through it.
cp "$LOCAL/same-words.new.json" "$LAB/native-voices-lab/same-words.json" && rm "$LOCAL/same-words.new.json"
echo "-> $LAB/native-voices-lab/same-words.json"
