#!/usr/bin/env bash
# One command for the store screenshots: install the build, seed the demo state,
# capture every screen, frame each with its caption and jar. README.md has the details.
#
#   scripts/store-screenshots/run.sh emulator --apk app/build/outputs/apk/play/debug/app-play-debug.apk
#   scripts/store-screenshots/run.sh emulator --apk … --only 03 04   # redo some shots (ids or file names)
#   scripts/store-screenshots/run.sh frame                           # re-frame out/raw only (captions, jar poses)
#   scripts/store-screenshots/run.sh emulator-stop                   # after --keep-emulator
#   scripts/store-screenshots/run.sh 24281JEGR01333 --apk <apk> --package app.marmalade.tts.<suffix>
#
# Targets:
#   emulator       a headless AVD on the build machine ($STORE_SHOTS_HOST, else $BUILD_HOST: the heavy-work box's ssh name), booted
#                  with scripts/emulator/emulator.sh as its own AVD (mtts-store-shots, port 5592) under
#                  the machine's heavy-job lock, stopped and deleted afterwards. Clear the run with the
#                  machine's gatekeeper first.
#   emulator-stop  stop and delete a kept emulator (frees the lock).
#   <serial>       the Pixel 6a over local adb, under ~/.cache/pixel8a-bench.lock for the whole run;
#                  the app is uninstalled at the end, so it must be a throwaway-suffix build (--package).
#   frame          no device: frame what is already in out/raw.
#
# Options:  --apk PATH        build to install (default: keep whatever is installed)
#           --package ID      the build's application id (default app.marmalade.tts.debug)
#           --bundles DIR     engine bundle cache (default ~/.cache/marmalade-store-shots/bundles)
#           --only ID...      shot ids or file names from shots.json
#           --out DIR         default scripts/store-screenshots/out (raw/ and framed/ under it)
#           --keep-emulator   leave the AVD running (and the lock held); redo captures with capture.py
#                             directly (README), then run.sh emulator-stop
#           --during-game     run even while a game runs on the build machine: only with Max's OK for that run
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
target=${1:?usage: run.sh emulator|emulator-stop|<serial>|frame [options]}; shift
apk="" package="" only=() keep=0 during_game=0
bundles=${STORE_SHOTS_BUNDLES:-$HOME/.cache/marmalade-store-shots/bundles}
out=$here/out
while (($#)); do
    case $1 in
        --apk) apk=$(realpath "$2"); shift 2 ;;
        --package) package=$2; shift 2 ;;
        --bundles) bundles=$2; shift 2 ;;
        --out) out=$2; shift 2 ;;
        --keep-emulator) keep=1; shift ;;
        --during-game) during_game=1; shift ;;
        --only) shift; while (($#)) && [[ $1 != --* ]]; do only+=("$1"); shift; done ;;
        *) echo "unknown option $1" >&2; exit 2 ;;
    esac
done
raw=$out/raw framed=$out/framed
host=${STORE_SHOTS_HOST:-${BUILD_HOST:?set BUILD_HOST (or STORE_SHOTS_HOST) to the heavy-work box ssh name}}
avd=mtts-store-shots port=5592 serial=emulator-5592
sdk='$HOME/Android/Sdk'                 # expanded by the build machine's shell
remote='build/tts/store-shots-run'      # per-run copies, outside the build helper's mirrors
emu() { ssh "$host" "EMU_AVD=$avd EMU_PORT=$port $*" < "$repo/scripts/emulator/emulator.sh"; }
emu_delete() {
    emu 'bash -s stop' || true
    ssh "$host" "rm -rf ~/.android/avd/$avd.avd ~/.android/avd/$avd.ini $remote" || true
}
if [[ $target == emulator-stop ]]; then emu_delete; exit 0; fi

mkdir -p "$raw" "$framed"
# A broken spec or an unknown shot name fails here, before any device work.
python3 "$here/frame.py" --check ${only[@]+--only "${only[@]}"} >/dev/null
captures=$(python3 - "$here/shots.json" ${only[@]+"${only[@]}"} <<'EOF'
import json, sys
shots = json.load(open(sys.argv[1]))["shots"]
want = set(sys.argv[2:])
print(" ".join(dict.fromkeys(s["capture"] for s in shots if not want or s["id"] in want or s["file"] in want)))
EOF
)
[[ -n $captures ]] || { echo "no shots to capture" >&2; exit 2; }
pkg_args=(); [[ -n $package ]] && pkg_args=(--package "$package")

case $target in
frame) ;;
emulator)
    cpus=${STORE_SHOTS_CPUS:-0-7,16-23}   # half the build machine's cores, as its builds use
    if ((!during_game)); then
        rc=0; ssh "$host" '~/.local/bin/game-running' || rc=$?
        # 1 = no game; 0 = a game; anything else (ssh failed, no script) counts as a game.
        ((rc == 1)) || { echo "$host may be running a game (game-running: $rc); try later" \
            "(or --during-game, with Max's OK for this run)" >&2; exit 1; }
    fi
    python3 "$here/bundles.py" "$bundles"
    ssh "$host" "mkdir -p $remote/bundles"
    rsync -a --info=progress0 "$bundles/" "$host:$remote/bundles/"
    [[ -n $apk ]] && rsync -a "$apk" "$host:$remote/app.apk"
    cleanup() {
        if ((keep)); then echo "emulator left running: $serial on $host; stop it with: run.sh emulator-stop"
        else emu_delete; fi
    }
    trap cleanup EXIT
    emu 'bash -s provision' >/dev/null
    ssh "$host" "$sdk/platform-tools/adb start-server"   # outside the lock, so the server never holds it
    # Plain flock (no -o): the emulator inherits the lock and holds it until it exits.
    emu "flock ~/.cache/tts-heavy.lock choom -n 500 -- taskset -c $cpus nice -n 19 bash -s start --wipe" | tail -1
    python3 "$here/capture.py" --serial $serial --ssh "$host" --adb "$sdk/platform-tools/adb" \
        ${apk:+--apk "$remote/app.apk"} ${pkg_args[@]+"${pkg_args[@]}"} --bundles "$remote/bundles" \
        --out "$raw" --only $captures
    ;;
*)
    phone_args=()
    case $target in
        24281JEGR01333)      # the Pixel 6a, the agents' shared test phone
            [[ -n $package && $package != app.marmalade.tts.debug ]] || {
                echo "the 6a run uninstalls the app at the end: build with a throwaway applicationIdSuffix" \
                     "and pass --package (app.marmalade.tts.debug belongs to every branch's build)" >&2; exit 2; }
            phone_args=(flock -o -w 3600 "$HOME/.cache/pixel8a-bench.lock") ;;   # -o: nothing it starts keeps the lock
        emulator-*) ;;       # a local emulator you started yourself
        *) echo "refusing $target: only the Pixel 6a or an emulator (never Max's own phone)" >&2; exit 2 ;;
    esac
    python3 "$here/bundles.py" "$bundles"
    timeout 30 adb start-server      # before the phone lock, so the server never starts inside it
    # capture.py's --bundles is on the adb host, which is this one.
    ${phone_args[@]+"${phone_args[@]}"} timeout 3600 python3 "$here/capture.py" --serial "$target" \
        ${apk:+--apk "$apk"} ${pkg_args[@]+"${pkg_args[@]}"} --bundles "$bundles" --out "$raw" --only $captures \
        $([[ $target == 24281JEGR01333 ]] && echo --uninstall)
    ;;
esac

python3 "$here/frame.py" --raw "$raw" --out "$framed" ${only[@]+--only "${only[@]}"}
echo "framed shots: $framed"
