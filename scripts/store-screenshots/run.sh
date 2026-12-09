#!/usr/bin/env bash
# One command for the store screenshots: install the build, seed the demo state,
# capture every screen, frame each with its caption and jar. README.md has the details.
#
#   scripts/store-screenshots/run.sh emulator --apk app/build/outputs/apk/play/debug/app-play-debug.apk
#   scripts/store-screenshots/run.sh emulator --only 03 04     # redo some shots (ids or file names)
#   scripts/store-screenshots/run.sh frame                      # re-frame out/raw only (captions, jar poses)
#   scripts/store-screenshots/run.sh 24281JEGR01333 --apk <throwaway-suffix APK>   # the shared test phone
#
# Targets:
#   emulator   a headless AVD on the build machine ($STORE_SHOTS_HOST, else $BUILD_HOST: the heavy-work box's ssh name), booted with
#              scripts/emulator/emulator.sh as its own AVD (mtts-store-shots, port 5592) under the
#              machine's heavy-job lock, stopped and deleted afterwards. Clear the run with the
#              machine's gatekeeper first.
#   <serial>   the Pixel 6a over local adb, under ~/.cache/pixel8a-bench.lock for the whole run;
#              the app is uninstalled at the end, so build it with a throwaway applicationIdSuffix.
#   frame      no device: frame what is already in out/raw.
#
# Options:  --apk PATH        build to install (default: keep whatever is installed)
#           --bundles DIR     engine bundle cache (default ~/.cache/marmalade-store-shots/bundles)
#           --only ID...      shot ids or file names from shots.json
#           --out DIR         default scripts/store-screenshots/out (raw/ and framed/ under it)
#           --keep-emulator   leave the AVD running (and the lock held) for more captures
#           --during-game     run even while a game runs on the build machine: only with Max's OK for that run
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
target=${1:?usage: run.sh emulator|<serial>|frame [options]}; shift
apk="" only=() keep=0 during_game=0
bundles=${STORE_SHOTS_BUNDLES:-$HOME/.cache/marmalade-store-shots/bundles}
out=$here/out
while (($#)); do
    case $1 in
        --apk) apk=$(realpath "$2"); shift 2 ;;
        --bundles) bundles=$2; shift 2 ;;
        --out) out=$2; shift 2 ;;
        --keep-emulator) keep=1; shift ;;
        --during-game) during_game=1; shift ;;
        --only) shift; while (($#)) && [[ $1 != --* ]]; do only+=("$1"); shift; done ;;
        *) echo "unknown option $1" >&2; exit 2 ;;
    esac
done
raw=$out/raw framed=$out/framed
mkdir -p "$raw" "$framed"
python3 "$here/frame.py" --check >/dev/null    # a broken spec fails before any device work

# The captures the chosen shots need (shots.json "capture" fields).
captures=$(python3 - "$here/shots.json" "${only[@]}" <<'EOF'
import json, sys
shots = json.load(open(sys.argv[1]))["shots"]
want = set(sys.argv[2:])
print(" ".join(dict.fromkeys(s["capture"] for s in shots if not want or s["id"] in want or s["file"] in want)))
EOF
)
only_args=(); ((${#only[@]})) && only_args=(--only "${only[@]}")

case $target in
frame) ;;
emulator)
    host=${STORE_SHOTS_HOST:-build-host}
    avd=mtts-store-shots port=5592 serial=emulator-5592
    sdk='$HOME/Android/Sdk'
    remote='build/tts/store-shots'      # outside the build helper's mirrors
    cpus=${STORE_SHOTS_CPUS:-0-7,16-23}   # half the build machine's cores, as its builds use
    if ((!during_game)) && ssh "$host" '~/.local/bin/game-running'; then
        echo "$host is running a game; try later (or --during-game, with Max's OK for this run)" >&2; exit 1
    fi
    python3 "$here/bundles.py" "$bundles"
    ssh "$host" "mkdir -p $remote/bundles"
    rsync -a --info=progress0 "$bundles/" "$host:$remote/bundles/"
    [[ -n $apk ]] && rsync -a "$apk" "$host:$remote/app.apk"
    emu() { ssh "$host" "EMU_AVD=$avd EMU_PORT=$port $*" < "$repo/scripts/emulator/emulator.sh"; }
    cleanup() {
        ((keep)) && { echo "emulator left running: $serial on $host (stop: emu stop)"; return; }
        emu 'bash -s stop' || true
        ssh "$host" "rm -rf ~/.android/avd/$avd.avd ~/.android/avd/$avd.ini $remote" || true
    }
    trap cleanup EXIT
    emu 'bash -s provision' >/dev/null
    ssh "$host" "$sdk/platform-tools/adb start-server"   # outside the lock, so the server never holds it
    # Plain flock (no -o): the emulator inherits the lock and holds it until it exits.
    emu "flock ~/.cache/tts-heavy.lock choom -n 500 -- taskset -c $cpus nice -n 19 bash -s start --wipe" | tail -1
    python3 "$here/capture.py" --serial $serial --ssh "$host" --adb "$sdk/platform-tools/adb" \
        ${apk:+--apk "$remote/app.apk"} --bundles "$remote/bundles" --out "$raw" --only $captures
    ;;
*)
    case $target in
        24281JEGR01333) ;;   # the Pixel 6a, the agents' shared test phone
        emulator-*) ;;       # a local emulator you started yourself
        *) echo "refusing $target: only the Pixel 6a or an emulator (never Max's own phone)" >&2; exit 2 ;;
    esac
    python3 "$here/bundles.py" "$bundles"
    lock_args=()
    [[ $target == 24281JEGR01333 ]] && lock_args=(flock -o -w 3600 "$HOME/.cache/pixel8a-bench.lock")   # -o: nothing it starts keeps the lock
    # Push from a local dir: capture.py's --bundles is on the adb host, which is this one.
    "${lock_args[@]}" timeout 3600 python3 "$here/capture.py" --serial "$target" ${apk:+--apk "$apk"} \
        --bundles "$bundles" --out "$raw" --only $captures \
        $([[ $target == 24281JEGR01333 ]] && echo --uninstall)
    ;;
esac

python3 "$here/frame.py" --raw "$raw" --out "$framed" "${only_args[@]}"
echo "framed shots: $framed"
