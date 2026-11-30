#!/bin/bash
# Voice roster (#225), heavy-work box side. run.sh copies this folder, plan.json and the APK's
# latents.bin to WORK and calls it; clear the run with the heavy-work box's gatekeeper first.
#
#   remote.sh WORK CACHE STEP...     STEP: setup | unpack | render | score | export | gains | all
#   (gains: Pocket's output gains solved after the app's chain, #285; VOICE_ROSTER_TARGET=<LUFS> overrides
#   gains.TARGET_LUFS)
#
# WORK  scratch: venv/, bundles/ (unpacked downloads, render only), dl/ (the archives), out/ (results.json,
#       loudness.json, solved.json, audio/)
# CACHE the render and score cache that makes reruns incremental (keep it between runs)
# Heavy steps run under the box's shared heavy-job lock, pinned to half the cores at nice 19.
set -euo pipefail
WORK=$(realpath -m "$1"); CACHE=$(realpath -m "$2"); shift 2
HERE=$(cd "$(dirname "$0")" && pwd)
PY="$WORK/venv/bin/python"
PIN="taskset -c 0-7,16-23 nice -n 19"
HEAVY="flock -o $HOME/.cache/tts-heavy.lock choom -n 500 --"
mkdir -p "$CACHE" "$WORK/bundles" "$WORK/out"
[ -s "$WORK/run.pid" ] || echo $$ > "$WORK/run.pid"   # run.sh waits on this process

memory_ok() {
  local avail; avail=$(free -g | awk '/^Mem:/{print $7}')
  if [ "$avail" -lt 20 ]; then echo "only ${avail} GB available, need 20: stopping"; exit 1; fi
}

unpack() {  # every download the plan names, checked against its sha256, plus the v34 encoder
  "$PY" - "$WORK/plan.json" "$WORK/dl" "$WORK/bundles" <<'EOF'
import hashlib, json, subprocess, sys
from pathlib import Path
plan, dl, out = json.loads(Path(sys.argv[1]).read_text()), Path(sys.argv[2]), Path(sys.argv[3])
want = [(e["engine"], e["file"], e["sha256"]) for e in plan["engines"]]
want.append(("encoder", plan["encoder"]["file"], plan["encoder"]["sha256"]))
for name, f, sha in want:
    stamp = out / name / ".sha256"
    if stamp.is_file() and stamp.read_text().strip() == sha:
        continue
    got = hashlib.sha256((dl / f).read_bytes()).hexdigest()
    if got != sha:
        sys.exit(f"{f}: sha256 {got} != {sha}")
    subprocess.run(["rm", "-rf", str(out / name), str(out / ".tmp")], check=True)
    (out / ".tmp").mkdir()
    subprocess.run(["tar", "xzf", str(dl / f), "-C", str(out / ".tmp")], check=True)
    top = next((out / ".tmp").iterdir())
    top.rename(out / name)
    (out / ".tmp").rmdir()
    stamp.write_text(sha)
    print("unpacked", name, f)
EOF
}

for step in "$@"; do
  case $step in
    setup)
      if [ ! -x "$PY" ]; then
        UV=~/.local/bin/uv
        $UV venv -q --python 3.12 "$WORK/venv"
        if [ -f "$HERE/requirements.lock" ]; then
          $UV pip install -q --python "$PY" -r "$HERE/requirements.lock" \
            --index-strategy unsafe-best-match --extra-index-url https://download.pytorch.org/whl/cpu
        else
          # torch from the CPU-only index (its wheels carry no upload dates), the rest a week old or more.
          $UV pip install -q --python "$PY" torch torchaudio --index-url https://download.pytorch.org/whl/cpu
          $UV pip install -q --python "$PY" -r "$HERE/requirements.in" \
            --exclude-newer "$(date -d '7 days ago' +%Y-%m-%d)" --index-strategy unsafe-best-match \
            --extra-index-url https://download.pytorch.org/whl/cpu
          $UV pip freeze --python "$PY" > "$WORK/requirements.lock"
          [ -s "$WORK/requirements.lock" ] || { echo "empty freeze"; exit 1; }
          echo "froze $(wc -l < "$WORK/requirements.lock") packages into $WORK/requirements.lock"
        fi
      fi ;;
    unpack) unpack ;;   # only the downloads (same_words_remote.sh, #231)
    render)
      unpack
      memory_ok
      # Two workers, each its own engines (render.py --shard), 6 threads each.
      $HEAVY bash -c "$PIN $PY '$HERE/render.py' '$WORK/plan.json' '$CACHE' --bundles '$WORK/bundles' \
          --latents '$WORK/latents.bin' --threads 6 --shard 0/2 --route-check > '$WORK/render0.log' 2>&1 &
        $PIN $PY '$HERE/render.py' '$WORK/plan.json' '$CACHE' --bundles '$WORK/bundles' \
          --latents '$WORK/latents.bin' --threads 6 --shard 1/2 > '$WORK/render1.log' 2>&1 &
        wait -n; a=\$?; wait -n; b=\$?; exit \$((a|b))" || { tail -n 5 "$WORK"/render?.log; exit 1; }
      tail -n 2 "$WORK"/render?.log ;;
    score)
      memory_ok
      # Two workers, 6 threads each, each a share of every model's items.
      $HEAVY bash -c "$PIN $PY '$HERE/score.py' '$WORK/plan.json' '$CACHE' --threads 6 --shard 0/2 > '$WORK/score0.log' 2>&1 &
        $PIN $PY '$HERE/score.py' '$WORK/plan.json' '$CACHE' --threads 6 --shard 1/2 > '$WORK/score1.log' 2>&1 &
        wait -n; a=\$?; wait -n; b=\$?; exit \$((a|b))" || { tail -n 20 "$WORK"/score?.log; exit 1; }
      grep -hE "^(whisper|kana|nemotron|ecapa|wavlm|loudness):" "$WORK"/score?.log | tail -n 20 ;;
    export)
      rm -rf "$WORK/out"; mkdir -p "$WORK/out"
      $PIN "$PY" "$HERE/export.py" "$WORK/plan.json" "$CACHE" "$WORK/out" ;;
    gains)
      memory_ok
      $HEAVY $PIN "$PY" "$HERE/gains.py" solve --results "$WORK/out/results.json" --loudness "$WORK/out/loudness.json" \
        --cache "$CACHE" --out "$WORK/out/solved.json" --workers 8 ${VOICE_ROSTER_TARGET:+--target "$VOICE_ROSTER_TARGET"} ;;
    all) "$0" "$WORK" "$CACHE" setup render score export gains ;;
    *) echo "unknown step $step"; exit 2 ;;
  esac
done
echo "voice-roster: done"
