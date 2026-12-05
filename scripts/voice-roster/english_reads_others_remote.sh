#!/bin/bash
# English voices reading other languages (#329): heavy-work box side, called by english_reads_others.sh.
#
#   english_reads_others_remote.sh WORK STEP...     STEP: setup | render | clips | score
#
# WORK holds plan.json, latents.bin, dl/ (the archives), bundles/ (unpacked), cache/ (renders), out/ (clips,
# transcripts), venv/. Heavy steps run under the box's shared heavy-job lock, pinned to half the cores at nice 19.
set -euo pipefail
WORK=$(realpath -m "$1"); shift
HERE=$(cd "$(dirname "$0")" && pwd)
PY="$WORK/venv/bin/python"
PIN="taskset -c 0-7,16-23 nice -n 19"
HEAVY="flock -o $HOME/.cache/tts-heavy.lock choom -n 500 --"
mkdir -p "$WORK/bundles" "$WORK/cache" "$WORK/out"
[ -s "$WORK/run.pid" ] || echo $$ > "$WORK/run.pid"

memory_ok() {
  local avail; avail=$(free -g | awk '/^Mem:/{print $7}')
  if [ "$avail" -lt 20 ]; then echo "only ${avail} GB available, need 20: stopping"; exit 1; fi
}

no_game() {  # renders and transcriptions wait while a game runs (a missing script counts as a game)
  while [ ! -x ~/.local/bin/game-running ] || ~/.local/bin/game-running; do echo "game running: waiting"; sleep 60; done
}

for step in "$@"; do
  case $step in
    setup)
      [ -x "$PY" ] || { ~/.local/bin/uv venv -q --python 3.12 "$WORK/venv"
        ~/.local/bin/uv pip install -q --python "$PY" -r "$HERE/requirements.lock" \
          --index-strategy unsafe-best-match --extra-index-url https://download.pytorch.org/whl/cpu; } ;;
    render)
      "$PY" - "$WORK/plan.json" "$WORK/dl" "$WORK/bundles" <<'EOF'
import hashlib, json, subprocess, sys
from pathlib import Path
plan, dl, out = json.loads(Path(sys.argv[1]).read_text()), Path(sys.argv[2]), Path(sys.argv[3])
for e in plan["engines"]:
    stamp = out / e["engine"] / ".sha256"
    if stamp.is_file() and stamp.read_text().strip() == e["sha256"]:
        continue
    got = hashlib.sha256((dl / e["file"]).read_bytes()).hexdigest()
    if got != e["sha256"]:
        sys.exit(f"{e['file']}: sha256 {got} != {e['sha256']}")
    subprocess.run(["rm", "-rf", str(out / e["engine"]), str(out / ".tmp")], check=True)
    (out / ".tmp").mkdir()
    subprocess.run(["tar", "xzf", str(dl / e["file"]), "-C", str(out / ".tmp")], check=True)
    next((out / ".tmp").iterdir()).rename(out / e["engine"])
    (out / ".tmp").rmdir()
    stamp.write_text(e["sha256"])
    print("unpacked", e["engine"], e["file"])
EOF
      no_game; memory_ok
      $HEAVY $PIN "$PY" "$HERE/render.py" "$WORK/plan.json" "$WORK/cache" --bundles "$WORK/bundles" \
        --latents "$WORK/latents.bin" --threads 6 ;;
    clips) $PIN "$PY" "$HERE/english_reads_others.py" clips "$WORK/plan.json" "$WORK/cache" "$WORK/out" --bundles "$WORK/bundles" ;;
    score)
      no_game; memory_ok
      $HEAVY $PIN "$PY" "$HERE/english_reads_others.py" score "$WORK/plan.json" "$WORK/out" --threads 6 ;;
    *) echo "unknown step $step"; exit 2 ;;
  esac
done
echo "english-reads-others: done"
