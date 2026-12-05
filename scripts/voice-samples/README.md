# Voice audition samples (#204)

`app/src/main/assets/voice-samples/` holds one short clip per voice a user is
offered (`VoiceSampleSet.voices`, which leaves out the Pocket voices
`scripts/voice-library/config.json` withholds, and `EXCLUDED` /
`EXCLUDED_PACKS`, each with its reason): the voice saying its preview line
(`PreviewLines.lineFor`). A preview button plays the clip at once instead of
loading the engine (`SpeechPlayer.preview` → `MarmaladeSynthService`), falling
back to a live render when the voice has no clip of that exact line, or its
engine isn't installed.

**Re-run this whenever the voice set, a voice's weights or a preview line
changes.** `VoiceSamplesTest` fails until you do: it checks that the manifest
covers exactly the offered voices, each with its current line. When voices
only leave an engine because they aren't recorded in its language (#259: each
voice is offered only by its own language's engine) or their language holds
them back for now (#261, `PocketLanguages.ONLY_VOICE_KEYS`), `render.py prune` drops
their clips and manifest rows and leaves every other byte alone: no emulator.

## How the clips are made

The app renders them itself, so they are what the app says:

1. `render.py emulator` boots the headless emulator on the build machine
   (`scripts/emulator/emulator.sh`, its own AVD from `config.json`), installs
   the debug APK and starts `VoiceSampleService` (debug builds only). That
   lists the voices and their lines, installs their engines and packs through
   the app's own installer, and renders each line through the app's system
   TTS path: the engines at their defaults (Pocket at each voice's locked
   temperature, #232, else 0.3), the AudioSeal mark (0x4D54) added by the app
   as for any on-device speech.
2. `render.py encode` trims edge silence, encodes Ogg Opus (32 kbit/s, 120 ms
   frames, `-application audio`, bit-exact), runs the AudioSeal detector on
   every decoded clip (fails below 0.9 of frames marked), and writes the
   clips plus `manifest.json` (file, text, sha256, duration, detector score),
   then runs `level` (below).

## The level a clip plays at (#330)

A preview must sound as loud as the voice's live speech. The clips can't
carry that level in their bytes: #204's set was rendered before #228's
per-voice gains existed (at the cloned recording's own level, 4 to 21 dB
under live speech) and later clips at older gain tables, and baking a level
in would mean an Opus re-encode, a second lossy generation, every time the
target moves. So `manifest.json` carries each clip's `gainDb`, and the app
plays the clip through that gain and `PocketLimiter`, the live output stage
(`VoiceSampleLevel`). `render.py level` solves each gain through
`scripts/voice-roster/pocketpcm.py`'s exact port of that chain (48 kHz) to
`PocketVoiceGainData.TARGET_LUFS`, the level live Pocket speech is solved at,
with `gains.py`'s solver (within 0.1 LU, at most +24 dB), and records the
clip's own `lufs` and its `lufsPlayed`. It leaves the clips byte for byte and
takes seconds a clip: light work, fine on the hub.

**Re-run `level` whenever the gain table's target changes** (`gains.py
--target` or `TARGET_LUFS`): `VoiceSamplesTest` fails until you do.

```bash
python3 scripts/voice-samples/render.py level   # a venv with numpy, scipy, pyloudnorm; ffmpeg on the PATH
```

What keeps the mark (measured on #204's first run, where 341 of 660 clips
fell under 0.9): the head cut starts on AudioSeal's 20 ms grid, and a clip
whose mark it still weakens keeps its lead-in; `-application voip` cost the
mark on some voices, `audio` doesn't, at the same size. A loud stretch
under 0.4 s after a silence of 1.2 s or more is cut (Pocket Japanese can
leave a click seconds after the line); a longer one is a second sentence and
stays. A take that never rises above -30 dBFS fails the run, and so does one
under half its engine's median length (half a line?): re-render it, and if it
stays near-silent, the voice goes in `VoiceSampleSet.EXCLUDED` with its
reason. (#206 had a per-language exclusion for a voice a language's model
can't speak at all; it left with the two voices it held in #253: bring it
back from git if one turns up.) `encode` also refuses any voice
`scripts/voice-library/config.json` withholds.

Pocket samples at random, so a re-render gives a different take of the same
line; the procedure and settings are what's reproducible. Encoding the same
WAVs again gives the same bytes.

## Run it

On the build machine (clear it with the heavy-work box's gatekeeper first; the
emulator and the render are heavy work):

```bash
# from the hub: build the debug APK there (tts-remote-build leaves the
# checkout in ~/build/tts/<checkout>)
tts-remote-build . :app:assembleFdroidDebug

# on the build machine, in that checkout, after the game check, pinned and
# niced as the gatekeeper says (it decides whether to take tts-heavy.lock:
# for #204's first run it said not to, so a Gradle gate could run beside it):
apk=app/build/outputs/apk/fdroid/debug/app-fdroid-debug.apk
taskset -c 0-7,16-23 nice -n 19 choom -n 500 -- python3 scripts/voice-samples/render.py emulator \
    --apk "$apk" --run v1 --out ~/scratch/voice-samples
.venv/bin/python scripts/voice-samples/render.py encode \
    --wavs ~/scratch/voice-samples/v1 --detector audioseal-det16.onnx
```

then copy `app/src/main/assets/voice-samples/` back into your checkout and
run the unit tests.

**Adding voices without re-taking the rest** (#283): render just them with
`emulator --only '<regex>'`, then `encode --only '<same regex>'` on that run.
It encodes those voices and adds them to the clips already in `--assets`;
every other file and manifest row stays byte for byte (a full encode would
need every voice's WAV, and a re-render is a new take). `--keep` leaves the emulator up, with its engines
installed, for a quick `--only '<regex>'` re-render of a few voices (delete
their WAVs on the AVD first); otherwise stop it and delete the AVD
(`~/.android/avd/marmalade-tts-samples.*`) when done.

- The detector: `tools/watermark/export_audioseal.py` writes
  `audioseal-det16.onnx` (a rerun's SHA-256 differs from `tools/watermark/SHA256SUMS`;
  see that README).
- The encode venv needs `numpy`, `onnxruntime` and, for `level`, `pyloudnorm`
  (`uv venv` + `uv pip install numpy onnxruntime pyloudnorm`), plus ffmpeg
  with libopus on the PATH.
- `python3 -m unittest discover scripts/voice-samples` tests the trimming.
