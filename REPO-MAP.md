# marmalade-tts-android — repo map

> **Read this first when investigating or fixing this codebase.** This
> file is the orientation pass that lets you skip 10+ Grep/Glob calls.
> Last updated against v0.1.17 (commit e60ab4d). Specific file:line
> refs may drift; the *shape* of the map is stable.
>
> - Entries touched by the v1.1.0 review pass (2026-09-22, commits
>   `fc46ffa`..) are current: reader routing, synth service, install
>   failures, chunking, voice filtering, alias fallback.
> - [ ] **TODO (2026-08-02): stale refresh needed** — still documents the
>   sherpa-onnx engines (`SherpaEngine`, `KittenEngine`, `KokoroEngine`,
>   `KittenVoiceCatalog`) removed in June, and Kitten Mini removed in
>   `ec79437`. Trust the code over this map until refreshed.

## In one sentence

Offline TTS engine for Android. Compose UI on top of vendored
Sherpa-ONNX inference, ships engine models as downloadable plugins,
registers itself as a system TTS service so any app can route through
it. Sister project to `/home/max/coding/marmalade-tts-cli` (the
desktop CLI ancestor) and `/home/max/coding/marmalade-android` (the
chat app whose visual identity was ported here).

## Build & run

```bash
cd /home/max/coding/marmalade-tts-android
./gradlew assembleDebug       # build only
./gradlew installDebug        # build + install on connected device
./gradlew test                # unit tests (Robolectric + JVM)
./gradlew :app:lint           # lint
```

`applicationIdSuffix = ".debug"` so the installed package is
`app.marmalade.tts.debug`. Debug-signed releases only through v0.1.x.

