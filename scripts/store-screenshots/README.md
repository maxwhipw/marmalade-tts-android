# Store screenshots

One command reshoots the Play / F-Droid phone screenshots after a visual change:
it installs a build, puts demo content on a device, captures each screen, and
frames each capture with its caption and the 3D jar in the style Max picked in
#79 (the "S2 amber panorama": caption band on top, the screen in a cream-ringed
card, the jar in front of the card's lower corner, waves running on across the
set). The framed images are 1080x1920 24-bit RGB PNG, Play's 9:16 promotion format.

Nothing here writes to `fastlane/` or the README. New images and any new or
changed caption go to Max in a lab first (public text: his sign-off in final
form); copy them into `fastlane/metadata/android/en-US/images/phoneScreenshots/`
only after his yes.

## Files

| File | What it is |
|---|---|
| `run.sh` | The one command: device, capture, frame. |
| `shots.json` | The set: per shot its id/file name, which capture, theme (the system dark or light mode the capture runs in), caption (and its sign-off state), card side, jar pose and placement. |
| `demo.json` | The demo state: speak text, reader URL, aliases and their apps, the effect being edited, which engine bundles are installed, "languages you speak". |
| `capture.py` | Seeds the app and captures each screen through adb + uiautomator (taps by on-screen label). |
| `frame.py` | Crops each capture and frames it (HTML rendered by headless Chromium, flattened to RGB). |
| `device.py` | adb helpers (local or over ssh), every call with a timeout. |
| `bundles.py` | Checks the sideloaded engine archives against the app's catalog sha256s; fetches missing ones from the catalog URL. |
| `jar/` | The jar renders (800x960 RGBA, `<face>-<R\|L>.png`) and `shots.py`, the Blender script that made them. |
| `fonts/fredoka_variable.ttf` | The caption font (OFL-1.1; the app dropped it in #83 but the store set keeps it). Body text uses the app's own Manrope. |
| `test_frame.py` | Tests for the pure parts: spec loader, layout, crop/flatten, adb parsing, bundle checks. |

Output goes to `out/` (gitignored): `out/raw/<capture>.png` (1080x2400) and
`out/framed/<NN-name>.png` plus `out/framed/strip.webp` (the row, small).

## Prerequisites

- On the machine you run it from: Python 3 with Pillow, and a headless Chromium
  (the Playwright headless shell under `~/.cache/ms-playwright/` is found on its
  own; otherwise set `$CHROME`). Framing is light: it is fine on the hub.
- A Play-flavour **debug** APK of the commit to shoot (`tts-remote-build . :app:assemblePlayDebug`).
  Debug, because capture.py sideloads the engines with `run-as` and marks setup
  done with the debug-only `DevStateService`; the Play flavour has no debug badge
  or developer rows, so the screens are the store's.
- The engine bundle archives `demo.json` lists, in `~/.cache/marmalade-store-shots/bundles`
  (or `--bundles DIR`). `bundles.py` downloads them from the catalog's release URL
  when missing; before a release is uploaded, copy the staged archives in by hand
  (their sha256 must match `PocketBundleReleases.kt`).
- For the default target, ssh to the build machine (`$STORE_SHOTS_HOST`, else
  `$BUILD_HOST`, the heavy-work box's ssh name) with KVM and the SDK's platform-tools. **Clear the run with that
  machine's gatekeeper first** and don't start while a game runs (run.sh refuses;
  `--during-game` overrides that only when Max has OK'd that run). The emulator
  runs pinned to half the cores (`$STORE_SHOTS_CPUS`, default `0-7,16-23`) at nice 19.
  It boots its own AVD (`mtts-store-shots`, emulator-5592, Android 15, Pixel 6
  size) with `scripts/emulator/emulator.sh`, holding `~/.cache/tts-heavy.lock` while
  it runs, and stops and deletes it, plus its copies under `~/build/tts/store-shots-run`,
  at the end. If another build needs the lock, it waits; to free the lock between
  shots, redo the rest later with `--only`.

## Run it

```bash
scripts/store-screenshots/run.sh emulator --apk app/build/outputs/apk/play/debug/app-play-debug.apk
```

About 15 minutes (seeding, seven captures, framing). Then look at `out/framed/` and put the set
in a lab for Max; after his yes, copy the approved files into fastlane (a shot still `pending` stays out).

- Redo some shots: `run.sh emulator --apk … --only 03 06` (ids or file names).
  The demo state is seeded again each run (the AVD starts wiped).
- Iterate on one capture without reseeding: `run.sh emulator --apk … --keep-emulator`,
  then `python3 capture.py --serial emulator-5592 --ssh "$BUILD_HOST" --adb '$HOME/Android/Sdk/platform-tools/adb'
  --bundles build/tts/store-shots-run/bundles --no-seed --only <capture>` as often as needed,
  then `run.sh frame` and **`run.sh emulator-stop`** (the kept emulator holds the heavy lock).
- Change only a caption or a jar placement: edit `shots.json`, then
  `run.sh frame` (re-frames `out/raw`, no device).
- The Pixel 6a instead of the emulator: `run.sh 24281JEGR01333 --apk <apk> --package app.marmalade.tts.<suffix>`.
  It holds `~/.cache/pixel8a-bench.lock` for the whole run and uninstalls the app at
  the end, so build with a throwaway, uncommitted `applicationIdSuffix` and name it
  with `--package`; it refuses `app.marmalade.tts.debug`, which every branch's build
  shares. run.sh refuses every other phone.

The device is restored at the end, also after a failure or timeout: night mode,
navigation mode, the demo-mode status bar and its setting, the soft-keyboard
setting, and the app's per-app locale.

## Change the set

- **Caption:** edit `headline` / `subline` in `shots.json` and set `caption` to
  `proposed` (or `pending <why>`). Once Max signs the exact text off it becomes
  `approved`; `kept` means unchanged from the last signed-off set. `run.sh frame`.
- **Add a shot:** add a capture function to `capture.py` (`cap_<name>`, starting
  with `self.launch(<tab>)`, ending with `self.shot("<name>")`) and list it in
  `PHASE1` (or `PHASE2` if it needs every language installed); add its demo data
  to `demo.json`; add an entry to `shots.json` with that `capture`. File names
  start with the id, because fastlane orders by name.
- **Drop a shot:** delete its `shots.json` entry (and its capture if nothing else
  uses it). Gaps in the numbers are fine, since fastlane only sorts by name: the 2.0.0
  set has no 05 while the voice list waits on the voice renames (#381).
- **Move the jar:** `jar.base` is the y of its base in the 1080x1920 image,
  `jar.nudge` pushes it away from the card; pick values where it covers no app
  content, and check at full size.
- **Demo content:** `demo.json`. Keep it public domain and non-personal, voices
  the build ships, no real API keys (07 is the disclosure before any key).
- **When the UI changes:** capture.py finds controls by their on-screen English
  labels. A renamed label makes a capture stop with `not on screen after …s: '<label>'`
  and the labels it saw; fix the label in `capture.py` or `demo.json`.

## Re-render a jar pose

The jar is the mascot from the design lab (Forgejo `claude-agent/marmalade-design-lab`,
branch `mascot-3d`, `labs/mascot-3d/`). Blender runs on the build machine, not the hub:

```bash
git clone -b mascot-3d <forgejo>/claude-agent/marmalade-design-lab.git /tmp/dl
cp scripts/store-screenshots/jar/shots.py /tmp/dl/labs/mascot-3d/src/
rsync -a /tmp/dl/labs/mascot-3d/{src,tex} \"$BUILD_HOST\":scratch/jar/
ssh \"$BUILD_HOST\" 'cd scratch/jar && nice blender -b --factory-startup --python src/shots.py -- think:L joy:R'
rsync \"$BUILD_HOST\":scratch/jar/renders/'*.png' /tmp/jar/     # 1600x1920
python3 -c "from PIL import Image; import sys; [Image.open(f).resize((800, 960), Image.LANCZOS).save('scripts/store-screenshots/jar/' + f.split('/')[-1], optimize=True) for f in sys.argv[1:]]" /tmp/jar/*.png
```

`R` turns the jar toward the viewer's left (for a card on its left), `L` the other
way. Faces: happy, joy, think, focused, alert, speaking, sleepy (and the lab's others).
Then delete `scratch/jar` and `/tmp/dl`.
