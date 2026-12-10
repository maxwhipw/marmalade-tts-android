# Release smoke gate

Before every release, make every engine speak every language it offers on a
real phone, from the R8-minified release build, and check that each engine
keeps up at the speeds the app offers (the speed stage, below). Unit tests can't catch this
class of bug: v1.1.0 shipped with German unable to speak at all because
Android's regex (ICU) rejects a flag the JVM accepts (#22). Other bugs only a
device shows: JNI, missing assets, classes R8 stripped.

## What it does

`release-smoke.py`:

0. Refuses to run (exit 2) while the app still offers a Pocket voice that
   `scripts/voice-library/config.json` withholds from the build (#203: no
   latent ships for it, so no v35 download can speak it; #274: every voice
   Max hasn't cleared is withheld). The app withholds the same set itself
   (`VoiceLibraryData.withheld`, which the sync writes and no engine offers),
   so this fires only when config.json changed without a resync.
   `--allow-withheld` runs anyway, for branch testing only, never a release.
1. Finds the test phone (a Pixel 6a by default; any other model is refused)
   and holds the shared phone lock (`~/.cache/pixel8a-bench.lock`) for the
   whole run.
2. With `--apk`, first refuses an APK that lacks espeak-ng, Open JTalk (each
   library in every ABI it ships) or their licences (2.0.0 carries them for the screen-reader grace period,
   #266: `APK_CARRIES_GPL`; the release that drops it flips that back, and
   then an APK holding any of their files is refused, as after #235) or that
   holds a voice encoder, or whose code names
   `mimi_encoder` (#241: no cloning capability is distributed), then installs
   the build with `adb install -r` (never an uninstall). A debuggable app's Room DB and DataStore are copied off the
   phone first (`--backup-dir`); the rc build isn't debuggable and holds no
   user data, so it is installed without one.
3. Installs the probe (`probe/`, package `app.marmalade.tts.smokeprobe`), a
   test-only APK that drives the app through Android's public
   `TextToSpeech` API: the same path TalkBack and every other app use, and
   one that works however R8 renamed the app's classes.
   Given `-e locale de-DE` and no `-e voice`, it sends a request that names
   only a language, as TalkBack does, and reports the voice the engine
   picked: a manual check of language routing (#68).
4. Checks that every engine under test is on the download the build's
   catalog offers. It restarts the app (`am force-stop`) and reads the lines
   its TTS service logs on start (tag `EngineBundle`, one per engine and voice
   pack on disk: the release its `.install_meta.json` records, the catalog's,
   and whether they match). If one isn't, the gate stops before measuring
   (exit 2) and names it: update it in the app's Engines screen, or pass
   `--allow-outdated` to measure it as it is. A build from before #51 logs no
   such lines and is refused the same way. Why: the rc keeps whatever its
   Engines screen last installed, and #42's Kokoro rows (Kokoro was removed
   in 2.0.0) timed the pre-v26 bundle while the table said v26.
5. Lists the voices the app offers other apps, which are the user's aliases,
   by name (#343: apps see aliases, not voices), so the rc's phone needs one
   alias per engine × language (per voice pack for VITS) and on each speed
   voice (One-time phone setup). Each alias renders its language's line from
   `sentences.tsv` to a WAV on the phone; the app's log says which voice and
   engine it is. A cloud alias (`,net` in the probe's list) is skipped.
   Nothing is played, here or in the speed stage: the gate never needs sound.
   With `--stage speed` this still runs, ungated, to learn which alias is
   which voice.
6. A row passes when audio came out (samples, a plausible length for the
   sentence, not silence), the alias it asked for spoke it at the rate it
   asked for (below, "Which voice spoke"), and the app's process logged no
   error or exception while rendering it. A Pocket engine whose language keeps
   a short opening sentence apart (`shortOpeningsApart` in
   `data/PocketLanguages.kt`: French and Portuguese, #195) must also have sent
   its line's opening ("Bonjour.", "Bom dia.") as a piece of its own: fewer
   than two pieces in the app's `pieces:` line (see Speed stage) fails the
   row, since merged into the next sentence the French model often skips it.
   The speed stage can't show this: `speed:fr` is long enough that the token
   limit splits its "Bonjour." off with or without the rule. This stage sets no speech rate, so the phone's system
   speech rate (Settings → Text-to-speech → Speech rate) applies; the length
   check divides by it. The gate reads it and never changes it. (A client
   that calls `setSpeechRate` gets its own rate: the speed stage does.) If the app's process dies or restarts during a row, that row
   fails at once and the run carries on. An expected engine no alias spoke
   with is a FAIL row, not a skip. Every voice an alias spoke is also checked,
   whatever `--engines` speaks (#305 L18): one of an engine outside the expected and
   skipped ones (a developer engine, a hidden language's, a grace-period
   Kitten or Kokoro left on the phone), of a hidden language
   (`HiddenLanguages.kt`), of an unreleased VITS pack (the Ukrainian pack,
   #307) or withheld (`VoiceLibraryData.withheld`; `--allow-withheld` waives
   this one) counts as a failure.
7. Runs the speed stage (below).
8. Prints a pass/fail table per stage and exits 1 on any failure (2 on a
   setup error). Results (`table.md`, `speed-table.md`, `results.json`, the
   WAVs, `speed-lab.html`) go to `build/release-smoke/<time>/`.

**Which voice spoke** (#50, #343). Only the app knows which voice an alias
is, and an alias whose voice can't speak gets a stand-in. The TTS service logs
one Info line per request (`MarmaladeTtsService: onSynthesizeText: voice=…
engine=… speed=… effectBlocks=… chars=… lang=… asked=<alias>`; `asked` is last,
as a name may hold spaces). A row fails unless the request carried the alias
it asked for, at its rate, with no effect (`routing.py`), so make the rc's
aliases at 1.0× with no effect; a speed row also fails when another voice than
the one the smoke stage heard spoke. Until #50 every "Kitten" row was Pocket,
from a default-voice echo. A build from before #343 logs another line shape
and fails every row.

The `bundle` column is the release the engine's files on the phone came
from (a VITS row: its pack's), read from the app's `EngineBundle` lines. With
`--allow-outdated` an engine off the catalog shows as `v23 (catalog v26)`.
`results.json` keeps every logged bundle under `bundles`.

## Speed stage

Does playback keep up at 1.0×, 1.25×, 1.5× and 2.0×, and does the app warn
where it doesn't? Users speed voices up (alias slider, reader chips); an engine
that renders slower than the audio plays stalls mid-sentence. The app's speed
warning (`perf/SpeedPerfWarning.kt`) is meant to say so beforehand. This stage
checks that it tells the truth, that chunk mode keeps the gaps between
sentences, and that no release gets slower unnoticed.

**Chunk mode** (#54). The streaming engines (Kitten, Pocket) send a piece (a sentence, or a clause piece of one) slice by slice.
For each request the engine decides whether streaming keeps up at the asked
speed; if not, it holds each piece's slices until the rest of the piece can't
run dry, so playback may wait between pieces but never inside one. The engine
logs its choice once per request (tag `RenderMode`, Info, kept in the R8
build): `pocket-tts-fr mode=chunk rtf=0.43 (predicted) speed=2.00
played=0.86 path=sliced`. `path=whole` means the engine renders every piece
whole before sending it, which the gate treats like chunk mode. VITS renders
whole sentences anyway and logs no such line.

- **Rows.** One voice per engine, spoken through an alias on it (the smoke
  stage learned which; with none on the phone the engine's rows fail)
  (`SPEED_VOICES` in `speed.py`: English
  Pocket Kathleen (the baseline's voice since #269), each Pocket language's default voice (Thorsten, Estelle,
  Javier (since #385), Cadu, Paola and Alex for Kyutai's six, Mahiro for Japanese;
  Hindi is hidden; the list comes from `data/PocketLanguages.kt`), plus the
  first voice of every released
  VITS pack) × the four speeds. Every row reads the same sentence pair in its
  voice's language, `speed:en` in `sentences.tsv` (Pocket French:
  `speed:fr`, Pocket German: `speed:de`, a VITS voice: its
  pack's language, Chaowen `speed:zh`, …): a short sentence then a long one,
  the hardest common case for chunking.
  The engine is warmed up first, and each row is rendered `--takes` times
  (default 2, interleaved across speeds) and judged on the best take.
- **Every take starts cold.** After each render the gate waits until its
  audio would have finished playing in real time (from first sound, plus any
  waits and stalls), plus 1 s (`COLD_MARGIN_MS`). The app's playback horizon
  (`engine/PlaybackHorizon.kt`) counts emitted audio as still playing until
  then, and its chunking reads it: renders back to back saw 4–6 s of audio
  "still ahead", kept whole sentences and hid the stall a listener meets
  after a pause.
- **How it measures, silently.** The probe asks for the speed with
  `setSpeechRate`, as a client app would, renders to a file, and timestamps
  every chunk as the engine hands it to Android (`onAudioAvailable`).
  `speed.py` replays those arrival times against a real-time audio clock:
  **first sound** is when the first chunk arrived; a gap is a chunk arriving
  after everything before it had already played out (gaps under 50 ms are
  buffer jitter and not counted). At the end of each request the app logs
  where each piece starts in the audio it handed over (`MarmaladeTtsService:
  pieces: starts=0,52800,… samples=…`, sample offsets), and `pieces.py` reads
  it with the `RenderMode` line. A gap right before the chunk that starts a
  piece (byte offset 2 × its sample offset) is a **wait**: playback paused
  between sentences. Any other gap is a **stall**: a stutter inside one. A
  build from before #54 logs no pieces line, so every gap counts as a stall
  and the row notes that piece boundaries were unknown. This is the system-TTS path
  (TalkBack, other apps). The in-app reader schedules its own segments
  (`MarmaladeSynthService`) and isn't measured here, but its engine runs in
  the slower place (below).
- **Verdicts.** Each metric is judged on the best take, except a stall
  inside a piece in chunk mode: any one take with one fails the row.
  - PASS: keeps up (no wait or stall of 300 ms or more; shorter ones land at
    a chunk seam as a slightly long pause).
  - WARNED: waits or stalls 300 ms or more, and the app shows its speed
    warning at that speed. Some engines can't keep up at 2× on a 6a; the app
    saying so is correct. Reported, not failed; the notes say whether it
    waited between pieces or stalled inside one.
  - FAIL: no audio or an error; the audio didn't get shorter with speed (the
    rate never reached the engine); the app chose chunk mode (or
    `path=whole`) and playback still stalled inside a piece, however briefly
    (every take, at least one in chunk mode); a stall of 300 ms or more at a
    speed where the app shows **no** warning (the warning lies), or a wait
    that long there while streaming; or slower than the baseline (below). In
    chunk mode a wait before a sentence is the design, not the warning lying:
    such a row passes with a note, and only the baseline bounds its waits.
  The warning is computed the way a fresh install on the reference phone
  sees it: no measured RTF yet, so `EngineRecommender`'s prediction
  (`ANCHOR_PROBE_RTF` × `TIER1_CONSERVATISM` × `REFERENCE_COST`) × speed > 0.6
  (`EFFECTIVE_RTF_THRESHOLD`). Since #54 the same decision puts the engine in
  chunk mode, so on the reference phone "warns" and `mode=chunk` agree. The
  gate reads those constants from the Kotlin, so retuning a cost retunes the
  gate. **While `perf/SpeedGuess.kt` is off (#145)** the app makes no
  prediction for the warning: a fresh install never warns (chunk mode still
  follows the prediction). The gate reads that switch too, so any long gap
  while streaming then fails as an unwarned one.
- **Which cores this measures** (#50). Android's TTS manager
  (system_server) binds the engine for every client with
  `BIND_SCHEDULE_LIKE_TOP_APP`, so a system-TTS engine runs on the
  `top-app` cpuset whatever app asks and whether the screen is on or off:
  the Pixel 6a's two X1 cores included. The gate's numbers are therefore what
  TalkBack and other apps' users get. Since #52 the in-app reader gets the
  same cores: while it plays it holds a TTS session to its own engine
  (`TopAppHold`). Before that, with the screen off it ran in the
  `foreground` cpuset (CPUs 0–5 on the 6a, no X1), about half as fast
  (Kokoro v26, since removed, at 1.0×: RTF ~0.43 here, ~1.0 there, with 1–2 s stalls). The
  speed warning's costs now model these cores, so a long stall where the
  prediction shows no warning is a real failure.
- **Screen off, phone cool.** It runs with the screen off, as when listening
  (it presses the sleep key if the screen is on). Before each engine it
  waits until the phone's skin sensor reads 35.5 °C or less with no thermal throttling (`--cool-skin-c`,
  up to `--cool-timeout` 15 min, else that engine's rows fail as too warm):
  a 6a warm from the previous engine renders up to a third slower, which
  would read as a regression. The 6a idles at 33–34 °C on its charger and
  reads 36–37 °C after use; 1.3.4 and 2.0.0 were measured at 35.5 °C, so a
  baseline row and a fresh one compare at the same threshold. Lower it only
  for a phone that cools further, and say so with the result. Each row records the skin temperature and free
  memory it started from. A full run takes about half an hour, mostly
  cooling.
- **Output.** `speed-table.md` (with the mode the app chose: `chunk`,
  `stream`, `whole`, `-` for no line, or e.g. `stream/chunk` when takes
  differed; the longest wait between pieces; the longest stall inside a
  piece) and `speed-lab.html` with the clips: “as rendered” and, where a row
  waited or stalled, “as heard” (the clip with silence put in at each wait
  and stall). `results.json` keeps each take's waits, stalls, piece starts
  and the `RenderMode` fields (mode, path, rtf, source; null without a line). With `--whisper-python <python with faster_whisper>`
  (or `MTTS_WHISPER_PYTHON`) each clip is also transcribed offline
  (`whisper-check.py`) and the lab shows how much of the text Whisper heard.
  That's for listening, not gated. To serve the lab, copy `speed-lab.html`
  and `speed/` into a registered labs directory.

### Baseline

`speed-baseline.json` holds the last release's numbers on the reference phone
per `voice@speed`: first sound, render RTF (render time ÷ audio length),
longest stall inside a piece (`longest_stall_ms`) and longest wait between
pieces (`longest_wait_ms`), best of the takes. A row fails when a value exceeds
baseline × factor + slack (`speed.py`: first sound × 1.5 + 200 ms, render
RTF × 1.25 + 0.05, stall and wait each × 1.25 + 250 ms), above the run-to-run
spread on a cooled 6a. A row measured before #54 has no `longest_wait_ms`;
its `longest_stall_ms` was the longest gap of either kind, so the gate
compares the longest gap of either kind against it, as before. A re-baseline
writes both fields (a run whose piece boundaries were unknown keeps writing
the old form). A row with no baseline entry fails too, so a new voice or engine can't
skip the comparison.

Refresh it on purpose only, once a release's numbers are checked: run the
gate with `--write-baseline`, review the diff of `speed-baseline.json`, commit
it with the release. It replaces only the rows that ran, so one engine can be
refreshed alone. Example, after a new Pocket German bundle is installed in
the rc through its Engines screen:

```bash
scripts/release-smoke/release-smoke.py --engines pocket-tts-de --write-baseline
```

(`--engines` limits both stages to those engines; `--stage speed` skips the
smoke stage.) To judge a run before writing it, run without the flag, then
write that run's rows with `--baseline-from build/release-smoke/<time>/results.json`
(no phone needed; same rows `--write-baseline` would have written). A deliberate slowdown (a bigger model) is the same: re-measure,
say why in the commit.

## Run it

```bash
export ANDROID_HOME=$HOME/Android/Sdk
flock ~/.cache/marmalade-gradle.lock ./gradlew :app:assembleFdroidRelease -PsmokeRelease  # app.marmalade.tts.rc
scripts/release-smoke/release-smoke.py \
    --apk app/build/outputs/apk/fdroid/release/app-fdroid-release.apk
```

Both stages run by default; `--stage smoke` or `--stage speed` runs one, and
`--engines a,b` limits them to those engines. The smoke stage takes a few
minutes on the 6a, the speed stage about half an hour (mostly cool-down).

Without `--apk` it tests what is already installed (`--package`, default
`app.marmalade.tts.rc`). Both flavors offer the same engines to system TTS, so
the same command tests a Play build (`assemblePlayRelease -PsmokeRelease`,
`app-play-release.apk`); the Play and F-Droid rc builds share the rc package,
so test one at a time.

## One-time phone setup

The rc build is a separate app (`app.marmalade.tts.rc`) with its own data, and
it isn't debuggable, so engine bundles can't be copied into it. Install each
engine once through the rc's own UI: open Marmalade (rc) → Engines → install
Pocket TTS and its languages (the APK carries no engine since #112; Kitten
and the Jenny pack left in #235). `adb install -r` keeps them across later builds. When a build's
catalog moves an engine to a new download, the gate refuses that engine until
it is updated the same way (Engines → Update).

Then make the aliases the gate speaks (Aliases → +; other apps see only
aliases since #343), each at 1.0× with no effect and no pause: one on each
`SPEED_VOICES` voice (English Pocket's Kathleen, each Pocket language's
default voice), which also gives every engine × language its smoke row, and
one on the first voice of each released VITS pack. Name them anything (a name
can't hold `,` or `;`). Keep no cloud key on the rc. An alias on a voice no
release may offer fails the gate (step 6).

## Changing it

- New language: add its line to `sentences.tsv`, and an alias of it on the
  rc. The gate fails any alias whose language has no line.
- New engine: add it to `EXPECTED_ENGINES` in `release-smoke.py`, its speed
  voice to `SPEED_VOICES` in `speed.py`, make an alias on that voice on the
  rc, then measure its baseline rows
  (`--engines <name> --write-baseline`).
- Speed-stage and network-smoke logic: `python3 -m unittest discover scripts/release-smoke`.
- A log line that is harmless but matches the error check: add a regex to
  `logcat-allow.txt`, with a comment saying why it is harmless.
- The probe builds from the SDK's build tools (`build-probe.sh`), outside
  Gradle, so the app's reproducible build is untouched.

## Downloads that aren't uploaded yet

A new engine bundle or voice pack is tested before Max's yes to upload it, so
the catalog points at a release asset that doesn't exist yet. Serve the staged
archives to a scratch build instead (`staged-downloads.py`; #176):

```bash
git worktree add --detach ~/.cache/x/scratch HEAD
scripts/release-smoke/staged-downloads.py patch ~/.cache/x/scratch <staged>/*.tar.gz [--suffix .x]
tts-remote-build ~/.cache/x/scratch -PsmokeRelease :app:assemblePlayRelease   # or a throwaway debug build
scripts/release-smoke/staged-downloads.py serve <staged>/*.tar.gz --serial "$SERIAL"
```

`patch` makes the downloader fetch exactly those file names from
`http://127.0.0.1:18176/` and allows cleartext to 127.0.0.1 only; catalog
URLs and shas stay as they are, so an install records the real URL and the
gate's `EngineBundle` check sees the release users will get. `serve` refuses an
archive whose sha256 isn't in its folder's `SHA256SUMS` or in the catalog,
serves only the named files over `adb reverse`, and removes the reverse on
exit. The patch lives only in the scratch checkout: never commit it, and
delete the worktree (and its `~/build/tts/<name>` copy) afterwards. Once the
upload happens, an rc built from main reads the same installs as current.

## Network smoke (#127)

`network-smoke.py`, also before every release: the rc build sends nothing
during offline use. PRIVACY.md promises no telemetry, and the build guards
(`check<Variant>ApkContents`, `…BundleContents`, `…ManifestAllowlist`)
only catch the libraries we know of; this checks what the app actually does.

It runs on an emulator, not the 6a. Judging the app's traffic needs root:
an iptables owner match counts the app UID's packets, CONNMARK marks its
connections, and the emulator's packet capture shows DNS. DNS leaves from
Android's resolver (netd), not from the app's UID, so no per-UID counter on
an unrooted phone sees a lookup, and the 6a has neither iptables access nor
a capture. Same approach as marmalade-stt-android's `network-smoke.py`.

On a fresh, wiped AVD of its own (the AOSP image `scripts/emulator/emulator.sh
provision` installs; its disk images are deleted afterwards) it:

1. installs the rc build and the probe, and lets setup's engine step
   download English Pocket (the APK carries no voice since #112; English
   Pocket is the static English pick, since this emulator reports no CPU
   frequencies, and any other download stops the run; Kitten, the small
   download this used, left in #235). That is
   network use the app is meant to make, so it happens before the window.
   The window opens only once the app's UID holds no TCP connection that
   could still send (`/proc/net/tcp{,6}`, any state but LISTEN and
   TIME_WAIT; up to 330 s, else no verdict naming the remote): the
   download's github.com hop stays in HttpURLConnection's pool after the
   redirect, GitHub closes it after 30 s idle, and the phone's ACK (and the
   app's FIN when the pool lets go of it, 5 min after its last use) would
   count as the app's packets (#380). Then it looks up a marker name and starts counting the app UID's packets
   and connections;
2. walks the app as a new user would, offline: the rest of the setup guide
   (a voice preview through `MarmaladeSynthService`), a typed sentence spoken
   from the Speak tab, every tab. Both in-app plays must show in logcat
   (`TopAppHold: self session bound`). Then the alias setup made (Alba;
   apps see aliases, #343) speaks a sentence through the public TTS API, as
   another app would. No cloud
   voice, download or shared link;
3. looks up a second marker name. PASS needs 0 packets and 0 connections from
   the app's UID, and every DNS query in the capture between the two markers
   must be Android's own (network validation, network time, key
   provisioning: `SYSTEM_NAMES` in `network.py`). A repeat that Android
   answers from its cache never reaches the capture, and sends nothing either;
4. sends one UDP packet as the app's UID (`su`) after the window. The counter
   and the connection marks must see it, or the clean numbers prove nothing.
   It goes over IPv4; the IPv6 rules are the same, but nothing proves them.

What one run can't see: anything the app would only do later (a periodic job,
a flush on the next launch), and what screens the walk doesn't open.

Exit 0 PASS, 1 FAIL, 2 no verdict (setup error, or the UI changed: the walk
taps by text, see `offline_use`). The report goes to `<work>/report.txt`, next
to the capture and logcat. Run it on the emulator host (KVM), from a checkout
there:

```bash
./gradlew :app:assembleFdroidRelease -PsmokeRelease   # -PsmokeRelease adds x86_64
scripts/release-smoke/build-probe.sh
scripts/release-smoke/network-smoke.py --apk app/build/outputs/apk/fdroid/release/app-fdroid-release.apk
```

A run takes about seven minutes, mostly that wait. To see it fail,
`--during 'su {uid},{uid},3003 ping -c 1 -W 2 example.org'` runs a command
as the app's UID inside the window. The judging logic is in `network.py`,
tested by `test_network.py` (fixtures: a recorded clean run's DNS, iptables
and conntrack output).

## The voice list as other apps see it

Not part of the gate: the probe's `voices` mode, for a voice picker that
fails on Marmalade (#108); since #343 the voices are the user's aliases. It binds like a picker (construct, wait for
`onInit`, `getVoices()` at once), times both, and reports every voice's name,
locale (with the ISO 639-2 and 3166 alpha-3 codes pickers group by),
quality, latency, network flag and features, then `getDefaultVoice()` and
`getVoice()`, and `setLanguage()` for each listed locale. A null voice or a
`-2` (`LANG_NOT_SUPPORTED`) there means the default voice name isn't in the
list. `force-stop` the app first for a cold bind (`$SERIAL` is the test phone's adb serial):

```bash
adb -s "$SERIAL" shell am force-stop app.marmalade.tts.rc
adb -s "$SERIAL" shell am instrument -w -e engine app.marmalade.tts.rc \
    -e mode voices app.marmalade.tts.smokeprobe/.SmokeProbe
```

A `speak` run with `-e staleName <name>` also sends that voice name with the
request, listed or not, as a long-lived client still carrying a 1.3.x voice id
or a renamed alias's name does: the app routes it as naming nothing (#343 q10),
and its `asked=` log field shows the name.

## Numbers for a speed claim (#373)

Not part of the gate: `latency.py` measures what a user of system TTS gets,
for store text like the "Fast." bullet. One locked block per language, screen
off, after the phone cools to `--cool-skin-c`; every request at 1.0× through
an alias the app lists (it auto-creates one per language at setup), default
settings. Per run it times **first sound** (the first chunk the engine hands
Android after `speak()`, which the framework writes to the speaker at once):
cold (the app force-stopped first, so the request pays process start and
model load) and warm (the engine loaded, as keep-alive leaves it for 10 min
after each speak), for the smoke line and a ~20 s paragraph; then renders a
~1 min text to a file for **× real time** (audio seconds ÷ wall seconds). The
played rows use the probe's `-e play 1` (`speak()` instead of
`synthesizeToFile`). It writes `runs.json` (each run's skin temperature,
battery, the voices and thread count the app logged) and `table.md` (median
and worst per row) under `build/latency/<time>/`.

```bash
scripts/release-smoke/latency.py --package app.marmalade.tts.rc \
    --voices en=Alba,de=Thorsten,ja=Mahiro --runs 5
```

## Not covered

- How the audio sounds. Ear tests stay manual (`docs/release/device-test-lab.html`);
  the speed lab is for listening, the gate only times.
- The in-app reader (`MarmaladeSynthService` segments): the gate drives system
  TTS only. The reader runs on the same cores (see Speed stage), and debug
  builds log its stalls (`AudioTrackOutput: … stall before …`), but R8 strips
  Debug logs, so timing it on the rc would need an Info-level line.
- Developer-only engines: system TTS never offers them to other apps.