Unit tests run per flavor: `testFdroidDebugUnitTest` and
`testPlayDebugUnitTest` must both pass. Test JVMs get
`java.io.tmpdir = app/build/tmp/<task>/` (#47): Robolectric's ~200
`robolectric-*` dirs per run, which a killed or starved JVM leaves
behind, stay out of marmalade's shared `/tmp` tmpfs, and each run sweeps
the previous run's leftovers. A fresh worktree has no
`local.properties` and no espeak-ng checkout: build with
`ANDROID_HOME=$HOME/Android/Sdk` and run
`git -c protocol.file.allow=always submodule update --init third_party/espeak-ng`
first (the shared submodule URL points at the main checkout's copy).

Robolectric runs the real `MarmaladeTtsApplication` unless a test's
`@Config(application = …)` says otherwise, and its `onCreate` seeds
`marmalade_db` on `Dispatchers.IO`. A test that wipes or counts that
database must use a plain `Application` (`CatalogSeedGateTest`, #137), or
the seed lands in it whenever it starts late. To shake out a flake, loop
the class under load on the build machine (a repeat rule or
`ParameterizedRobolectricTestRunner`, plus niced busy loops under
`timeout`); #137's two races failed about half the runs that way.

**Release smoke gate (#28), before every release:**
`scripts/release-smoke/release-smoke.py --apk <-PsmokeRelease APK>` makes
every engine × language the build advertises speak one sentence on the
Pixel 6a, from the R8 build, and exits non-zero on any failure (no audio,
implausible length, silence, or an error/exception logged by the app's
process; for Pocket French and Portuguese also a short opening sentence
that didn't come as its own piece, #195/#196, read from the app's `pieces:`
line). It drives the app through the public `TextToSpeech` API from a
test-only probe APK (`scripts/release-smoke/probe/`, built by the SDK's
build tools outside Gradle), so R8's renaming doesn't matter and no
debug-only hook is needed. The rc package's engine bundles are installed
once through its own UI (not debuggable, so nothing can be copied in). A
download that isn't uploaded yet reaches a scratch build through
`scripts/release-smoke/staged-downloads.py` (#176: loopback server over
`adb reverse`, an uncommitted fetch rewrite by file name; the install still
records the catalog URL).
Unit tests can't catch what it catches: v1.1.0's German died on ICU regex
(#22) while every JVM test passed; so did a Chinese clock pattern on main
(`[:：]…[0-9:]`, ICU reads `[:`…`:]` as a property name), which
`IcuRegexSyntaxTest` now catches with a source scan: escape colons in
regex character classes. Kokoro's accented de/bg rows send that
request language with a Kokoro voice. On system TTS the request's language
is the prior of `LanguageRoute` (#134, see "Language of unclear text"), so
those sentences are checked to detect as that language (German, since #59) or
to make the detector abstain (Cyrillic, which then keeps the requested bg). Not
covered: developer-only engines (system TTS never offers them). Gotcha: a
client that sets no rate gets the phone's system speech rate
(`settings get secure tts_default_rate`; 1.82× on the 6a) in
`SynthesisRequest.speechRate`, so the smoke stage, which sets none, scales its
length check by it; `setSpeechRate(x)` is honoured as given (measured
2026-10-10). **Speed stage (#42), run by default:** one voice per engine ×
1.0/1.25/1.5/2.0×, silently: the probe timestamps each chunk
(`onAudioAvailable`) and `speed.py` replays the arrivals against a real-time
clock for first sound and stalls, screen off, waiting before each engine for
the phone to cool (skin ≤ 33 °C: a warm 6a renders a third slower). On its
charger in a warm room the 6a can sit at 34–35 °C and never get there: each
engine then waits out `--cool-timeout` (15 min) and fails "too warm", so a
run burns over an hour for nothing. Check `dumpsys thermalservice` first, and
if the skin won't drop, pass `--cool-skin-c 35.5` and say so with the result
(warmer is slower, so a pass is conservative; 1.3.4, 2026-11-07). A stall where `SpeedPerfWarning` (the
reference phone's prediction, constants read from the Kotlin) shows no warning
fails, as does a regression against the committed `speed-baseline.json`
(refresh on purpose: `--write-baseline`, per engine with `--engines`).
Since #54 each gap is a **wait** (playback ran dry exactly at a piece's first
byte, from the service's Info line `pieces: starts=… samples=…`) or a
**stall** (inside a piece); a stall inside a piece when the engine's
`RenderMode` line says chunk mode (or `path=whole`) fails the row.
Before measuring it restarts the app and reads the `EngineBundle` lines its
TTS service logs on start (`install/InstalledBundle.kt`: per engine/pack on
disk, the download its install meta records vs the catalog's) and refuses
an engine that isn't on the catalog's download (#51: #42 timed a pre-v26
Kokoro while its table read the catalog); every speed take waits until the
previous take's audio would have finished playing, so the playback horizon
is empty and each take is the cold case. It
writes a listening lab (`speed-lab.html`, “as heard” clips with the stalls
put in). System-TTS path only; the in-app reader's segment scheduling isn't
measured. **Every row checks which voice spoke it** (#50): the TTS service
logs `onSynthesizeText: asked=… voice=… engine=… speed=… effectBlocks=…` at
Info (R8 keeps it), and a row fails unless the voice it asked for spoke it at
its rate with no effect (`routing.py`). A request for Kitten Bella, the
advertised default, reads as an auto-filled echo and goes to the primary
alias: on the rc that is Pocket, so until #50 every "Kitten" row was Pocket
(the "Kitten 0.45 vs predicted 0.25" gap). No row asks for Bella now (smoke
takes Bruno, speed Leo). **Which cores it measures:** Android's TTS manager
(system_server) binds the engine for every client with
`BIND_SCHEDULE_LIKE_TOP_APP` (`dumpsys activity services`: client `system`,
flags `0x80001`, "SLTA"), so system TTS runs on the `top-app` cpuset, X1 cores
included, whoever asks and screen on or off. The in-app reader with the
screen off runs in its own foreground service, in the `foreground` cpuset
(6a: CPUs 0–5, no X1), about half as fast, until #52: it now holds a TTS
session to its own engine while it plays (`TopAppHold`), so it runs top-app
too, and `REFERENCE_COST` predicts that path. README next to the script.

**Network smoke (#127), also per release:** `scripts/release-smoke/network-smoke.py`
runs the rc on a fresh emulator (root: iptables owner counter, CONNMARK, packet
capture; the 6a can't, DNS leaves from netd, not the app's UID) through the setup
guide, the Speak tab and every Kitten voice offline, and fails on any packet or
connection from the app's UID or any non-system DNS lookup in that window.
`-PsmokeRelease` builds carry x86_64 for it.

**Headless emulator on the build machine (#34):** `scripts/emulator/emulator.sh`
(`provision` / `start` / `stop`, piped over ssh:
`ssh "$BUILD_HOST" 'bash -s' -- start < scripts/emulator/emulator.sh`) boots
an API 35 x86_64 AVD with no window or audio as `emulator-5580`. Only the
debug build carries x86_64, so it runs debug builds, not the R8 rc. Bundles
are sideloaded by extracting a tarball into `files/engines/` with `run-as`
(no install meta = treated as current), and the release gate's probe speaks
through the public TTS API to WAVs. Use it for wide checks a phone would
tie up (every language, two bundles A/B); it checks the app's path, not
phone-exact audio (x86 ORT rounds differently) and not speed. Always `stop`
it when done. README next to the script. For Android 16 QPR2 (the API 36.1
image), don't make the AVD with `avdmanager create avd -d pixel_7`: headless,
it can't take screenshots (screencap asserts `hasReadColorBufferDma`,
screenrecord records 0 frames). A hand-written config.ini with
`hw.gpu.enabled=yes`, `hw.gpu.mode=swiftshader_indirect` and no skin works
(found on #153's UI lab; the API 36 image is fine either way).

## Module structure

Single Gradle module `:app`. No multi-module split (yet).

```
app/src/main/
  java/app/marmalade/tts/
    audio/            Synthesis pipeline + audio effects
    data/             Room DB + DataStore Prefs + voice catalogs
    di/               Hilt DI graph (single AppModule)
    engine/           SherpaEngine base + Kitten/Kokoro subclasses
    install/          EngineCatalog + EngineInstaller (HTTP + tar.gz/tar.bz2)
    preprocessing/    Text rules + emoji prosody + ProsodyApplier
    service/          TTS service, foreground synth, helpers
    ui/               Compose screens, ViewModels, navigation, theme
  res/
    drawable/         9 mascot vectors (3 used: happy, speaking, focused)
    values/           strings*.xml, themes.xml
    values-night/     themes.xml (dark window theme, see Known quirks)
    xml/              tts_engine.xml (TTS engine descriptor)
  assets/             langdetect.tab, cloud-providers.json, licenses/, watermark/ (the AudioSeal generator),
                      voice-samples/ (#204: an audition sample per offered voice + manifest.json)
  AndroidManifest.xml
```

## Architecture — one liner per layer

- **UI**: Jetpack Compose + Material 3, bottom nav, single
  `MainActivity` host, `AppRoot` runs the nav graph.
- **State**: ViewModels expose `StateFlow`s; UI collects via
  `collectAsStateWithLifecycle`.
- **DI**: Hilt. Single `AppModule` provides DAOs, settings, engines,
  installer, router.
- **Data**: Room (v13 schema, 4 entities) for voice/alias/per-app/effect
  mappings; DataStore Preferences for user settings (theme, primary
  alias, per-engine preprocessing rule toggles).
- **Engines**: every shipping engine runs its ONNX graphs directly on
  Microsoft's `com.microsoft.onnxruntime:onnxruntime-android` (1.26.0, from
  Maven; the vendored sherpa-onnx AAR is gone). **Stay at ORT 1.28 or lower
  (#126).** From 1.29.0 on the AAR declares a ContentProvider
  (`ai.onnxruntime.TelemetryInitializer`, authority
  `${applicationId}.onnxruntime_telemetry_initializer`) that starts a 1DS
  telemetry client at every launch, merges `ACCESS_NETWORK_STATE`, and its
  `libonnxruntime.so` posts to `mobile.events.data.microsoft.com` (checked in
  the 1.30.0 and 1.31.1 AARs; 1.26.0 and 1.28.0 have none of it). PRIVACY.md
  promises no telemetry. Build guards in `app/build.gradle.kts` fail a bump
  (#126, #127): `check<Variant>TelemetryManifest` (merged manifest: the
  provider, its authority or `ACCESS_NETWORK_STATE`) and
  `check<Variant>ManifestAllowlist` (every permission, provider, receiver,
  service, instrumentation, androidx.startup initializer and `<application>`
  hook such as `appComponentFactory` or `usesCleartextTraffic` must be on
  `app/manifest-allowlist.txt` for that variant, and every line there must
  still be in the manifest), both before every assemble, install, bundle and
  unit test run; `check<Variant>ApkContents` / `check<Variant>BundleContents`
  (every entry and entry path of every APK and AAB, META-INF and assets
  included, searched for the endpoints and package names of ORT's 1DS client
  and the common telemetry, analytics and ad SDKs; a minified build's R8
  mapping and an AAB's `dependencies.pb` too; any nested zip/gzip/xz/zstd/
  bzip2/7z/dex/ELF payload outside `lib/` and the dex slots fails; assemble,
  install and bundle depend on them, so a hit fails the build before the
  artifact counts as built; each writes `app/build/reports/packaged-bytes/
  <variant>-apk.txt` / `-aab.txt` only on a pass, so read that, not the log,
  which an up-to-date run leaves silent); `checkNoTrackingGuards` (all three
  guards' companion functions on small crafted APKs, AABs, manifests and
  allowlists, one case per false negative #149 fixed plus marmalade-stt-android
  #157's set (#151), every unit test run: a guard edit that stops catching one
  fails the gate; add a case with any new rule, and check it fails against a
  deliberately weakened guard); a `gradle.taskGraph.whenReady` wiring check
  (#151: a planned assemble, install, bundle or test<Variant>UnitTest that
  doesn't depend on its guards, or a guarded task that no longer exists under
  its name, fails the run, `-m` dry runs included); and `DependencyDenylistTest` (the
  same SDKs and ORT 1.29+ in `app/gradle.lockfile`, and that the guard's
  `mavenGroups` copy has every denied group, every unit test run). Hosts get
  a word-boundary check in dex only: after the NULs are dropped from binary
  XML and protobuf the next byte is a length or a tag, and Go/Rust literals
  in a `.so` sit back to back (#149).
  Per release, `scripts/release-smoke/network-smoke.py` checks on an emulator
  that the rc sends nothing during offline use. A bump past 1.28 is Max's decision (frozen
  build input, F-Droid reproducibility) and would need: the provider and the
  permission removed (`tools:node="remove"`), `ORT_DISABLE_TELEMETRY=1` set
  before ORT starts, `OrtEnvironment.setTelemetry(false)`, proof on a phone
  that nothing reaches Microsoft, and the content guards relaxed, since the
  client code would still ship in the `.so`. Same pin as
  marmalade-stt-android (#138, its ARCHITECTURE D3); the guards follow its #145
  and #151 (ported in #149).
  Models download separately per engine (setup recommends one per
  device: see "Engine speed + recommendation"). Since v0.1.19 Kokoro is **multi-language** — 53 voices
  across American + British English, Spanish, French, Hindi, Italian,
  Japanese, Brazilian Portuguese, and Mandarin; since #171 it offers only the
  6 French, Italian and Brazilian Portuguese ones (see "Retired voices"). Voice/language
  orthogonality holds at the synthesizer (non-English voice speaks
  English with the voice's accent).

## Key files by concern

When investigating **{concern}**, start at **{files}**:

### Synthesis pipeline (input → audio out)
- `audio/SynthesisPipeline.kt` — *canonical* pipeline since v0.1.17;
  shared by all three call sites
- `audio/Synthesizer.kt` — in-app Speak path
- `service/MarmaladeTtsService.kt` — system TTS service (external
  apps call here); has `runBlocking` hot-path caches (v0.1.16) for
  voice→engine and rule lookup
- `service/MarmaladeSynthService.kt` — the Narrator's foreground host
  (step C1): a shell that turns intents into Narrator commands and projects
  the Narrator's state onto the notification and media session
  (`ServiceUi.render`). Only `ACTION_SPEAK` and `ACTION_HOST` (both sent via
  `startForegroundService`) promote it; once nothing is on air it leaves the
  foreground and drops the notification at once (no stale "Speaking…" with a
  live Pause after Stop; a read arriving within the grace promotes it again)
  and stops itself 1.5 s later (`stopSelfResult(lastStartId)`, so a newer
  start in flight still reaches its `startForeground`). `ACTION_SPEAK` → `SpeakShim` → one Narrator one-shot and
  one `PreviewCompletions` post. A new speak queues behind other spoken text,
  reads over a playing article (which resumes after it) and **replaces an
  article the user paused** (the Narrator decides — plan §2.8)
- Order of the canonical chain: emoji-detect → preprocess →
  strip-emoji → engine synth → ProsodyApplier → EffectChain → **watermark**
  (for the Narrator's audio the EffectChain step runs on the playback side —
  see "effect chain at PLAYBACK" under Known quirks — and the watermark after
  it, in the writer)

### Watermark (#163) — the last step of all on-device audio
Every sample an on-device engine speaks gets AudioSeal's mark (Meta, MIT;
NOTICE.md) as the very last step, after speed (WSOLA/live Tempo) and effects;
cloud voices are not marked (Max). Payload: the fixed 16-bit code 0x4D54
("Marmalade TTS"), never per device or user.
- `audio/watermark/Watermark.kt` — the Hilt singleton: loads
  `assets/watermark/audioseal-gen16.onnx` (30 MB, fp16 weights, fp32 compute;
  export + SHA-256s in `tools/watermark/`) into a direct buffer (heap-backed
  on Android: the 30 MB sit on the Java heap until ORT has parsed them) on first use
  or `warmUpAsync` (EngineWarmup, when an engine warmed), frees it via
  `release` when an EngineResidency sweep keeps no engine. ONE thread of its
  own (`watermark`), 2 ORT intra-op threads, spinning off. Hands out stages.
  Fail-open: a load or run failure, an Error (OOM) too, logs `E/Watermark`
  and the audio goes out unmarked (speech for a screen reader beats the
  label); a failed load stays failed, not retried per window. Debug knobs
  (`dev/engine-knobs.properties`): `watermark=off` for A/B runs,
  `watermarkThreads=<n>`, `watermarkFirstMs=<ms>` (> 0; else ignored).
- `Watermarker.kt` + `SincResampler.kt` — the generator runs at 16 kHz; the
  app resamples engine rate → 16 kHz → engine rate itself with a port of
  torchaudio's default sinc resampler (one model for 24 kHz, VITS's 22.05 kHz
  and the low packs' 16 kHz; no 22.05 kHz export needed).
- `WatermarkWindows.kt` — **the 20 ms grid**: AudioSeal works in 20 ms frames
  (320 samples at 16 kHz), so every window's model input starts on the
  stream's grid (480 samples at 24 kHz, 441 at 22.05 kHz, 320 at 16 kHz); a
  window off the grid made the detector lose the mark for the rest of the
  file (#158: 0.43 of frames vs 1.00). Windows may END anywhere: the next one
  restarts at the last grid point with up to 0.1 s of earlier audio as
  context and discards what was already marked. The context also matters for
  quality: the generator starts each input cold and its first ~0.1 s comes
  out louder (PESQ 3.94 → 4.11 with 0.5 s windows).
- `WatermarkStage.kt` — pipelined async stage: producer submits PCM with a
  tag, the marker thread marks windows (min/max size per path, `flush` = mark
  what waits now), `poll` returns marked pieces in order, cut where they went
  in. **A window is never longer than the marked audio still ahead of the
  listener** (the stage models that queue: each window plays in real time
  from when it is ready), floor 0.3 s; with nothing ahead (a stream's start,
  after a wait) at most the first-window size. Why: with an engine rendering
  alongside, marking 1 s took 730 ms on the 6a, so a 1 s window after a
  0.34 s one stalled 0.39 s inside the sentence (every Kokoro chunk-mode
  stall of #163's first rounds, at fixed sample offsets). Debug knob
  `watermarkTrace=on` logs every window (start, frames, mark ms, waiting).
  **A stop leaves nothing on the shared marker thread**: `clear()` (TalkBack
  swipe, reader tap) turns the stream's queued windows into no-ops and
  terminates its window being marked (ORT `RunOptions.setTerminate`, via
  `WatermarkModel.abort`; only that stream's own run). Otherwise the next
  utterance waited behind dead work, and the wait inflated `MarkingLatency`;
  a window that waited for the thread isn't timed either.
  `MarkedInOrder.kt` runs it as a coroutine pair for system TTS, **the producer on
  `Dispatchers.Default`**: `audioAvailable` blocks while ~0.5 s waits to play,
  and a producer on the consumer's thread couldn't hand the next piece to the
  marker meanwhile.
- **System TTS** (`MarmaladeTtsService.streamingSynthesis` / `batchedSynthesis`):
  after the StreamingEffectChain, via `markedInOrder`; whole engine slices,
  windows ≤ 1 s. Audio produced before an engine failure is still delivered
  first (the fallback's "partly heard" rule depends on it).
- **The engines allow for the marker's delay** (`engine/MarkingDelay`, in
  ChunkMode.kt, carried by `markedInOrder` while marking and by the
  Narrator's render job for on-device voices via `WatermarkPort`; absent =
  no delay, the pre-watermark behaviour). Each engine hands it to its
  `PlaybackHorizon` at a stream's start (`delayedBy`): `remainingMs` (Kokoro's
  slice sizing, cut-first) reads the cover ahead minus it, floored at 0;
  `requestRemainingMs` stays raw, because chunk mode's `PieceGate` charges it
  to everything released instead (`holdMs(pipelineMs)`): each slice still to
  render arrives that much later, and a held piece starts that much after its
  release, so with nothing queued the delay cancels (the 6a A/B, round 3:
  charging only the slices held each piece ~0.35 s too long, with the same
  zero stalls). The delay is MEASURED (`MarkingLatency` in
  `Watermark`): from submit to first samples ready, for pieces that found
  nothing waiting, ignoring anything that waited for the model load; starts
  at 400 ms, jumps up to a slower sample, drifts down 10 % per faster one
  (0.36–0.72 s on the 6a under Kokoro). Debug knob `watermarkPacing=off`
  zeroes it for A/B runs.
- The model loads when a stage is made (each system-TTS request, in
  parallel with the engine's first render), on system TTS's routed-voice
  warm-up, and when a reader session's on-device voice resolves; a cold
  load is ~0.5 s on the 6a. Logcat `Watermark: stage rate=… delay=…ms`
  shows which delay a request's pacing allowed for.
- **Narrator** (`TrackWriter`): the session's shaped audio (after live Tempo
  and effects) goes through the track's stage (`markStage`, built by
  AudioTrackOutput: windows 0.25–0.5 s); the writer shapes up to
  `DEFAULT_MARK_AHEAD_MS` (500 ms) ahead, so **a reader speed change is heard
  ~0.5 s later than before**. Begin carries `watermark = !voice.cloud`; an
  unmarked session waits for the stage to empty; padding and unmarked frames
  `skip` through the stage so the grid holds. Marks/events count frames in
  the stage (`shapedAhead()`).
- **Voice samples (#204)** are files, marked when they were rendered: their
  sessions are unmarked (`Narrator.marked`), and a track's stage is made at
  its first marked session (`TrackWriter.begin`), not when the track opens.
- `WatermarkSinksTest` fails if audio gets a new way out (an AudioTrack or
  `audioAvailable` call) that skips the stage. Detection itself is checked on
  the desktop (`tools/watermark/simulate.py`) and on phone captures, not in
  unit tests (no desktop ORT in the test classpath).
- **Anyone can check a file** with `tools/watermark/check.py` (#211): Meta's
  official detector via the `audioseal` package; "Marmalade's" = at least
  0.25 of frames marked AND 14+ of the 16 bits match 0x4D54. Thresholds and
  their measurements: tools/watermark/README.md "Checking a file".

### Engines
- `engine/EngineRegistry.kt` — **the one `engineName → TtsEngine` table**
  (2026-09-29). Name narrowing (`knownEngineOrDefault`, `engineNameFor`,
  unknown → Kokoro Direct), system TTS's narrower set
  (`SYSTEM_TTS_ENGINE_NAMES`: developer-only engines never offered to other
  apps), `onDevice` (all but cloud: residency, native-handle release,
  "release all") and `warmable` (on-device minus developer-only). A new
  engine is added HERE; never write another `when (engineName)` dispatch.
- **Debug-only bench (`app/src/debug/.../devbench/`, issue #1 "B1", 2026-10-04)**:
  `Kokoro7mDevEngine` (Kokoro-7M-Distill as a `KokoroDirectEngine` subclass,
  one style row, en-us, bundle **sideloaded** into
  `filesDir/engines/kokoro-7m-dev/`) and `EngineBenchService`, an adb-only
  foreground service (exported, guarded by `android.permission.DUMP`) that
  renders a sentence file through any engine to WAVs **without playing
  anything** and logs `B1Bench` lines (TTFA, RTF, load ms, PSS delta, thermal).
  Neither is in `EngineRegistry`/`EngineCatalog`: the debug source set keeps
  them out of every release build, developer mode included. Usage in the
  service's file comment; tests in `app/src/testDebug/`.
  The 7M only works on misaki's phoneme spellings (issue #4: plain espeak
  gave 31–34% WER, upstream's own pipeline 3–4%), so it overrides
  `KokoroDirectEngine.englishPhonemes` (a no-op seam for Kokoro-82M) with
  tied espeak → `EspeakToMisaki`, a port of misaki's own EspeakFallback.
  **A small student is only as good as the front end it was distilled on**:
  check that before blaming the model.
  Streaming was prototyped here as dev engines: Kitten (issue #3 "D1a",
  `~/coding/scratch/kitten-stream-d1a/`) and Kokoro (#5 "D1c",
  `~/coding/scratch/kokoro-stream-d1c/`). Both are gone: since #10 and #13
  "E" that is how **KittenDirect and KokoroDirect themselves render** (see
  "Kitten streams" and "Kokoro streams" below). On the phone each generator
  call carries ~120 ms of fixed overhead, which is why slices double up to
  4 s instead of staying at 1 s (#5, #9). **Intra-op spinning helps the split
  path only** (#5 clean phone bench, 2026-10-07, Heart, B1 set; first audio
  median/worst, RTF): unsplit Kokoro 1.81 s / 5.6 s, RTF 0.70; streamed
  1.36 s / 2.3 s, RTF 0.85; streamed + spin 0.94 s / 1.38 s, RTF 0.79; the
  unsplit model with spin RTF 0.78 vs 0.75 without. The planner and every
  slice are many short ORT calls, and sleeping pool threads pay a wake-up on
  each. #13 measured spinning's cost in process CPU time over a 6-minute
  screen-off read: +2.5% (within run-to-run noise), so it stays on.
- **Debug-only model timing (`devbench/OnnxBenchService`, issue #12 "X1")**:
  times ANY `.onnx`/`.ort` file with no engine around it, silently (outputs
  are dropped). One adb start = one line of `files/x1/specs.txt` = one
  session, then **the process kills itself**, so every run's load time and
  PSS start from a fresh process (it releases any engine that app start
  warmed first). The spec grammar, input recipes (seeded random, constants,
  `.npy` sliced or wrapped along an axis, dims linear in `T`) and log lines
  (`X1Bench`: load ms, PSS total/native/other, VmHWM, first call, per-size
  median, fixed + per-audio-second fit) are in `OnnxBenchSpec`, pinned by
  `OnnxBenchSpecTest`. Session knobs: `ep`, `threads`, `opt`, `arena`,
  `mempattern`, `prepack`, `spin`, `mmap` (`.ort` with initializers in the
  mapping), `shrink`. Driver, models and results:
  `~/coding/scratch/x1-phone-timing/` (`x1.py`). Gotchas: ORT 1.26's
  "Runtime"-style `.ort` of Kokoro's QDQ graph won't load (selector replay
  error), so CPU runs use "Fixed" style with `--target_platform arm`; the
  8a flags LIGHT throttling at ~39 °C skin (`VIRTUAL-SKIN`), so the driver
  gates on that and requeues a run that ended throttled.
  `BenchDevice` holds the thermal line and foreground notice both bench
  services share. **Findings to know before touching an engine's
  session setup** (X1, Pixel 8a, measurement only; results lab
  `tts-training-research/x1-results-lab.html`):
  - XNNPACK keeps a separate weight copy per reuse of a shared layer:
    ALBERT on XNNPACK is +280 MB against +35 MB on the plain CPU EP, which
    is most of Kitten's 364 MB. XNNPACK was also slower than the CPU EP for
    all 21 models tried. **Applied in #13 "A"**: Kitten's planner left
    XNNPACK.
  - With prepacking off, the XNNPACK planner SIGSEGVs in ORT 1.26.
  - 4 intra-op threads ran Kitten's generator 1.8× faster than the 5 that
    `CpuClusterDetector` picked. **Why (#13 "C")**: a screen-off reader is a
    foreground service, and the 8a's `foreground` cpuset is CPUs 0–7 (the
    prime core, CPU 8, is only in `top-app`), so the 5th thread ran on a
    little core. The autodetect now leaves out a lone prime core when at
    least two other fast cores remain (`CpuClusterDetector.threadsFor`; a
    1 + 1 + 6 Snapdragon 765G keeps it, or it would drop to one thread);
    apps can't read `/dev/cpuset` (SELinux), so the rule is general, not a
    lookup.
  - **Threads are always auto (#157)**: every engine takes its count from
    `engine/EngineThreads.forLoad`, which logs `intra-op threads N (auto)`
    (or `(debug knob)`) under the engine's tag at load. There is no user
    setting any more (Max, 2026-11-07: more threads were rarely faster, and a
    manual value let people slow the app down unknowingly); the debug-only
    `threads` knob below is the one override, for our benches. The old
    `intra_op_threads` DataStore key is dropped on the first start after the
    update by `data/RetiredSettingsMigration` (a DataStore `DataMigration`
    wired in `AppModule`; add any future retired key to its list). With the
    thread chips gone, Advanced settings holds only the developer toggle and
    the debug benchmark, so the Play release build (neither) hides the
    Settings → Advanced row (`AppRoot` passes `onNavigateToAdvanced = null`).
  - A fresh or idle process's first ~1 s of calls costs +40–85 ms each.
  - An arena shrink after each run halves the generator's and Kokoro's
    peak RAM. **Applied in #13 "B"** (`OrtRunAbort(shrinkArena)`, Kitten's
    generator and every Kokoro run).
  - **A/B in one APK (#13)**: debug builds read session knobs from
    `files/dev/engine-knobs.properties` at engine load (`EngineDevKnobs`;
    the release twin returns null): `threads`, `shrink=false`,
    `kitten.plannerXnnpack=true`, `kokoro.stream=false`, `kokoro.spin`.
    `EngineBenchService --ez exit true` gives each run a fresh process and
    logs peak PSS, VmHWM, process CPU time and battery charge per run;
    `--es dumpTokens` writes phone-exact Kokoro token ids. Driver:
    `~/coding/scratch/lean-engines/bench.py`.
- **Kitten's planner runs a trained small text encoder, not ALBERT**
  (issue #14 "X2" trained it, #17 put it in the app): a 4-layer width-256
  encoder (3.4M weights, X1's `te-d256` shape; ALBERT + `bert_encoder` was
  5.8M) maps the same token ids to the same `d_en` that Kitten's duration
  and F0/N predictors consume; everything else in `kitten.onnx` stays.
  `split.py`'s `with_student` swaps it in by graph surgery (its output
  replaces `/bert_encoder/Add_output_0`, names prefixed `x2/`, opset 17 →
  20), so the planner is deterministic from `kitten.onnx` + `student.onnx`
  (both sha-pinned). Desktop parity with #14's PyTorch path is exact
  (durations identical on all 136 B1 cases, F0 within 3e-4 Hz); vs ALBERT
  0.108 frames/token (90% identical), F0 5.3 Hz, streamed Whisper WER
  4.46% vs 4.33% (all number/spelling formatting). `genstats/` was
  recomputed with the new planner. The student must see exactly the app's
  Kitten token ids (it was trained on them), and its position table caps
  inputs at 512 tokens like ALBERT's (`x2//pos/Gather` errors past it).
  A dynamic-int8 student passes the same lines (4 MB vs 13.5 MB) but is
  not shipped (#17 report). Weights, training, ONNX export:
  `~/coding/scratch/x2-encoder/`; #17 parity/WER/bench scripts:
  `~/coding/scratch/kitten-small-planner/`.
- **Kokoro's planner is about half ALBERT on a slower phone** (issue #16;
  in the app since #25 as "the v26 planner", see "Kokoro streams"). On the Pixel 6a (Tensor G1, the app's CPU EP,
  4 threads, spin) the planner takes 209/435/830/1248 ms at 32/80/160/240
  tokens and ALBERT + `bert_encoder` (fp32; the rest of the planner is
  already int8 QDQ) is 44–52% of it; x86 desktop 27–32%; the 8a is
  unmeasured. Two drop-ins for d_en (`/bert_encoder/Add_output_0`,
  [1,T,512]), both verified on desktop only:
  - **int8 ALBERT** needs ALBERT's Identity nodes folded before
    `quantize_dynamic` (the shared layer's weights reach its MatMuls through
    them: a plain call quantizes 8 of 74), and the int8 planner must be
    re-joined from parts (quantizing the whole planner aborts ORT 1.26/1.30
    at load). All-int8 fails Chinese (1.6 frames/token, 31 Hz); keeping the
    FFN expansion MatMul fp32 ("int8f") passes all 8 languages tested and saves
    ~half of ALBERT's time.
  - **An English-only student** (#14's 4-layer width-256 encoder with a
    512-wide output, distilled from Kokoro's ALBERT on half #14's corpus):
    within the X2 lines on English (0.14 frames/token, 3.6 Hz, WER equal;
    a width-192, 2.0M version passes too, 0.16 / 3.9 Hz, but saves only
    ~14 ms more), NOT on ja/zh, so other languages keep ALBERT. On the 6a ALBERT alone is
    645 ms at 240 tokens, the student 40 ms; the planner with it 245/645 ms
    at 80/240 tokens (today's 433/1244).
  - Every lighter planner (int8 or student ALBERT) on the 6a sometimes
    starts a fresh bench process ~1.8× slow and flips fast mid-run; today's
    planner never did (18 runs), nor did today's planner re-joined from its
    parts the same way (so it's the graph's weight, not the surgery).
    Pinning ORT's pool threads to the big cores ("6;7;8") cures the int8
    planners, not the student's.
  - **In the app's own process (#25, 6a, a 157-token English / ~92-token
    Spanish sentence ×8, fresh process per run, screen off)** it is not a
    start-up effect and not special to the lighter graphs: single pieces
    take 1.4–2× at any point, in some runs (v26 English 4 of 42 pieces,
    normal 0.51 s; Spanish 4 of 60, 0.44 s), and today's whole planner
    flips more (0.87 ↔ 1.2 s English, 0.52 ↔ 0.86 s Spanish). Likely
    cause: the 6a's `foreground` cpuset is CPUs 0–5 (`/proc/<pid>/status`
    `Cpus_allowed_list`), so its two X1 cores (6–7) are top-app only and a
    screen-off reader has two fast cores (A76, 4–5) for 4 threads. ORT's
    `session.intra_op_thread_affinities` ids are **1-based** (#16's "6;7;8"
    = CPUs 5–7, two of them outside that cpuset). Pinning the pool to the
    A76s ("5;6", 3 threads) or 2–3 threads unpinned is slower overall
    (English 0.61 s normal; Spanish 40% slow pieces), so the thread rule
    stays 4 unpinned; the `kokoro.affinity` knob remains for A/Bs.
  Scripts, parts and results: `~/coding/scratch/kokoro-planner-k16/`
  (README.md; corpus, teacher store and checkpoints on the build machine, same path;
  lab `tts-training-research/kokoro-planner-lab.html`).
- **Debug-only pickable engines (`BuildTypeEngines`, issue #9)**: a
  prototype engine can be made selectable like any other voice in the DEBUG
  build (aliases, the picker, the primary alias that system TTS uses). None
  is listed today: "Kitten Nano (streaming)" retired in #10 and "Kokoro
  (streaming)" (`kokoro-stream-dev`) in #13 "E". The seam is
  `engine/BuildTypeEngines.kt`, one file per build type: `src/debug/` lists
  the engines, their voice rows, labels and an on-disk check, and binds the
  instances into `EngineRegistry`'s `Set<TtsEngine>` (Hilt `@ElementsIntoSet`);
  `src/release/` is an empty twin with the same signatures, so release builds
  list, route to and load nothing extra. `retiredEngines` (retired engine →
  replacement with the same voice keys; debug: `kokoro-stream-dev` →
  KokoroDirect) is applied at every start by `data/RetiredEngines.kt`
  (`migrateRetiredEngines`): aliases and the default voice move, the retired
  voice rows go; idempotent, a no-op in release. Main code consults the seam
  in `EngineRegistry` (`ENGINE_NAMES`, never `warmable`, `displayName`),
  `MarmaladeTtsApplication` (retirements, then rows upserted on every start,
  outside CATALOG_VERSION), `EngineInstaller.verify` +
  `probeInstalledVoiceAssets` (sideloaded = installed), `VoicePath` and the
  alias editor's engine list. Bundles stay sideloaded (no catalog entry); a
  debug-only engine goes through the seam, never into `EngineCatalog`.
- **Retired voices** (issue #19, cross-engine since #171): a voice dropped
  from a catalog goes in that catalog's retirement table, a
  `Retirement(target, fallbacks)` per retired id (`data/RetiredEngines.kt`;
  Pocket/VITS tables are plain id → id, wrapped there). The target may be on
  another engine; `Retirement.resolve(canSpeak)` takes the first of target +
  fallbacks + `Retirement.LAST_RESORT` (Kitten Rosie, so nothing goes silent
  while Kitten is installed) this install can speak (`canSpeakOnDisk`:
  engine dir, a Pocket voice's own files, a VITS pack dir), else the target.
  `migrateRetiredVoices` applies the resolved map on every start, release
  too, after the reseed: it records the moves FIRST (crash-safe, idempotent),
  then aliases keep their ids and move with `VoiceAliasDao.repointVoice`
  (voiceId AND engine column), the default voice follows, the row is
  deleted. Per-app routes point at alias ids, so they follow the alias. A
  move that landed on a fallback carries `intended` (the target) and is also
  kept in `SettingsRepository.pendingRetiredVoicePromotions` (its own key, so
  the card's OK doesn't cancel it). `promoteRetiredVoiceFallbacks` finishes
  it once the target becomes speakable, at start and after every engine or
  pack install (the installer's `EngineFilesChanged` hook,
  `di/AppModule.engineFilesChanged`), unless the user changed the alias in
  between; it rewrites only the record lines it applied. Today:
  - Pocket's `marius` → `alba` (quality) and the VCTK
    `azelma`/`eponine`/`fantine` → `mary` (#160, consent), WAVs left in the
    bundle, unread; mirrored per language engine by
    `PocketLanguage.retiredVoices` and for the clean twin by
    `PocketDevVoiceCatalog.retiredVoices` (no Mary there, nor any woman's
    voice, so its VCTK ids go to production Pocket's Mary, #198). Each falls
    back to the engine's default when the target's files are missing (a v21
    English Pocket has no Mary), but a woman's target never to a man's voice
    (`PocketLanguages.fallbackKeysFor`: Mary, then Jenny, then Kitten Rosie,
    instead of Alba). A library voice retiring to null takes each engine's
    default, so `sync_library.py` allows null only for a man's voice.
    `PocketEngine.voiceToRender` also maps a retired key itself
    (`PocketVoiceCatalog.liveVoiceKey`).
  - Kokoro (`KokoroDirectVoiceCatalog.retirements`, #171: Kokoro is being
    replaced entirely): every English voice → Pocket by accent and gender
    (US women Mary, US men Stephen, UK women Jenny, UK men Ramone), falling
    back to the other woman donor (Jenny/Mary) / Javert (men), then Kitten
    Rosie/Bruno (never Alba for a woman, #198: Alba is male-voiced, ~140 Hz
    median F0, Kyutai's "m"; a test checks no woman's chain holds a male voice);
    Spanish → Pocket Spanish Rita, then Kitten (the last resort); Hindi →
    Pocket Hindi Rasa Female/Male by gender, Japanese (#160's four
    unconsented included) → Pocket Japanese Kurage, `jm_kumo` → FM44, then
    Kitten; all eight Mandarin (`MANDARIN`, men too: a single speaker) → the
    VITS Chaowen pack, then Kitten. Kokoro keeps only French, Italian and
    Brazilian Portuguese.
    A Pocket catalog's own retirement falls back to its engine's default voice
    (`pocketDefaultKey` → `PocketLanguages.defaultVoiceKeyFor`).
    Kokoro addresses `voices.bin` by row, so a retired voice stays in the
    private `speakerVoices` (rows don't shift) and only leaves `voices`.
    Kokoro no longer maps keys itself: its targets are on other engines, so
    the dispatch points map before the engine is picked.
  - VITS: the Norwegian NVCC pack left `VoicePackCatalog` (#160); its ten
    ids go to the VITS default (Jenny) via `VitsVoiceCatalog.retiredVoices`,
    and `MarmaladeTtsApplication.deleteRetiredPacks` removes a copy left on
    disk (`VitsVoiceCatalog.RETIRED_PACK_IDS`), since no screen lists it.

  The voices-changed card (`ui/screen/VoiceChangeNotice.kt`) offers what a
  waiting voice needs by `voiceChangeDownloadKey`: a VITS voice's pack
  (`EngineInstaller.installPack`; the VITS engine is only its packs, so an
  installed English pack doesn't bring Chaowen), else the engine. An
  intended voice whose engine is installed but lacks the voice (an old
  Pocket without Mary) gets a plain line and no download.

  `allRetirements` (`RetiredEngines.kt`) is the union start-up applies;
  `liveVoiceId(id, filesDir)` is the runtime mapping, used at every dispatch
  point: system TTS (`liveVoiceName`: a requested voice, `onLoadVoice`,
  `onIsValidVoiceName`, and the resolved alias/per-app params with their
  fallback voice) and in-app (`NarratorResolver.resolve`), so a request
  before the migration has run, or a client that saved the old name, never
  reaches the retired voice. Listing is filtered too: `advertisableVoices`
  drops every `allRetirements` id whatever Room holds (#180: the first start
  after an upgrade lists voices before the migration deletes the rows).
  What the migration moved for this user
  (`RetiredVoiceMove`: alias name or default voice, old id, new id, and the
  `intended` id when it landed on a fallback; encoded with \u001E/\u001F,
  3 or 4 fields) is appended to `SettingsRepository.retiredVoiceMoves` for a
  one-time notice; nothing is written when nothing moved. The notice is the **voices-changed card**
  (#170, `ui/screen/VoiceChangeCard.kt`, text a draft until Max signs it
  off, English only till then): at the top of Speak and of the Aliases tab,
  one `VoiceChangeViewModel` each over the same record, so OK on either
  clears it. `voiceChangeNotice` (`VoiceChangeNotice.kt`) decides the lines:
  a move stays only while its alias (by name) still uses the replacement,
  and the default voice gets a line only when no alias line names the same
  voice (Speak keeps the default voice on the applied alias's). Nothing
  clears the record but OK: start-up writes it before moving the aliases, so
  a screen reading in between sees moves no alias uses yet. A move onto
  another engine that isn't installed adds that engine's download (size
  first, then the installer's progress); a move within an uninstalled engine
  doesn't. A move on a fallback whose `intended` engine is missing (#171:
  Rosie until Pocket brings Mary) names both voices and offers the intended
  engine, saying the voice speaks meanwhile; the install's hook then moves
  the voice on and the line follows the rewritten record. "Choose another voice" opens the alias's editor with the picker
  up (from Speak via the Aliases entry's `savedStateHandle`
  `chooseVoiceFor`), or Voices for the default voice. English system
  TTS never reaches Kokoro: the Kokoro descriptor dropped en/es,
  `EngineRecommender.candidates` is Pocket then Kitten, and with no primary
  the English default is `PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID`
  (one constant, Max's pick), then Kitten's. The installer's Pocket layout
  check requires a WAV per offered voice only (per engine: the clean twin
  checks its own list). Consent rule: a shipped voice needs its speaker's
  agreement to becoming an app voice (Max, 2026-11-09); open or
  public-domain recordings are fine for base training only.
- **Bundle containers** (#65): publish bundles as tar.gz. The installer
  reads tar.gz and tar.bz2 (by magic bytes), but bzip2 goes through
  commons-compress's pure-Java decoder: Pocket's 225 MB unpacked in 15 s as
  tar.bz2 and 1.8 s as tar.gz on the build machine's emulator, the rest of the
  install (sha256, layout check, swap) under 0.3 s. Every install logs one
  line, `EngineInstaller: Installed <engine> from <file>: fetch+sha256 … ms,
  unpack … ms, check … ms, swap … ms`. To repack a bundle in another
  container without changing its files, list the old archive's sha256 in
  `EngineArchive.sameContentAs`: an install from it stays current (no
  update prompt, `current` in the EngineBundle line). `InstallMetaTest`
  covers the meta check under Robolectric (plain JVM tests stub org.json).
- **Pocket voices missing from an older download** (#44): a v21 install
  has two of v27's seven offered voices (plus the VCTK files, not offered
  since #160) and stays usable (Outdated) until updated.
  `engine/pocket/PocketVoiceFiles.kt` decides per voice (`voices/<k>.wav`
  or `voice_cache/<k>.emb`); `PocketEngine.voiceToRender` speaks a request
  for a missing voice with `alba`, logging once per voice, and system TTS
  (`MarmaladeTtsService.advertisableVoices`, shared with CHECK_TTS_DATA)
  lists only `PocketEngine.installedVoiceKeys()`. The in-app lists do the
  same (#45): `probeInstalledVoiceAssets` fills
  `InstalledVoiceAssets.pocketVoices` from `EngineInstaller.pocketVoiceKeys()`
  (and, since #175, `pocketLanguageVoices` per language engine from
  `pocketLanguageVoiceKeys(engine)`), and both surfaces share
  `PocketVoiceFiles.isOffered`: only a voice its engine's catalog offers
  today, with its files, so a retired or withdrawn row Room still holds
  after an upgrade is never listed (the developer twin's rows never reach
  it; they follow its engine). The installer's layout check
  asks only for the default voice's WAV and the files of the voices the
  bundle's own `predefined_voices` names: a catalog voice the download lacks
  is hidden, not Corrupt.
- **Shared Pocket voices** (#175, `data/SharedVoices.kt`): every Pocket
  engine offers data-curator's `ready` voices, plus Alba (pending Max:
  English and Kyutai's six only) and #172's own voices (their engine only,
  until the library lists them). `VoiceLibraryData.kt` is GENERATED: rerun
  `scripts/voice-library/sync_library.py` (reads
  `~/coding/data-curator/library/`, needs a clean commit there and a
  `library/consent.json` entry for every ready voice it ships; writes the
  Kotlin, `scripts/voice-library/library.json` and
  `LICENSES/pocket-voices.md`), then `build_latents.py` on the build
  machine (**since #203 the voices are the APK's latents**, see "Shared voice
  latents" below: each clip's sha256 checked against the manifest, VCTK
  refused, clips at any rate, resampled exactly like `PocketAudio`, which
  `scripts/pocket-bundle/test_make_voice_cache.py` and
  `PocketReferenceTest.resampleMatchesTheBundleBuilder` pin with one shared
  table of golden values) and commit what it writes. A voice change rebuilds
  no download. `build_bundles.py` runs only when a model changes (it writes
  each download's speaker projection); then copy its `sizes.json` to
  `scripts/voice-library/bundles.json` and run `write_catalog.py --tag vNN`
  (writes `install/PocketBundleReleases.kt`). The sync also writes each
  voice's public source link and change note (`VoiceLibraryData.notices`,
  from data-curator's redistribution table, config.json
  `attribution_table`; a shipped voice without a row stops it): the licence
  screen and `pocket-voices.md` show them.
  To see a resync's cost first, `resync_dry_run.py` (arithmetic from
  `latents.json`, nothing built) reports the voice count and the APK's
  latents-asset growth for every shippable voice and for a curated
  list (data-curator's `library/curated.json`, or `--curated FILE`), what
  the sync would skip and why, and the shipped keys a scenario drops (each
  needs a `retired` entry first). **Before a bundle upload** run
  `pre_upload_check.py [--remote]`: data-curator's donor-withdrawal check,
  every shipped voice still `ready`, the APK's latents (sha, no withheld or
  VCTK recording), each staged archive against `SHA256SUMS` and the catalog,
  with no voices or encoder inside and the projection the latents were
  checked against, the staged voice packs against `VoicePackCatalog`, and (read-only) which
  catalog downloads GitHub already has; it prints the `gh release` commands
  and never runs them (`--uploaded` afterwards: nothing may be missing).
  The upload itself needs Max's yes each time. Script tests:
  `python3 -m unittest discover scripts/voice-library` and
  `scripts/pocket-bundle`. No CATALOG_VERSION bump: the seed gate also compares
  `VoiceLibraryData.FINGERPRINT`. **Metadata-only resync** (#184):
  `sync_library.py --keep-keys` takes the library's current accents, names
  and credits for exactly the voices `library.json` ships, adds none of the
  newly ready ones, and stops if a recording changed, so the built bundles
  stand with no rebuild. `--keep-keys --update-recordings` (#187) also takes
  those voices' new recordings (data-curator's switch to Kyutai's enhanced
  donor clips changed 21) and lists each one; then rebuild the latents.
  **Recording pins** (#187): config.json's `recording_overrides` (key →
  clip_path, sha256, duration_s, note) ships another file for a voice than
  its manifest names (a donor's plain clip, a trimmed cut) without touching
  data-curator; the sync writes the pinned recording everywhere, the dry run
  counts it, and pre_upload_check names it. Empty by default: which file
  Mary, Javert and Stephen ship is Max's call. A library voice's WAV in a
  source bundle doesn't matter (build_bundles.py replaces it with the checked
  clip; only `kept` voices' source WAVs are checked). Order per engine (`forEngine`): natives, then the
  accent-region tier (#184, `SharedVoices.accentHome`: data-curator writes a
  non-native accent as language + home region; config.json's
  `accent_regions` maps a region to the language it belongs to, followed by
  the other languages native there, whose speakers keep their place, so
  `en-DE` Ramone sits right after German's natives but `gl-ES` stays a
  Galician speaker on Spanish; an unlisted region places no one), then
  `relatedLanguages` in order, then the rest; within a group the
  language's `featured` voice (config.json, provisional), then English
  Pocket's pre-#175 order, then #172's, then library order. `sortOrder` is
  the position. Pickers show "<language> accent" for a non-native voice
  (`VoiceAccents`, in `VoiceCreditLine`), except on the engine of its accent
  region (no note there; DRAFT, Max picks the wording, #184). Licences: one generated
  `LicenseCatalog` entry per licence (`sharedVoiceComponents`); config.json
  excludes ready voices whose licence text the app lacks. `SharedVoicesTest`
  is the guard (Mary = donor 3973; no Kyutai VCTK sha; app = manifests;
  the APK's latents = every voice minus config.json's `withheld`, with the
  recordings the app names, in `latents.json`, so a resync without a latents
  rebuild fails the gate; every engine's default voice has a latent unless
  withheld; every latent voice has a notice).
  **Language exclusions** (#206): a voice one language's model can't speak
  goes in that `PocketLanguage`'s `excludedVoices` (key, same-gender
  replacement, reason with the issue). `SharedVoices.forEngine` drops it on
  that engine only, `PocketLanguage.retiredVoices` retires it there to the
  replacement (so `allRetirements` moves aliases and the default voice, and
  the reseed's prune keeps the row until then), `PocketEngine.voiceToRender`
  maps a direct request the same way, and the voices-changed card tells the
  move as a language fit (`VoiceChangeReason.LANGUAGE`), not a consent
  removal. Today: Hindi Jessica → Camille, Pierre → Erick. Saryps Labs'
  Hindi falls into near-silence with no EOS on those two clips at every
  temperature (worse at low ones; a crop of the clip's first ~6 s speaks), so
  it's model × voice, not our pipeline; the evidence is on Forgejo #206 and
  the repro scripts in hub `~/coding/scratch/c206/`.
- **Shared voice latents** (#203, #202's option A; `engine/pocket/PocketVoiceLatents.kt`):
  every Pocket language's `mimi_encoder` ends in a bias-free
  `MatMul(latent, W)`, W the language's `[32, 1024]` speaker projection
  (`val_419`), and the rest of the encoder carries the same weights in all
  nine (Hindi's and Japanese's exports fold a few reshape shapes into
  constants). So the APK carries each voice once as a `[frames, 32]` float32
  latent (`assets/pocket-voices/latents.bin`, 75 voices 1.2 MB; key → offset
  and frames in the generated `PocketVoiceLatentsData.kt`), and a v35
  download only its W (`speaker_proj.npy`, 128 KB; no `voices/`,
  `voice_cache/` or encoder; `bundle.json` has no `predefined_voices` and
  names `speaker_projection`; a `NOTICE.md` says it holds no voices).
  `build_latents.py` cuts one encoder before that MatMul, runs each clip
  twice (bit-identical), and checks latent × W against every language's
  embedding (the source bundle's `.emb` when its bundle.json records the same
  recording, else that language's whole encoder): v34 vs the cut graph is
  ≤ 6.8e-6 relative (the v34 `.emb`s were baked by another ORT build; a
  fresh whole-encoder run matches bit for bit). It writes `latents.bin`, the
  Kotlin index, `scripts/voice-library/latents.json` (shas, the projections
  it checked against) and `src/test/resources/pocket/latent-golden.json`
  (`PocketVoiceLatentsTest` checks real embedding values from it).
  `PocketEngine.embeddingForVoice`: memory → the download's `.emb` (v27–v34)
  → shared latent × `speaker_proj.npy` (read once per load) → encode the WAV.
  `mimi_encoder` opens only on that last step, never at load (v35 has none;
  −60 to −80 MB on the 6a per #202). `PocketVoiceFiles.has` and both install
  checks accept a latent plus the projection; a damaged projection is Corrupt.
  config.json's `withheld` gets no latent (rasa_female, rasa_male until #200:
  data-curator #86 says no in any form; jenny and ritsu, custom licence
  terms, parked by Max 2026-11-14, #205); the app still lists them in code
  (rows, retirements, #198's Mary-then-Jenny fallback) until #205/#200, so
  pre_upload_check fails on a withheld latent and release-smoke refuses to
  run while one is still offered (`--allow-withheld` for branch tests). An embedding differing by ~1e-6 still gives a different seeded
  take (same voice).
  **A voice that leaves the library** (a donor withdraws; consent) goes in
  config.json's `retired` (key → replacement key, or null for each engine's
  default); the sync refuses to drop a shipped key that isn't listed. It
  becomes `VoiceLibraryData.retired` → `SharedVoices.retiredVoices` →
  `allRetirements`, so aliases move. The reseed also deletes Pocket rows
  their engine no longer offers (`pruneWithdrawnPocketVoices`; retired ids
  stay), and PocketEngine won't speak a key outside
  `PocketVoiceFiles.offeredKeys` even when an older download still has its
  file. Embedding-only voices can't be rebuilt: a damaged `.emb` with no WAV
  fails the request and stays put, and the install check
  (`PocketVoiceFiles.embIsWhole`) calls the download Corrupt so the user is
  offered a reinstall. The scripts use explicit checks, never `assert`
  (`python -O` skips those).
- **Pocket voice sources** (#30 research, #38 shipped): v27 adds mary,
  rita, stephen, ramone (CC0 Kyutai Unmute donors `3973`,
  `spanish-limaperu`, `thepolishdane`, `floyd2026`; the published
  `voice-donations/<donor>.wav`, unchanged) and jenny (Jenny (Dioco)
  dataset, custom licence: the name must keep "Jenny", and "Jenny (Dioco)"
  where practical; shown as "Jenny (Dioco)", the VITS pack's as "Jenny
  (Dioco, VITS)" (#64); a 17 s reference:
  three whole recipe clips, `~/coding/scratch/pocket-v27-38/src/mkref-jenny.sh`;
  #30's 26 s `refs/jenny.wav` OOM-killed the emulator on first use, see
  the encoder-memory note below). Adding a voice since #175 = data-curator
  marks it ready, then the "Shared Pocket voices" steps above, and the
  pacing check `scripts/voice-library/pacing.py` (#183: renders a fixed
  paragraph as the app does, measures the pauses, flags outliers;
  `pacing_cer.py` adds Whisper's character error rate, #187; results and
  thresholds in `scripts/voice-library/pacing/README.md`, including v34's
  enhanced donor clips against v33's plain ones). A reference clip's
  silences carry over into Pocket's pauses: the Kyutai donors' 10 s cuts give
  ~1 s between sentences against Alba's ~0.5 s, and trimming the clip
  shortens them.
  Re-check each Kyutai donor file is still on HF before a release (donors
  can ask for deletion, ToU §8). The clean twin
  (`PocketDevVoiceCatalog.BUNDLE_VOICE_KEYS`) keeps its v10 archive's five.
  **Precomputed embeddings** (#38, v27 to v34; replaced by the APK's latents
  in v35, #203): the bundle ships
  `voice_cache/<voice>.emb` for every predefined voice, made by
  `scripts/pocket-bundle/make_voice_cache.py` from the bundle's own WAVs and
  `mimi_encoder` (the app's preprocessing ported exactly, one ORT thread,
  checked bit-identical over two runs; against the app's own encode on the
  x86 emulator the max abs diff is ≤ 7.5e-7). PocketEngine reads the `.emb`
  before it would encode, so a phone never runs the encoder for a built-in
  voice; a missing or wrong-size `.emb` falls back to the WAV. Pixel 6a,
  first use with the shipped file: alba +0.42 GB / first sound 0.34 s,
  mary +0.43 GB / 0.42 s, jenny +0.47 GB / 0.73 s (encoding on the phone:
  +1.09 / +1.14 / +2.65 GB and 0.66 / 1.75 / 3.5 s). The cache is
  tied to one weights version, and an update replaces the whole engine dir
  (`EngineInstallerTest.anUpdateLeavesNoFileFromTheOldInstallBehind`), so
  an old cache never meets new weights. A ~1e-7 embedding difference still
  changes a seeded take (the sampler amplifies it), so a shipped `.emb` and
  an on-phone encode give different takes of the same voice.
  **Reference length costs memory when the encoder does run** (a missing
  `.emb`, a bundle before v27): `mimi_encoder` peaks
  roughly with the square of the WAV's length (desktop ORT, 3 threads:
  10 s 0.9 GB, 15 s 1.7 GB, 20 s 3.0 GB, 26 s 4.4 GB; the app caps at 30 s).
  Pixel 6a, first use (fresh `voice_cache`), peak PSS over the idle app:
  alba 10.0 s +1.09 GB, mary 10.0 s +1.14 GB, jenny 16.8 s +2.65 GB
  (VmHWM 2.83 GB); with the embedding cached, +0.43 GB. Read a WAV's length
  with `soxi`, not from its size: alba is 48 kHz and the VCTK voices 32 kHz.
  Upstream's references run 7.9–12.9 s (azelma the longest) and Jenny's
  16.8 s is the outlier; with the shipped `.emb` that no longer matters.
  Reference clips are encoded as they are, never loudness-normalised, so a
  fresh `.emb` bake (`make_voice_cache.py`) and an on-phone encode keep
  matching; a clip under half a second is refused. **No cloning** (#177):
  the app never offered making a voice from a user's recording, and the
  unused backend (`cloneVoice`, `cloned_voices/`, the `cloned-` prefix, the
  #154 loudness normaliser `audio/Loudness.kt` and its CLI parity fixtures,
  the bench's `cloneWav`) is gone. The voice bank keeps the same mechanism:
  `voices/<key>.wav` → `voice_cache/<key>.emb`, encode fallback included.
  The CLI's cloning and its loudness port (marmalade-tts-cli #56) live on
  there, on its own fixture copies.
  Deferred to a later release, names already chosen by Max (don't ship
  yet): Kyutai donors Greggy = Greg, Roscoe = Roscoe, P0LFR = Jason,
  Andrea_(Spanish) = Andrea (no "Spanish" label), LC = Bogdan,
  Ineedthisnow = Chike, Yesid = Yesid, Jeremy_Q = Jeremy; and the
  CC-BY-SA picks G, H, J from #30's lab (OpenSLR 83 Scottish female,
  Irish male; OpenSLR 70 Nigerian male), CC0-only for now.
- **Kitten streams** (issue #10, `engine/kitten/KittenDirectEngine.kt`):
  the bundle (a download, engines release v31; the APK carried it up to
  1.3.x, #112) is `planner.onnx` + `gen.onnx` + `genstats/<voice>.bin`
  + `voices/<voice>.bin`, cut from upstream's `kitten.onnx` by
  `scripts/kitten-stream/split.py` (the text encoder is the X2 student
  since #17, Kitten's other weights unchanged; `verify.py` checks the split
  is exact, slices join at >120 dB SNR, the fixed norm statistics sit at
  Kitten's own run-to-run noise, ~0.6 dB mel, and prints the student's
  timing/pitch distance from ALBERT). The bundle's `SHA256SUMS` is its
  **content fingerprint**: its sha256 is `KITTEN_DIRECT`'s
  `EngineArchive.contentFingerprint`, and an install whose own copy hashes
  to it counts as current whatever its install meta says (1.3.x copied
  Kitten from the APK and recorded v22's sha; `checkInstallMeta` and
  start-up's `installedBundles`, the `EngineBundle` lines the release gate
  reads, both re-stamp it, #179). `KittenDownloadTest` pins the fingerprint to the archive.
  Each clause chunk is planned ONCE (style row, durations, pitch, decoder
  front, harmonic source), then the generator renders its speech frames in
  slices of 0.5 s, 1 s, doubling to 4 s with 4 frames of context
  (`KittenStreamSlicing`), each sent as its own `SynthAudio`. Every planner
  and slice run goes through `AbortableInference`; `synthLock` is held per
  ORT call, never across a send. No non-streaming mode (one slice costs what
  the unsplit model did; each extra slice ~120 ms on an 8a). Clause chunking
  (F rules) stays: it is prosody, not latency. The layout check rejects the
  pre-1.2 `kitten.onnx` layout (and the v22 download, which still had it);
  an older Kitten (old/missing `SHA256SUMS`) shows as Outdated and updates
  by download. `scripts/kitten-stream/pack.py` packs a bundle directory and
  its `SHA256SUMS` reproducibly (no espeak-ng-data); the files are in the
  v31 archive and at `v1.3.3:app/src/main/assets/engines-seed/`. Only a piece's first slice
  is a `SynthAudio.resumePoint` (see the Narrator's resume points).
- **Kokoro streams** (issue #13 "E", `engine/kokoro/KokoroDirectEngine.kt`,
  prototyped in #5): a bundle with `planner.onnx` + `gen.onnx`
  + `genstats/<voice>.bin` (a non-empty file for every one of the engine's
  `genStatsVoiceKeys`, all 53 catalog voices or German's `thorsten`, or it
  isn't the streaming layout: `hasAllGenStats`; an unknown voice key renders
  with speaker 0's stats, `genStatsKeyFor`; the int8 v23 model cut in two,
  weights unchanged; scripts `~/coding/scratch/kokoro-stream-d1c/`) plans
  each piece ONCE and renders it in Kitten's slices (0.5 s, 1 s, doubling to
  4 s, 4 frames of context; `KokoroStreamSlicing`, whose slices never cut
  inside the trailing pause, so TailTrim + SilenceCompressor run on the last
  slice alone). The generator's 48 norms can't use one fixed table per voice
  (~2.9 dB off): `genstats/<voice>.bin` is a small per-voice linear model and
  `KokoroGenStats` turns it into each piece's table from its pause share and
  length. Sentences stay whole up to the 500-token cap (budget target 360);
  over-cap chunks still re-split (`tokenPieces`). The planner reads a whole
  piece before its first slice (~5 ms a token on the 8a), so a first
  sentence over 160 tokens is cut at a clause into an ~80-token head when
  its plan would be heard: nothing playing covers it, or a pre-roll is due
  (`kokoroStreamCutFirst`; #13 review, the long-article set waited up to
  5.5 s without it). **Later chunks are cut while rendering** (#49):
  before each chunk after the first, `nextChunk` predicts its wait for a
  first sound and, when that outruns the audio still to play (`horizon` +
  audio held for a pre-roll) by more than 150 ms, cuts it at a clause
  (`TextChunker.clauseHead`, never a word gap) into a head sized to fit
  (`kokoroLaterHead`; 15 tokens up to the budget's max, topped up to
  1.35× by the packer: `kokoroLaterCutBudget`); the rest goes back on the
  queue and is checked in turn. The wait is a `PieceCostModel` line fitted
  through the latest short (< 60 tokens) and long measured pieces (Kokoro's
  costs are mostly fixed: 6a v26 plan ~100 ms at 19 tokens, ~250 ms at 153;
  German v28 ~235 / ~345 ms at 18 / 164), plus the first slice on the
  streaming path; the whole path uses its render time. **Measured cold on
  the 6a** ("Good morning." + a 150-token sentence): streaming (v26 Kokoro,
  v28 German) never stalled there at 1× even before; the cut matters on the
  whole path (German v25, any Kokoro still on a pre-v26 bundle), where
  rendering the second sentence whole stalled 1.2–2.6 s. A sentence with
  no clause mark after its head still renders its rest whole there. A
  `StreamPerf` `kokoro cut` line logs each cut. The gate's speed stage
  renders takes back to back, so the horizon carries the last take's
  audio into the next (#51). Pre-roll above 1× banks SLICES, not chunks
  (`PrerollGate.streamBankMs`): played audio enough to cover the request's
  estimated deficit, from the last measured streamed RTF (0.85 before any),
  with the hold's render time capped at 2 s. Holding whole chunks made a
  sped-up listener wait for a full sentence plus the next one's plan. No
  bank in chunk mode (#57): the gate already holds each piece, and the bank
  only held a finished first sentence back until the next was released
  (German at 2× on the 6a: 2–2.5 s of silence after a tap).
  Both graphs: CPU EP (QDQ),
  intra-op spinning ON (#5 clean phone bench, Heart: first sound median /
  worst 1.81 s / 5.6 s unsplit → 0.94 s / 1.38 s streamed + spinning). A
  bundle without the layout (v23 and older, the German engine's v25, the debug 7M)
  renders exactly as before
  through `model.onnx` (the whole path: short first
  piece, chunk-grain `PrerollGate`, spinning off). `isInstalled` and the
  installer's layout check accept either; `modelFile()` prefers a `.ort` of
  any graph. Debug knobs (`EngineDevKnobs`): `kokoro.stream=false` forces the
  whole path when model.onnx is present, `kokoro.spin=false|true`. The
  `render path:` log line at load names the path, threads, spin and shrink;
  `StreamPerf` has one plan line per request (`cutFirst`, `bank`), then per
  piece `kokoro plan=…`, per slice `kokoro slice=i/n`, and `kokoro piece …
  rtf=`. `lexicon-zh.txt` (68k entries, 0.6–0.8 s) loads on the first text
  with a CJK run (`mandarinLexicon()`), not at load (#13 "D2").
  The v26 download (#25) is the first to ship the layout: `planner-rest.ort`
  + `textenc.ort` + `textenc-en.ort` + `gen.ort` ("Fixed" style, ARM; the
  ORT converter isn't byte-deterministic, so the files are frozen in
  `~/coding/scratch/kokoro-v26/ort/` with their sums) + #13's genstats,
  unchanged (refitting all 53 voices under the v26 planners moved nothing
  beyond 0.07 dB), and no `phonemizer/` (the unread espeak-ng-data;
  `model-format.txt` stays, `isQuantizedBundle` reads it). Built by `~/coding/scratch/kokoro-v26/bundle/make_bundle.sh`.
  On the 6a (screen off, B1 set) first sound 2.1 s → 0.8 s (Heart),
  3.7 s → 1.5 s (Spanish); load 3.1 s → 1.0 s; peak −110 to −230 MB; RTF
  0.89 → 0.94 and processor time +35–70% per audio minute (streaming's).
  **The v26 planner** (issue #25): `planner-rest` (the planner minus ALBERT
  + `bert_encoder`; extra input `/bert_encoder/Add_output_0`, [1,T,512]) fed
  per piece by one of two text encoders (tokens → that tensor):
  `textenc-en` (#16's d256 English student) when the piece's ids are English
  (an `en*` language and no Han run, `textEncoderFor`; the student reads only
  token ids, so the voice doesn't matter), else `textenc` (#16's "int8f"
  ALBERT, every language). `hasSplitPlanner` = planner-rest + textenc
  (textenc-en optional; without it English uses textenc) and it wins over a
  whole `planner` when both are present. Encoder sessions open on first use
  (`textEncoderSession`, ~50–90 ms / ~230 ms on the 6a) and stay open; the
  warmup opens textenc too when the default voice is non-English. Two whole
  planners were rejected: each carries the same 89 MB "rest", so the
  download would grow ~80 MB and a language switch would reload 100 MB.
  Debug knobs: `kokoro.planner=whole` (use a whole `planner` beside the
  v26 files, for an A/B), `kokoro.affinity` (ORT
  `session.intra_op_thread_affinities` for the streaming graphs). The plan
  line names the encoder (`enc=`), the load line both files.
  **Kokoro German streams the same way** (issue #35): `KokoroGermanEngine`
  only overrides `genStatsVoiceKeys` (`thorsten`), and the installer's
  `verifyKokoroDeLayout` accepts the whole model or planner-rest + textenc
  + gen + `genstats/thorsten.bin` (no textenc-en: `lang` is always `de`).
  Its v28 bundle is cut from v25's model.onnx exactly like v26
  (`~/coding/scratch/kokoro-de-k35/`, `graphs/README.md`). Thorsten's
  ALBERT differs from base Kokoro's (fine-tuned, ~0.01 per weight), so its
  `textenc` is int8f of its OWN ALBERT; v26's can't be reused. Thorsten's
  graph names match base's except the duration output (`onnx::Shape_3392`).
  Its genstats are fitted on German only (250 lines, CV sentence-collector
  CC0 + PD Kafka/Hesse; tokens from the app-exact G2P spec
  `kokoro-german-lab/fixtures/gen_fixtures_de.py`): 0.84 dB held out.
  The catalog points at engines release v28 (`kokoro-de-v1_0.tar.gz`,
  153,045,045 B, installed 170,513,746; `bundle/make_bundle.sh`). On the
  6a's reader cores (#52's top-app hold, screen off) it starts speaking in
  0.4 s instead of 1.2 s at the same render speed (RTF 0.43 vs v25 0.41):
  `REFERENCE_COST[kokoro-de]` 2.12. On the `foreground` cpuset (Android 11
  and older) 0.8 s instead of 2.4 s but RTF 0.97 vs 0.85 (Thorsten's
  planner keeps more fp32 than base Kokoro's): `FOREGROUND_COST` 4.62.
- **Chunk mode: whole pieces when the engine can't keep up** (#54,
  `engine/ChunkMode.kt`). Per request each streaming engine (Kokoro's
  streaming path, Kitten, Pocket) picks a `RenderMode`: chunk mode exactly
  where the speed-up warning shows (`SpeedPerfWarning.behind`: RTF × playback
  rate > 0.6, else the static speed > 1.35 when nothing is known; while
  `SpeedGuess` is off the warning needs a measured RTF, chunk mode doesn't,
  #145), else
  stream (slices as they render, as before). The RTF is the warning's:
  `perf/RenderPace.of` (the app's measured RTF, else `EngineRecommender`'s
  prediction); `ChunkModeTest` pins that the two agree. The engines kept
  their own in-process RTF in round 1; it flipped modes between requests
  (the gate's warm-up read Kokoro at 0.61) and the UI couldn't see it, so it
  went. The mode is decided per piece (`RequestPace.pieceMode`), at the speed
  the piece will be heard at: the Narrator's render job carries the session's
  live tempo (`LivePlaybackRate`, a coroutine-context element the engines'
  flows inherit), so a speed change mid-segment reaches the next piece without
  a re-render; system TTS has none and keeps the request's rate. The piece
  already streaming when the speed rises can still stall once inside: its
  first slices are already in the writer's queue (`Narrator.pump` writes
  every rendered chunk at once), so only a hold inside the writer could stop
  it (6a reader, 1× → 2× mid-paragraph: 16–22 stalls inside pieces per take
  before; after, 0–1 per take, always in that piece, none in any later one;
  on main after 1.3.2's WSOLA, 2026-10-23: 0 in 12 takes, Kokoro and Pocket,
  1× → 1.5× and 2×, #55 closed). In chunk mode
  a `PieceGate` holds each piece's slices for `holdMs`: until every slice
  still to render arrives before playback reaches it (estimates from the
  piece's slice grid and a `SliceCost` fit, Kokoro's and Kitten's scaled by
  how far it has been running behind, `cautiousMs`: the second-worst
  actual ÷ fit ratio of similar-size slices, at most 1.25, so a slowdown
  counts and one outlier doesn't; each × 1.1, plus one slice per piece at
  up to 2× its estimate, `PieceGate.SLOW_SLICE`, #57: once released nothing
  calls a piece back, and on the 6a the first 2 s slice of a Kokoro piece is
  the noisy one, up to 1.35× the fit where later ones stay within 1.11×; one
  at ~1.8× stalled a released piece 468 ms, and a margin on every slice big
  enough for that holds whole sentences near real time; Pocket's gate adds
  none, its `chunkRest` charges its own slow decode), in audio ms turned
  into played time at the current rate, against this request's own audio
  still ahead, `PlaybackHorizon.requestRemainingMs`: an earlier request's
  audio may have been flushed by a Stop the engine never hears of, e.g. a
  client flushing an utterance whose render had finished), else until the
  piece is fully rendered: a wait falls before a sentence or clause, never
  inside one. Kokoro and Kitten use `TimedPieceGate` (a timer re-checks at
  the computed moment, `PieceGate.recheck`, and releases unless the slice in
  flight is already late, in which case its arrival decides) and cut 2 s
  slices in chunk mode. Those cost one extra generator call per 4 s (~120 ms,
  ~+0.03 RTF): the engines report it as `SynthAudio.extraRenderMs`, which
  `SegmentRenderer` leaves out of the measured RTF, so the mode can't feed
  its own decision. Why 2 s (`KittenStreamSlicing.CHUNK_MODE_MAX_SLICE_FRAMES`):
  a 4 s last slice needs most of the sentence banked. First try (1.3 margin, release only at a
  slice, 4 s slices) made Kokoro at 2× on the 6a wait 2.3 s before the long
  gate sentence, where streaming had stuttered ~1.1 s in all; #54's rule
  waited ~0.5 s once but stuttered in about 1 take in 6, and with the slow
  slice allowed for (#57) it waits 1.0–1.3 s once, no stutter in 6 takes.
  Pocket stays slice-granular (its deadline-cut
  slices are small). Its hold (`PocketStreamPlan.chunkRest`) assumes one
  decode per piece takes `DECODE_SAFETY` (3×) a full slice's, as its cut
  rule does (about one slice in 50 is parked on a little core): charging
  every slice 3× read as a decoder that never keeps up and held whole
  chunks (2× first sound 1.2 s instead of 0.3 s). Kokoro's whole path
  (no streaming layout, e.g. German v25) sends whole pieces anyway and logs
  `path=whole`. Logs: Info `RenderMode: <engine> mode=chunk rtf=0.43
  (predicted) speed=2.00 played=0.86 path=sliced` per request, again when a
  piece's mode or speed changes (R8 keeps it;
  the release gate reads it), `StreamPerf` `<engine> chunk-mode release
  held=…ms slices=… rest=…` per held piece. Debug knob `chunkMode=on|off`
  forces a mode. The 0.6 threshold: on the 6a Kokoro v26 (RTF ~0.43)
  streamed clean at 1.25× (played 0.54) and stalled 60–120 ms at 1.5× (0.65).
- **Pocket streams** (issue #15, `engine/PocketEngine.kt` + `engine/pocket/`;
  both flavors since #29). Five graphs: text_conditioner, mimi_encoder (voice prompt),
  flow_lm_main (the AR transformer, int8, 6 KV caches of 1000 rows), flow_lm_flow
  (one LSD step), mimi_decoder (56 state slots). Per mini-chunk: fresh flow_lm
  state from the voice prompt, AR frames at 12.5 Hz, each latent frame decoded
  into 1920 samples. What #15 changed, and why (results lab
  `tts-training-research/pocket-speed-lab.html`, Pixel 6a):
  - **State is carried, never copied** (`PocketStateCarry`): a run's output
    tensors are the next run's inputs, and the `Result` owning them closes once
    nothing references it. ORT 1.26's `OnnxTensor.getFloatBuffer()` allocates a
    heap array and copies; the old path did that for the 49 MB of KV caches twice
    per AR frame (1.5 s per frame on the 6a). Init states (`flowInitStates`,
    `mimiState`) are only read, never refilled: refilling the decoder's slots one
    value at a time cost ~0.95 s per sentence. ORT never writes a graph input.
  - **The voice prompt runs once per voice** (`voicePrompt`, "C"): phase 1 has
    no randomness, so later chunks start from its cached state frame. It holds
    ~49 MB native while the engine is loaded (the 1000-row cache; ~22 MB at
    448 rows with "F"), freed by `release()` (residency evicts idle engines)
    Dropping it after every request was
    measured on the 6a and rejected: first sound +190 ms, CPU +10%, and idle
    PSS no lower (799 vs 774 MB, mean of 2: the native heap keeps the freed
    memory and re-running phase 1 grows it).
  - **Decode batches of at most 46 frames are exact** (`PocketMimiBatch`, "D"):
    the export bakes mimi's attention ring at 1000 slots, and the decoder writes
    16 steps per latent frame with a 250-step lookback, so a batch B is exact
    iff `16·B + 249 ≤ capacity`. Larger batches overwrite keys still needed and
    corrupt early frames SILENTLY (the old P-AL 64-frame re-decode garbled
    frames 8–32 of long sentences; probably the old "distorted word" reports).
  - **Every AR frame needs a flow_lm cache row** (#23): the voice prompt
    (BOS + up to 375 rows for a 30 s reference), the chunk's tokens and one row
    per frame must fit in the cache (1000 rows shipped); past it
    flow_lm_main throws a Reshape error and the request fails. So a word
    over the chunk's token limit (URL, hash) is cut into pieces
    (`PocketTokenSplit`; it and the chunk packing count tokens after
    `preprocessForPocket`, whose trailing `.` is a token), and the
    frame cap is cut to the rows left (`PocketCacheShapes.frameBudget`,
    logs `Frame cap … cut to …`).
  - **Where EOS ends a chunk** (#101, `pocket/PocketEosGate`): upstream stops
    `framesAfterEos` frames after the first frame whose `eos_logit` passes −4.
    Pocket Portuguese often passed it for a frame or two at the end of a short
    opening sentence merged into the chunk ("Bom dia.", "Cuidado!", "Pronto.")
    and dropped the rest. The text pipeline was fine: the whole chunk reached the
    model. The rate was the same on desktop ORT, the x86 emulator and the 6a, so
    it isn't device numerics. At a real end the logit climbs on: pt median
    peak +15.7 within the 3 frames after a crossing, which the chunk renders
    anyway. So a crossing whose logit doesn't reach 0 within those 3 frames is
    ignored, and confirmed ends stop on the same frame as before.
    - Measured pt early stops (2+ final words missing, Whisper) before → after:
      desktop 8.2% → 3.0% (600 renders), emulator 8.6 → 4.4% (360),
      6a 8.3 → 4.4% (360), on a corpus heavy on short openings.
    - The shipped default measured on the 6a: 5 of 120 pt renders stopped early
      (4.2%); the old rule would have stopped 9 of the same 120 early. All 60
      English renders stopped on the old rule's frame.
    - English: 0 early stops before and after; no real end moved in 480 renders.
      A fixed-seed emulator A/B had all 40 English renders and 80 of 84 pt
      byte-identical; the other 4 were early stops that now finish.
    - Higher confirm levels (3, 5, 7) also catch the stops where the logit
      spikes as hard as a real end (+5 to +7.5, mostly "Cuidado!" on javert),
      but they let some real ends run on into a babbled extra word ("…próxima?
      Falou."), and at 5 they move English ends by 0.24 s. That's a product
      call, so the default stays 0.
    - Upstream's later `_MIN_FRAMES_BEFORE_EOS = 6` changes nothing on this
      data: the earliest early crossing was at frame 6.
    - A frames-per-token floor would catch most of the rest in pt (early stops
      ≤ 1.67, real ends ≥ 1.92 on the 6a), but English real ends go down to 1.53.
    - Study, tracer, device driver and scorer: `~/coding/scratch/pocket-eos-101/`
      on the hub. Logs: `EOS candidate at frame N ignored: peak logit …`, and
      `ignored=` in the `Pocket chunk` summary.
    - **A crossing held above −4 through the window confirms too** (#207).
      Pocket Japanese's real ends jump from about −10 to just under 0 and
      plateau there, often for 20+ frames, without reaching 0. The gate ignored
      them, and the chunk ran on to a later crossing or the frame cap: about
      3.4 s more (median; max 6.8 s), mostly quiet, with a repeated phrase or
      filler ("えーと") in about a third. Desktop port, temperature 0.3, 75
      voices × 5 lines × 20 seeds: shared voices missed EOS in 26 of 7,000
      renders and ended 0.64 s+ late in 92 more (preview line: 1.4% + 3.8%).
      Japanese's own voices: 0 and 3 of 500. With the rule: 0 misses. Whisper
      heard every moved render whole at the new stop (CER at the cut ≈ the
      controls').
      - #101's ignored pt crossings are one-frame spikes back to −8.5 or lower,
        so none of its 1,866 pt/en/emulator/6a stops move. Other languages
        (1,050 traces, de/fr/es/it/nl/pt/hi): only 4 Hindi stops move, 3
        frames earlier, a −3.x ramp just before a +8 to +18 jump: the frame
        upstream's own rule stops on.
      - No higher floor separates the two shapes: Japanese plateaus that
        reach a real end go down to −3.97.
      - Scripts and data: `~/coding/scratch/c207/` on the hub.
  - **The merge rule and short openings** (#195, `pocketOuterChunks`):
    sentences under 40 characters merge with the next (`POCKET_MIN_CHARS_PER_CHUNK`),
    so "Bonjour. Aujourd'hui, …" reached the model as one chunk, and the
    French model skipped "Bonjour." in about a quarter of renders (#194).
    Where `PocketLanguage.shortOpeningsApart` is set (French and Portuguese
    only), a sentence of at most 2 words that would *start* a chunk, ending at
    a real sentence break (`SentenceGaps.isSentenceBreak`: not "Dr.", "Note:"
    or "Wait... and"), is a chunk of its own. A later chunk counts too: every
    mini-chunk starts from the voice prompt, so the model sees the same input.
    A short sentence inside a chunk stays merged.
    - Desktop renders (the app's port, temperature 0.3, Whisper; table and WAVs
      in the main checkout's gitignored
      `docs/design/pocket-voices/clone-check/short-opening/`): French opening
      skipped 30/190 → 14/190 (other openings than "Bonjour." 5/90 → 0/90);
      Portuguese early stops after the opening (#101's metric) 11/216 → 0/216.
    - Not set elsewhere: English, Spanish, Italian and Dutch had nothing to fix
      (0–2 skips per 30–120 renders) and only got a longer pause. German,
      Hindi and Japanese: see #196 below.
    - Costs: the pause after the opening grows in French (median 0.44 → 0.88 s;
      a lone chunk keeps 5 frames after EOS for ≤ 4 words) and stays ~0.95 s in
      Portuguese. On the 6a (rc, release-smoke speed
      stage, 3 takes) first sound didn't move beyond noise (French 496 → 502 ms,
      Portuguese 488 → 448 ms median; identical plans vary ±50 ms) and no gap
      reached 50 ms before the second chunk, at 1× or 2×.
    - Tried and rejected: upstream's 8-space short-input padding on the lone
      chunk (79/100 skipped); "Bonjour, aujourd'hui" (comma, one chunk) tied
      the split on its one text (13 vs 14/100) but rewrites the user's
      punctuation and erases the sentence pause.
    - **Scoring a split with Whisper** (#196): on the whole clip Whisper often
      drops a quiet lone opening followed by the pause, though the word is
      there. Score the lone chunk on its own too: Kerstin's lone "Achtung"
      was heard 30/30 alone, while the whole clips counted it skipped 10 times.
      Re-scored that way, French "Bonjour." etc. go from 27/190 real skips
      merged (Whisper's first word at the audio's onset, nothing before it) to
      1/190 split. So #195's 30 → 14 understated the gain.
    - **No EOS floor for short chunks** (#196): real ends of 1–2 word chunks
      cross the EOS threshold from frame 4 (median 9–13 by language, 991
      lone openings). A floor of 8 frames moves 10–30% of them, and some
      Portuguese and Japanese ones then never end until the frame cap. Upstream's
      floor of 6 moves only a few.
    - **Erick's lone "Bonjour."** (#196) isn't near-silent: in 10 of 20 takes
      the model says it quietly (peak −25 to −30 dBFS against −3 to −7 in his
      other takes), and the EOS at frame 5–6 is the real end. Whisper hears it
      alone in 19 of 20. Quiet lone openings (peak under −20 dBFS) came from
      two voices only: Erick ("Bonjour." 10/20, "Bonsoir." 2/5) and Thorsten's
      lone "Achtung." (5/10, the takes Whisper mishears alone); none of the
      other 974 lone openings in six languages. A floor can't fix it (one at
      14 frames helped 2 of Erick's 20 takes).
    - **German, Hindi, Japanese stay off** (#196; same method, v34, 0.3, the
      whole-clip and the lone scores). German: real skips 6/270 merged → 2/270
      split (p = 0.29; both Thorsten's lone "Achtung", which Whisper mishears
      alone in 4 of his 30 takes, as "Ach komm", "Aktuell"), the pause
      0.58 → 0.86 s. A lone "Achtung." is misheard alone as often as
      "Achtung!" (1 each), so the "!" isn't the cause; "Vorsicht!" and
      "Hallo!" were clean. Hindi: 8/90 → 5/90
      (mostly Anil mispronouncing "सुप्रभात" both ways; p = 0.57), pause
      0.37 → 0.66 s. Japanese: 0/90 both ways. Japanese also has no spaces,
      so the 2-word count would make every sentence that starts a chunk "short".
    - **Measured, not applied** (#196; Max's ear decides): 1+2 frames after EOS
      for a kept-apart opener instead of 3+2 trims the French pause by 0.16 s
      (median 0.86 → 0.70 s, 190 renders) with no more skips (11 → 10).
    - `scripts/release-smoke`'s smoke stage fails a Pocket French or Portuguese
      row whose short opening didn't come as its own piece (#196).
  - **Streamed render** (`streamChunks`, "E"): frames go to the decoder in
    slices while the AR loop runs; by default the decoder runs on its own
    coroutine (`pocket.stream=inline` decodes on the AR thread). The decoder's
    job queue holds 2 slices (`DECODE_QUEUE`), so when the Narrator's
    read-ahead permit closes the AR loop stops too: past it the engine renders
    at most `ENGINE_AHEAD_CHUNKS` (8, now counting slices) + 4 slices, about
    30 s or 6 sentences of long text on the 6a (an unlimited queue rendered
    the whole segment). Slices are
    cut by deadline (`PocketSliceClock`): the first at 6 frames, each later
    one when waiting one more frame would let playback run dry (min 4 frames,
    max the exact batch). Fixed doubling slices (6/12/24/46) stalled in 13
    of 14 sentences at RTF 0.63, and a length-estimated hold only halved
    that (sentence lengths are only known to ±15%). A first-sound hold
    (`PocketStreamPlan.holdMs`, capped 3 s) is only set when the render
    can't keep up (slow phone, high speed); the decoder's cost per slice is
    fitted live (`engine/SliceCost`, ~60 ms + 24 ms/frame on the 6a; no line
    until sizes span 8 frames, or a 6- and a 7-frame slice tilt it to ~0 ms).
  - **Decode safety factor** ("G", `PocketSliceClock.DECODE_SAFETY` = 3): the
    deadline assumes a slice may take 3× its usual decode. A screen-off app
    (even a foreground service) is in the `foreground` cpuset, cores 0–5 on
    the 6a: no big cores. The AR loop and the decoder each keep a mid core
    busy, and now and then the scheduler parks the decoder on a little core
    for seconds (2.4–5.5× slower slices, ~1 in 50). With the bare estimate
    70 of 91 slices arrived with < 0.5 s of audio left; with 3×: pauses
    1.3 s → 0 per 3-paragraph run, 0.44 s → 0.01 s per 14 sentences, same
    RTF, +3% CPU, audio within 1 LSB. Per-thread cores: `ps -T -p <pid> -o
    TID,PSR,TIME+` (`~/coding/scratch/pocket-speed/psr.sh`).
  - **Chunk mode** (#54, `engine/ChunkMode.kt`): when the mini-chunk's
    `RenderMode` (decided per mini-chunk by the request's `RequestPace`) says the
    render can't keep up, a `PieceGate` in front of the bank holds its slices
    until `PocketStreamPlan.chunkRest` (length guessed from tokens ×1.2, AR at
    `arMs`, decoder at `decodeCost`, one decode charged `DECODE_SAFETY`) says the
    rest can't run dry against this request's audio still ahead
    (`horizon.requestRemainingMs`), else until the chunk is decoded. A chunk past
    its length guess has no length to go by: it is held to its end. The cut rule
    still cuts small slices then; it costs nothing measurable, since the decoder
    runs beside the AR loop (6a: 4-frame slices decode at ~21 ms/frame, the AR
    loop takes ~29; render RTF in chunk mode at 2× 0.307 per 1×, streaming at
    1.5× 0.303).
  - **Threads** ("B", `PocketSessionPlan`): the flow head and the decoder get
    half the threads (at least 2): with the decoder alongside the AR loop, two
    full pools oversubscribed the 6a (2 decoder threads: same RTF, −11% CPU,
    audio within 1 LSB). XNNPACK stays on everywhere (off: −4% RTF, +10% CPU);
    intra-op spinning stays off (on: RTF 0.61 → 0.84, CPU ×2.4, because
    spinning threads starve the decoder running alongside).
  - **Symbolic cache axes** ("F", `PocketCacheShapes`): if a bundle ships
    `*_dyncache` graphs (cache axis −1 in the declared shape), flow_lm's caches
    are sized per voice (`roundUp64(promptRows + tokens + maxFrames)`, ≤ 1000)
    and mimi's ring at 320 (batch ≤ 4). v21 doesn't have them; the v27 bundle
    (#31, 2026-09 weights) declares them as its default graphs in bundle.json.
  - **Weights versions** (#31): Kyutai's `english_2026-09` only retrained
    the flow_lm backbone (transformer, text conditioner, speaker projection,
    EOS head, BOS embeddings). The flow head and the whole Mimi codec are
    bit-identical to 2026-04, so `flow_lm_flow` and `mimi_decoder` (and the
    ≤ 46-frame exact batch) carry over unchanged. `mimi_encoder.onnx` bakes
    the speaker projection in, so a voice embedding (`voice_cache/*.emb`)
    belongs to one weights version: never reuse
    one across versions. Kyutai's gated repo needs an accepted prohibited-use
    prompt; the ungated `kyutai/pocket-tts-without-voice-cloning` has the
    same weights with the Mimi encoder zeroed, so an export from it takes
    the encoder graph from the previous bundle and swaps in the new
    speaker projection (initializer `val_419`, `[32,1024]` = W^T). Export
    tooling, configs and checks: `~/coding/scratch/pocket-2026-09/` on
    the build machine (`tools/`, with a `README` in `export/`); the exporter
    run on 2026-04 reproduces v21's graphs exactly.
  - Debug knobs (`EngineDevKnobs`): `pocket.xnnpack`, `pocket.spin`,
    `pocket.<text|enc|dec|main|flow>.threads` (`PocketSessionPlan`),
    `pocket.stream=inline`, `pocket.decode=<frames>`, `pocket.decodeSafety`, `pocket.seed` (bit-exact
    A/B), `pocket.eosConfirm=<logit>` (−4 = the old stop rule), `pocket.eosTrace=true` (every frame's
    EOS logit per chunk, `EOS trace chunk i:`), `pocket.ortProfile=<requests>`, `pocket.file.<graph>` (sideloaded
    graph), `pocket.cacheLen`, `pocket.mimiCap`. Logcat `StreamPerf`: per chunk
    `pocket chunk=i prof …` (AR split main/state/flow) and `… decode=…`, per
    slice `pocket slice …`, per request `pocket hold=…`, per held chunk `pocket chunk-mode release …`. Bench driver and
    analysis scripts: `~/coding/scratch/pocket-speed/`.
- **Pocket languages** (#68, GitHub #30): `data/PocketLanguages.kt` lists
  Kyutai's six 6-layer checkpoints (German, French, Spanish, Portuguese,
  Italian, Dutch; the `_24l` ones are out of scope), each its own engine
  `pocket-tts-<code>` run by the same `PocketEngine` class
  (`engine/PocketLanguageEngines.kt` builds one per language; the name is
  the constructor's third argument). Kyutai trains one model per language
  with its own SentencePiece tokenizer and no language token, and every one
  shares English Pocket's Mimi codec bit for bit, so a bundle is English
  Pocket's layout: its own `flow_lm_main`, `flow_lm_flow`,
  `text_conditioner`, BOS and tokenizer; v27's `mimi_decoder_dyncache`
  byte for byte; v27's `mimi_encoder` with the language's speaker
  projection as `val_419` (the ungated repo again); the shared voices'
  `voice_cache/` through that projection (#175; the #68 build had v27's ten
  WAVs), so a user's Pocket voice is the same voice in every language
  (`PocketLanguage.voices`, same keys and credits). `bundle.json` carries upstream's
  `replace_characters` / `remove_semicolons` and a `language`.
  - **Text** (`engine/pocket/PocketLanguageText.kt`): before the shared
    Pocket step, digits become words (the models were trained on spelled
    numbers; "18 Uhr" spoke as noise in all six), German through Kokoro
    German's `GermanTextNormalizer` (a misaki port that departs from misaki
    on purpose since #138: "am vierzehnten März" after am/vom/zum/den…, and
    a yearless "28.02." as a date when a part is zero-padded or a date word
    comes before it, so "Python 3.12." stays a number; its golden vectors in
    `src/test/resources/german/fixtures.json` carry the new readings), the
    others through ICU's `spellout`
    via `android.icu.text.MessageFormat` (RuleBasedNumberFormat is hidden
    from the compile SDK; ordinals and gendered cardinals through named
    rule sets like `%spellout-ordinal-feminine`, falling back to the default
    if an ICU lacks one), plus each language's words for dates (with month
    names and ICU's `%spellout-numbering-year`; a yearless "28/02" only with
    a slash, a two-digit month and a zero-padded part or a day past 12, so
    "24/7", "1/2" and a rating "8/10" stay numbers, #138),
    clock times (10.30 in it/nl/es, 18 h 30 in French), ordinals (1er, 2ª,
    3e), prices with cents, temperatures, decimals with grouped thousands
    (1.234,56) and percent; then upstream `prepare_text_prompt`'s character
    rewrites; then
    `PocketSymbols`: none of the six tokenizers has `% € $ £ ° + & @` (German
    not even `-`), so each becomes a word instead of an unknown token. English
    Pocket never runs it, so its text is unchanged. Robolectric tests
    (`PocketLanguageTextTest`): a JVM `android.icu` is stubs only.
  - **Community Pocket models** (#172; found in #165): Saryps Labs' Hindi
    (`pocket-tts-hi`, `saryps-labs/pocket-tts-hindi` @ 6bff9c1e) and
    takuma104's Japanese (`pocket-tts-ja`, `pocket-tts-ja-cc` @ 6bfc869a),
    in `PocketLanguages.all` like Kyutai's six but with **own voices**
    (`PocketLanguage.ownVoices`): Hindi `rasa_female` (default), `rasa_male`;
    Japanese `kurage` (default), `mahiro`, `ei`, `ritsu`, `fm44`,
    `matsukaze` (Hadou held back: his licence bans religious use). Keys are
    voice ids, never rename them. Everything that assumed English Pocket's
    keys asks the language now: the fallback voice and install check
    (`PocketLanguages.defaultVoiceKeyFor`), installed keys
    (`PocketVoiceFiles.presentKeys(dir, keys)`), credits and names
    (`PocketLanguage.creditFor` / `displayNameFor`), and
    `TtsLocales.pocketVoiceKeyOf` returns null for them (no twin voice to
    keep). `retiredVoices` is empty for them. Not in `PREFERRED_ENGINE`, so
    they answer before Kokoro.
    - **Bundles** (tooling kept in `~/coding/scratch/c172/tools/` on the
      hub, `build_bundle.py`, run on the build machine): re-exported from the safetensors with KevinAHM's
      exporter (the #68 recipe, `--exact` fails at 2e-6 on the encoder, the
      tolerant run is used), `edit_cache.py` for the symbolic cache. Hindi:
      `flow_lm_main` int8 on the feed-forward MatMuls only, attention fp32,
      as Saryps' own release quantizes it; v27's
      `mimi_decoder_dyncache` byte for byte (`check_codec.py`: Kyutai's
      codec unchanged). Japanese: every MatMul int8, its **own** decoder
      (44 decoder tensors differ) through `edit_cache.py mimi`. The engine
      needs nothing for that: it loads whatever `onnx_files` names.
    - **Text** (`PocketLanguageText.prepare` before chunking, `.forModel`
      after, wired through `PocketEngine.modelText` at every
      `tokenizer.encode`): Hindi's tokenizer is Devanagari only (no digits,
      no punctuation, no Latin, no byte fallback), so `PocketHindiText`
      spells numbers, times, dates, ₹/$/€/£ and % in Hindi (ICU spellout
      `hi`, lakh/crore; a clock time takes the "बजे" written after it, #186:
      "12:00 बजे" read "बारह बजे बजे"), Latin letters as Hindi letter names, and after
      chunking keeps only Devanagari (the danda goes). Japanese keeps 。 for
      the chunker (TextChunker splits there without a space) and gets its
      `replace_characters` after chunking, plus the spaces between sentences
      removed. Japanese digits stay digits: the model reads them (Whisper
      read 2026年11月10日, 18時30分に3人, 1,250円 back from renders), but
      thousands separators go after chunking: with them it sometimes reads
      "3,500" as "3, 500". A clock time does get 時/分 in `prepare`
      ("18:30" → "18時30分", #186): with the colon the model read "18、30".
      `bundle.json` keys `append_terminal_punctuation` (Hindi false) and
      `capitalize_first_letter` (Japanese false) are honoured. The fallback
      splitter (`SENTENCE_SPLIT_REGEX`, `COMMA_SPLIT_REGEX`) and
      `PocketLineBreaks` know 。！？、 and the danda. The Kotlin tokenizer
      always applies NFKC; Japanese's model says `identity`, harmless for
      its text.
    - **Not uploaded**: the catalog points at engines release v32
      (`pocket-tts-hi-v2026_09.tar.gz`, `pocket-tts-ja-v2026_10.tar.gz`);
      until Max's yes and the upload, those downloads 404.
    - **6a**: in-app RTF ~0.42–0.55 (both), first sound ~0.35–0.6 s; in
      #165's standalone C++ runtime Hindi ran at 0.30, Japanese 0.46.
  - **Kyutai's small English models** (#174, none in the app yet:
    `english_{18m,7m,2m}[_refl]_2026-10` in the ungated repo) export to the
    same five graph names, but PocketEngine would need changes: the model
    width is 512/224/112, not 1024; the flow head is one pass (18m/7m
    "drifting", 2m "pointwise"), wrapped as `x + flow_dir`; the conditioning
    output is 64 wide; 2m has its own smaller Mimi decoder (17 state slots,
    not 33); and pocket-tts 4.x's rules apply (temperature 0.3, EOS logit
    > −1 counted only from frame 6, frame cap `ceil((tokens/3 + 2) × 12.5)`,
    no space padding). The `_refl` twins retrain only the backbone. The
    ungated weights zero the Mimi encoder; Silencio-2's checkpoint (CC BY)
    carries the same small-codec encoder, which with each model's own
    `speaker_proj` reproduces Kyutai's saved alba state to 1e-6, so donor
    voices embed without the gated repo. Pixel 6a, standalone runtime with
    the app's session plan: first sound ~45 ms (2m), ~70 (7m), ~95 (18m) vs
    Kitten ~110–180; RTF 0.10 / 0.20 / 0.28 vs Kitten 0.15. Exports, tools
    and numbers: `~/coding/scratch/engine-contenders-166/` (hub) and
    `~/scratch/ec166/small-pocket/` (heavy-work box).
  - **Routing**: `TtsLocales.defaultVoiceFor` ranks a language's Pocket
    above Kokoro and Kokoro German, and keeps the user's Pocket voice key
    (`preferVoiceKey`, from the primary alias or the request's voice), so
    an Alba alias reads German in Pocket German's Alba, and a Pocket German
    primary reads English in English Pocket's Alba; the reader's
    `VoiceForLanguage` and system TTS's auto-language step share it.
    **Dutch is not detectable yet:** `LangDetector`'s table (trained by the
    CLI's `tools/langdetect-train`, mirrored exactly) has no `nl`, and Dutch
    text detects as `de`. A client asking for Dutch reaches Pocket Dutch
    (its auto-filled voice isn't the primary's, so nothing reroutes it),
    but the reader and an auto alias's per-utterance step send Dutch text
    to a German voice if one is installed. Retraining with Dutch is Forgejo #100.
  - **Catalog**: `EngineCatalog.pocketLanguage(...)` builds each card; one
    archive per language, `pocket-tts-<code>-v2026_10.tar.gz` on engines
    release v30. Costs = English Pocket's (same graphs and shapes):
    `EngineRecommender.POCKET_LANGUAGE_*_COST`. Quality is GOOD,
    provisional until Max listens (pinned in EngineCatalogTest).
  - **Tooling**: export, bundle assembly (`build_bundle.py`), codec check
    and desktop WER in `~/coding/scratch/pocket-langs-68/`;
    the exporter is in `~/coding/scratch/pocket-2026-09/tools/` on the build machine.
- `engine/vits/` — **VITS Marmalade** (`vits-marmalade-v1`): Piper-class
  checkpoints as downloadable voice packs (`install/VoicePackCatalog.kt`),
  our own ORT path, no Piper code. The frontend forks on the pack config's
  `phoneme_type` (`VitsPackConfig.VitsPhonemeType`): `espeak` (IPA,
  `^ _ (p _)* $`), `text` (graphemes) and, since #173, **`pinyin`**
  (Mandarin chaowen, `zh-chaowen-medium`):
  - `MandarinPinyin.convert(text, PinyinDictionary)` → initial/final/tone
    units; `VitsPhonemeIds.encodePinyin` pads per **syllable**
    (`^ zh ong 1 _ … 。 _ $`, no pad after `^`), unlike the espeak path.
    Digits through `ChineseNumbers.expand` first; bidirectional maximum
    matching over the pack's `pinyin-zh.txt` (loaded at pack load, ~91k
    rows); 一/不 sandhi but **no 3-3 sandhi** (chaowen's training transcripts
    keep both third tones); erhua is its own `Ø er 1`; Latin letters spelled
    with Mandarin letter names (full-width ones folded to ASCII first, a
    digit stuck to letters read digit by digit); quotes, brackets and spaces
    dropped.
  - **Chunking**: a Han character is about one syllable, so a pinyin pack
    chunks at 100 characters (min 20) instead of the engine's 400, and cuts a
    long comma-only sentence at 、，；： (`TextChunker.splitToFit`).
  - The conventions come from the desktop pipeline (Piper 1.8 + g2pW, run
    at arm's length). g2pW gives **Taiwan readings** (和 han4, 期 qi2, 质 zhi2)
    and uneven 一 sandhi; we keep mainland readings on purpose, so parity is
    ~75% of sentences / ~98.6% of syllables (`MandarinPinyinParityTest`, 200
    of chaowen's CC0 training sentences). Fix a misread word in
    `scripts/vits-pack-zh/overrides.tsv`, rebuild the pack, re-run
    `make_test_fixtures.py`.
  - `scripts/vits-pack-zh/`: `build_pinyin_dict.py` (pinyin-data +
    phrase-pinyin-data `pinyin.txt` only, both pinned; merged file CC BY-SA
    4.0 as a precaution), `build_pack.sh` (byte-reproducible tarball; the
    catalog's sha256 must match), `make_test_fixtures.py` (the test
    dictionary is the subset of rows found in the test sentences, which
    gives the full file's output on them).
  - **Routing**: `VoicePackCatalog.PREFERRED_PACK` (zh → chaowen) puts an
    installed chaowen ahead of Kokoro and Pocket in
    `TtsLocales.defaultVoiceFor`, and its engine first in
    `LanguageRecommender`. Installing an engine **for a language** (setup,
    the Engines screen's recommendation: `LocaleRecommendation
    .installLanguageOf`) fetches that language's released pack
    (`VoicePackCatalog.packFor`, `EngineInstaller.install(engine,
    language)`); the engine card's own Install still fetches the default
    pack (Jenny).
- `engine/SherpaEngine.kt` — abstract base (loadLock, ensureModelLoaded,
  synthesize, release, floatToPcm16, sampleRate)
- `engine/KittenEngine.kt`, `engine/KokoroEngine.kt` — subclasses,
  ~100 lines each; only override `buildModelConfig`, `speakerIdFor`,
  `engineName`, `modelFileName`, `defaultSampleRate`
- `data/KittenVoiceCatalog.kt`, `data/KokoroVoiceCatalog.kt` — static
  voice metadata (seeded into Room at app startup).
  `KokoroVoiceCatalog.languageFor(voiceKey)` derives the natural BCP-47
  language code from the upstream voice-key prefix (a=en-US, b=en-GB,
  e=es-ES, f=fr-FR, h=hi-IN, i=it-IT, j=ja-JP, p=pt-BR, z=zh-CN).

- **Kokoro chunk sizing is in model tokens** (`TextChunker.planByTokens`,
  budget `TOKEN_BUDGET` in `KokoroDirectEngine`, inherited by the German
  engine): sentences split at `.!?;:` + space, newlines and 。！？；：; tiny
  sentences merge up to 90 tokens (never past 200, never the request's
  first); a sentence over 270 is cut at `,;:`/—/、，；： to ≤ 200, then
  word level (spaces; Japanese kana→kanji/katakana steps), then hard. The
  Devanagari danda (`।`, `॥`, and "।।" as one mark; with or without spaces
  around it) is a sentence end in every `TextChunker` split, the reader's
  `splitText` and `ArticleCleanup.endsSentence` (#62). (The
  streaming path uses target 360 and never the short first piece below; see
  "Kokoro streams".) Every piece of a cut sentence uses the WHOLE sentence's style row
  (`TokenChunk.rowTokens` → `kokoroStyleRow`) — Kokoro picks its row by
  token count, and a short piece's own row sounds like a sentence end.
  **Short first piece** (Max's blind A/B, `docs/release/first-piece-lab.html`):
  when the audio Kokoro already emitted (`engine/PlaybackHorizon`, an
  in-engine estimate — the service passes no "cold" flag) can't cover
  rendering the first sentence, that sentence alone is cut at a clause
  mark (never a word gap) into a 15–55-token first piece sized for
  ~1.1 s of render from the last measured ms/token, then pieces growing
  by `0.9 / (RTF × playbackRate)` (`kokoroStreamBudget`). No seam trim.
  One `D/StreamPerf: kokoro plan …` line per request (cutFirst, aheadMs,
  firstPiece, growth, msPerToken). Other engines still
  chunk by characters (`TextChunker.chunk` / `clauseChunks`).
- **Over-cap chunks**: `audio/TextChunker.splitToFit(text, fits)`
  re-splits a chunk that still overflows an engine's cap (clause
  punctuation → whitespace → hard cut, nothing dropped). Kokoro and
  Kitten call it with a "phonemizes to ≤ cap tokens" predicate
  (`tokenPieces` / `ipaPieces`) and render + emit each piece as its own
  stream chunk, never joined first;
  `TtsEngine.maxInputChars` is the per-engine character cap.

### Narrator (`playback/`) — the owner of all in-app speech
The reader-session redesign (local plan `docs/release/READER-SESSION-PLAN.md`,
steps A → C1 → C2 → C3 → E → G). Since C1 every in-app read goes through the
one Narrator: the reader drives it directly (`ReaderPlaybackController`), the
Speak screen / previews / shares / Tasker reach it through the service's
`ACTION_SPEAK` shim (`SpeakShim`; step E moves the in-app callers in-process),
and `MarmaladeSynthService` is its foreground host. System TTS
(`MarmaladeTtsService`) does not use it. The package itself is pure Kotlin.
- `playback/NarratorApi.kt` — `NarratorControl` (commands, one
  `StateFlow<NarratorState>`), `NarratorShell` (focus/host signals) and the
  ports the service shell will implement (`SessionResolver`,
  `SegmentPreparer`, `FocusPort`, `HostPort`, `ResidencyPort`, …).
- `playback/StartPolicy.kt` — pure start/hold: today's PrerollGate formula
  minus the audio already banked, fed the session's RTF EWMA.
- `playback/RenderPlanner.kt` — pure "what to render next": ~60 s ahead for
  on-device voices (also while paused), cloud only this segment + the next.
  `NarratorConfig(todaysDepthOnly = true)` depth-limits every voice — how
  C1–C3 must run until G (Pocket holds its lock for a whole utterance). The
  60 s cap applies to depth-limited voices too, so one huge segment (a long
  share with no blank lines) never renders whole into the heap.
- `playback/AudioOutput.kt` — the writer port: stream items (Begin/Write/End)
  queue at their frame, controls (Play/Pause/Flush/SetTempo) apply at the
  next slice; every chunk tagged `(sessionId, epoch, segment, chunk)`.
- `playback/Narrator.kt` — the one owner: a command loop on its own
  single thread (`Narrator.newLoopDispatcher()`) whose handlers never
  suspend; resolution and rendering are child jobs reporting tagged events.
  After every message `settle()` plans the render (RenderPlanner), runs the
  StartPolicy, writes chunks to the output, syncs track play/pause, focus
  and residency, and publishes the state. Audio is keyed by per-session
  epochs (a jump/stop/resume bumps it and flushes the writer); child jobs
  by their own token. Encodes Max's §6 answers: a share while the article
  plays interrupts on the `Interrupt` track and the article resumes from the
  start of the interrupted chunk's sentence; ~60 s ahead on-device, cloud this block +
  next; preparing continues while paused except after `PauseReason.Navigation`;
  every speed change (cloud too) is the writer's live Tempo, engines render
  at 1.0 (speed range: the article 0.5–3, the reader's slider 0.5–2; a one-shot
  0.25–4, system TTS's range, for Tasker's `EXTRA_SPEED`); permanent focus loss → `Paused(FocusLoss)`; 30 min paused → stopped
  (Idle, the shell stops); Previous/Next act on the article only (Next past
  the last block finishes it; from a stopped article both start playing, as
  the reader always did). `play`/`pause`/`toggle` act on the one-shot on air,
  else the article (notification, media keys); `playArticle`/`pauseArticle`
  are the reader's article-only buttons.
  A stop drops the article's audio and restarts its block on Play — a
  re-render need not cut the same chunks (Kokoro's short first piece).
  **Resume points** (issue #11): every rewind to "the heard chunk" (resume
  after an interrupting share, rewriting the other sessions on a flushed
  track) goes through `Session.listenerChunk()`, which steps back to the
  last chunk flagged `SynthAudio.resumePoint`. Engines that render whole
  pieces leave it true; streaming ones flag only a piece's first slice
  (KittenDirect, KokoroDirect streaming), so on-device voices resume
  at the sentence (or clause) start, never mid-word. The cloud engine flags
  a request's first network buffer: a cloud resume restarts the interrupted
  REQUEST (≤ 1000 chars, usually the paragraph; the MP3 path is one buffer
  per request anyway). `trimHeard` never drops the listener's sentence. The
  render budget counts ahead from the heard chunk, not the resume point (a
  whole cloud paragraph would otherwise count as "ahead").
- `playback/SegmentRenderer.kt` — one render job: prepare, stream the
  engine at 1.0, wait for the budget permit between chunks, one TTFA sample
  and one RTF sample per job (chunks after a permit wait are skewed: the
  engines keep rendering into their own buffer meanwhile — cut from the
  channelFlow's 64 to `ENGINE_AHEAD_CHUNKS = 8` by a fused `.buffer(8)`).
- Device side (step C1): `di/NarratorModule.kt` builds the one `Narrator`
  (`NarratorConfig(todaysDepthOnly = true)` until G, loop on
  `Narrator.newLoopDispatcher()`, logcat tag `Narrator`) over
  `service/NarratorResolver.kt` (voice once per session: alias / installed /
  explicit / language-aware share, the no-alias fallback, rules, cloud flag;
  `NarratorPreparer` = rules → emoji strip → per-segment phonemizer language),
  `service/NarratorPorts.kt` (`ServiceHost` = "service is foreground now",
  `AudioFocusPort` = one `AudioFocusRequest` per hold, `NarratorStats` = TTFA
  into `VoiceLatencyTracker` + RTF into settings, `NarratorWakeLock`/`WakeLockArm`
  = held while buffering/playing, re-armed per heard chunk), `TopAppHold` (#52:
  while buffering/playing, plus a 5 s grace, holds a `TextToSpeech` session to
  the app's own engine so the process runs in `top-app`, see Known quirks),
  `EngineResidency`
  (the `ResidencyPort`), `KeepaliveCoordinator` (session start) and
  `service/AudioTrackOutput.kt` — the writer (step C2): ONE thread,
  `narrator-writer`, is the only caller of the in-app AudioTracks (at most two:
  `Track.Main`, `Track.Interrupt`). It runs `playback/TrackWriter.kt` — pure
  Kotlin, the same code the harness runs — per track: a flat state machine
  that applies commands between ≤ 20 ms input slices and writes non-blocking.
  **Playback is continuous**: one track for every block of a session and across
  sessions at the same sample rate (no drain, rebuild or chain restart at a
  paragraph); a Begin at another rate waits until the audio ahead is heard,
  then rebuilds at that boundary frame. One `StreamingEffectChain` (live Tempo
  + alias effects) per session. Flush = pause → `AudioTrack.flush()` (ignored
  while playing!) → head and frame marks reset → older epochs dropped. **The
  mixer plays whole periods**, so a track's last few tens of ms stay unplayed
  until more data comes (the old per-block "head stalled … abandoning drain"):
  when the writer has nothing to write and real audio is stuck, it pads
  silence just past it (at a session end at once, mid-session after 40 ms).
  The pad doubles while the head stays stuck (AudioTrack starts a new or
  flushed track only near a full ~250 ms buffer) and shrinks back to 60 ms
  once the real audio is heard. On Pause the queued padding is flushed — if
  the head is still short (AudioTrack pauses asynchronously), re-checked for
  200 ms. The live Tempo stage holds back up to a frame plus its search reach (~53 ms): about to run
  dry mid-session, the writer pushes it out (`drainLiveTempo`, later effects
  keep their state, one ring-out at the session end).
  Logcat `D/AudioTrackOutput`: `track opened|released|rebuild`, and per block
  boundary `seg A→B session=S pad=Xms underrun=Yms` (0/0 = gapless); a chunk
  that came after the session's real audio ran out (the render fell behind,
  #52) logs `stall before seg S chunk C session=X silent=Yms piece=start|mid`,
  from when the audio ran dry to the late chunk's write; `piece=mid` is a
  stutter inside a sentence (#54: `OutputCommand.Write.pieceStart` carries
  the chunk's resume-point flag). A refused
  format, failed write or parked track (head frozen 2.5 s while playing real
  audio) → `OutputEvent.TrackFailed` for EVERY session with audio on or queued
  for that track (a short one-shot can sit on it whole, End applied) → each
  fails. A track idle 30 s is released; a paused or idle writer sleeps on its
  inbox. The Narrator rewrites a flushed track's other sessions under a new
  epoch, so a report sent before the Flush applied is ignored. The harness's
  `VirtualAudioOutput` can model the device's start threshold
  (`startThresholdMs` + a 250 ms `bufferMs`) and asynchronous pause
  (`pauseLatencyMs`); its 30 ms default buffer hides both.
  `service/ServiceUi.kt` is the pure state → notification/media-session table.
  `service/SpeakShim.kt` holds the `ACTION_SPEAK` shim and `PlaybackHost`
  (`ServicePlaybackHost` sends `ACTION_HOST` so the service is foreground
  before the reader plays; the Narrator fails a session whose host never
  comes up within 5 s with `FailureKind.HOST_REFUSED`). **Android refuses
  `startForegroundService` from the background** (targetSdk 36): a link shared
  then left before it loads would autoplay into that wall. So
  `service/ArticleLoadHold.kt` starts the host from `ShareIntentActivity`
  (still in front) and the service shows "Loading article…" until the reader's
  load is over (`ReaderViewModel` ends the hold after play / failure / rebind /
  back-out; 90 s timeout); `ServicePlaybackHost.start()` counts an
  already-foreground host as success. A refused start from the background shows
  `reader_error_background_start` ("Couldn't start reading in the background.
  Tap Play."), not "Synthesis failed". **Every notification the service
  posts (playback and "Loading article…") has a delete intent of
  `ACTION_STOP`** (#94): Android 14+ lets the user swipe away a foreground
  service's notification despite `setOngoing`. A stop while a share is
  loading cancels the load (`ArticleLoadHold.cancel`), and the reader then
  opens that article without autoplaying it. **Swiping away the shade's media
  player is not a dismissal** (Android 13+): SystemUI only marks the player
  timed out (logcat `MediaDataFilter: Media carousel swiped away`) and sends
  the app nothing, playing or paused; the notification stays posted, the read
  carries on, and the player returns on the next pause→play (verified on the
  Pixel 6a, Android 14, 2026-10-20). After a permanent focus loss the service leaves the
  foreground (`STOP_FOREGROUND_DETACH`) with a swipe-away-able notification
  whose delete intent stops the read; it reports a lost host to the Narrator
  only when destroyed while still foreground. Destroyed while detached (the
  system stops background services), it leaves that notification up, re-posted
  without the released media session, timing out with the Narrator's 30 min
  paused timeout.
- Tests: `test/.../playback/` — `NarratorHarness` (virtual clock, fake
  ports, invariants), `FakeEngine` (lock, non-abortable mode, over-cap
  re-split, internal buffer), `VirtualAudioOutput` (the device's own
  `TrackWriter` over a virtual AudioTrack that plays whole mixer periods,
  ignores a flush while playing and can be parked; side-band frame tags, so
  stale audio is caught frame-exact), and the §5.2 scenarios in
  `Narrator{Scenarios,Budget,Sessions,Output,ResumePoint}Test` (Output = C2:
  no gap at a paragraph, one track per session, stale epochs, flush
  mid-write, rate change, interrupt, parked track). The writer against a REAL
  AudioTrack: `androidTest/.../AudioTrackOutputInstrumentedTest` — **emulator
  only**, run with `am instrument`, never `connectedAndroidTest` (recipe in
  its KDoc). The reader's stories
  (`ReaderPlaybackControllerTest`, `ReaderViewModelTest`), the shim
  (`SpeakShimTest`) and the shell's duties (`NarratorShellTest`) run against
  the same harness.

### Cloud API engine (hosted voices)
- `engine/api/CloudApiEngine.kt` — OpenAI-compatible `/audio/speech`
  synthesis with true streaming (WAV header parse + chunked PCM emit).
  Text over `maxInputChars` (1000) is sent as several requests:
  sentence-packed chunks, `splitToFit` for a single oversize sentence.
  One engine for all providers; the voice id carries provider + model:
  `cloud-api-v1:<provider>:<model>:<voice>`. A cancel can't interrupt
  `HttpURLConnection`'s blocking I/O, so `CloudSpeechHttp.post` hands an
  abort action (`disconnect`) to `abortOnCancel`, whose watcher runs it on
  cancel: a system-TTS stop ends the request at once instead of after the
  60 s read timeout (#120). The resulting IOException surfaces as a
  cancellation.
- `data/cloud/CloudProviders.kt` — provider descriptors as data
  (parse of `cloud-providers.json` + of live `/models?type=tts`).
- `data/cloud/CloudProviderStore.kt` — merges bundled asset, remotely
  fetched descriptor overrides (engines repo), and per-provider live
  voice discovery; owns the engine's `voice_meta` rows via
  `VoiceMetaDao.replaceEngine` (no static catalog / CATALOG_VERSION
  involvement). Caches under `filesDir/cloud/`. The remote copy may add
  providers and change models, but may only move a **built-in**
  provider's `baseUrl` (where saved API keys go) within its own site —
  `CloudProviders.pinBuiltInSites`; an off-site move keeps the bundled
  URL and sets `CloudProvider.movedOffSite`, which the Cloud screen shows
  as "update the app" for keyed providers. A provider only in the remote
  list is held the same way once the user saves a key for it:
  `setCloudApiKey` records the `baseUrl` the key was saved for
  (`SettingsRepository.cloudApiKeyBaseUrls`) and `CloudProviders.pinKeyedSites`
  refuses an off-site move from it on every load. Keys saved before that
  (≤ 1.1.0) get their provider's current URL on first load (trust on first
  use, `CloudProviderStore.pinKeyed`). The site rule is a PSL-free
  approximation (limits documented on `registrableDomain`). Any change to
  the engines repo's `cloud-providers.json` needs Max's manual review;
  agents never merge it.
- "Installed" = any provider key in `SettingsRepository.cloudApiKeys`,
  which reads `data/cloud/CloudApiKeys.kt`'s `EncryptedCloudApiKeys` (#128):
  `files/secrets/cloud-api-keys.bin`, AES-GCM under an Android Keystore key,
  excluded from device transfer by `res/xml/data_extraction_rules.xml`. The
  first read moves the old plaintext DataStore prefs (`cloud_api_key_<provider>`,
  legacy `cloud_api_key` as Venice) into it and deletes them. Only a file
  that can never be read (AEADBadTagException, damaged layout or contents)
  is deleted; any other Keystore failure (BACKEND_BUSY and the like) keeps
  it and caches nothing: `keys` emits empty after a few failed reads and
  keeps retrying, `set` throws `KeysUnavailable` (CloudApiViewModel shows
  it on the card). A
  `SettingsRepository` built by hand in a test gets `InMemoryCloudApiKeys`. Configure UI: Engines tab → Cloud voices card →
  `ui/screen/CloudApiScreen.kt`.
- Key dialog (`ProviderKeyDialog`): a password field (#117). The typed
  draft lives in `CloudApiViewModel.keyDraft` (#156) so it survives a
  rotation, and never in `rememberSaveable`/`SavedStateHandle`: a secret
  must not enter the saved-instance-state Bundle. Closing the dialog
  clears it. "Show key" may stay saveable.

### Install / download
- `install/EngineCatalog.kt` — descriptors for installable engines
  (URL, sha256, archiveRoot, label, isRecommended). Single tarball
  per engine (`.tar.bz2`).
- `install/EngineInstaller.kt` — HTTP download, sha256 verify,
  tar.bz2 extract via Apache `commons-compress`, atomic rename. Per-
  engine `StateFlow<InstallState>` (Idle / Downloading / Extracting /
  Installed / Failed).
  - Refuses up front (`InstallFailure.NO_SPACE`) when free space can't
    hold the remaining download + unpacked size + margin; HTTP 404/410
    maps to `InstallFailure.NOT_AVAILABLE`. `InstallState.Failed.failure`
    carries the kind; `ui/screen/EnginesScreen.installFailureText(state)`
    is the one localized rendering (engine cards, pack rows, onboarding).
  - An install is current when its `.install_meta.json` records the
    catalog's sha (or one of `sameContentAs`), or when its `SHA256SUMS`
    hashes to the archive's `contentFingerprint` (Kitten copied from the
    APK by 1.3.x, #112). No engine ships in the APK any more.
  - A failed download keeps its partial archive for resume
    (`Failed.partialDownloadBytes`); "Remove download" →
    `discardDownload` / `discardPackDownload` deletes it. Stale `*.tmp`
    scratch dirs/archives are swept when the installer is constructed.
  - **A probe never replaces Failed** (#144, Max 2026-11-04: an error stays
    until the user dismisses it). `verify` / `verifyPack` still return the
    disk's answer (after a failed update the old files speak, and
    `usableOnDisk` needs that), but `publishProbe` doesn't publish it over a
    Failed. Failed clears on Retry (a new install), Remove download, an
    uninstall, a Cancel, a pack install or removal re-probing its engine
    (`probePackEngine`, `overFailed = true`), or Dismiss. Dismiss is shown on
    a failed card or pack row with no partial download, and runs the same
    `discardDownload` / `discardPackDownload` as Remove download.
    `EnginesViewModel.refresh` and `EngineDetailViewModel.refreshPacks` also
    keep a Failed they show instead of writing the probe over it, and their
    remove actions write the installer's state back (a failed uninstall's
    error lives only in the screen's map). Onboarding keeps its own Failed
    until Retry; its install collector skips the flow's current value
    (`drop(1)`), which would replay the old Failed under a fresh Retry, and only an engine's latest install run writes its row (`installRuns`, #150): the installer publishes Failed before `install` returns, so a Retry can start while the failed run is still finishing. `EnginesViewModel.install` (`installRuns`) and `EngineDetailViewModel.installPack` (`packInstallRuns`) drop a stale run's result the same way. An app restart clears it: flows start from the disk, and the
    startup sweep deletes partial downloads.
  - **Cancel (#131):** `cancelInstall(engine)` / `cancelPackInstall(id)`
    bump a per-target cancel generation. Each install takes an
    `InstallTicket` when called (before waiting on the install mutex), so a
    Cancel stops the running install and any queued behind it, never a later
    one. The pipeline checks the ticket per read (download and unpack) and
    once more before the final swap; past that a cancel is too late. Cancel
    also runs the live download's `RangeResult.abort` (`conn.disconnect()` in
    `UrlHttpFetcher`) so a stalled read can't hang. That runs on IO because it
    can touch the network. Never close the stream from the cancelling thread
    instead: okio throws "Unbalanced enter/exit" when its source is closed
    mid-read (seen on Android 16). Cleanup (partial archive,
    scratch dir, disk probe into the state flow) happens inside
    `runArchiveInstall` under the mutex, and the install returns
    `InstallCancelledException`: callers show the installer's state, not a
    Failed. The fetcher hands its abort over before connecting
    (`openRange(…, onConnection)`), so a cancel also stops an open that hangs
    on a dead network; before that it waited out the open's timeouts (~40 s
    on an emulator).
  - **Locks and races (#119).** One `Mutex` per target (engine, `pack:<id>`).
    Installing a pack-based engine (VITS) holds the engine's lock, then its
    default pack's (`installPackBasedEngine`), and mirrors the pack's
    progress into the engine's state flow: the card and onboarding watch the
    engine. Locks are always taken engine first. `uninstall` cancels any
    install of the engine and its packs, then takes all their locks and
    resets the pack states; `uninstallPack` cancels that pack's install the
    same way (#141). A pack's uninstall, and its successful install, re-probe
    the pack's engine (`probePackEngine` → `publishProbe`), so the engine's
    card leaves Installed with its last pack and comes back with a new one
    (#142). The Engines screen's pack count mirrors every pack's state flow
    (as the engine page does), so it follows an engine uninstall.
    `uninstallPack` and a pack's update release only that pack
    (`NativeEngineHandle.releasePack` → `TtsEngine.releasePack`, which
    `VitsDirectEngine` overrides), so a read in another pack keeps going. A
    pack-based engine's card settles even when the screen that started its
    install closes mid-way.
    The voice lists use `usableOnDisk` / `packUsableOnDisk`: `verify`, but
    mid-install a disk probe, so an engine's voices stay pickable while its
    update downloads. `EngineFilesChanged` runs `NonCancellable` (a caller
    that went away still clears the measured RTF).
  - **Layout check before the swap (#141):** the install stamps its
    `.install_meta.json` into the scratch dir and runs the layout check
    there, so a malformed bundle (sha256 right, a file missing) fails
    before the old install is touched.
  - **Crash-safe swap (#119):** `swapIn` renames the old install to
    `<name>.old`, the scratch dir to `<name>`, then deletes `.old`; if the
    second rename fails the old one moves back. The startup sweep moves a
    `.old` back when `<name>` is missing (a crash between the two renames),
    else deletes it. A `.old` that won't fully delete is renamed to a `.tmp`
    name (`discardMovedAside`), which the sweep deletes and never restores;
    uninstalls clear it before deleting `<name>`, or the next start would put
    it back.
    `renameDir` is the test seam (`EngineInstallerRaceTest` copies `files/`
    between the steps to simulate a crash).

### Engine speed + recommendation (issues #18, #19)
- **Predictions are OFF (#145, Max 2026-11-04)** until #146's 6a test proves
  a guess accurate enough to act on. The one switch is
  `perf/SpeedGuess.kt` (`SpeedGuess.ENABLED = false`); everything below
  describes the model, which stays for #146's devbench and comes back by
  flipping it. While off: setup and the Engines screen recommend by language
  alone (no "May be slow", no speed-picked Recommended: English takes the
  catalog's static pick, Kitten), and setup runs no phone check
  (`LanguageRecommender.recommend(guesses)`, `OnboardingViewModel`); the
  speed-up warning (alias editor, reader) shows only from a measured RTF, and
  not from the static 1.35 rule either (`SpeedPerfWarning.shouldWarn`).
  Chunk mode is playback, not a warning, so it still reads the prediction
  (`RenderPace.estimate`, ungated): without it an unused engine on a slow
  phone would stream, and stutter inside sentences, up to 1.35×, and system
  TTS never records a measured RTF, so it would stay there. An unused engine
  may therefore play whole pieces unwarned. Each use takes the switch as a defaulted `guesses`
  parameter, so the tests still cover the guessing path; the release gate's
  speed stage reads the switch from the Kotlin too. The Alias, reader and
  Engines screens still run the probe (it measures Kitten once, when
  installed); nothing reads the result while the switch is off.
- `perf/DeviceCapability.kt` — the probe: Kitten, once downloaded, renders
  one fixed sentence in the app (onboarding, reader and alias screens ask),
  stored once per install (`SettingsRepository.kittenRtfMeasurement`;
  one older than `MEASURED_SINCE_MILLIS` is measured again), plus a Tier-1
  CPU score from sysfs for when it can't run (null, "no signal", when no
  policy reports a real `cpuinfo_max_freq`: under 100 MHz counts as none,
  since the x86_64 emulator's `dummy` driver reports 2 kHz, #77). **Setup on a fresh install
  has Tier 1 only** (the APK carries no Kitten since #112); an uninstalled
  Kitten doesn't latch the benchmark as failed, so a later screen measures
  it once downloaded.
- `perf/EngineRecommender.kt` — every engine's cost is a fixed multiple of
  that probe RTF (`REFERENCE_COST`), measured once on the reference phone
  (Pixel 6a, 2026-10-09, `~/coding/scratch/engine-speed-18/`, lab
  `tts-training-research/engine-speed-lab.html`); borrowed from Marmalade
  STT's `SpeedBudget`. `recommend(probe, offered)`: the first of
  `candidates` (Pocket where the build offers it, else Kokoro; then Kitten)
  predicted at RTF ≤ 0.6 (= `SpeedPerfWarning`'s line, so a recommended
  engine never warns or plays whole pieces at 1.0×; 0.8 before #54) takes the one
  Recommended pill; others are FINE up to 0.9, then MAY_BE_SLOW; Kitten is
  never warned. Flavor-aware only through `EngineCatalog.visibleTo`; since
  Pocket reached Play (#29) both builds offer the same engines, so a phone
  gets the same pill on either (the Pixel 6a: Pocket, predicted 0.35).
  Pocket's cost (2.39) is the v27 bundle's render, from #38's ABBA against
  v21 scaled by that session's v21 re-measure (see the KDoc).
  `predictedRtf` feeds the speed-up warning before measured RTFs accrue
  (only while `SpeedGuess` is on).
- `lang/UserLanguages.kt` + `lang/UserLanguageRepository.kt` (#155) — the
  user languages, the rule shared with marmalade-stt-android (agent-wiki
  `projects/marmalade-user-languages.md`; its test table T1–T13 is
  `lang/SharedLanguageRuleTest`). Signals in order: the per-app language and
  the system list (`LocaleManager` on 13+, else `Resources.getSystem()`), the
  enabled keyboards' subtypes with mode "keyboard" (needs the manifest's
  `android.view.InputMethod` `<queries>` entry; the #127 allowlist covers
  permissions and components, not queries, so it has no line for it), then
  the user's additions; minus unticked codes (`SettingsRepository.
  userLanguageChoices`, keys `user_languages_added` / `_unticked`). Matching
  goes through `UserLanguages.code` (legacy iw/in/ji, Cantonese `yue` apart
  from Mandarin `zh`), never `Locale.language`, which on Android still says
  `iw`. `PHONE_LANGUAGES_CAN_BE_UNTICKED` is Max's Q3, one switch.
  **Signals are messy (#159):** every signal passes `UserLanguages.isLanguage`
  (drops `und`/`zxx`/`mul`/`mis`, AOSP's no-language `zz`, the pseudo-locales
  `en-XA`/`ar-XB`, and anything with no display name, e.g. `Locale` reading a
  script-only `Latn` as a language), so a row never shows a bare code.
  Keyboard subtypes go through `UserLanguages.keyboardLocale`. What Gboard
  reports (emulator matrix, 2026-11-08): its built-in subtypes fill in only the
  old `locale` string (`en_US`, `iw_IL` with legacy `iw`, `sr`) with an empty
  `languageTag`; the ones it adds itself carry a tag (`en-US`); one keyboard
  subtype has no locale at all and `overridesImplicitlyEnabledSubtype`, so a
  Gboard that hasn't enabled anything explicitly reports no language. The
  API 34 image's preloaded Gboard (12.4) never publishes its languages, even
  one added in its own settings, and the API 28–33 images' Gboard reported
  none either: like FUTO, the user ticks them. The newer
  Gboard on the API 35/36 images enables a keyboard per system language,
  pseudo-locales included (an `ar-XB` phone gets a real Arabic keyboard,
  which then counts as a keyboard language). `sr__#Latn` and underscores in a
  tag are read too.
  On 13+ a missing or throwing `LocaleManager` falls back to
  `Resources.getSystem()`'s list (`UserLanguageRepositoryTest`). No Samsung
  device or image was available to check Samsung Keyboard. Signals are
  read fresh on each use, not observed: the Engines tab re-reads on
  `refresh()`. Only setup and the Engines tab read this; the TTS service's
  routing never does (`MarmaladeTtsServiceTest`'s German-request-on-an-
  English-phone case pins that). The screen is `ui/screen/LanguagesScreen.kt`
  (`Routes.Languages` from the Engines tab; setup hosts it itself over the
  wizard), opened by `ui/components/LanguagesLine.kt`. It is design C2 of the
  combined lab (Max, 2026-11-07): a round `SearchBarDefaults.InputField`
  pinned over ONE list, the user's rows then the other offered languages
  (`LanguagesViewModel.order`/`items`, tested in `LanguagesListTest`). The
  order is frozen in a `rememberSaveable` when the screen opens, so a row the
  user ticks never jumps; it rejoins the user's rows on the next visit. One
  tick box does everything (`UserLanguages.tick`: add, tick, untick, or remove
  an only-added language), so there is no picker page and no ✕. The last
  ticked row can't be unticked (`UserLanguage.onlyTicked` →
  `canUntick` false, which disables its box and makes `tick` ignore it),
  matching STT's screen. The rows carry no "Main language" label and the
  `PHONE` source shows as "System language" (Max, 2026-11-08); the first
  ticked language still leads `firstVoice` (`ui/onboarding/FirstVoice.kt`)
  and the engine order. No divider
  under the search field: the list fades under it (`topFade`, a `DstIn`
  gradient once the list has scrolled).
- `perf/LanguageRecommender.kt` (#99, Max on GitHub #30) — language first,
  then speed: one `LanguagePick` per distinct user language (above) that an
  offered engine speaks. English keeps `EngineRecommender`'s pick. Any
  other language takes only engines that speak it natively (never the
  accented `partialLanguageCodes` tier, Max 2026-09-20), best first: a
  one-language Kokoro (Kokoro German), the multilingual Kokoro, its own
  Pocket, the rest, with Pocket moved first where
  `PocketLanguages.PREFERRED_ENGINE` says so. That table is #99 decision 1,
  open until an intelligibility measurement: Kokoro for de/fr/es/pt/it
  today, a one-line flip per language, also read by
  `TtsLocales.defaultVoiceFor` for routing. Then the first predicted ≤ 0.6,
  else the fastest (then it
  also wears "May be slow"); with no probe signal, the best. A language
  nothing speaks gets no pick and is named in `unspoken`; only when that is
  every language does each get the English pick, flagged (`native = false`,
  `fallback`), and the UI says so (`UnspokenLanguagesNote`, two wordings).
  `listed` is the shared rule's list: offered engines that natively speak a
  user language, or the English-capable ones in the fallback.
  `LocaleRecommendation.split` (setup and the Engines screen alike): the
  picks, then the user's own engines (installed or mid-install, and on the
  Engines tab the primary alias's engine), then the rest of `listed`; every
  other engine (other languages, and on the Engines tab in developer mode
  the developer engines) is the second list, behind "Show N more engines"
  (`ui/components/EnginePills.kt`) for everyone: Max, 2026-11-07, reversing
  "not even behind Show more" ("people won't like it if they can't reach
  another engine"). The button hides only when that list is empty. A
  language change in setup unticks what moved behind Show more unless the
  user ticked it. The pill names the languages only when
  the picks serve more than one ("RECOMMENDED FOR GERMAN"). Setup ticks
  every pick; the voice step (`firstVoiceGroups`) orders voices by the
  language list and leads with the first language's engine.
- `perf/SpeedPerfWarning.kt` — the speed-up warning, and chunk mode's
  decision (#54, `behind`): measured RTF × effective speed > 0.6, else the
  probe prediction, else the static 1.35 (0.8 before #54, where streaming
  already stuttered). The measured RTF is an EMA per engine
  (`SettingsRepository.engineRtf`, fed by `SegmentRenderer` via
  `SynthStatsPort.recordRtf`, warm segments only); it restarts when the
  phonemizer language changes (`engine_rtf_language_<engine>`; no detected
  language counts as the voice's own, `UtteranceLanguage.renderLanguage`, so
  headings don't restart it), so a blend of two languages can't flip the
  warning between reads. The alias editor's warning reads the alias speed
  alone, as the Speak screen and shared text play it (the reader sheet has
  its own, on its chip); on system TTS the speed is alias × the calling
  app's rate (TalkBack sends its own; only apps that set none get
  `tts_default_rate`), which the editor can't know, so it doesn't guess.
  The engine decides chunk mode from the request's real rate there, so
  playback still never stutters inside a sentence; only the warning can be
  missing. It is dropped
  when stale (#40): every value when the app's versionCode differs from
  the one stamped with them (`measured_rtf_version_code`; read as absent,
  wiped by the next `recordEngineRtf`), and one engine's when an install
  puts new files under it (bundle or voice pack:
  `EngineInstaller`'s `EngineFilesChanged` → `clearEngineRtf`, bound in
  `AppModule`). The warning then runs on the prediction until re-measured.
  **The costs model the `top-app` cores (#52):** the in-app reader holds a
  TTS session to its own engine while it plays (`TopAppHold`, Known
  quirks), so it renders where system TTS does. #52 re-based every cost by
  its bench ratio with/without that session (Kitten 0.62, Jenny 0.37,
  Pocket 1.70, Kokoro 2.25, Kokoro German 2.06; table in the KDoc): on the
  6a Kokoro predicts 0.46 (system TTS measured 0.40–0.43 in #50), so it is
  "Fine" in onboarding and warns from about 1.75×. Before #52 they
  modelled the screen-off `foreground` cpuset (Kokoro 4.69, predicting
  0.97, warning from 1.0×). Android 11 and older keep the slow placement
  (no TTS manager service, so no hold) and keep those pre-#52 costs:
  `FOREGROUND_COST`, picked by `DeviceProbe.readerOnFastCores` (=
  `TopAppHold.supported`, the hold's own SDK gate).
- Re-bench before changing a cost or a `SpeedTier`: costs are bench
  service RTF ÷ in-app probe RTF, and the bench must run on the reader's
  cores: `EngineBenchService --ez topApp true` holds the reader's TTS
  session for the run. **Where an engine runs decides its speed on the 6a
  (#50):** the bench service without that session (and, before #52, the
  in-app reader with the screen off) sits in the `foreground` cpuset (CPUs
  0–5: no X1); system TTS is bound by system_server with
  `BIND_SCHEDULE_LIKE_TOP_APP` and gets `top-app` (CPUs 0–7) for every
  client, TalkBack included; so does the app in front. Same text, same
  build: Kokoro v26 RTF 0.97–1.16 vs 0.40–0.43, Jenny 0.16 vs 0.08, Kitten
  0.24 vs 0.12–0.18, Kokoro German 0.84 vs 0.43. Fewer threads don't help
  in `foreground` (#25). Check a process's cpuset with
  `adb shell cat /proc/<pid>/cpuset`. Debug
  `devbench/DevStateService` replays onboarding and forces a probe value
  (`--ez onboarded false --ef kittenRtf <x>`, <= 0 clears it).
  **Checking the judgement itself (#146):** `DevStateService --ei
  kittenProbeRuns <n> [--ez topApp true]` runs the shipped probe
  (`measureKittenRtf`) n times from a released Kitten (run 0 cold, the rest
  warm) and logs what `EngineRecommender` predicts from Tier 1 and from the
  runs (`DevState: predict …`); `EngineBenchService --ez cold true` renders
  the first sentence straight after the load, as the first Speak after a
  fresh start does. Findings (6a, 2026-11-04): the probe reads 0.18–0.20
  with Kitten unloaded and 0.13–0.15 loaded (0.39–0.49 vs ~0.27 without the
  X1 cores), and it is stored once, so a probe taken while Kitten happens to
  be loaded leaves every prediction ~35% optimistic. On the reference phone
  every cost ratio still holds (Tier 1 +6…+24%, fresh probe −15…0%), but
  without the X1 cores Pocket slows far less than Kitten (0.32 → 0.45 vs
  0.13 → 0.26), so Tier 1 guesses it at 0.90 and the probe at 0.75: the
  fixed ratios don't carry across hardware. The engine's own second short
  sentence after a load predicted every engine near a line within −8…+17%.
  Driver, results and lab: `~/coding/scratch/mtts-speed-146/`.
- `install/EngineCatalog.kt` `SpeedTier` — the card's 4-segment meter,
  from the same bench: Kitten/Jenny 4, Pocket 3 (v27 0.49 RTF, still FAST), Kokoro/Kokoro German 2
  (MODERATE), HEAVY only the Pocket clean-reference build.
- `install/QualityGrade.kt` — the card's Quality meter (`EngineDescriptor.quality`)
  and the voice-pack meter share this ranked scale (#78): Pocket and Kokoro 4,
  Kitten 3, VITS 2; the Pocket languages 3 for now (#68, provisional). Max's listening grades, pinned by EngineCatalogTest and
  QualityGradeTest; agents never change them.

### Preprocessing
- `preprocessing/Preprocessor.kt` — applies the rule set
- `preprocessing/PreprocessingRules.kt` — 27 rules, most ported from the CLI
  (numbers, abbreviations, symbols, etc.); `ALL`'s order is the order they
  run. **`code` runs first** (#143, the CLI's #52): it silently removes
  fenced blocks and inline spans that look like a command, path or URL
  (`looksLikeCode`; command words in `SHELL_COMMANDS`, plus
  `SHELL_COMMANDS_ENGLISH`, words like "make"/"find" that need a path or
  filename argument too), then `tidyCodeGaps` closes each gap (a marker char
  first, so it can fix "Run this: `ls`." → "Run this." and drop empty
  brackets and code-only list items). It runs by default on books and web
  pages, so **prose safety beats catching every block**: a ~~~ fence needs a
  language glued on (`~~~python`) and a closer, because bare "~~~" lines are
  scene breaks and a pair would swallow the scene; an unclosed bare ``` goes
  alone (a stray closer when text arrives split); only an unclosed fence with
  an info string runs to the end. Old-style `quotes' and plain `words` stay
  for `markdown`. Its space runs are possessive and its repeats bounded
  (quadratic scans and stack overflow on 20K-space or 1000-item inputs, found
  in review); each closer pattern is listed once per text and binary-searched
  (`FenceClosers`, #147: many unclosed openers were quadratic). Punctuation
  after a gap counts as the code's only before space, the end, more
  punctuation or a closing bracket or quote (`PUNCT_END`, #147: the "!" of
  "![img](a.png)" went with the code), and text with no code comes back
  untouched, lone CRs included. It's in every default profile and in
  `STRUCTURAL`. **The CLI's port must match**: `CodeRuleParityTest` runs the
  CLI's fixture table (`src/test/resources/preprocessing/code-rule.json`, a
  copy of the CLI's `ts/test/fixtures/code-rule.json`); a change to the rule
  goes in both apps and both copies. The html rule strips only tag-shaped text
  (`<!--…-->|<[/!?]?[A-Za-z][^<>]*>`), and the currency rule reads a
  one-digit fraction as tenths and keeps a following scale word ("$1.5
  billion" → "1.5 billion dollars") (#121); the CLI's
  `ts/src/preprocessing.ts` matches since its #46. The time rule writes an
  undotted am/pm in capitals and reads an hour with only a suffix ("7:05 am"
  → "seven oh five AM", "7pm" → "seven PM"; "a.m." stays as written): espeak
  and English Pocket read a lowercase "am" as the word (#188; the CLI's
  `_time` needs the same change). The `year` rule (#191; English Pocket's
  set, and Kitten's and VITS's since #192; not in the CLI, not in Kokoro's
  set) runs just
  before `number_sign`/`number`: Pocket reads a digit year the way people say
  it ("1600" → "sixteen hundred", "1066" → "ten sixty-six"; Whisper on
  renders), but `number` spells everything outside 1900-2099 as a count, so
  "in 1850" became "one thousand eight hundred fifty". espeak reads a digit
  year as a count either way ("1850" → "one thousand eight hundred fifty",
  "1999" → "nineteen hundred ninety-nine") and the rule's words as written
  (tools/espeak-shim-check, #192). It writes a 1000-2099
  out as a year after a year word ("in", "of", "since" …, with a range: "from
  1914 to 1918"), a capitalised month, before or after an era, as a decade
  ("1850s") or alone on its line; a lowercase word after it that isn't a small
  word ("of 1234 people") leaves it to `number` unless it's a round hundred.
  1900-2099 with no year context still reach the engine as digits, which
  Pocket reads as a year. An amount of money isn't one (#192): `number`
  spells a 1900-2099 followed by a currency name (a scale word may come
  between: "1999 million dollars") as a count, so "$1999" → "1999 dollars" →
  "one thousand nine hundred ninety-nine dollars" (Pocket said "nineteen
  ninety-nine dollars", heard as "$19.99"); "in 2020 dollars" pays for it.
  Nor is a number with a thousands comma ("1,999 people", "2,000").
  Deliberate differences
  from the CLI: the £ minor plural ("pennies" here, "pennys" there); a "#"
  glued onto a letter is no hashtag, and a note letter before it reads
  "sharp" ("C#7" → "C sharp seven", #125); a standalone "<3" reads
  "heart" (the CLI reads "<three"). Rules that write English words are
  split out so non-English profiles can skip them: `heart` (after `html`,
  which decodes "&lt;3") and `number_sign` ("#5" → "number 5", "C#" → "C
  sharp"; the CLI's hashtag rule does both), next to `hashtag` ("#word" →
  "hashtag word", German too). Both run right before `number`, as in the
  CLI, so "#1" is "number one".
- `preprocessing/EngineProfiles.kt` — default rule sets per engine. Kokoro
  German and Pocket's language engines get no rule that writes English
  ("Ich <3 dich" read "Ich heart dich"); their engines read numbers and
  symbols in their own language. **A new default rule never reaches a
  customised rule set** (Forgejo #130): once someone toggles any rule for an
  engine, the stored CSV is the whole set, so e.g. `heart`/`number_sign` are
  off for them (an English profile customised before the split reads "<3"
  as "<three" again) until they tap "Reset to defaults".
  **Per utterance (#136):** multilingual Kokoro reading anything but English
  (its phonemization language not `en-*`) keeps only `EngineProfiles.STRUCTURAL`
  (the Pocket language set) among the enabled rules
  (`EngineProfiles.forUtterance`, called by `MarmaladeTtsService` and
  `NarratorPreparer`, which now resolves the language before preprocessing),
  so espeak reads "9:30", "3/11/2026", "75%" and "#5" in the utterance's own
  language instead of "nine thirty" / "March eleventh". Kitten too (#138):
  an auto alias phonemizes the detected language on its English voice.
  Chinese phonemizes as `en-us` on Kokoro, so it is told by its text
  (`lang/ChineseNumbers.isChinese`: Han, no kana, at least as many Han
  characters as other-script words), and Kokoro's zh path
  (`encodeTextToTokens`) turns its digits into Chinese numerals
  (`ChineseNumbers.expand`: 九点三十分, 百分之七十五, 二零二六年三月十一日,
  摄氏度) so the Mandarin lexicon reads them; espeak en-us read them in
  English. A VITS pack in another language narrows the same way (#140); a
  VITS voice has no phonemization language, so `forUtterance` takes the
  voice id and reads the pack's `languageCode`. Kokoro German runs no rule
  outside its defaults, which since #121 (CORRECT-8) leave out `percentage`,
  `math` and `ampersand`: espeak-de reads "50%", "&", "×", "=" itself.
  **espeak drops a bare "<" or ">" in every language** (en, es, fr, it, pt,
  de checked), so `SymbolWords` (below) writes words for them before espeak;
  Pocket's language engines still drop them.
- `preprocessing/EmojiProsody.kt` — detects emoji → emotion mapping
- `preprocessing/ProsodyApplier.kt` — applies emotion to engine
  params (speed, energy)
- Per-language text fixups that every engine needs live at the espeak
  choke point, `phonemizer/EspeakPhonemizer.phonemize` (its text step is
  `EspeakPhonemizer.textFor`), not in the rule
  set: `EsTextFixups` (Spanish voices, before espeak: old spelling's
  standalone á/é/ó/ú → a/e/o/u, else espeak says "a acentuada", #26),
  dates and prices for fr/es/it/pt (before espeak, #102:
  `PocketNumbers.datesAndMoney`, Pocket's own spell-out: "3/11/2026" → "tres
  de noviembre de dos mil veintiséis", "R$ 12,50" → "doce reales con
  cincuenta"; espeak read "tres barra once barra…" and "ere dólar…"; clock
  times, percent and plain numbers espeak reads right, so they stay digits),
  `SymbolWords` (es/fr/it/pt/de, before espeak, #140: a comparison between
  numbers or words of up to three letters, "x < 7" → "x menor que 7", with
  "≤"/"≥" and a negative operand's minus; "#1" → "número 1" in es/fr/it/pt;
  a spaced "&" → "y"/"e" in es/it; espeak dropped "<"/">", read "#1" as
  "almohadilla uno"/"cancelletto uno" and "&" as "ampersand"/"and"; tags,
  arrows, hearts and menu paths ("Ajustes > Red > Wi-Fi": a chain reads only
  if every link is a comparison) keep their signs; Kokoro German's `GermanG2P` runs it before
  its normalizer, which would spell the numbers first),
  `DegreeFixups` (en/es/fr/it/pt/de, before espeak: "20 °C" → "20 grados
  Celsius"; espeak spells the scale letter, and drops the minus of "-5°" in
  Spanish, #138) and `EnPhonemeFixups` (English voices, after espeak: IPA
  repairs like "yeah", per acoustic model). Check what espeak makes of a
  string with `tools/espeak-shim-check` on the build machine (its
  `shimcheck-*` binary takes `<espeak-ng-data dir> <voice> [tie]` and reads
  lines from stdin; host espeak voice names, so `fr`, not `fr-fr`).
- Dashes (#43): espeak ends a clause at a spaced en or em dash, and the JNI
  shim re-injects the glyph into the IPA. The shared Kokoro/Kitten vocab
  (`engine/kitten/IpaTokenVocab.kt`) has only the em dash (9), so the en
  dash is aliased to it; VITS packs have neither, so
  `VitsPhonemeIds.splitClauses` turns a spaced dash into a `;` clause (what
  Piper trained on). espeak-de 1.52 phonemizes "aneinander" with a literal
  `1` (its de_list entry). Since #48 `EspeakPhonemizer.stripDigits` drops
  every ASCII digit from raw espeak IPA for all engines (espeak spells
  numbers out, so a digit there is dictionary notation): "aneinander", the
  hyphenated "aneinander-geklebt" and a lone Cyrillic letter on an English
  voice ("л" → `ˈɛl1`) lose theirs. The `GermanOverrides` entry #46 added for
  "aneinander" gave the same IPA and went in #62.
  `stripInWordDots` (#62) drops a `.` written against a phoneme: espeak's
  Hindi retroflex flap (ड़, ढ़) is the phoneme `r.`, which has no IPA symbol,
  so its name passes through (पढ़ें → `pˈʌr.hẽː`; 552 of 3,000 Common Voice
  Hindi sentences, no other app language has any). The shim puts every
  re-injected mark after a space, so no clause end is touched. Measured on
  the emulator (Kokoro v26, 4 Hindi voices × 30 flap sentences + 2 × 8
  paragraphs, Whisper large-v3-turbo; `~/coding/scratch/mtts-62`): with the
  dot Kokoro splits the word ("फार ने", "जमावर आ"); without it the word stays
  whole and WER drops 33.0 → 28.3% (paragraphs 30.4 → 29.0%), but the flap
  leans toward र (Whisper spells the ड़/ढ़ word exactly 26/132 times vs 42).
  Mapping `r.` to `ɽ` instead (vocab 129) was worse on both (31.4%, 8/132):
  Kokoro's Hindi evidently never learned ɽ. The danda chunker (above) took
  the paragraphs from 32.5 to 30.4%.
- Clause punctuation (#46): `espeak_jni.c` re-injects the LAST mark of
  each clause that only spaces/closing quotes follow, so marks espeak
  reads through ("3.5", "10–20") don't replace the terminator. espeak's
  cursor runs one character past each clause (its lookahead, carried
  into the next call), which the shim drops before scanning. A Hindi danda
  (`।` U+0964, `॥` U+0965) has no vocab token, so the shim injects `.` for
  it (#48).
  `tools/espeak-shim-check/run.sh` compiles the real shim on the host
  against `app/build/espeak-hostgen` and prints its IPA over a fixed
  9-language sentence set; diff two runs to see what a shim change does.

### Language of unclear text (#134)
- `lang/LanguageRoute.kt` decides the language of text that names none, for
  all three routes: system TTS (`MarmaladeTtsService.resolveUtteranceLanguage`),
  the Narrator's per-segment step (`UtteranceLanguage.resolve`, from
  `NarratorPreparer`) and the reader/share voice pick (`LanguageVoiceSelector`).
  Max's rule (2026-11-03, CLI #44): unclear text is in the **prior**'s
  language; it switches only when clearly foreign. A port of the CLI's
  `ts/src/lang_route.ts` over the same `langdetect.tab` (byte-identical, so
  the thresholds are the CLI's: 3 foreign-leaning words, 2/3 of the leaning
  words, a total cost gap of 300 over the prior; names, inner-capital
  products and words that aren't sentence-initial capitals carry no
  evidence). `LangDetector.detect` is now only the eval's "before".
- **Prior** (`priorFor`): an explicit alias language; else the voice's own
  language when it isn't English (#44b: an auto Kokoro `ff_siwis`; also Kokoro
  German and the Pocket language engines); else the system locale's
  (`Locale.getDefault()`, read per decision), or on system TTS the request's
  language (`requestOrLocale`).
- **Android's differences from the CLI policy** (agreed with the head,
  2026-11-03): (1) a locale or request language counts when a voice can
  phonemize it (`LangDetector.espeakCodeFor`), not only when the detector
  scores it, so Bulgarian (Kokoro's accented tier) stays bg where the CLI
  reads English; (2) text with no Latin letters (Cyrillic, Greek) gives the
  trigram table no evidence and keeps the prior; (3) on system TTS the
  request's language replaces the locale as the prior, because Android sends
  the default locale for a client that sets none, so it can't tell an
  explicit language from a default one; the CLI's explicit code is a hard
  override instead. The voice's own non-English language still comes first.
- Per utterance on system TTS (the CLI's one-shot form). In the Narrator,
  `NarratorResolver` decides the whole text's language once (the article
  sample, or a one-shot's text) into `ResolvedVoice.textLanguage`, and each
  segment is judged under it, so a heading in an English article stays
  English on a French phone. `LanguageRoute.Utterance` (fragment-to-fragment
  context) is what the eval uses.
- `LangDetector.script` doesn't count "・", "ー" or "ｰ" as kana (#140): Chinese
  writes foreign names with the middle dot ("迈克尔・乔丹"), so it read as
  Japanese; `ChineseNumbers.isChinese` skips the same marks.
- `LangDetector` normalizes by code point (as the CLI and the training script
  do): a math-styled word (𝐍𝐞𝐰) is letters, so an evidence word always has
  trigram costs.
- Eval: `LangRouteEvalTest` scores the CLI's fixture
  (`src/test/resources/langroute`, copied verbatim; raw text, since Android
  detects before preprocessing) and prints before/after tables to the test
  XML's stdout. 112/3380 English misrouted → 0 (held-out 28/805 → 0); foreign
  6+ words 129/129; quoted 48/48; short foreign openers 33 → 18/39 (the
  accepted trade-off). Same numbers as the CLI.

### Persistence
- `data/db/MarmaladeDb.kt` — RoomDatabase, schema v13 (history in its
  kdoc). Every step has a migration except 1→2 (v1 held no user data) and 9→10
  (alias re-key): the armed `fallbackToDestructiveMigration()` resets
  those on purpose.
  The fallback would also hide a broken new migration by wiping aliases,
  so test each one without it: `Migration12To13Test` builds a real v12
  file from `app/schemas/.../12.json` and opens it with the migration
  alone (Robolectric has no instrumentation assets for
  `MigrationTestHelper`). An older step's test (`Migration11To12Test`)
  opens with the chain on to the current version, since Room opens at the
  latest.
- **Catalog versioning**: `MarmaladeTtsApplication.CATALOG_VERSION` (int,
  bumped on every catalog content change) gates a one-shot `upsertAll`
  re-seed on cold start; the last-applied version lives in DataStore via
  `SettingsRepository.catalogVersion`. Pre-v0.1.19 the seed used a
  "rows-absent" gate which left existing installs stranded when a
  catalog *expanded* (the bug that hid 52 of the 53 multi-lang Kokoro
  voices from upgraders). Bump the constant when you change any
  `*VoiceCatalog`. The gate (`needsCatalogSeed`) also reseeds when the
  Kitten default's row is missing under a current stamp: Room's destructive
  fallback wipes the tables but not DataStore, which left every voice list
  empty for good (#110).
- `data/db/VoiceMeta.kt` + DAO — installed voices (engine, voice id,
  display name, gender, language, isInstalled flag)
- `data/db/VoiceAlias.kt` + DAO — user "personas" (name + engine +
  voiceId + speed + effectId + phonemizationLanguage + expressiveness).
  `fallbackAliasId` holds another alias's **id** (not a FK; the editor
  writes ids since v1.1.0). `expressiveness` (v12, #36) is Pocket's
  sampling temperature (`data/Expressiveness.kt`: 0.2–0.7, null = the
  engine default `POCKET_DEFAULT` = 0.3, Kyutai's recommendation, by
  Max's call; 1.1.0 always sampled at 0.7). It rides
  to the engine as `TtsEngine.synthesize/synthesizeStream(…,
  expressiveness)` on every path an alias reaches: the Narrator
  (`ResolvedVoice.expressiveness` → `SegmentRenderer`), the Speak screen
  (`SpeechPlayer.speak` → `EXTRA_EXPRESSIVENESS` →
  `OneShotVoice.Explicit`) and system TTS (`SynthParams`). Pocket and its
  dev twin turn it into the flow head's noise std (`pocketNoiseStd`) and
  log `request temperature=…` per request; every other engine ignores it.
  `sentencePauseMs` (v13, #96, `NOT NULL DEFAULT 0`) is the pause between
  sentences ([Pause between sentences](#pause-between-sentences-96) below);
  it rides the same paths as `expressiveness` (`ResolvedVoice` /
  `OneShotVoice.Explicit.sentencePauseMs`, `EXTRA_SENTENCE_PAUSE_MS`,
  `SynthParams.sentencePauseMs`).
- `data/db/AppAliasMapping.kt` + DAO — per-app routing (packageName
  → aliasId). `aliasId` is deliberately **not a foreign key**: the alias
  upsert is a REPLACE (delete + insert), so a cascade would drop an app's
  routing on every alias edit (`text_rule.scope` has the same trap). So
  `AliasViewModel.delete` and `promoteToPrimary` call
  `releaseAppsRoutedTo`, `AppRoutingViewModel` runs `deleteOrphans()` when
  it starts, and its `mappings` hides rows naming a missing alias. The
  routing sheet never shows an alias id (GitHub #32 showed "Routed to
  <uuid>" and regressed once; `AppRoutingViewModelTest`,
  `AliasViewModelTest.deletingAnAlias_freesItsAppsToBeRoutedElsewhere`,
  `AppAliasMappingDaoTest` guard it).
- `data/SettingsRepository.kt` — DataStore Prefs (theme preset, theme
  mode, primary alias name, keep-engine-loaded, per-engine preprocessing
  enables, the last "What's new" notes seen — see Navigation). `keepEngineLoaded` is **stored but unused** as of v0.1.16
  — UI toggle was removed; the engines don't honour it yet.

### Pause between sentences (#96)
An alias's `sentencePauseMs` ([`data/SentencePause.kt`](app/src/main/java/app/marmalade/tts/data/SentencePause.kt):
Natural 0 / Short 250 / Medium 500 / Long 1000; a paragraph break gets
`paragraphMs` = 1.5×) is silence added on top of the voice's own pause,
only BETWEEN sentences. Never for cloud voices (`SentencePause.appliesTo`;
the editor hides the slider and saves 0). **At Natural every engine takes
its pre-#96 path**: each check is `sentencePauseMs > 0`, pinned by
`PocketSentencePauseTest` (chunk plan identical to the old call),
`KittenSentenceGapTest`, `KokoroSentencePauseTest` and the
`SentenceGapsTest` identity cases.
- **Where it goes: one rule.** `SentenceGaps.isSentenceBreak(before, after)`
  (`engine/SentenceGaps.kt`): after `. ! ? …` (and 。！？ and the danda), unless
  the next text starts lower case or with a digit ("Well… maybe", "“Wait!” she
  said", "approx. 5") or the period ends an abbreviation, an initial or
  letters joined by periods ("Fig.", "Dr.", "J.", "U.S."). Clause marks and
  word cuts never take one. A blank line takes the paragraph pause (1.5×),
  inside the same engine request. No `TextChunker` split cuts at such an
  abbreviation's period either (`SentenceGaps.isAbbreviation`): Kokoro's
  `planByTokens` (#98), `chunk` for Pocket, VITS and cloud, and Kitten's
  `clauseChunks` (#124). A line break after it still splits. "I" and a
  lower-case letter not before a digit ("did I.", "Così è.") are words, not
  initials (#124 review); "plan B." still reads as an initial. A German day
  before its month ("am 14. März", "3. Okt.") is no sentence end, nor a
  yearless "28.02." before lower case or a digit (#138: Kokoro German cut "am
  14." off as a piece of its own); `isAbbreviation` takes the text after the
  period for this (`AFTER_WINDOW`, 12 characters, also the `Follower`'s
  lookahead). Only that part of the rule, so text without an abbreviation or
  a day number chunks exactly as before. With
  the default text rules the `abbreviation` rule has already rewritten "Dr.",
  "Mr.", "St.", "U.S." and the like, so what reaches the chunkers is "Prof.",
  "Fig.", "vol.", initials, and everything when that rule is off.
- **Who adds it.** `TtsEngine.synthesize/synthesizeStream(…, sentencePauseMs)`
  carries it; each engine puts it where its audio has a sentence end:
  - Kitten: on its own gap after a chunk (`kittenGapMs`); it already renders
    a chunk per clause, so nothing else changes. `SentenceGaps.Follower`
    reads each chunk's pause off the request text after it (blank lines
    included), matching chunks on their non-whitespace characters.
  - Pocket, its dev twin and VITS: a silence chunk (not a resume point)
    after each chunk the rule says, never the last. Their plans come from
    `SentenceGaps.byParagraph`: with a pause, each paragraph is chunked on
    its own (Pocket's preprocessing collapses blank lines) and its last chunk
    gets the paragraph pause. Pocket and VITS merge tiny sentences as at
    Natural except across a real sentence end (`TextChunker.chunk(keepApart)`),
    so "Yes. No." gets its pause while "Fig. 3" and clause marks still merge.
    The dev twin (developer mode only) still packs sentences up to its token
    cap (`splitIntoBestSentences`, unchanged), so it pauses only between
    packs and at blank lines, not between the sentences inside a pack.
  - Kokoro keeps its grouping: re-cutting grouped sentences moved their
    pitch by up to 1.3 semitones (#96 lab) and costs a planner call each.
    `engine/kokoro/KokoroSentencePause.kt` splices zeros into the middle of
    each `. ! ? …` pause-token run (ids ≤ 16) that has speech on both sides,
    placed from the planner's `duration` output (600 samples a frame),
    snapped to the quietest cut within 10 ms. The piece's text says which of
    those runs get one (`SentenceGaps.innerBreaks`, matched to the runs in
    order; when the counts differ it splices only if the phonemizer plainly
    dropped the abbreviations' marks, else none). The phonemizer keeps a `.`
    token for "Fig.", "Dr.", "p." and "U.S." (token dump on the 6a), so the
    text, not the tokens, decides. The pause after a piece
    comes from `SentenceGaps.Follower` over the request text. Same on the
    whole path from the unsplit model's second output (`pred_dur`); a model
    without it logs `whole model gave … durations` and pauses only between
    pieces. Logcat `StreamPerf`: `kokoro pause=…ms splices=[…] trailing=…`
    per piece, plus `textBreaks=… (token runs differ)` when unmatched.
- **Paragraphs in the reader** are segments: `SegmentRenderer.render(…,
  pauseAfterMs)` ends every segment but the session's last with a silence
  chunk (`Narrator.paragraphPauseMs`; not a resume point). System TTS sends
  a whole utterance as one request and the engine adds the paragraph pause
  at its blank lines, so no paragraph pays a fresh first-audio wait. On the
  6a at Medium, a two-paragraph request's sentence gap grew by 500 ms and
  its paragraph gap by 750 ms (Kitten exactly, Kokoro within 10 ms; Pocket
  and VITS within ~120 ms, their chunk edges differ from mid-chunk gaps).
- **RTF.** An added pause renders in no time, so it is marked
  (`SynthAudio.addedSilence`, set by `SentenceGaps.silence`, Kitten's gap and
  Kokoro's splices) and `SegmentRenderer` leaves it out of the measured RTF
  (`SynthAudio.renderedMs`). Counted, a Long pause made Pocket look ~25%
  faster on the 6a (per-read RTF 0.31 against 0.42 at Natural; left out,
  0.43 at both, and Kokoro 0.57 at both), and that
  shared RTF drives chunk mode and the speed warning for every alias.
  `NarratorBudgetTest` 26c pins it.
- **Waits don't stack on pauses.** Pause frames are real audio to the
  writer: they play while the engine renders the next sentence, and a stall
  (`stall before … silent=`) only starts once they are heard; chunk mode's
  piece gates count an emitted pause as audio still ahead. So the silence
  heard at a join is the voice's gap plus max(pause, the wait the phone
  needed anyway), never both. The Narrator's start hold must not count the
  pause as rendered speech: its live RTF, its banked-sentence count and its
  estimate of speech still to render all use `Chunk.renderedMs`. Counted, a
  Long pause halved the live RTF and a pause chunk passed for a banked
  sentence, so playback started with one sentence banked instead of two and
  the waits came from the first join on (`NarratorPauseWaitTest`: 850 ms
  heard at every join where 500 was due). On the 6a at 2×, Kokoro's stalls
  per read fell from 2.5–3.3 s at Natural to 0.1–0.4 s at Medium and
  0–0.3 s at Long, streaming or chunk mode.
- Pauses are audio like any other, so the writer's live Tempo scales them
  with speed.
- Device checks (debug only): `EngineBenchService --ei pauseMs <ms>`;
  `DevStateService --es readFile <f> --es alias <name>` reads with an
  alias; `service/NarratorCapture` (debug twin; release returns the track
  unchanged) appends what the Narrator writes to its tracks to
  `files/dev/narrator-capture-<rate>.pcm` while `files/dev/narrator-capture`
  exists — the reader's real output, for measuring gaps silently. When that
  file says `timeline`, the capture is what was heard: padding, and zeros for
  the time the track sat empty, so a stall shows up as silence.

### TTS service surface (external apps)
- `service/MarmaladeTtsService.kt` — `TextToSpeechService` subclass;
  handles `onSynthesizeText`, `onIsLanguageAvailable`, `onLoadLanguage`,
  `onGetLanguage`, `onLoadVoice`
  - **Invariant: `onGetDefaultVoiceNameFor` only names a voice
    `onGetVoices` lists** (#108). The framework looks the name up in the
    list: an unlisted one makes `getDefaultVoice()`/`getVoice()` return null
    and `setLanguage()` return `LANG_NOT_SUPPORTED`, while speaking keeps
    working (reproduced on the 6a). Found chasing Samsung Routines' "Couldn't
    load voices" (GitHub #37); whether it is that report's cause is
    unconfirmed without a Samsung phone. English answers come from `englishDefaultVoiceId` (primary
    alias's voice → Kitten default → an installed English voice, each only
    if listed), and `resolveSynthParams` treats that substitute as an
    auto-fill echo, so the primary still speaks. Reproduce a client's view
    with the smoke probe's `voices` mode (`scripts/release-smoke/README.md`).
  - **Cloud voices are listed last** (`advertisableVoices`, #117): the DAO
    orders by engine id and `cloud-api-v1` sorts first. Locale defaults go
    through `localeDefaultVoice`: an on-device voice of the language beats a
    cloud voice of the exact region (the in-app rule,
    `VoiceForLanguage.installedVoiceFor`); a cloud voice answers only for a
    language no on-device voice speaks. Whether other apps may pick or be
    offered cloud voices at all is #122.
  - **Country matches** (`TtsLocales.availability`): a language/region is
    `LANG_COUNTRY_AVAILABLE` when an installed voice carries that region;
    English with any voice installed is at least `LANG_AVAILABLE`, and en-US
    always a country match (en-GB is one only with a British voice, #116).
    `TtsLocalesTest` walks every released catalog row, so a pack released in
    a language the ISO maps lack (the staged is/uk/sv/kk/nb packs) fails
    there instead of shipping as `LANG_NOT_SUPPORTED`.
  - **No voice installed** (a fresh install: the APK carries none, #112):
    English is `LANG_MISSING_DATA` (`TtsLocales.availability`, matching
    CheckVoiceDataActivity's "eng-USA unavailable"), `onGetVoices` is
    empty, `onGetDefaultVoiceNameFor` is "", and `onSynthesizeText` calls
    `error(ERROR_NOT_INSTALLED_YET)` then `done()`, no `start()` (AOSP dispatches
    the error to the client from `done()`; without it the client hears nothing). With no primary
    alias (setup unfinished) the absolute fallback is an installed voice,
    not Kitten's default.
- `service/CheckVoiceDataActivity.kt` — Android invokes this to
  enumerate installed voices (BCP-47 → ISO-639-3 conversion). Filters
  through `MarmaladeTtsService.advertisableVoices`, the same rule the
  service's voice list uses (VITS per pack + released only)
- `service/GetSampleTextActivity.kt` — returns "Hello, this is
  Marmalade speaking." for the system picker's Play button
- `service/TtsRouter.kt` — `@Singleton` that resolves
  `(callerPackage) → VoiceAlias?` via: per-app mapping → primary
  alias → engine default. Gotcha (#176): `callerPackage` comes from
  `getNameForUid(callerUid)`, which Android 11+ package visibility filters,
  and the manifest's `<queries>` covers LAUNCHER apps only. A per-app row for
  the release-smoke probe (no launcher entry) never fired on the 6a: the
  request got the primary alias. Expect the same for TalkBack, which has no
  launcher entry either. `fallbackVoiceIdFor(alias)` resolves a cloud
  alias's offline fallback by id, then by name (legacy rows stored a name)
- `AndroidManifest.xml` — `TTS_SERVICE` intent-filter declares
  `DEFAULT` category, `CHECK_TTS_DATA` + `GET_SAMPLE_TEXT` + `CONFIGURE_ENGINE`
  filters are also wired. `xml/tts_engine.xml` declares
  `settingsActivity` pointing at `MainActivity`.

### Other entry points
- `service/MarmaladeSynthService.kt` — the Narrator's foreground host,
  with media-session/lock-screen transport (see Pipeline above)
- `ui/intent/ShareIntentActivity.kt` — share-sheet target +
  `PROCESS_TEXT` selection action; dispatches to MarmaladeSynthService,
  or hands a shared link to reader mode
- `ui/intent/ShareRouting.kt` — the pure "reader or speak?" decision the
  share trampoline makes (ACTION_SEND that is essentially just a link —
  `reader/SharedUrlDetector.findLinkShare`: a URL plus at most a short
  one-line title — → reader; everything else, prose containing a link and
  PROCESS_TEXT included → speak). Unit-tested on the JVM.
- `service/SpeakDispatcher.kt` — wraps the foreground-service start
  intent for shared text (share sheet, PROCESS_TEXT, the reader's "read
  text as-is"); marks it `EXTRA_SHARED`, so the Narrator's resolver
  (`NarratorResolver`, `OneShotVoice.LanguageAware`) detects the whole
  text's language once and, if the
  primary alias's voice doesn't speak it, uses the same choice as the
  reader (`LanguageVoiceSelector`: other on-device alias → installed on-device voice
  → primary), logged as `D/ShareVoice`. Explicit-voice callers (Speak
  screen, previews) and the reader are untouched; system TTS
  (`MarmaladeTtsService`) keeps its own per-utterance rerouting, only for
  an auto-detect Kitten/Pocket alias and only to an installed voice
  (`resolveUtteranceLanguage` → `VoiceForLanguage.installedVoiceFor`, the
  reader's step: Kokoro (or Kokoro German) and the language's own Pocket
  (#68) in the order `PocketLanguages.PREFERRED_ENGINE` sets, then the
  rest, never cloud; #60).
  `request.voiceName` doesn't block it: Android fills it in from
  `onGetDefaultVoiceNameFor` for any client that calls `setLanguage`
  (emulator-verified), and a deliberate pick never carries "auto"

### Navigation
- `ui/AppRoot.kt` — Scaffold + NavigationBar (5 tabs) + NavHost.
  The selected tab's label is bold, one line, ellipsized: the look of the
  shared library's `MarmaladeNavigationBarLabel` (marmalade-ui 99ca502, used
  by STT), copied locally because TTS doesn't depend on marmalade-ui (#95).
  Tabs: **Speak / Aliases / Effects / Engines / Settings** (Aliases
  promoted to a tab in v0.1.18; Voices left the bottom bar and Engines
  rejoined it in v0.3.0-alpha.12 — Voices is now a detail route
  `voices?engine={e}`, reached from Speak or engine-scoped from
  EngineDetailScreen). Other detail routes: EngineDetail/{name},
  CloudApi, Licenses, EffectEditor, Reader. Bottom bar hides on detail
  routes (`showBottomBar` predicate at the top of AppRoot).
- **Reader mode** (`Routes.ReaderPattern` = `reader?url=…&text=…` →
  `ui/reader/ReaderScreen.kt` + `ReaderViewModel.kt`): share a link →
  fetch + extract (`reader/ArticleFetcher`, `reader/ArticleExtractor`,
  parsed on the `@ReaderParseDispatcher` from
  `reader/ReaderParseDispatcher.kt`, off Main) → article rendered as
  native Compose text blocks. Page furniture that Readability keeps
  (`nav`/`aside`/`footer`/`dialog` landmarks and their ARIA roles,
  infoboxes, navboxes, sidebars, hatnotes, edit links, footnote-marker
  superscripts like `[1]`/`[citation needed]`) is removed by tag, role and
  class name in `ArticleExtractor.removeNoise` *before* Readability runs —
  its cleaned HTML has no class names left (Readability sometimes keeps a
  wrapper around the whole page, menus included). Its output keeps `<a>`
  tags, so `reader/LinkFurniture` then drops link-shaped furniture while
  walking it: `ul`/`ol` with ≥70% of letters in links (unless a paragraph
  ending in a colon introduces it), link-only rows and runs of short
  link-only blocks, and the headings standing over nothing but those.
  `ArticleCleanup` then filters the block list. Entered from ShareIntentActivity (or the
  playback notification), which starts MainActivity with
  `EXTRA_READER_URL` through the non-exported `ReaderEntry` activity-alias
  (`MainActivity.readerIntent`). **A reader URL that reaches MainActivity any
  other way is a link from another app (#128, SEC-6)**: the reader route
  carries `fromAnotherApp` (absent = true), the ViewModel starts in
  `ReaderUiState.Confirm` ("Read this page?" + host) and fetches only after
  the tap. **Every fetch is public-hosts-only (#144)**, the user's own share
  included (an app can send `ShareIntentActivity` ACTION_SEND directly, and
  Android can't tell that from a real share; Max: no setting).
  `ArticleFetcher.fetch` checks every hop's host with `reader/PublicAddress`
  (resolves; loopback, private, link-local, CGNAT/Tailscale, ULA and
  NAT64-wrapped private refused) and fails as `ReaderFailure.NotPublic`; a
  host that doesn't resolve (offline) is a `NetworkError`, not NotPublic. A
  Unicode host is resolved in punycode (`PublicAddress.asciiHost`): java.net.URL
  keeps it as typed, the OkHttp that connects converts it. JVM
  tests stand the loopback server in for a public site with
  `isPublicHost = { true }`. It also refuses a link or `Location`
  whose authority holds user info or a backslash
  (`PublicAddress.hasAmbiguousAuthority`, read from the raw string):
  Android's java.net.URL reads `https://127.0.0.1\@public.example/` as host
  public.example while the OkHttp that connects goes to 127.0.0.1, and the
  JDK's URL rejects it outright, so a parsed URL can't be trusted there. The
  confirm card shows such an authority whole. Every fetch drops tracking query
  parameters on every hop (`reader/TrackingParameters`). Note `am start` of
  MainActivity with extras while its task is up only brings the task forward
  (no `onNewIntent`), so emulator checks of this path start cold. MainActivity takes a request only from a fresh
  launch or `onNewIntent` — not a recreation or a Recents replay (a
  request still pending when onboarding was up survives via saved
  state). AppRoot navigates with `popUpTo(ReaderPattern) { inclusive }`
  and no `launchSingleTop`, so each new link gets a fresh entry and
  ViewModel; the same URL already on top is left alone. The article is
  in-memory only — never persisted. The list follows the spoken block
  (`ReaderAutoScroll`) except after a user drag, and never while
  TalkBack's touch exploration is on (watched live via
  `AccessibilityManager`) — it would steal accessibility focus; then only
  a ToC pick scrolls. The contents (`ui/reader/ReaderToc.kt`, #66) are a
  Material modal drawer from the END edge, wrapping the reader's Scaffold:
  `ModalNavigationDrawer` only opens from the start, so it runs in the mirrored
  `LocalLayoutDirection` and the drawer and page get the real one back. Swipe
  opening is off (`gesturesEnabled = isOpen`); scrim tap, swipe, a pick or Back
  close it. **Voice per article** (`reader/ReaderVoicePicker.kt`
  over the shared `lang/VoiceForLanguage.kt` + `lang/LanguageVoiceSelector.kt`,
  2026-09-28): once per article, before the first block, the reader
  detects the article's language (`LangDetector` over the first ~2000
  chars: en es fr it pt de by char trigrams, ja zh hi by script; German
  joined in #59, the table's provenance is `LICENSES/langdetect.md` and it is
  trained by the CLI repo's `tools/langdetect-train/`, so the two ship the
  same table) and, if the primary alias's voice doesn't speak it
  (`VoiceMeta.languageCode`, language subtag only; a multilingual cloud
  voice — OpenAI-style, stored as `en-US` as a placeholder — counts as
  speaking everything, `CloudApiVoiceCatalog.hasKnownLanguage`), reads it in another
  on-device alias whose voice does (`VoiceChoice.Alias` →
  `TtsRouter.resolveAlias(aliasId=…)` in `NarratorResolver`), else an installed on-device,
  pickable voice of that language (`VoiceChoice.Installed`, dry, 1.0x), else the
  primary as before. **Never a cloud voice or cloud alias** (Max's privacy
  rule): text reaches a provider only through a cloud primary. Unclear text is
  in the primary voice's language when it speaks one non-English language
  (`LanguageRoute.priorFor`, #134), so a German primary keeps reading text
  the detector can't place (#59); on an English primary it is the system
  locale's. A rebind keeps the article's voice; logged as `D/ReaderVoice`.
  **The voice follows the primary alias (#66):** the Narrator resolves an
  article's voice once per session, so before #66 a held article (re-shared,
  reopened from the notification) kept reading in the old primary forever.
  `ReaderPlaybackController` now watches the primary alias row (rename and
  fallback edits ignored) and on a change re-runs the pick and calls
  `NarratorControl.setArticleVoice`, which drops every rendered chunk, re-resolves
  and restarts the listener's block in the new voice (playing keeps playing,
  paused stays paused; logged `D/Narrator: voice change`). An alias the user
  picks in the reader (`pickAlias`, `ReaderPlaybackState.voicePicked`) wins for
  the rest of that article.
  **The alias dial (#67, Max's design; an icon since #81):** voice and speed
  are ONE control, the transport bar's dial (`AliasDial` in ReaderScreen): a
  speaking-person icon (`ic_reader_voice`, Material Symbols, credited in
  NOTICE) with the speed on a `Badge` whenever it isn't 1× (`speedBadgeShown`).
  It is a bare `clickable` (unbounded ripple, 48 dp), not an `IconButton`,
  which clips content to its 40 dp state layer and would cut the badge off.
  TalkBack reads one description, who reads
  (`ReaderViewModel.readingVoice`: the alias, or an installed voice's own name;
  "Reading speed" with neither) then the speed, and the badge is cleared from
  semantics. It opens `ReaderDialSheet`: the alias rows (`PersonaRow`
  from `ui/components/PersonaSheet.kt`, the Speak screen's) then the alias
  editor's speed slider (`ui/components/SpeedSlider.kt`, shared since #71:
  0.5–2.0× in 0.1 steps); it stays open on a pick so the speed it brings
  shows. The slider applies on release (one `setSpeed` per drag), and always
  has a stop at the reading alias's own speed: off the 0.1 grid it drops its
  detents and snaps by hand (`snapSpeed`). A pick goes to
  `ReaderPlaybackController.pickAlias`. The top bar is just "Reader". Both
  flanks take equal weight, so the transport is centred (#67's name-and-speed
  dial had pushed it right of centre).
  **Speed is an override:** an alias switch or primary change brings the new
  alias's speed, unless the user set a speed in the reader. That override
  (`Narrator` `Session.speedOverride`: set when the user's speed differs from
  the voice's own, cleared when they pick the voice's own speed again)
  outlasts every switch, even one to an alias whose speed it happens to equal.
  `ReaderPlaybackController.setSpeed` rounds with `roundedSpeed`, as the
  alias's own speed is, so a slider's float noise can't keep an override.
  The reading speed is
  session-only and an **absolute override** of the reading alias's speed,
  not a factor on it: each new article starts at that alias's own speed
  (`ReaderViewModel.startingSpeed` → `ReaderPlaybackController.open`),
  and it is the Narrator's session speed, applied at playback *instead of*
  the alias's speed (voice, effect and language still come from the
  alias). A mid-article speed change is applied
  live (the writer's Tempo; no restart, no re-render — cloud voices too).
  **The reader is a Narrator client** (`reader/ReaderPlaybackController`,
  step C1): it holds the extracted article for rebinds, forwards commands
  (`playArticle`/`pauseArticle`, `jumpTo`, `next`/`previous`, `setSpeed`,
  `pause(Navigation)` on back) after `PlaybackHost.start()` for any command
  that may start audio, and projects `NarratorState` onto
  `ReaderPlaybackState` (a share reading over the article shows as Playing).
  Forward or a tap onto the prepared next block plays its audio at once; the
  Narrator keeps heard audio for an instant Back.
- `ui/AppRootViewModel.kt` — collects theme preset + mode + onboarded
  flag from `SettingsRepository`; drives `MainActivity` decisions.
- `ui/onboarding/OnboardingScreen.kt` + `OnboardingViewModel.kt` —
  Welcome → EnginePick → Installing → ChooseVoice → BackgroundUnrestricted
  → NotificationPermission → SystemDefault, one path for everyone (#87:
  the old "Use defaults" shortcut skipped the battery step).
  **ChooseVoice** (`ui/onboarding/VoiceStep.kt`, Max's concept A of the
  walkthrough-87 lab) lists the installed, pickable voices grouped by engine,
  each with #86's speaker sample (`VoicePreviewer` in the VM, so it plays
  through `MarmaladeSynthService`); the lead section shows 6, the others 3,
  then "Show N more". One voice is picked on arrival and "Use <voice>"
  (`useVoice`) saves it as the first, primary alias, named after the voice
  (`aliasNameFor`: "Jenny (Dioco)" → "Jenny Dioco"), 1.0×, no effect. The
  order is `ui/onboarding/FirstVoice.kt` (`firstVoiceGroups`, unit-tested):
  the engine with a voice in the phone's language leads, taking the phone
  check's engine first; within an engine, phone language (and its region)
  first, then `sortOrder` (Kitten's best-first: Rosie), then name. Pocket and
  Kokoro have no best-first order yet (Max's ear). The defaults no longer
  come from the catalogs' `DEFAULT_VOICE_ID`s. EnginePick lists the card wearing the Recommended pill
  first (`EngineCardState.showsRecommended`: the probe's fit, else the
  catalog flag, i.e. Kitten until the probe answers), the rest in catalog
  order (#63). **No engine is built in** (#112, Max 2026-11-03): nothing
  is ticked until the check finishes, then its recommendations (one per
  user language), unless the user already toggled a card; Kitten is an
  ordinary download. **Skip is always offered (#145, Max 2026-11-04)**, so an
  offline first launch gets into the app: `skipEngineInstall` probes the disk
  and goes to the voice step when something can speak, else
  `continueWithoutVoice` (also the voice step's Skip when every download
  failed) sets `withoutVoice` and jumps to the battery step; Back there
  returns to where the user skipped from and re-arms the alias gate.
  `finish()` then completes with no alias and no primary, and
  `OnboardingScreen`'s `onComplete(withoutVoice)` makes `AppRoot` open the
  Engines tab once (`openEngines`, a saveable one-shot). Every screen copes
  with no voice: Speak's Speak button shows "Tap to install …" (→ Engines),
  the Aliases editor's voice sheet says to install an engine from the Engines
  tab, the reader names the engine it would read with (no primary alias: the
  Narrator's `DEFAULT_VOICE`, Kitten; "Kitten TTS Nano engine not
  installed"), and system TTS answers ERROR_NOT_INSTALLED_YET (#112b). While speed
  guesses are off (above) there is no phone check: the step shows its cards at
  once. The step shows only working dots ("Checking your phone…") and disables
  Install until `probeDone` (#76): set when the check gives a verdict, no
  verdict (`recommend` returned null) or throws, or after `PROBE_WAIT_MS`
  (20 s from onboarding's start; the real check is a few sysfs reads on a
  fresh install, see its KDoc). Past the cap the list by language alone
  shows and is ticked; a late verdict still re-sorts and relabels it but
  ticks nothing, and the list scrolls back to the top whenever its order changes.
  `finish()` flips the onboarded flag. A failed install
  row keeps the installer's own `Failed` (localized via
  `installFailureText`) and offers Retry + "Remove download"; when every row
  failed the step's title says "Install failed", not "Setup complete"
  (`installingTitleRes`, #148). **System Back (#148)** is one `BackHandler`
  in `OnboardingScreen` calling `vm.back()`, the on-screen Back's path, off
  on Welcome so Back leaves the app there. So `back()` must be right from
  every step, including those with no Back button: Installing stays put
  while a row is Downloading/Extracting (the downloads would run on behind a
  picker that can start them again), ChooseVoice returns to where it was
  entered from (`voiceStepFrom`: the picker after a Skip that found a voice
  on disk, whose progress step would list rows that never start), and
  SystemDefault skips the notification step below Android 13
  (`asksNotifications`), which would otherwise move straight back on.
- `MainActivity.kt` — decides between `OnboardingScreen` and `AppRoot`
  based on `onboarded` flag; sets theme via `MarmaladeTtsTheme`.
- `ui/SettingsLinks.kt` + `ui/SystemSettings.kt` (#53, ported from
  marmalade-stt-android #79) — onboarding's and Settings' jumps into system
  Settings (Text-to-speech output; the battery exemption). `SettingsLinks`
  holds the pure per-SDK target lists and the resolve rule (unit-tested);
  `SystemSettings.open` resolves each target (one exported match, no
  permission we lack; only the final `ACTION_SETTINGS` may show a chooser),
  starts it with NEW_TASK|CLEAR_TASK, and if our screen comes back within
  1.5 s from a full-screen page while the job isn't done, tries the next
  target. The battery dialog isn't watched: a quick Deny is an answer. On AOSP 9–17 the
  first target always wins (`com.android.settings.TTS_SETTINGS`; the battery
  dialog); the rest are for phone makers' Settings. Debug probe:
  `devbench/SettingsLinkProbeActivity` (usage in its KDoc).
- **"What's new" pop-up** (#41, 1.2): `ui/whatsnew/WhatsNewDialog.kt`
  (an M3 `AlertDialog`; title is a heading, notes a TalkBack list) shown by
  `AppRoot` over the Speak route only, while `AppRootViewModel.showWhatsNew`.
  The rule is `ui/whatsnew/WhatsNew.decide`, run once per process when
  `AppRootViewModel` is created: stored
  `SettingsRepository.whatsNewSeenVersion` (DataStore
  `whats_new_seen_version`) ≥ `WhatsNew.NOTES_VERSION` → nothing; else not
  onboarded at launch → fresh install, record the version unshown; else
  (a 1.1.0 user has no key but is onboarded) → show, and any dismissal
  records it. Settings → About → "What's new" opens the same dialog and
  records nothing. **New notes for a release:** replace
  `res/values*/strings_whats_new.xml` (8 locales; public text) and raise
  `NOTES_VERSION` to that release's versionCode without the ABI digit.

### DI
- `di/AppModule.kt` — single Hilt module. Provides:
  - `MarmaladeDb` + 3 DAOs
  - `SettingsRepository`
  - `EngineFilesDir` (typealias `() -> File`)
  - `KittenEngine`, `KokoroEngine` (both `@Singleton open`)
  - `NativeEngineHandle` — `release(engineName)` drops only that
    engine's native handle (`NativeEngineHandle.routing` over
    `EngineRegistry.onDevice`; an unknown name releases all), so
    uninstalling one engine can't abort another's read
  - `EngineRegistry` is `@Inject`-constructed (not provided here); so are
    `EngineResidency` and `EngineWarmup`, which take their engine lists from it
  - `EngineInstaller`
  - `TtsRouter`

### Theme
- `ui/theme/Theme.kt` — `MarmaladeTtsTheme(darkTheme, themePreset, content)`
  + `resolveThemeIsDark(mode, isSystemDark)` helper; provides the depth
  tokens below
- `ui/theme/Color.kt` — palette + `ThemePreset` enum
  (`SYSTEM / MARMALADE / MIDNIGHT / FOREST / BERRY`); MARMALADE is
  the default since v0.1.10. `MarmaladeToast` / `MarmaladeToastInk` are the
  v0 toast pair (the dark-mode stand-in for orange). Every surfaceContainer
  role plus surfaceBright/Dim is set in both schemes: an unset one falls back
  to Material's lavender (`DepthTest` checks). Dark is the agent-cards lab's
  stone ramp (#83): page/bars #1C1917, sheets #221E1C, nav bar #24201E, cards
  #292524 (surfaceContainerHigh), menus #2F2A28 (Highest).
  `onSurfaceVariant` is ink at 64% and `outlineVariant` ink at 13% (light) /
  11% (dark), so quiet text and dividers read the same on any surface.
  `ThemeContrastTest` (#89) holds WCAG AA where we promise it: dim/faint on
  every surface in both modes and every preset, and in dark mode the outline
  (3:1, menus included), primary as text and every filled-button label
  (`labelOn` picks white or ink by contrast). Light mode's orange and Stone
  400 outline are knowingly below AA (Max, 2026-10-17); light presets keep
  their luminance-cut `onPrimary`.
- **Depth and motion layer (#83)**, ported from the design-lab agent-cards
  lab and the webui's #259 tokens. Spend these; don't hand-pick colours,
  shadows or durations on a screen:
  - `ui/theme/Depth.kt` — `MaterialTheme.depth`: the text ramp (`dim` is the
    quietest text, ≥ 4.5:1; `faint` glyphs/icons only; `ghost` decoration),
    hairlines (`line`, `line2`), `hover`, `selected` (toast wash), surfaces
    (`page`, `card`, `raised`, `sheet`, `scrim`), shadows (`cardShadow`,
    `menuShadow`, `barShadow`) and `isDark`. `Modifier.softShadow(shadow,
    shape)` draws a CSS-style shadow (offset, blur, spread) with a framework
    shadow layer; Compose 1.7 has none. `LIGHT_DEPTH` is the light-mode pick
    (FLAT / SOFT / LIFTED; Max chooses in the #83 lab).
  - `ui/theme/Motion.kt` — one easing (0.2, 0.8, 0.2, 1) and 150/200/320 ms
    (`MarmaladeMotion.fast/base/slow`), `expand`/`collapse`/`fadeEnter`/
    `fadeExit`, `riseIn()` (8 dp up + fade). Compose already scales finite
    animations by the system animator scale ("Remove animations" = 0), so
    only endless loops check `rememberReducedMotion()`.
  - `ui/components/Surfaces.kt` — the parts screens use: `MarmaladeCard`
    (card fill, hairline, soft shadow, animated toast wash when `selected`;
    never an accent border), `MarmaladeSheet` (use for every bottom sheet; a
    `ListItem` inside needs a transparent container or it paints the page
    colour over the sheet), `MarmaladeMenu` (an `ExposedDropdownMenu` can't
    use it: dress it the same by hand), `chevronAngle`, `WorkingDots` (Max
    rejected spinning rings; it carries the old indicator's "in progress"
    semantics) and `LiveDot`.
  - Max's #83 picks (round 1, 2026-10-16) that shape what screens spend:
    section titles stay the orange accent in both modes (Settings, Advanced,
    Licences, privacy `##`); dark mode keeps its orange accents (O was
    skipped); the Effects and Engines screens are as before #83 (I and J
    skipped). Light-mode alias cards stay the plain Material `Card`, dark
    ones are `MarmaladeCard` (`AliasCard` branches on `depth.isDark`).
  - Round-2 picks (Max, 2026-10-16): a ticked engine card in light mode
    takes a faint toast wash (`LIGHT_TICK_WASH` in
    `ui/onboarding/OnboardingScreen.kt`); stepped sliders show no marks.
- `ui/components/SliderMarks.kt` (#84) — `SteppedSliderTrack`, the track of
  every stepped slider (`SpeedSlider`, the alias editor's expressiveness):
  Material's dot per detent read as a dotted line, so it draws no marks
  (Max's pick over one mark at 1× or faint dots); each new stop gives a
  `TextHandleMove` haptic tick. Onboarding's speed slider is
  the shared `SpeedSlider`.

## Data flow (mermaid-free, just text)

**External app calls TTS** → Android binds `MarmaladeTtsService` →
`onSynthesizeText` resolves voice via cache (or `runBlocking` DAO
miss) → `TtsRouter.resolveAlias(callerPackage)` picks the alias →
`runSynthesisPipeline(text, engine, voiceId, speed, rules, preset, synthLambda)` →
engine synth callback hits `KittenEngine.synthesize()` or
`KokoroEngine.synthesize()` → PCM16 written back to the framework
callback.

**In-app Speak (SpeakScreen)** → `SpeakViewModel.speak(text)` →
`Synthesizer.speak()` → `runSynthesisPipeline(...)` → result handed to
`MarmaladeSynthService` for foreground playback.

**Engine install** → user taps card → `EnginesViewModel.install(name)` →
`EngineInstaller.install(name, onProgress)` → HTTP GET → sha256
verify → tar.bz2 extract → atomic rename `scratch/ → engines/<name>/` →
StateFlow emits `Installed` → `VoiceMetaDao` rows for that engine
flip their `isInstalled` flag.

## Conventions

- **Package naming**: lowercase, separated by concern (`audio.`,
  `engine.`, `service.`). Never use `util.` as a bucket.
- **Compose**: every screen has its own `*Screen.kt` + `*ViewModel.kt`.
  Top-level `@Composable fun XScreen(onNavigate..., viewModel: VM = hiltViewModel())`.
- **Nested Scaffold**: `AppRoot`'s outer Scaffold owns status-bar
  insets. **Every per-screen Scaffold must use
  `contentWindowInsets = WindowInsets(0)` AND pass
  `windowInsets = WindowInsets(0)` to its TopAppBar.** Otherwise the
  bar double-pads. Imported bug from sister chat app, fixed in v0.1.14.
- **Hilt + Activities**: Hilt rejects bare `Activity`. Use
  `ComponentActivity` for activities that need `@AndroidEntryPoint`.
  See `CheckVoiceDataActivity.kt`.
- **Engine name constants**: literal `"kitten"` / `"kokoro"` are
  duplicated across the codebase (catalogs, profiles, when-blocks).
  TODO: consolidate into an enum. Code reviewer flagged this as a
  MEDIUM finding.
- **`@string/app_name` is "Marmalade TTS"** (proper case since
  v0.1.17). Package names and applicationId stay lowercase
  (`app.marmalade.tts`).

## Decided: onnxruntime-direct, no sherpa-onnx

Every engine runs its ONNX graphs directly on
`com.microsoft.onnxruntime:onnxruntime-android` (MIT), with the TTS layer
written in-app; the vendored `libs/sherpa-onnx-*.aar` is gone. Sherpa's
config quirks (lexicon paths, `lang`, int8/fp32 pairing, hidden
`speaker_speed_priors`) caused the Kokoro and Kitten quality regressions
that drove the switch. Stay at ORT 1.28 or lower (see "Engines" and #126).

- **Phonemizer:** espeak-ng, compiled into the APK (see CLAUDE.md, "Engine
  bundle licensing"). The OpenPhonemizer path (Maise, BSD-3 weights) was
  dropped: its weights were trained on espeak-generated CC-BY-SA-4.0 data
  (found 2026-10-12), so treat anything derived from it as share-alike.
- **GPL boundary:** `woheller69/ttsengine` (SherpaTTS) is GPL-3.0. Observe
  its behaviour only; don't read its source into a context that writes
  Marmalade code.

## Known quirks / recent gotchas

- **Compose forces the layout's direction on text unless told otherwise
  (#161).** With `TextDirection.Unspecified` (Compose 1.7's default), every
  paragraph is laid out in the layout direction, so on a phone set to an RTL
  language the app has no translation for (Hebrew, Arabic, Persian), the
  English fallback strings run right to left and their final period lands at
  the start of the line. `MarmaladeTypography` sets `TextDirection.Content`
  on every style (`TypographyDirectionTest` checks each by reflection), so
  build new text styles from `MaterialTheme.typography`, not a bare
  `TextStyle(...)`. The layout itself still mirrors on those phones.

- **ViewModel tests run Main unconfined, on the installer's IO threads
  (#178).** `MainDispatcherRule` sets `UnconfinedTestDispatcher`, so a VM
  coroutine resumed from a `withContext(Dispatchers.IO)` keeps running on that
  IO thread, inside the coroutines unconfined event loop. A plain `launch` made
  there is queued until the coroutine suspends, so a collector meant to
  subscribe *before* the call it watches (onboarding's `drop(1)` of the
  installer's stale state) can subscribe after it and drop the real first
  state. Start such collectors with `CoroutineStart.UNDISPATCHED`. A derived
  `stateIn` read with `.value` right after a `join()` can likewise lag: wait on
  the flow instead. And don't `runBlocking` to force an ordering in a test: it
  drains that queue. A test that leaves real installer work running must end
  with `vm.cancelAndJoinScope()` (`util/ViewModelScopes.kt`): that work
  resumes the VM through Main when it ends, and after the rule resets Main
  the resume throws into whichever test runs next
  (`UncaughtExceptionsBeforeTest`).

- **A reordered lazy list hides its new first item (#99).** `LazyColumn`
  keeps the previously first visible key in view, so when the phone check
  answers late and moves Pocket above Kitten, the recommended card sits
  above the viewport. Setup's engine step and the Engines tab scroll back to
  item 0 when the recommendation changes; the Engines tab skips that on a
  return from an engine's details, so the reader keeps their place.

- **An engine language with no entry in `languageNameResOrNull` reads as
  "English"** on its card (Pocket Dutch did, #68). `EngineLanguageNamesTest`
  fails until every catalog language has a name and a flag.

- **`EngineResidency.beginSynth` can block (#119).** The sweep marks an
  engine `evicting` in the same locked section where it decides the engine
  is idle, and `beginSynth` waits until that release finishes, so a new
  synthesis never runs into a release (`PocketEngine.release()` aborts a
  running synthesis). The wait lasts as long as that release (closing the
  engine's sessions, after any warmup or benchmark holding its locks).

- **A synthesis can queue on an engine's synth lock behind a `release()`
  (#142).** It passed the loaded check (`env != null`) before the release
  began, so clearing fields in another order can't help. Pocket and PocketDev
  hold `synthLock` for the whole utterance and take it through
  `withLockLoaded` (`engine/LoadedLock.kt`), which rechecks `env` under the
  lock and loads again if a release ran meanwhile. PocketDev NPE'd on
  `bundle!!`; Pocket's `readEmbCache` threw inside a catch-all that deleted
  the voice's `.emb`. Kitten, Kokoro and VITS take the lock per ORT call and
  read fields with `?: error(...)` (VITS's captured pack hits ORT's own
  closed-session check), so theirs fails as an ordinary error, like a release
  between chunks. `PocketReleaseRaceTest` fakes a loaded engine on the JVM:
  `ShadowOrtEnvironment` (Robolectric, `instrumentedPackages =
  ["ai.onnxruntime"]`) skips ORT's native static init, and an
  `OrtEnvironment` allocated without its constructor stands in as `env`.

- **Never call `TtsEngine.release()` on an engine that may be reading.**
  Kokoro, Kitten and VITS check `env` per chunk and Pocket aborts, so a
  release between chunks kills the read ("phonemizer missing" in the
  Narrator's `failed` line). Residency's sweep checks `inFlight`. A setting
  read only at load once went through `EngineResidency.reloadAll` (#119),
  which released each engine once no synthesis ran on it; its only user, the
  ONNX thread setting, went in #157 and so did it. A future load-time setting
  needs the same deferred release, never `release()` straight away. Reproduce with `DevStateService --es readFile` on ONE long
  paragraph: with short paragraphs the segment is rendered before the
  release lands and the next one reloads, so nothing fails.

- **The lock screen's media player ignores a notification's public version
  (#128).** The playback notification is `VISIBILITY_PRIVATE` with a
  quote-free public version, but Android 13+ draws the lock-screen media player
  from the full notification (Android 16 emulator: "hide sensitive content"
  on, PIN set, the player showed the quoted text). So `service/LockScreenWatch`
  drops the quote while the phone is locked or the screen off (SCREEN_OFF /
  USER_PRESENT broadcasts set the state; `KeyguardManager.isKeyguardLocked` can
  still read true while USER_PRESENT is delivered) and re-renders on each.
  Its receiver is registered **exported**: SystemUI, under its own uid, sends
  USER_PRESENT, and a `RECEIVER_NOT_EXPORTED` receiver never gets it.
  Power-menu **Lockdown** can't be handled: it locks with the screen on, apps
  get no broadcast (CLOSE_SYSTEM_DIALOGS goes to system/SystemUI only), and
  the lock-screen player freezes on what it showed when Lockdown was tapped,
  ignoring later notification updates and session metadata (Android 16
  emulator, 2026-11-04).

- **Low memory overrides keep-loaded only on a critical signal (#128).**
  Under pressure `EngineResidency` ignores Persistent keepalive and releases
  engines idle longer than `PRESSURE_IDLE_MS` (1 min), never the selected one
  or one mid-synthesis. The trigger, per API level:
  - **API ≤ 33:** `onTrimMemory` (from the Application) with RUNNING_CRITICAL
    or COMPLETE. Never UI_HIDDEN, BACKGROUND, RUNNING_LOW, RUNNING_MODERATE or
    MODERATE: those arrive in ordinary use, and a trigger that fires there
    leaves Smart keep-loaded never keeping anything (Max, 2026-11-03).
  - **API 34+:** `ActivityManager.MemoryInfo.lowMemory`, checked on every
    sweep (each synthesis start sweeps). Since API 34 `onTrimMemory` never
    gets RUNNING_* or COMPLETE, `onLowMemory` is never called, and a process
    held by a foreground service never gets BACKGROUND either, so there is no
    callback to wait for. Skipped below API 34, where the trim levels serve.
    Measured on the Pixel 6a (Android 14, 2026-11-04) over 11.5 min of
    switching between two browsers, Maps, Settings and other apps: lowMemory
    was false in 230 of 230 samples, with availMem 1.1-2.2 GB against a 216 MB
    threshold. So one true reading is taken as is; no run of readings is
    required. Debug probe: `DevStateService --ei memPollSeconds <n>`.

- **At most three engines stay resident besides Kitten, and a nearly full
  Java heap empties the rest (#181).** Outside Persistent, a sweep keeps the
  `MAX_RESIDENT` (3) most recently used engines (selected and mid-synthesis
  ones count and are never evicted) plus Kitten (`EngineRegistry.DEFAULT_ENGINE`,
  `alwaysWarm`: TalkBack's first sound), and releases the least recently used
  one beyond that, however recently it spoke (logcat `evicting <engine>: least
  recently used of more than 3`). Persistent is not capped: its warm-all would
  reload whatever the cap evicted. In every mode, once our Java heap is over
  75 % of its cap (`HEAP_LOW_FRACTION`; `Runtime`, a limit the system's
  low-memory signal never reports) a sweep releases all but Kitten, the
  selected and mid-synthesis engines (`Java heap nearly full, Java heap
  <used>/<max> MB`). The sweep a synthesis starts runs while that engine
  loads, so the new arrival is what pushes the oldest out. An engine released
  under pressure (low memory or the heap guard) is skipped by Persistent's
  warm-all (`EngineWarmup` asks `EngineResidency.mayWarm`) until a synthesis
  or a Speak-screen selection asks for it again; otherwise warm-all reloaded
  it and the next sweep released it, round and round. Why: each Pocket
  engine holds ~290 MB native, and before #181 also ~25 MB of Java heap; #176
  rendered Kitten plus all nine Pocket engines within a minute (Smart keeps
  everything used in the last 10 min): Java 232 of 256 MB, native 2.7 GB,
  then an OOM in the watermark killed the process.
- **ART puts direct ByteBuffers on the Java heap (#181).**
  `ByteBuffer.allocateDirect` is a non-movable array in the managed heap on
  Android, counted in `dumpsys meminfo`'s Java Heap and against the 256 MB
  cap, not native memory. Pocket's init states (flow_lm's six KV caches at a
  voice-sized 448 rows, 22 MB, and mimi's rings, 2.7 MB) are such buffers,
  read-only, and identical across the language bundles, so
  `engine/pocket/PocketInitStates.shared` holds one refcounted copy for all
  Pocket engines (acquired at load / per cache length, released in
  `releaseInternal`); `PocketStateSlot.bindAsTensor` is synchronized because
  engines bind the same slot. The OOM's 3,670,035-byte allocation was one
  such 448-row cache slot.

- **Device transfer carries everything but the cloud API keys (#128).**
  `allowBackup="false"` may not stop Android 12+ device-to-device transfer
  (the docs: "on devices from some device manufacturers"), and a missing
  `<device-transfer>` copies everything. `res/xml/data_extraction_rules.xml`
  excludes every domain from cloud backup and only `files/secrets/` (the key
  file) from transfer (`BackupRulesTest`). Android 11 and lower honour
  `allowBackup="false"` alone.

- **Release builds keep `Log.i/w/e`; only `Log.d/v` are stripped (#117).**
  `proguard-rules.pro` removes debug and verbose calls, so any spoken text in
  an info, warn or error line reaches logcat and bug-report zips. Log lengths
  and counts there; text goes in `Log.d` or nowhere. `ReleaseLogHygieneTest`
  scans the sources for the shapes that leaked (a `text="…"` summary field,
  `$text`/`$line`-style interpolation anywhere in a `Log.[iwe](…)` call,
  multi-line calls included; extend its variable list when a new name holds
  user text).

- **The window theme must be dark at night, or Android 16 inverts the app
  (#106, GitHub #39).** Android 16 QPR2's "Expanded" dark theme inverts any
  window whose theme has `isLightTheme=true`; HWUI inverts filled areas only,
  so Compose's own dark page turned cream under light text. Compose draws
  both themes, so `values-night/themes.xml` gives `Theme.MarmaladeTts` a dark
  parent (`isLightTheme=false`), which is Android's opt-out
  (`ViewRootImpl.determineForceDarkType`). Keep the two theme files in step.

- **The fdroid release APK carries no ART baseline profile (#90).** F-Droid
  rebuilds the app and byte-compares it with our GitHub APK. AGP's compiled
  `assets/dexopt/baseline.prof`/`.profm` change with the build machine's core
  count, which failed 1.3.0, so `app/build.gradle.kts` disables every
  `*FdroidRelease*ArtProfile*` task. Play keeps its profile. The same file
  drops `META-INF/version-control-info` (`vcsInfo { include = false }`) for
  the same reason. Check a repro fix with two clean `assembleFdroidRelease`
  builds on different core counts (`taskset -c 0-3 … --max-workers=4`) and
  `diff -r` of the unzipped APKs.

- **Android 17 Settings crashes on an explicit component without its action
  (#53, from STT #79).** Language & region's `onViewCreated` compares the
  intent's action, so `setClassName(...)` alone NPEs Settings, and with
  Settings in our task that took our activity down too. Every explicit
  Settings component in `SettingsLinks` carries its action, Settings always
  opens in its own task, and a bounce (back within 1.5 s) falls through to
  the next target. Related traps: `LANGUAGE_SETTINGS` matches two activities
  on 14/15 (a chooser); the highlight extra `:settings:fragment_args_key` is
  read only inside the `:settings:show_fragment_args` bundle up to 16; the
  battery dialog closes at once when we're already exempt; on 15
  `Settings$LanguageAndInputSettingsActivity` still resolves but crashes
  Settings ("Invalid fragment for this activity"), so it isn't a 14+ target.

- **In-app speech holds a TTS session to its own app (#52, `service/TopAppHold.kt`).**
  A screen-off foreground service sits in the `foreground` cpuset (6a: CPUs
  0–5, no X1), where Kokoro rendered at RTF ~0.95 and stalled at 1.0×. Android's
  TTS manager (system_server) binds an engine for every `TextToSpeech` client
  with `BIND_SCHEDULE_LIKE_TOP_APP`, and that puts the engine's whole process in
  `top-app`. So while the Narrator is buffering or playing, `TopAppHold`
  holds a silent `TextToSpeech(context, …, packageName)` session; the app's
  threads then run on the X1s screen on or off (check: `adb shell cat
  /proc/<pid>/cpuset`; `dumpsys activity services <pkg>/…MarmaladeTtsService`
  shows client `system`, flags `0x80001` "SLTA"). Apps have no public API
  for the cpuset itself (`BIND_SCHEDULE_LIKE_TOP_APP` is a system API).
  Android 12+ only (the TTS manager service; before it, `TextToSpeech` bound
  from the client's own process, so the hold is skipped there). The
  session's bind creates `MarmaladeTtsService`, whose framework `onCreate`
  loads the default language: `onLoadLanguage` would warm the system-TTS
  voice's model next to the reader's, so a service created while
  `TopAppHold.connecting` skips the model warm-up (the rules cache still
  seeds). Debug builds' A/B switch: `topAppHold=off` in
  `files/dev/engine-knobs.properties`. Cost (#52, 6a, 24-min screen-off
  Kokoro read, A-B-B-A, energy from the power rails via perfetto
  `android.power`): with the hold 103 J per audio minute vs 123 without
  (CPU rails 77 vs 89): the X1s finish sooner and idle, where the A55/A76s
  ran flat out and stalled ~180 times (~3.4 min of silence). Skin peaks
  ~1 °C higher with the hold, but the read ends cooler. Scripts:
  `~/coding/scratch/mtts-52/` (`inapp52.py`, `energy.py`).

- **No Quick Settings tile (removed 2026-09-27, before 1.1.0 shipped)**:
  the "Speak clipboard" tile was pulled rather than debugged. If it comes
  back: a `TileService` can't read the clipboard on Android 10+ (only the
  focused app or default IME can), so it needs a focus-holding trampoline
  activity. The last (still buggy) attempt is in commit `2c6ffb7`
  (`SpeakClipboardTileService` + `SpeakClipboardActivity`).
- **Cancelling a stream aborts the ONNX run in flight** (Kokoro incl.
  German, Kitten, VITS): every `session.run` goes through
  `engine/AbortableInference.kt`, which gives the run its own
  `RunOptions` and calls `setTerminate(true)` when the collecting
  coroutine is cancelled; the resulting OrtException comes back as a
  CancellationException (logcat: `StreamPerf: <engine> inference aborted
  (cancelled)`). Without it the abandoned chunk ran to completion under
  synthLock and the service's synth mutex, and a reader tap paid for it.
  A new ORT engine should route its runs through it too, consuming and
  closing the `Result` inside the block. Pocket doesn't use it: its AR
  steps are short with an `ensureActive` between them, but a cancelled
  render still waits for a decoder slice in flight (up to ~1 s for a
  46-frame slice on a 6a) before releasing `synthLock`.
- **User `speed` is a time-stretch, not a model parameter**: Pocket's
  ONNX graphs are autoregressive with no speed input, and Kokoro's and
  Kitten's `speed` tensors saturate (Kokoro ~2.2x for a requested 3.0x;
  Kitten byte-identical ~1.85x for both 2.5x and 3.0x) while slurring
  articulation — so all three set
  `TtsEngine.supportsNativeSpeed = false`. Kitten's per-voice priors are
  NOT user speed and stay in its tensor.
  System TTS routes the request through `service/SpeedFallback.kt`
  first, which hands the engine 1.0 and prepends an
  `EffectBlock.Tempo(speed)` time-stretch to the effect chain (issue #7;
  Kokoro and Kitten joined 2026-09-12, mirroring the CLI's move to
  `sox tempo`). The Tempo stage is **WSOLA** (#91): each 1024-sample frame
  may start up to 240 samples (10 ms at 24 kHz) off its nominal position,
  wherever it best matches what followed the previous frame (coarse search
  every 4th start, then full resolution). The plain OLA it replaced summed
  frames at arbitrary phase and warbled at the 47 Hz frame rate at every
  speed but 1.0, system TTS and the reader alike, from 1.1.0 to 1.3.1
  ("vibratey and robotic", GitHub #21/#24). Pinned by
  `StreamingEffectChainTest` "tempo keeps a voiced tone's level steady".
  A new engine that can't (or shouldn't) honour `speed` only has to
  override the flag. The Narrator renders every engine at 1.0 and applies
  every speed at playback (next quirk).
- **The Narrator's effect chain runs at PLAYBACK, not in the render**
  (2026-09-28, carried into the Narrator in C1): render jobs hand the
  writer raw engine PCM rendered at 1.0 (so RTF is measured pre-stretch);
  the writer (`playback/TrackWriter` in `service/AudioTrackOutput`, one
  `StreamingEffectChain` per session with a live Tempo stage in front of the
  alias's effects) shapes it in 20 ms slices right before the AudioTrack. A speed change is an
  `OutputCommand.SetTempo`, audible within the AudioTrack's ~250 ms buffer,
  logged `D/Narrator: speed A→B` — no restart, no re-render, cloud voices
  included. Engine pre-roll (`playbackRate`) is sized at stream start only
  (untouched until C3), so a big mid-block speed increase can briefly
  underrun on a slow device. `MarmaladeTtsService` (system TTS) is
  unaffected — its chain still runs inline.
- **TTS engine registration requires `DEFAULT` category** on the
  `TTS_SERVICE` intent-filter AND `CHECK_TTS_DATA` activity AND a
  populated `tts_engine.xml` with `settingsActivity`. All three are
  needed for Android to list the engine in Settings. Fixed in v0.1.15.
- **runBlocking on TTS worker thread**: `onSynthesizeText` runs on
  the framework worker, watchdog ~10s. v0.1.16 added
  `ConcurrentHashMap` caches at `onCreate`/`onLoadLanguage` to keep
  the hot path lock-free; a single defensive runBlocking fallback
  remains for cache misses.
- **Hilt + saved-state-registry-owner**: composables outside
  NavBackStackEntry can't use `hiltViewModel()`. Use `viewModel()` at
  the AppRoot + OnboardingScreen entry points.
- **Effect framework status**: `EffectChain.kt` is real pure-Kotlin
  DSP (3-tap comb-filter reverb for CAVE, HPF+LPF+softclip for
  TELEPHONE). Not a stub. Effects
  bind to aliases (`VoiceAlias.effectId`), not voices, so they
  only fire when an alias is active. `SpeakViewModel` auto-applies
  the primary alias on init (v0.1.18) so effects fire on first
  Speak without needing the user to tap the alias chip manually.
- **A dirty alias editor asks before closing (#131), and material3 1.3.1's
  sheet only half helps.** Swipe and scrim tap consult the sheet state's
  `confirmValueChange` (veto = the sheet springs back), but Back doesn't: the
  sheet dialog calls `sheetState.hide()` and then `onDismissRequest`. So
  `AliasEditorSheet` turns the sheet's own Back off
  (`ModalBottomSheetProperties(shouldDismissOnBackPress = false)`) and handles
  it with a `BackHandler` inside the sheet content, which registers on the
  sheet window's dispatcher (the `ComponentDialog` sets itself as the decor
  view's back-dispatcher owner). The dirty check is
  `AliasViewModel.hasUnsavedEdits()`, the editor state compared with what
  `openEditor` filled in. Also note `confirmValueChange` runs again when any
  hide animation settles, so close a dirty editor by dropping its state
  (`dismissEditor`), not by `hide()`.
- **Built-in effect names are seeded in English**: the `effect` rows of
  the built-ins (`BuiltinEffects`) keep English names, the CLI's. Show any
  effect's name through `effectDisplayName` (`ui/components/EffectNames.kt`),
  which reads a built-in's name from `effects_preset_*` strings by id and
  keeps a custom effect's own name; and list them in `effectDisplayOrder`, as
  the DAO sorts built-ins by the English name (#118 UI-1).
- **Voice list filtering**: Room holds every catalog voice, so disk
  state decides what's pickable. `data/VoiceAvailability.kt`:
  `probeInstalledVoiceAssets` (engine `verify` + per-pack `verifyPack`)
  → `pickableVoices(assets, showDeveloper)` — on disk (a VITS voice needs
  its own pack, a built-in Pocket voice its own files) and, outside developer mode, not a developer-only engine
  or unreleased pack. The Play flavor has no developer mode at all: its
  toggle is hidden, and `EngineCatalog.effectiveDeveloperMode` (applied by
  `SettingsRepository.showDeveloperEngines` and `pickableVoices`) turns a
  stored `true` — F-Droid data carried over — into false there. It also
  hides unreleased packs (`VoicePackCatalog.showsUnreleased`, also used by
  the Engines/EngineDetail pack lists). Shared by `VoicePickerViewModel`, the alias
  editor, onboarding's alias step and the reader/share voice choice
  (`LanguageVoiceSelector`). "On disk" means `isUsableOnDisk` (Installed
  or Outdated) for engines and packs alike (#45): an Outdated download
  still speaks, and 1.2 re-publishes Kokoro, Pocket and Kokoro German, so
  an `is Installed` test there empties the pickers for most users after an
  app update. Keep `is InstallState.Installed` for install actions only
  (onboarding's skip-download guard, the Engines card's buttons).
  Tests that need a pack listed must use the released pack (Jenny,
  `VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM`) or expect
  `showsUnreleased(...)`: Play hides staged packs even with developer mode
  on, and a `flow.first { … }` waiting for one hangs into an
  `UncompletedCoroutinesError` after a minute instead of failing fast.
- **Voice credit lines** (#37): both pickers (`VoicePickerScreen`'s and
  `VoicePickerSheet`'s `VoiceRow`) show `VoiceCreditLine` under a voice,
  from `data/VoiceCredit.kt` (`VoiceCredits.forVoice`). The data sits next
  to each catalog: `PocketVoiceCatalog.creditFor(key)` (dev twin shares
  it), `VoicePack.credit` per pack, `KokoroGermanVoiceCatalog.CREDIT`.
  Kokoro/Kitten stock voices, and cloud voices have none on
  purpose (no documented source to credit). Keep it in step with
  CREDITS.md / LICENSES/ when a voice or pack is added: `VoiceCreditsTest`
  fails for an offered voice or pack without one. Only "Voice donor" and
  "model by" are translated; names and licence names are shown as written.
- **Voice previews** (#86): both pickers audition a voice through
  `ui/screen/VoicePreview.kt` (`VoicePreviewer` + `PreviewState`), owned by
  `VoicePickerViewModel` and `AliasViewModel`; it plays via `SpeechPlayer`,
  so the audio comes from `MarmaladeSynthService`. One sample at a time, and
  a generation token stops a superseded sample's completion from clobbering
  the new state. The alias editor's sheet makes it a play/stop toggle that
  stops when the sheet or the editor closes, or the screen leaves (a
  `DisposableEffect` in `AliasScreen`), and offers none on cloud voices
  (`AliasViewModel.canPreview`). `stop()` calls `SpeechPlayer.cancel()` only
  while a sample plays: `cancel()` stops the player's one in-flight request,
  which otherwise belongs to someone else (a Speak-screen read).
  **Audition samples (#204):** `VoicePreviewer` calls `SpeechPlayer.preview`;
  `Synthesizer.preview` sends the usual `ACTION_SPEAK` with `EXTRA_PREVIEW`
  (`OneShotVoice.Explicit.preview`), without suspending before its request id
  is set, so a stop right after the tap still finds it. `NarratorResolver`
  (off the main thread) then looks the voice up in `data/VoiceSamples.kt`
  (`assets/voice-samples/manifest.json`, read once): a clip of exactly the
  one-shot's text, for the voice asked for (not a retired voice's
  replacement), whose engine (and pack or Pocket voice files) is installed
  (`canSpeakOnDisk` + `isInstalled`), so a missing engine still fails as
  ModelMissing exactly as before. A session with
  `ResolvedVoice.sample` renders no engine: `Narrator.playSample` decodes
  the clip (`audio/VoiceSampleDecoder.kt`, MediaCodec via the cloud engine's
  `CompressedAudioDecoder`, 48 kHz out) into its one chunk: no residency, no
  latency or RTF sample, `Begin(watermark = false)` (the clip was marked when
  rendered), no marker warm-up, and `TrackWriter` now makes a track's
  watermark stage only at its first marked session, so a sample (or a cloud
  read) never loads the 30 MB generator. Logcat: `Narrator: sample
  session=… <asset> <n>ms decoded in <m>ms`. The set is
  `VoiceSampleSet.voices` (every engine neither developer-only nor
  F-Droid-only, released packs only, no Pocket voice without an APK latent,
  i.e. none `scripts/voice-library/config.json` withholds, minus `EXCLUDED`
  (Hindi Jessica and Pierre, #206) and `EXCLUDED_PACKS` (Jenny (Dioco)), each
  with its reason); others preview live. `VoiceSamplesTest` recomputes the set
  from config.json, and `render.py encode` refuses a withheld voice. The
  licence screen credits each voice's samples in that voice's own entry
  (`LicenseCatalog.AUDITION_SAMPLES`, `POCKET_VOICE_SHIPS_IN`). `scripts/voice-samples/` renders them (the debug
  `VoiceSampleService` in the headless emulator, through the app's own system
  TTS path, so the clips are what the app says, watermark included), then
  trims, encodes Ogg Opus 32 kbit/s / 120 ms frames and checks every clip
  with the AudioSeal detector. `VoiceSamplesTest` fails when a voice, a line
  or a name changes until it is re-run. Debug hook for device timing:
  DevStateService `--es preview <voice id>`.
  The
  sentence is `data/PreviewLines.kt` (#182): one line per speech language,
  chosen by `VoiceMeta.languageCode` (a shared voice on a Pocket language
  carries the engine's tag, so it previews as it will speak), never by the
  UI locale, so it is not a string resource. The voice name goes in only
  when it is written in the line's script; a Hindi or Japanese model spells
  a Latin name out letter by letter. A new language needs a line:
  `PreviewLinesTest` checks every seeded catalog row.
- **`kokoro-int8-multi-lang-v1_0` is an unblessed power-user export**
  — added to sherpa-onnx releases by PR #2137 but never included in
  the team's own APK build script (`scripts/apk/generate-tts-apk-script.py`).
  Naive dynamic int8 quantization on a vocoder produces the
  "tinny / staticy" output the v0.1.19 multi-lang Kokoro shipped with.
  If we ever want multi-lang Kokoro via sherpa-onnx, use either the
  **fp32 `kokoro-multi-lang-v1_0`** (~349 MB) or the team-validated
  **`kokoro-int8-multi-lang-v1_1`** (~92 MB). Never int8-v1.0.
- **Our Kokoro-family ONNX files carry a broken inverse STFT** (issue #6,
  2026-10-05). Kokoro's export-friendly `CustomSTFT` (`disable_complex=True`)
  never doubles the one-sided middle bins and never divides by the window
  overlap. So DC and Nyquist come out 2× too strong: +6 dB rumble below
  100 Hz, −3–4 dB presence across 1–10 kHz, +3 dB fizz near 12 kHz. This is
  in the shipped 82M int8 v23 and the fp32 it came from (Kitten and the
  German Thorsten files contain the same weights). It costs the 82M UTMOS 4.48 → 4.36 (Heart) and
  4.31 → 3.97 (Michael). The fix is data, not code: scale the two fp32
  initializers `kmodel.decoder.generator.stft.weight_backward_{real,imag}`
  (rows 1..9 ×2, all ÷1.5;
  `~/coding/scratch/kokoro-upstream-ab/patch_istft.py`). **Check per model:**
  one trained through this STFT compensates for it. The 7M student was, and
  the patch makes it worse. Same issue: the style row (`kokoroStyleRow`'s
  count vs upstream's count−1) is audibly and measurably irrelevant.
  **Not shipped (Max, blind listen 2026-10-06):** he could not hear the
  patched 82M from today's on any clip, so the v23 bundle stays as is.
- **Kitten nano 0.8 is trainable** (issue #7 "K0", 2026-10-06). Its
  `kitten.onnx` (since #10 shipped cut in two, see "Kitten streams") is an fp32 Kokoro `KModel` (hidden 128, 2 layers, a 256-wide
  decoder, the same ALBERT and 178-symbol vocab) and was trained through this
  same `CustomSTFT`. A PyTorch rebuild loading the ONNX weights matches it to
  fp32 rounding (identical durations), and fine-tunes on the build machine. Rebuild,
  weight map, Kokoro→Kitten teacher pipeline and measured training cost:
  `~/coding/scratch/kitten-trainable-k0/README.md`.
  **Kitten nano is band-limited to ~8 kHz** (nothing above 7.8 kHz; Kokoro
  has a full 8–12 kHz octave). Fine-tuning it on a full-band teacher with
  only StyleTTS2's spectral-convergence loss fills that band with hiss and
  steady tones at the iSTFT bin centres (9.6/10.8 kHz), pauses included (#8).
  Either low-pass the teacher to ~7.8 kHz or add log-mel L1; train on crops
  with real context each side, or every sentence ends in a tick. Details:
  `~/coding/scratch/kitten-trainable-k0/k0-hiss/README.md`.

## Where the docs live

- `CHANGELOG.md` — per-version changes (kept current; check before
  assuming a "recent change" is on main)
- `SPEC.md` — original v0.1 spec
- `ROADMAP.md` — planned v0.2+ work
- `STUBS.md` — known deferred items (some closed in v0.1.16's "Keep
  engine loaded" toggle removal)
- `PRIVACY.md`, `SECURITY.md` — what the app does and doesn't access
- `LICENSES/kitten-direct.md`, `LICENSES/kokoro-direct.md`,
  `LICENSES/pocket-tts.md`, `LICENSES/runtime-libraries.md`,
  `LICENSES/langdetect.md` (the language-detection table's training books) —
  per-component licenses (Apache-2.0 models; espeak-ng GPL-3.0-or-later,
  compiled from source into the APK, which makes the distributed APK a
  GPL combined work while source files stay MIT)
- `.review/*.md` — historical review artifacts from multi-agent
  audits. Useful for context on past decisions; don't treat as
  current truth.

## When investigating something not in this map

- `Grep` for the symbol/class first
- `Glob` for filenames second
- If you spawn a subagent, **point it at this file in the briefing**
  so it doesn't repeat the orientation work
- Update this file when you discover something a future agent should
  know (new architectural choices, new gotchas, new conventions)
