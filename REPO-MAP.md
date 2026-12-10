# marmalade-tts-android — repo map

> **Read this first when investigating or fixing this codebase.** This
> file is the orientation pass that lets you skip 10+ Grep/Glob calls.
> Last updated against v0.1.17 (commit e60ab4d). Specific file:line
> refs may drift; the *shape* of the map is stable.
>
> - Entries touched by the v1.1.0 review pass (2026-09-22, commits
>   `fc46ffa`..) are current: reader routing, synth service, install
>   failures, chunking, voice filtering, alias fallback.
> - Swept for Kokoro's removal (#209, 2.0.0, 2026-11-15): no Kokoro code
>   is left; a remaining "Kokoro" is history, a retired id
>   (`data/RetiredKokoro.kt`) or Venice's hosted cloud model.
> - Swept for Kitten's and espeak-ng's removal (#235, 2026-11-18): no
>   Kitten, espeak-ng, Open JTalk or native code is left and the APK is MIT;
>   a remaining "Kitten" is history or a retired id (`data/RetiredKitten.kt`).
> - **#266 (2.0.0, 2026-11-27) brought them back for the screen-reader grace
>   period only**: Kitten, Kokoro, Kokoro German, espeak-ng, Open JTalk and the
>   native build, restored verbatim from b530a547^ (native inputs = v1.3.4), so
>   the 2.0.0 APK is GPL-3.0-or-later again; 2.0.1 removes them. They are in
>   no catalog, picker or download list; see "Screen-reader grace period"
>   under Engines. Older history notes above and below that call them gone
>   describe 2.0.0 for everyone but grace users.

## In one sentence

Offline TTS engine for Android. Compose UI on top of ONNX Runtime
(each engine's graphs run directly), ships engine models as downloadable plugins,
registers itself as a system TTS service so any app can route through
it. Sister project to `~/coding/marmalade-tts-cli` (the
desktop CLI ancestor) and `~/coding/marmalade-android` (the
chat app whose visual identity was ported here).

## Build & run

Never run Gradle on the hub (CLAUDE.md): every build goes through the
remote helper, which runs it on the heavy-work box and copies the outputs
back.

```bash
tts-remote-build . :app:compileFdroidDebugKotlin   # quick compile check
tts-remote-build . :app:assembleFdroidDebug        # debug APK
tts-remote-build . :app:testFdroidDebugUnitTest :app:testPlayDebugUnitTest   # unit tests
tts-remote-build . -PsmokeRelease :app:assemblePlayRelease                  # R8 smoke build
```

`applicationIdSuffix = ".debug"` so the installed package is
`app.marmalade.tts.debug`. Debug-signed releases only through v0.1.x.

Unit tests run per flavor: `testFdroidDebugUnitTest` and
`testPlayDebugUnitTest` must both pass. Test JVMs get
`java.io.tmpdir = app/build/tmp/<task>/` (#47): Robolectric's ~200
`robolectric-*` dirs per run, which a killed or starved JVM leaves
behind, stay out of the hub's shared `/tmp` tmpfs, and each run sweeps
the previous run's leftovers. A fresh worktree has no
`local.properties`: build with `ANDROID_HOME=$HOME/Android/Sdk`. #235 removed
the native code, CMake build and espeak-ng submodule; #266 restored them for
2.0.0's screen-reader grace period exactly as v1.3.4 had them, and 2.0.1
removes them again. `ndkVersion` stays pinned either way, because AGP strips
ONNX Runtime's prebuilt `.so` files with it (F-Droid compares those bytes).

Robolectric runs the real `MarmaladeTtsApplication` unless a test's
`@Config(application = …)` says otherwise, and its `onCreate` seeds
`marmalade_db` on `Dispatchers.IO`. A test that wipes or counts that
database must use a plain `Application` (`CatalogSeedGateTest`, #137), or
the seed lands in it whenever it starts late. To shake out a flake, loop
the class under load on the build machine (a repeat rule or
`ParameterizedRobolectricTestRunner`, plus niced busy loops under
`timeout`); #137's two races failed about half the runs that way.

Compose UI tests (no Compose test library) compose through
`composeInActivity` / `withSemantics` in `test/.../ui/ComposeSemanticsHarness.kt`
(#363), never their own `ComposeView` + `AndroidUiDispatcher.Main`. That host
works around two Robolectric traps that made layout tests flaky. First, the
real Application's collectors outlive their test. When one of them calls
`getSystemService` between tests, Robolectric builds the next test's default
display from an empty configuration, so the display and the activity window
are 0 × 0 for that whole test. The host re-applies the test's own qualifiers
before it builds the activity. Second, `AndroidUiDispatcher.Main` is one per
process and dead from the second test on, so a Recomposer on it never
recomposed and its queue grew without end. The host runs its own main-looper
dispatcher and frame clock instead, and `settle(n)` steps frames of 16 ms.
Compose tests that don't need the real Application use a plain one, so they
leave no collectors behind.

**Release smoke gate (#28), before every release:**
`scripts/release-smoke/release-smoke.py --apk <-PsmokeRelease APK>` makes
every alias the rc phone lists (apps see aliases, not voices, #343; the
phone keeps one at 1.0×, no effect, on each voice to check:
`scripts/release-smoke/README.md`) speak one sentence on the
Pixel 6a, from the R8 build, and exits non-zero on any failure (no audio,
implausible length, silence, or an error/exception logged by the app's
process; for Pocket French and Portuguese also a short opening sentence
that didn't come as its own piece, #195/#196, read from the app's `pieces:`
line), or on any voice an alias spoke that no release may offer (an unexpected
engine, a hidden language's, an unreleased VITS pack's or a withheld one,
#305 L18). It drives the app through the public `TextToSpeech` API from a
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
regex character classes. Not
covered: developer-only engines (system TTS never offers them). Gotcha: a
client that sets no rate gets the phone's system speech rate
(`settings get secure tts_default_rate`; 1.82× on the 6a) in
`SynthesisRequest.speechRate`, so the smoke stage, which sets none, scales its
length check by it; `setSpeechRate(x)` is honoured as given (measured
2026-10-10). **Speed stage (#42), run by default:** one voice per engine ×
1.0/1.25/1.5/2.0×, silently: the probe timestamps each chunk
(`onAudioAvailable`) and `speed.py` replays the arrivals against a real-time
clock for first sound and stalls, screen off, waiting before each engine for
the phone to cool (skin ≤ 35.5 °C by default: a warm 6a renders a third
slower). The default was 33 °C until #353, but the 6a idles at 33–34 °C on
its charger, so each engine waited out `--cool-timeout` (15 min) and failed
"too warm"; 1.3.4 and 2.0.0's baselines were both measured at 35.5 °C. If the
skin won't drop even to that, check `dumpsys thermalservice` before a run. A stall where `SpeedPerfWarning` (the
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
an engine that isn't on the catalog's download (#51: #42 timed an old
download while its table read the catalog's); every speed take waits until the
previous take's audio would have finished playing, so the playback horizon
is empty and each take is the cold case. It
writes a listening lab (`speed-lab.html`, “as heard” clips with the stalls
put in). System-TTS path only; the in-app reader's segment scheduling isn't
measured. **Every row checks which voice spoke it** (#50, #343): the TTS service
logs `onSynthesizeText: voice=… engine=… speed=… effectBlocks=… chars=… lang=… asked=…`
at Info (R8 keeps it; `asked`, an alias name that may hold spaces, is last),
and a row fails unless the alias it asked for was the one named, at its rate
with no effect (`routing.py`); the smoke pass records which voice each alias
spoke, and the speed stage asks for the alias on each of its voices. The gate also checks the APK's espeak/Open JTalk/MeCab
entries against `APK_CARRIES_GPL` (`gpl_problem`): in 2.0.0 (GPL, #266) it fails
an APK that lacks them, each native library in every ABI the APK ships (C L11); from 2.0.1 (the switch flipped) one that has them. **Which cores it measures:** Android's TTS manager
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
capture; the 6a can't, DNS leaves from netd, not the app's UID): setup downloads
English Pocket first, the window waits until the app's UID holds no TCP socket
that could still send (#380: the download's pooled github.com hop, closed by
GitHub after 30 s idle, put the phone's ACK in the window; HttpURLConnection's
pool keeps it up to 5 min), then the setup guide, the Speak tab and three English
Pocket voices run offline, and it fails on any packet or
connection from the app's UID or any non-system DNS lookup in that window.
`-PsmokeRelease` builds carry x86_64 for it.

**RC downloads from a mirror (#263):** an rc built with
`-PsmokeRelease -PrcDownloadBase=<https base>` fetches every engines-repo
release asset from `<base>/<tag>/<file>` instead of GitHub, for testing
bundles that aren't uploaded yet. `install/EngineDownloadRoute` rewrites the
URL inside `UrlHttpFetcher` only: catalogs, `.install_meta.json` and the
`EngineBundle` log lines keep the GitHub URL, and the sha256 check is
unchanged. `BuildConfig.RC_DOWNLOAD_BASE` is empty in every other build (and
in an rc without the property); the rc logs `rc download base: …` once at
start when it's set. Pass the base on the command line only: it names a
private host and must never land in a tracked file.

**Speed-claim numbers (#373):** `scripts/release-smoke/latency.py` times
first sound (cold start and warm, through `speak()`: the probe's `-e play 1`)
and × real time (a ~1 min render) through system TTS, one locked block per
language (README, "Numbers for a speed claim"). 2.0.0 on the Pixel 6a
(R8 build of 90130015, Android 14, Pocket English Alba, German Thorsten,
Japanese Mahiro, 1.0×, defaults, 4 intra-op threads auto, stream mode;
5 runs each, skin 34–39.5 °C, warming as it ran): warm first sound median
0.39–0.49 s, worst 0.54 s; cold start (process killed: start + model +
watermark load) median 1.52–1.75 s, worst 1.91 s, plus ~0.27 s for the
client's bind; render median 2.45–2.76×, worst 2.43× (Japanese at 39.5 °C;
English worst 2.49×, 3.07× on a cool phone). The 6a's Tailscale is off, so
an rc with `-PrcDownloadBase` can't reach a tailnet mirror from it: stage
downloads with `staged-downloads.py` instead (edit the rc's
`applicationIdSuffix` in the scratch checkout for a throwaway package; its
`--suffix` only edits the debug one). Its setup creates one alias per
downloaded language, which is what the probe speaks through.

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

**Store screenshots (#372):** `scripts/store-screenshots/run.sh emulator --apk
<play debug APK>` reshoots the phone screenshots in one go: it boots its own
AVD through `scripts/emulator/emulator.sh` (`mtts-store-shots`, emulator-5592,
under the build machine's heavy-job lock), sideloads the engine bundles
`demo.json` lists (sha256-checked against `PocketBundleReleases.kt`), marks setup
done with the debug-only `DevStateService`, makes the demo aliases and app routes
through the UI, captures each screen by tapping on-screen labels (`capture.py`),
and frames each capture with its caption and the 3D jar in #79's S2 style
(`frame.py`, from `shots.json`; HTML rendered by headless Chromium). English is
sideloaded first and the other languages only before the Engines shot, so the
Aliases tab shows the English primary and the custom aliases rather than four
languages' primaries. Output stays in `scripts/store-screenshots/out/`
(gitignored); nothing goes to `fastlane/` until Max signs the images and captions
off in a lab. Gotchas: English Pocket's engine directory is
`pocket-tts-en-v2026_04` (its legacy name), not the tarball's `pocket-tts-en`, so
a sideload must rename it; the app makes a primary alias for each installed
language on start. README next to the script.

## Distribution flavours (`play` vs `fdroid`)

The rules are in CLAUDE.md, "Product rules". Both flavours share one
applicationId, one signing config and one feature set (no billing
dependency; the Pro IAP left in 1.0.0-beta.1). Neither has its own source
set; the differences hang off `BuildConfig.FLAVOR`:

- **Engine catalog:** `EngineDescriptor.fdroidOnly` engines (today only
  Small Pocket, #219, while it's developer-only; the Pocket developer twin
  that also carried it left in #241) are hidden from every user-facing list
  in the Play build (`EngineCatalog.visibleTo`); routing still resolves them
  (`EngineCatalog.byName`).
- **Voice packs:** unreleased packs (`VoicePack.released = false`) never list
  on Play, developer mode included (`VoicePackCatalog.showsUnreleased`), so
  developer mode reveals nothing there and Advanced settings hides its toggle
  (`EngineCatalog.developerModeRevealsAnything`).
- **Bug reports:** the Settings "Report a bug" link records the flavour.
- **Sponsors link:** shown only outside Play (`showsSponsorLink`). Tips, paid
  packs and creator payouts: #167's lab; a Play-billing supporter purchase is
  Forgejo #97.
- **Release builds:** the release workflow builds
  `bundlePlayRelease`/`assemblePlayRelease`; fdroiddata's recipe needs
  `gradle: [fdroid]`. Every `uses:` in `.github/workflows/release.yml` is
  pinned to a full commit SHA with its release tag in a trailing comment
  (#344): to bump one, resolve the new tag's commit from the action's repo
  (`git/ref/tags/<tag>`, following an annotated tag to its commit).

## Module structure

Single Gradle module `:app`. No multi-module split (yet).

```
app/src/main/
  java/app/marmalade/tts/
    audio/            Synthesis pipeline + audio effects
    data/             Room DB + DataStore Prefs + voice catalogs
    di/               Hilt DI graph (single AppModule)
    engine/           TtsEngine + EngineRegistry; pocket/, vits/, api/ (cloud)
    install/          EngineCatalog + EngineInstaller (HTTP + tar.gz/tar.bz2)
    net/              HttpLimits: the app's own requests' fixed User-Agent and body caps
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
  aliases per language, per-engine preprocessing rule toggles).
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
  provider or its authority; `ACCESS_NETWORK_STATE` left this list in #270,
  when the app began declaring it for Wi-Fi-only updates) and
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
  device: see "Engine speed + recommendation"). **The APK bakes in no
  engine** (#112, #235): a fresh install has no voice, and Android's own
  system voice covers accessibility until the user downloads one. On-device
  engines: Pocket TTS English plus one Pocket engine per language (de fr es
  pt it nl hi ja, "Pocket languages" below) and VITS Marmalade packs; cloud
  voices go through `cloud-api-v1`. Kokoro and Kokoro German were removed in
  2.0.0 (#209), Kitten in #235; their ids live on only in
  `data/RetiredKokoro.kt` / `data/RetiredKitten.kt` (see "Retired voices").

## Key files by concern

When investigating **{concern}**, start at **{files}**:

### Synthesis pipeline (input → audio out)
- `audio/SynthesisPipeline.kt` — the emoji-prosody/effects chain; its one
  caller is `MarmaladeTtsService.batchedSynthesis` (an utterance with an
  emotion emoji)
- `audio/Synthesizer.kt` — in-app Speak path. Text over 50,000 chars goes
  to the service as `cacheDir/speak-<id>.txt`; the request id is set before
  that write, so a Stop during it sends nothing (B L2), every way out before
  the service has it deletes the file, and `MarmaladeSynthService` sweeps
  `speak-*`/`cloud-audio*` files over an hour old at its start (Fa L11)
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
  strip-emoji → skip what the voice can't read (#295, "Readable text" under
  Preprocessing) → engine synth → ProsodyApplier → EffectChain → **watermark**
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
  export + SHA-256s in `tools/watermark/`; the exporter's per-node stack
  traces, with the export machine's paths, are stripped by
  `strip_traces.py`, #262, and `WatermarkAssetTest` pins the file's sha) into a direct buffer (heap-backed
  on Android: the 30 MB sit on the Java heap until ORT has parsed them) on first use
  or `warmUpAsync` (EngineWarmup, when an engine warmed), frees it via
  `release` when an EngineResidency sweep keeps no engine. ONE thread of its
  own (`watermark`), 2 ORT intra-op threads, spinning off. Hands out stages.
  Fail-open: a load or run failure, an Error (OOM) too, logs `E/Watermark`
  and the audio goes out unmarked (speech for a screen reader beats the
  label); a failed load stays failed, not retried per window. Debug knobs
  (`dev/engine-knobs.properties`): `watermark=off` for A/B runs,
  `watermarkThreads=<n>`, `watermarkFirstMs=<ms>` (> 0; else ignored).
- `Watermarker.kt` + `audio/SincResampler.kt` — the generator runs at 16 kHz; the
  app resamples engine rate → 16 kHz → engine rate itself with a port of
  torchaudio's default sinc resampler (one model for 24 kHz, VITS's 22.05 kHz
  and the low packs' 16 kHz; no 22.05 kHz export needed). (Its
  `kaiserBest` setting prepared Pocket voice clips, #229, until #241 removed
  every path from audio to a voice; the numpy port lives on in
  `scripts/pocket-bundle/make_voice_cache.py`.)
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
  0.34 s one stalled 0.39 s inside the sentence (every chunk-mode stall of
  #163's first rounds, measured on Kokoro, at fixed sample offsets). Debug knob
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
  first (the fallback's "partly heard" rule depends on it). **The first window
  is what 2.0.0's first sound costs over 1.3.4** (#353, B1 U1): on the 6a
  (R8 builds, warm, Pocket English, both orders) the engine's first audio came
  as early as 1.3.4's, then waited 41–169 ms for its first window to be marked
  before `audioAvailable`. Short and long texts pay it alike; the text work
  before the engine (speaker, rules, notices, chunk planning) is under ~20 ms
  on a 400-character text.
- **The engines allow for the marker's delay** (`engine/MarkingDelay`, in
  ChunkMode.kt, carried by `markedInOrder` while marking and by the
  Narrator's render job for on-device voices via `WatermarkPort`; absent =
  no delay, the pre-watermark behaviour). Each engine hands it to its
  `PlaybackHorizon` at a stream's start (`delayedBy`): `remainingMs` reads
  the cover ahead minus it, floored at 0 (its one reader, Kokoro's slice
  sizing, went in #209); `requestRemainingMs` stays raw, because chunk mode's `PieceGate` charges it
  to everything released instead (`holdMs(pipelineMs)`): each slice still to
  render arrives that much later, and a held piece starts that much after its
  release, so with nothing queued the delay cancels (the 6a A/B, round 3:
  charging only the slices held each piece ~0.35 s too long, with the same
  zero stalls). The delay is MEASURED (`MarkingLatency` in
  `Watermark`): from submit to first samples ready, for pieces that found
  nothing waiting, ignoring anything that waited for the model load; starts
  at 400 ms, jumps up to a slower sample, drifts down 10 % per faster one
  (0.36–0.72 s on the 6a with Kokoro rendering). Debug knob `watermarkPacing=off`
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
- **Voice samples (#204)** (`assets/voice-samples/`, one per offered voice,
  `scripts/voice-samples/`; `render.py prune` drops clips of voices that left
  an engine, or are withheld (#274), without re-rendering, #259) are files, marked when they were rendered: their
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
- **Screen-reader grace period (#266, 2.0.0 only; 2.0.1 deletes it)**:
  `data/ScreenReaderGrace.kt` + `engine/GraceWarning.kt`. Kitten
  (`engine/kitten/`), Kokoro and Kokoro German (`engine/kokoro/`), their
  phonemizers (`phonemizer/`, espeak-ng and Open JTalk over JNI,
  `app/src/main/cpp/`) and voice data (`data/Kitten*`/`Kokoro*VoiceCatalog`,
  never seeded) are restored verbatim from b530a547^; edits to them are
  limited to the removed `expressiveness` parameter. They are in
  `EngineRegistry` (dispatch, wrapped by `GraceWarning`) but in no
  `EngineCatalog`, picker, recommender or download list
  (`probeInstalledVoiceAssets` walks the catalog only). They're `warmable`,
  but `EngineWarmup` loads one only while a kept voice is on it
  (`protectedEngines(read(..))`; undecided = none, #306 L1): the warm-up at
  2.0.0's first start would otherwise load Kokoro for a user the decision
  then doesn't keep, whose files start-up deletes.
  - **Decision** (#342, Max 2026-12-05): `MarmaladeTtsApplication`, on every
    start while a grace engine is on disk, after Kitten Mini moves onto
    Kitten and before any retirement or deletion:
    `ScreenReaderGrace.updateAtStart` keeps (adding to the stored ones) the Kitten/Kokoro voices an
    alias, the default voice (unset = 1.3.x's Bella while Kitten is on
    disk, then stored: `defaultVoiceAtUpdate`) or system TTS's pick for one
    of the phone's other languages (`systemVoices`; English is the alias's
    or the default's) names, when a screen reader is on
    (`screenReaderOn` = `SpeechNotices.screenReaderOn`, the app's one check:
    touch exploration or a spoken-feedback service that explores by touch;
    Select to Speak doesn't count), the engine is on disk and no Pocket
    engine for the voice's language can speak (`decide`; `pocketSpeaks`: a
    1.3.x download, before v35, can't until updated, #241, so it doesn't
    count). Whether Marmalade is the default TTS engine no longer matters. No
    screen reader: nothing new is kept, so at the update the files go and the
    upgrade notice (`UpgradeReminder`) asks for the new engine; a screen
    reader turned off later ends nothing.
    #302G (Max 2026-12-01, "Keep Bella for them"): start-up passes the named
    voices through `withBellaWhenNothingSpeaks`, which adds Kitten's Bella
    while Kitten is on disk and none of them can speak (`emptyVoiceOf`: a
    1.3.x Pocket default or primary whose download predates v35), so
    `decide` keeps her for a screen-reader user and system TTS's stand-in
    (`SpeakerResolver.standIn`) reaches her; asked each start, so she
    drops once one of their voices speaks. Open questions are constants at the
    top of `ScreenReaderGrace` (lab `docs/design/a11y-grace-lab.html`).
  - **Kokoro only as Siwis (#267)**: `graceVoiceFor` maps every Kokoro voice
    to `SIWIS` (`ff_siwis`). Kokoro German's Thorsten (CC0, consented) stays
    Thorsten (`KOKORO_GERMAN_MOVES_TO_SIWIS = false`, Max 2026-11-27),
    screen-reader grace users only. `decide` returns the voices'
    own ids; `updateAtStart` stores them mapped and returns `Start.moves`
    (old id → Siwis), which start-up applies with `migrateRetiredVoices`
    BEFORE the retirements (a later start repeats a move whose Pocket
    can't speak, `retiresToSpeakingVoice`). Start-up seeds her voice row
    (`siwisMayBeKept`). `isKept` is false for every other Kokoro voice, so
    none is advertised; `liveVoiceId` speaks a saved one as Siwis unless its
    Pocket speaks. She reads `SIWIS_LANGUAGES` (Kokoro's, minus hidden
    hi/zh): system TTS counts her for each (`languagesOf`: availability,
    CHECK_TTS_DATA; `localeDefaultVoice` → `siwisFor` after any voice of the
    language, before cloud), and `GraceWarning`'s wrapper phonemizes her
    text in its detected language with the phone's as prior
    (`siwisReading` → `siwisPhonemization`): the request's language can't
    tell, Android stamps it with her fr-FR after setLanguage. The text rules
    follow the same choice (`GraceWarning.rulesLanguage`, called before
    `EngineProfiles.forUtterance` by the service and `NarratorPreparer`;
    review C M2), so English read by her keeps its English rules. The decision's
    system voices judge 1.3.x's voices as they were (`keptAsBefore`: a
    Kokoro voice 1.3.x still offered, which is all but `af_sky`: #171's
    retirements of Kokoro's English, Spanish, Hindi, Japanese and Mandarin
    voices never shipped, so 1.3.4 answered ja-JP with Alpha, #279; no Siwis
    fallback); later starts let
    her answer only the languages of the voices she replaced
    (`files/screen-reader-grace-siwis.txt`, `siwisLanguagesKept`), so a
    second phone language never starts or prolongs her period.
  - **Siwis: grace-period bridge only (#272, #274; Max 2026-11-27, option
    b)**: `SIWIS_CLEARED` stays true (the above). She keeps speaking for
    screen-reader users who already have Kokoro, and an alias, default or
    system-TTS request that names her still resolves to her (the alias editor
    and Speak show her name as the current voice), but no list offers her to
    pick: `pickableVoices` drops every removed engine's voice, and system TTS
    advertises her only on a grace device (`isKept`). Pocket French's Siwis is
    a held voice (withheld, #274). False:
    `enginesFor(false)` drops Kokoro (multilingual) from `ENGINES`
    (EngineRegistry no longer dispatches to it), `graceVoiceFor` maps nothing
    to Siwis, so no Kokoro voice is kept, moved, advertised or offered
    (`isKept`, `siwisMayBeKept`, `siwisFor`, `languagesOf`,
    `siwisLanguagesKept`) and its voices retire and its files go as for
    everyone. Kitten and Thorsten are unaffected, and espeak-ng's data stays
    while either is kept. `KOKORO_GERMAN_MOVES_TO_SIWIS` only applies while
    she is cleared, so Thorsten is never stranded. A device that kept her
    under a cleared build (an RC) drops her at the next start (`updateAtStart`
    filters the stored set to grace voices and deletes her languages file);
    the retirements then move what named her to French's first woman
    (Estelle; Pocket French's Siwis is withheld since #274). Every function depending on it takes `siwisCleared` defaulting
    to the const; tests pass it explicitly (or `assumeTrue` it, where a
    production entry point reads the const), so the flip is one line.
  - **Names (#278)**: the engines are in no `EngineCatalog`, so
    `ScreenReaderGrace.engineDisplayName` gives 1.3.4's catalog names
    ("Kitten TTS Nano", "Kokoro", "Kokoro German") to `VoicePathResolver`
    (Speak, its alias sheet, Aliases, the editor, Reader) and
    `EngineRegistry.displayName`; a Kokoro voice shows `bareName`
    ("Kokoro · Siwis"). Without it the UI and TalkBack showed raw ids.
  - **Storage**: `files/screen-reader-grace.txt`, one kept voice id per line
    (absent = undecided: a kept-looking voice still speaks then, unwarned;
    empty = no grace / over; present but unreadable = undecided for a
    request, and `updateAtStart` throws, so that start decides and deletes
    nothing). `isKept` reads it per request, like `canSpeakOnDisk`.
  - **Effect**: kept ids leave the retirement map (`allRetirements - kept`
    at start; `liveVoiceId` and `isRetiredOnDisk` per request, so system TTS
    advertises and speaks them), their engines' files and espeak-ng's data
    survive `RetiredEngineFiles` (`deletable(protectedEngines(kept))`).
  - **End**: each start intersects the kept set with what aliases, the
    default voice and the phone languages' system voices name, and drops a
    voice whose replacement speaks (`replacementSpeaks`, #342: a Pocket that
    speaks for each language it served; Siwis's are `siwisLanguagesKept`,
    French without them); empty = over, the normal retirement and deletion
    run. `isKept` asks `replacementSpeaks` per request too, so speech moves
    to the retirement at once after the install, before the next start
    deletes the files.
  - **Siwis's stand-ins (#359)**: start-up records what each alias (and the
    default voice, key `*default`) moving onto Siwis had,
    `files/screen-reader-grace-siwis-origins.txt` (`recordSiwisOrigins`,
    written before `migrateRetiredVoices(grace.moves)`). The record gives the
    alias its old voice's language (`PrimaryAliasRepository.languageOf` →
    `siwisOriginOf`), so Aliases, the primaries and `AppVoices` list it there,
    not as fr-FR. `endSiwisStandIns` (`RetiredEngines.kt`; at start after
    the grace moves and before the retirements, and in the install hook
    `engineFilesChanged`) moves an alias off her when its OWN language's
    Pocket speaks (`retiresToSpeakingVoice`, Max q1) or she is kept no more,
    to where that voice retires for everyone (`movableRetirements`: its
    language's Pocket by gender, English women Kathleen, men Alba; a hidden
    language's held retirement gives the Kokoro voice back), and records no
    card move. Siwis herself stays kept while a language she answers (a
    system voice) lacks Pocket. A record stays until its alias is deleted
    (or Kokoro's files are gone: `pruneSiwisOrigins`), not when the alias
    leaves her (#360 L1, L2): an alias put back on her (before #362 the
    alias editor saved the voice it opened with; it now follows its row,
    `AliasViewModel.followRow`, so this needs a race of milliseconds) moves
    again from the same record, and an install hook racing start-up's
    record-then-move can't drop it (the file's read-modify-writes share
    `originsLock`).
    An alias on her with no record is on her as herself, French (#360 M1):
    at the first decision a Siwis named as herself (alias, default or a
    system voice on `ff_siwis`) adds `fr` to her languages file, so English
    Pocket alone doesn't end her, and the alias moves to French's first
    woman when French Pocket speaks. Except (#360 L3, `unrecordedSiwisEnd`)
    while her languages file is non-empty and lacks `fr` (a phone that ran
    a build before #359, or an unreadable record): then it goes, when she
    ends, to the first language's Pocket woman, as before #359.
    `endSiwisStandIns` moves one on her as herself only while the stored
    grace file keeps her and French Pocket speaks (#362 M1): with no grace
    period (a 1.3.x user without a screen reader, alias or default on Kokoro
    Siwis) or once a start has ended hers, the retirements move it, to the
    same French woman, writing the card's `RetiredVoiceMove` and, French not
    downloaded, the `RetiredVoiceOrigin` behind "No voice · was Siwis"
    (#299). Moving it in `endSiwisStandIns` first had lost both.
    An alias leaving her there still named after her ("Siwis", "Siwis 2":
    the name #357's per-language alias gets) is named after its new voice
    (`nameOffSiwis`, #362: "Mahiro", "Mahiro 2" when taken); a name the user
    gave stays.
  - **Warning**: `GraceWarning.wrap` prepends `R.string.grace_warning`
    (`strings_grace.xml`, approved, all 8 locales, #287) + 500 ms of silence, same
    engine and voice, through the normal pipeline, when due (≥10 min since
    heard, not in a call). Heard = the request still not stopped 3 s (or
    the warning's length) after its first audio: engines render ahead of
    playback, so the request's job (`SpeechRequest`, set by
    `MarmaladeTtsService`, cancelled by `onStop`) is the signal; stored in
    `files/screen-reader-grace-heard.txt`. The warning is in the voice's
    language (Siwis: the phone's); a language the app doesn't translate
    speaks the English text read as `en-us`.
  - Kokoro's per-utterance language auto-detection is NOT restored: a kept
    Kokoro voice reads its own language (`EngineProfiles.forUtterance`
    narrows the rules by the voice's espeak code), Siwis excepted (above).
    `KokoroDirectEngine.spokenKey` speaks every key as Siwis (review L23);
    `KokoroGermanEngine` overrides it to keep Thorsten. The heard timer
    starts at the warning's first audio (review L6), so a render no faster
    than playback, stopped after `HEARD_AFTER_MS`, still counts.
- `engine/EngineRegistry.kt` — **the one `engineName → TtsEngine` table**
  (2026-09-29). Name narrowing (`knownEngineOrDefault`, `engineNameFor`,
  unknown → `DEFAULT_ENGINE`, English Pocket: a routing answer only, it may
  not be installed, and then system TTS answers "no voice yet"), system TTS's narrower set
  (`SYSTEM_TTS_ENGINE_NAMES`: developer-only engines never offered to other
  apps), `onDevice` (all but cloud: residency, native-handle release,
  "release all") and `warmable` (on-device minus developer-only). A new
  engine is added HERE; never write another `when (engineName)` dispatch.
- **Debug-only bench (`app/src/debug/.../devbench/`, issue #1 "B1", 2026-10-04)**:
  `EngineBenchService`, an adb-only
  foreground service (exported, guarded by `android.permission.DUMP`) that
  renders a sentence file through any engine to WAVs **without playing
  anything** and logs `B1Bench` lines (TTFA, RTF, load ms, PSS delta, thermal).
  It is in neither `EngineRegistry` nor `EngineCatalog`: the debug source set keeps
  it out of every release build, developer mode included. Usage in the
  service's file comment; tests in `app/src/testDebug/`. (Its Kokoro-7M
  student engine went with Kokoro in #209; lesson from it, issue #4: **a
  small student is only as good as the front end it was distilled on**,
  check that before blaming the model.)
  Streaming was prototyped here as dev engines (Kitten #3 "D1a", Kokoro #5
  "D1c", both engines gone). On the phone each generator call carried
  ~120 ms of fixed overhead, which is why streamed slices doubled up to 4 s
  instead of staying at 1 s (#5, #9). **Intra-op spinning helps a split
  (many short ORT calls) path only** (#5, measured on Kokoro: streamed first
  audio median 1.36 s → 0.94 s with spin; the unsplit model gained nothing);
  its CPU cost over a 6-minute screen-off read was +2.5%, within noise (#13).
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
  "Runtime"-style `.ort` of a QDQ graph (Kokoro's) won't load (selector replay
  error), so CPU runs use "Fixed" style with `--target_platform arm`; the
  8a flags LIGHT throttling at ~39 °C skin (`VIRTUAL-SKIN`), so the driver
  gates on that and requeues a run that ended throttled.
  `BenchDevice` holds the thermal line and foreground notice both bench
  services share. **Findings to know before touching an engine's
  session setup** (X1, Pixel 8a, measurement only; results lab
  `tts-training-research/x1-results-lab.html`):
  - XNNPACK keeps a separate weight copy per reuse of a shared layer
    (ALBERT: +280 MB against +35 MB on the plain CPU EP), and was slower than
    the CPU EP for all 21 models tried; with prepacking off it SIGSEGVs in
    ORT 1.26.
  - 4 intra-op threads ran Kitten's generator 1.8× faster than the 5 that
    `CpuClusterDetector` picked. **Why (#13 "C")**: a screen-off reader is a
    foreground service, and the 8a's `foreground` cpuset is CPUs 0–7 (the
    prime core, CPU 8, is only in `top-app`), so the 5th thread ran on a
    little core. The autodetect now leaves out a lone prime core when at
    least two other fast cores remain (`CpuClusterDetector.threadsFor`; a
    1 + 1 + 6 Snapdragon 765G keeps it, or it would drop to one thread);
    apps can't read `/dev/cpuset` (SELinux), so the rule is general, not a
    lookup. A policy with a placeholder `cpuinfo_max_freq` (under 100 MHz)
    is left out of the tiers (#309 L19); a single-tier phone still gets all
    cores but one (unmeasured on such a phone).
  - **Threads are always auto (#157)**: every engine takes its count from
    `engine/EngineThreads.forLoad`, which logs `intra-op threads N (auto)`
    (or `(debug knob)`) under the engine's tag at load. There is no user
    setting any more (Max, 2026-11-07: more threads were rarely faster, and a
    manual value let people slow the app down unknowingly); the debug-only
    `threads` knob below is the one override, for our benches. The old
    `intra_op_threads` DataStore key is dropped on the first start after the
    update by `data/RetiredSettingsMigration` (a DataStore `DataMigration`
    wired in `AppModule`; add any future retired key to its list; it also
    drops `baked_default_seeded`, unread since #112, #308). With the
    thread chips gone, Advanced settings holds only the developer toggle and
    the debug benchmark, so the Play release build (neither) hides the
    Settings → Advanced row (`AppRoot` passes `onNavigateToAdvanced = null`).
  - A fresh or idle process's first ~1 s of calls costs +40–85 ms each.
  - An arena shrink after each run halved Kitten's generator's peak RAM
    (#13 "B", `OrtRunAbort(shrinkArena)`; no engine asks for it since #235).
    Never in a 32-bit (armeabi-v7a) process: ORT builds no CPU arena there,
    and a run asking to shrink one fails with ORT_INVALID_ARGUMENT (every
    Kitten synth failed on those phones up to 1.3.4, #216, GitHub #45);
    `arenaShrinkList` drops the request there. Reproduce 32-bit on the 6a
    with `adb install --abi armeabi-v7a` (it runs 32-bit apps; the 8a can't).
  - **A/B in one APK (#13)**: debug builds read knobs from
    `files/dev/engine-knobs.properties` (`EngineDevKnobs`; the release twin
    returns null): `threads`, `chunkMode`, the `watermark*` knobs, `topAppHold=off`,
    `temperature` (every Pocket voice's sampling temperature, over its
    [locked level](#locked-levels-232)).
    `EngineBenchService --ez exit true` gives each run a fresh process and
    logs peak PSS, VmHWM, process CPU time and battery charge per run. Driver:
    `~/coding/scratch/lean-engines/bench.py`.
- **ORT's `session.intra_op_thread_affinities` ids are 1-based** ("6;7;8"
  = CPUs 5–7), found while tuning Kokoro's planner (#16, #25; removed in
  #209). Kokoro's planner study (int8 ALBERT, an English student encoder)
  stays in `~/coding/scratch/kokoro-planner-k16/` (README.md).
- **Retired engines** (`migrateRetiredEngines` in `data/RetiredEngines.kt`,
  every start, idempotent): retired engine → replacement with the same voice
  keys, listed in `MarmaladeTtsApplication`: the debug build's "Kokoro
  (streaming)" prototype (`RetiredKokoro.STREAM_DEV_ENGINE`, #13 "E") →
  Kokoro, whose voices the voice retirements then move on; Kitten Mini →
  Kitten; the Pocket developer twin → English Pocket. Aliases and the
  default voice move, the retired voice rows go. (The debug-only engine seam
  `BuildTypeEngines`, issue #9, listed no engine after #13 and was removed in
  #308; a future prototype would need a new one.)
- **Retired voices** (issue #19, cross-engine since #171): a voice dropped
  from a catalog goes in that catalog's retirement table, a
  `Retirement(target, fallbacks)` per retired id (`data/RetiredEngines.kt`;
  Pocket/VITS tables are plain id → id, wrapped there). The target may be on
  another engine; `Retirement.resolve(canSpeak)` takes the first of target +
  fallbacks this install can speak (`canSpeakOnDisk`: engine dir, a Pocket
  voice's own files, a VITS pack dir), else the target. There is no last
  resort since #235 (it was Kitten Rosie): with nothing speakable the target
  stands until its download (the 2.0.0 upgrade flow's setup; after a later
  update the voices-changed card names it, and the Engines tab has it, #270).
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
    `azelma`/`eponine`/`fantine` → `kathleen` (#160, consent; Mary until #269), WAVs left in the
    bundle, unread; mirrored per language engine by
    `PocketLanguage.retiredVoices`. Each falls
    back to the engine's default when the target can't be spoken (no latent
    in this build), but a woman's target never to a man's voice while the
    engine has a woman (`PocketLanguages.fallbackKeysFor`: the engine's own
    voices of that gender in its order, else its default; English: Kathleen,
    Jenny withheld, instead of Alba; Spanish: none since #385 withheld Rita (Andrea since #276), so its default, Javier; Portuguese has no woman yet, so its
    default, Cadu since #274 withheld Edresson, #259). On a language engine the VCTK three go to its first woman, not
    Kathleen, whom only English Pocket offers (#259). A library voice retiring to null takes each engine's
    default, so `sync_library.py` allows null only for a man's voice.
    `PocketEngine.voiceToRender` also maps a retired key itself
    (`PocketVoiceCatalog.liveVoiceKey`).
  - **No per-voice replacement table** (#269, Max 2026-11-27): most
    upgraders must download new Pocket engines anyway, so the 2.0.0 upgrade
    flow (#268, "Upgrade flow" under Navigation) is where people re-pick;
    these fallbacks still run at the update (Max 2026-11-28 9:25 PM: aliases
    on a removed voice fall back to a default voice, reviewed afterwards). Every Kokoro and Kitten voice
    goes by one rule, `genderRetirement(engine, gender)` (`RetiredEngines.kt`):
    the Pocket engine of its language, that engine's first voice of its gender
    (`PocketLanguages.fallbackKeysFor(...).first()`), else its default. English
    women → **Kathleen** (`PocketVoiceCatalog.ENGLISH_WOMEN_DEFAULT_KEY`), men →
    **Alba**; Japanese women → Mahiro (who leads Japanese since #269), men →
    Matsukaze (FM44 is withheld, #274); an engine with no voice of that gender
    gives its default (Italian men Paola, Portuguese women Cadu, German
    everyone Thorsten). Kokoro's `ff_siwis` (outside the grace period) goes by
    the same rule, to French's first woman, Estelle (until #274 she went to
    Pocket French's Siwis, now withheld). No
    fallbacks: since #241 a download speaks every voice its engine offers or
    (before v35) none, so another voice of the same engine never speaks where
    the target can't; the target stands until that download.
    `PocketVoiceCatalogTest` pins that the gender order gives Alba
    and Kathleen.
  - Kokoro and Kokoro German, removed in 2.0.0 (#209):
    `data/RetiredKokoro.kt` keeps the two engine ids and `KEYS`, every Kokoro
    voice key (the key's first letter is the language, the second the gender),
    retired by the rule above. Exceptions: `SAME_SPEAKER` (French Siwis and
    Kokoro German's Thorsten → the same people on Pocket) and Mandarin (all
    eight, men too → the VITS Chaowen pack, the one consented Mandarin voice).
    Until #269 this was `TARGETS`, a table of per-voice picks (#213's lab),
    the English ones onto Mary, Stephen and Ramone.
  - Kitten (`kitten-direct-v0_8`), removed in #235 (Max, 2026-11-18: no
    built-in voice; the reason, Max 2026-11-27: its voices' origin and their
    speakers' consent can't be confirmed. Its licence is clear, Kitten Nano's
    included, so licensing was never the reason): `data/RetiredKitten.kt` keeps the engine ids and
    `GENDERS`, retired by the rule above (women → Kathleen, men → Alba).
    Kitten Mini (`kitten-direct-mini-v0_8`, retired in
    1.0.0-beta.1) is first moved onto Kitten's ids by `migrateRetiredEngines`
    (`RetiredKitten.MINI_ENGINE to ENGINE`), then on to Pocket. A 1.3.x user
    who never picked a default voice was on Kitten's Bella; start-up stores
    Bella as the default (`ScreenReaderGrace.defaultVoiceAtUpdate`, while
    Kitten's download is on disk) so it moves to Kathleen with a card line,
    instead of the unset default turning silently into Alba (#269).
  - VITS (`VitsVoiceCatalog.retiredVoices`): the Norwegian NVCC pack (#160,
    consent); in #235 the Jenny (Dioco) pack → Kathleen (#269; Mary before), the x_low
    Ukrainian Lada → `uk-ukrainian_tts-medium#0`, and the other espeak-mode
    test packs (Icelandic ×4, Swedish NST, Kazakh ISSAI; NVCC too) → English
    Pocket's default (Alba since #269; the catalog keeps no gender for these
    developer-only speakers). `MarmaladeTtsApplication.deleteRetiredPacks` removes a
    copy left on disk (`VitsVoiceCatalog.RETIRED_PACK_IDS`), since no screen
    lists it.
  - Removed engines' downloads: `RetiredEngineFiles.delete(filesDir)`
    (`RetiredEngines.kt`; `RetiredKokoro.ENGINES + RetiredKitten.ENGINES`,
    minus a screen-reader grace user's protected engines, #266)
    deletes `engines/<engine>` and every `<engine>.*` sibling (the
    installer's `.tmp`, `.archive.tmp`, `.old`), and `deleteEspeakData` the
    `files/espeak-ng-data` tree 1.3.x unpacked; both run in
    `MarmaladeTtsApplication` on every start right after
    `deleteRetiredPacks()`, once the voice moves have run. Logs `deleted
    retired engine files: N bytes`; no UI text.

  **First voice (#235).** There is no built-in voice: a fresh install
  downloads one in setup. Speak offers no download at all (#270, Max
  2026-11-27: downloads start only in setup (onboarding, or its upgrader mode
  in the 2.0.0 upgrade flow, #268), on the Engines tab, or as opted-in
  automatic updates; #235's first-voice card on Speak, `FirstVoicePrompt`,
  and its `FirstVoiceDownloads` are gone). An upgrade from 1.3.x or earlier gets
  only the 2.0.0 upgrade notice (#268, "Upgrade flow" under Navigation).
  Since #267 a later upgrade posts `FirstVoiceNotification` when it finds no
  Pocket engine
  (`FirstVoice.pocketNeeded`; #235's "needs a voice" text with no voice at
  all, else the DRAFT `strings_pocket_notice.xml`), never a fresh install:
  `install/AppUpgrade` records the versionCode each start
  (`files/last-run-version.txt`, written atomically through a `.tmp`
  rename; no file + an existing database = 1.3.x; a file that doesn't read
  as a number = no upgrade, #312 L8)
  and leaves a pending notice that start-up's `postAfterUpgrade` takes once,
  after the grace start-up. Start-up posts it, not
  `service/PackageReplacedReceiver` (MY_PACKAGE_REPLACED, now only a
  wake-up; not exported since #312, which the system's broadcast passes): Android doesn't deliver that broadcast to a force-stopped app
  (6a, #267). A Pocket install by any route cancels it
  (`engineFilesChanged` → `cancelForInstalled`). **Engine missing**
  (#267/#269): `FirstVoiceNotification.engineMissingFor(context, language,
  engineInstalled)` is the one entry point for "speech failed: engine
  missing for <language>"; upgraders only (`AppUpgrade.wasUpgraded`), the
  language's own Pocket (`FirstVoice.pocketEngineFor`: never English in its
  place, nothing for hidden hi/zh or a language Pocket doesn't speak), the
  same notification id, updated, rate-limited (same engine 6 h, another
  1 min; kept in `files/engine-missing-notice-at.txt`, review M1; the
  upgrade notice counts), and nothing at all while
  the 2.0.0 upgrade intro is due (`AppUpgrade.introPending`, #287: the
  upgrade notice stays until the user has been through the intro). Its text
  is approved, all 8 locales (`strings_pocket_missing.xml`, #287). System TTS calls it from
  `onIsLanguageAvailable` (unsupported: setLanguage only queries such a language,
  through `onGetDefaultVoiceNameFor`), never from `onLoadLanguage`, which
  Android calls from `onCreate` with the phone's language (review M1),
  "no voice installed", and a Pocket voice whose engine isn't installed.
  The notification names `FirstVoice.engineFor(system language)` (Pocket
  for it, else English Pocket) and has no button: its tap
  (`FirstVoiceNotification.ACTION_OPEN`) starts MainActivity through the
  non-exported alias `app.marmalade.tts.FirstVoiceEntry` (the reader's #128
  pattern), which opens the Engines tab (`AppRoot`'s `openEnginesRequest`)
  and downloads nothing (#270: Max's RC started Pocket's download when he
  tapped it). The tap carries the offered engine (`EXTRA_ENGINE`, read by
  `FirstVoiceNotification.engineToShow`, catalog engines only) and Engines
  shows it (#300, `EnginesScreen(focusEngine)`): On-device, "Show more"
  opened if it waits there (`enginesListPlace`), scrolled to, again if the
  list reorders (the recommendation's back-to-top scroll is skipped
  meanwhile), until the user scrolls the list (any scroll but the screen's
  own, so a screen reader's too), taps "Show less" or leaves it. No
  highlight: the app has no such pattern. The 2.0.0 upgrade notice is the exception: its tap opens the
  upgrade flow ("Upgrade flow" under Navigation). No
  relay to another engine and no unasked download (Max, 2026-11-18):
  TalkBack on Marmalade with no voice is silent until then.

  **Speech notices (#302, Max 2026-11-30; `service/SpeechNotices.kt`).**
  `SpeechNotices.decide` is the one place that says which notice a
  *speech attempt* gets: a system-TTS `onSynthesizeText` with text (blank
  requests, `onIsLanguageAvailable`/`onLoadVoice` and in-app speech don't
  count; in the app the intro shows and #294 marks the alias). It reads
  only what's needed: one stat call (`introPending`) when nothing can be
  due; the screen-reader check and the shade (`activeNotifications`, by id)
  only while something could post: not for a fall-back whose notice isn't
  due, nor for a screen-reader user while the intro is due (shortcuts to
  `decide`'s answer). The service calls it inside `runCatching`: a notice
  that throws never costs the speech. Release logs show posts only ("nothing
  posted" is Debug).
  - **Upgrade notice comes back (#302A)**: while `AppUpgrade.introPending`,
    an attempt by someone without a screen reader re-posts
    `postUpgradeNotice` (id 235) when it isn't in the shade (swiped away,
    rebooted): a new post, so it alerts. While it shows, nothing at all (no
    re-post, so no update and no sound). Screen-reader users: no re-post
    (start-up's one post, and a grace user's ten-minute `GraceWarning`).
    Nothing else posts while the intro is due.
  - **"<alias> has no voice" (#302B)**: `resolveSpeaker` puts the alias
    asked to speak in `SynthParams.emptyAlias` when `emptyVoiceOf` says
    it can't and nobody stands in for it (`SpeakerChoice.empty`; a
    deliberate pick of another voice doesn't count). It speaks and fails.
    Own id (`EMPTY_ALIAS_ID` = 302), same "Voice setup" channel; extras carry
    the alias id and voice. Newly shown: alerts. Showing for that alias:
    nothing. Showing for another: re-posted naming the new one, silent
    (`setOnlyAlertOnce`). Screen-reader users: once per alias, checked
    before the change to another alias (two apps on two empty aliases
    can't swap it for ever); not again after a dismissal until the voice
    speaks again (`cancelIfSpeaks` drops its line) or the alias is fixed or
    deleted (`files/empty-alias-notice-told.txt`, "<alias id> <voice id>"
    lines). Not while the intro is due. An alias whose voice is
    `EmptyVoice.NotDownloaded` on an engine Engines lists (`downloadEngineFor`,
    without developer mode) gets what its card offers instead (#354 U5): the
    card's reason ("Pocket TTS French isn't on this phone",
    `alias_empty_not_downloaded`) as its text, and a "Download" action; both
    it and the tap open Engines on that engine (`openEnginesTap`). Its extras
    still name the alias, so an install takes it down. #302C's "is speaking
    for" does the same; a failed voice's notice never. It replaces engine-missing for that request
    (`engineMissingMayPost`), except with no voice installed at all, where
    engine-missing's Engines tab is the fix. Tap: `ACTION_OPEN_ALIAS` +
    `EXTRA_ALIAS_ID` through `FirstVoiceEntry` (`aliasToOpen`) →
    `AppRoot`'s `openAliasRequest` → the Aliases entry's `OPEN_ALIAS` →
    `AliasScreen` opens that alias's editor (`openAliasStep`: an alias since
    deleted leaves the user on the list; an editor holding unsaved edits is
    never replaced; the voices-changed card's "Choose another voice" goes
    through it too, #312 L11). It (and #302C's) goes when the voice it named speaks
    after an install (`engineFilesChanged` → `cancelIfSpeaks`), and when the
    user saves that alias with a voice that speaks, deletes it, or removes
    an app's route to it (`AliasNotices`, injected into `AliasViewModel` and
    `AppRoutingViewModel`). Strings DRAFT, all 8 locales
    (`strings_empty_alias_notice.xml`).
  - **Stand-ins (#302C, #302E, #319)**: a system-TTS request whose alias can't
    speak gets a stand-in, always on-device: `SpeakerResolver.standIn`, rows a
    to e of its KDoc (`SynthParams.fellBack` = from alias, to name).
    An installed voice comes from `languageStandIn`: `TtsLocales.defaultVoiceFor`
    over `installedVoices()`, so hidden, withheld, unreleased and undownloaded
    voices are out; engines limited to `EngineCatalog.visibleTo(flavour)`
    plus the screen-reader grace engines, so a grace user's kept Bella
    counts; the old voice's engine first, then the main alias's, then catalog
    order. It speaks with the empty alias's speed, effect and pause. Last, a
    screen-reader grace user's kept voice in any language (`graceStandIn`:
    one of the language, then one that reads it, Siwis's set, then Bella),
    reading the text's language (#306 L10; Max 2026-11-30: grace accents are
    acceptable). With none, the request fails with "has no voice". An alias
    whose voice failed before any audio, a cloud provider's call or an
    on-device engine that wouldn't load (q11), gets its own wording (#371,
    `FellBack.failed` = `FailedVoice.CLOUD` / `ON_DEVICE`,
    `SpeechNotices.failedVoiceNotice`): "Cloud voice for Nova failed" or
    "Offline voice for Nova failed", text "Alba spoke instead.", unless the
    phone was offline (`NetworkState.looksOffline`, #317). With nobody to
    speak for it (no stand-in, or it failed too) the request still fails,
    the same title with "Nothing else could read it." (`speakInstead`'s not-closed
    `Instead`, #354 F3), on the failed voice's clock; not offline, and not
    for an alias whose "has no voice" posted (`emptyAlias`). The warning on a Kitten voice reads its English text as English
    whatever the request's reading (`warningReading`). A grace voice standing
    in is wrapped by `GraceWarning` like any of its speech, so the spoken
    ten-minute warning still plays first. A stand-in posts a silent
    notice (`FELL_BACK_ID` = 3021, `setSilent`: no sound, no vibration; the
    channel never heads-up), "<stand-in> is speaking for <alias>" (a voice
    by its display name), at most
    once per `FELL_BACK_INTERVAL_MS` (6 h) across all aliases, last time in
    `files/alias-fell-back-notice-at.txt` so a restart keeps it (a cloud
    failure's on its own clock, `files/cloud-failed-notice-at.txt`, review
    L21); one at a time; tap opens the alias like #302B's. Screen-reader users get the
    same and no spoken warning (Max: no doubled speech). Not while the
    intro is due. Strings DRAFT, all 8 locales
    (`strings_alias_fell_back_notice.xml`).
  - **"Marmalade TTS couldn't read some text" (#295, Max 2026-12-02)**: a
    request whose text had letters and whose voice (the one that finally
    spoke) could read none (`PreparedText.unread`). Silent, own id
    (`UNREAD_ID` = 295), own six hours whichever language
    (`files/unread-text-notice-at.txt`, written *before* posting, and nothing
    posts if it can't be: TalkBack may read the notification through this
    engine, and in a language the voice can't read that could go round for
    ever). Order in `decide`: the intro, "has no voice", this, then "is
    speaking for", which a request nobody could read never posts or uses up.
    Never for partly skipped, blank, emoji-only or punctuation-only text, nor
    in-app speech. A screen reader also hears #327's no-voice line (under "Who
    speaks"); the notice posts as for anyone. The language is the text's (`lang/UnreadLanguage.kt`, null
    unless the text settles it; not `LangDetector.script`, which answers "hi"
    for Marathi), never the request's; Latin letters never settle it, so for
    text nobody may read (`Speaker.Nobody`) the resolver's clear language
    (`SpeakerChoice.unreadLanguage`: the 30-letter rule, Latin text only, #354
    F1) is named instead. Spoken languages are the on-device voices' only:
    a cloud provider's catalog voices (Venice's Kokoro lists Hindi ones)
    speak only through an alias (#354 F2). `unreadAbout`: no voice in this
    flavour's `EngineCatalog.visibleTo` (hidden languages included) →
    "isn't supported yet"; one it lists → the download offer, whose tap shows
    that engine on the Engines tab; unclear, or a voice for it installed →
    the plain text; the other taps open the app. Not posted while
    engine-missing (235) offers the same download or did within its own 6 h
    (`FirstVoiceNotification.offers`; its extras carry the engine). Fresh
    installs get it, the offer too: `OFFER_DOWNLOAD_ON_FRESH_INSTALLS`, asked
    of Max. Strings signed off (Max 2026-12-08), all 8 locales (`strings_unread_notice.xml`, #376).
  - **"Looks like you're reading Italian" (#334, Max 2026-12-05)**: the
    download hint. `SpeakerResolver.downloadHint` (asked in `resolveSpeaker`,
    carried as `SynthParams.foreignLanguage`) names the language when the text
    is clearly (`clearLanguage`, the 30-letter rule, measured against the
    reading voice's language) in any other language the detector names
    (en es fr de it pt nl by letters and words, ja zh hi by script; #339: no
    fixed list, English included), in letters the reading voice reads
    (`readsAny`: a Japanese voice reads Latin, so English on a Japanese-only
    phone gets the hint; kana under an English voice isn't read, #295's
    notice instead), and no alias (cloud or voiceless included) or installed
    voice speaks it; it never changes who speaks, and is null for Nobody, an
    empty alias and the grace any-language voice. Whether an engine exists is
    `offerFor`'s question below (zh and hi: none in 2.0.0, so no hint). `clearLanguage` keeps its last
    answer, so the hint's question is usually free. Posted only when the
    voice spoke something (not unread text), last in `decide` (any other due
    notice takes its place; "is speaking for" within its six hours doesn't).
    Silent, own id (`HINT_ID` = 334), own six hours across languages
    (`files/download-hint-notice-at.txt`, mirrors #295's limiter, written
    before posting). Not when: the language is in
    `SettingsRepository.downloadHintMuted` (DataStore
    `download_hint_muted_languages`; unreadable settings = not posted), the
    engine or its pack is downloading, unpacking or on disk
    (`EngineInstaller` state), this flavour's catalog has no engine for it
    (`offerFor`, shared with #295's offer), or engine-missing offers it. Tap:
    `openEnginesTap` on that engine. Button "Don't remind me for <language>"
    → `DownloadHintReceiver` (Hilt, not exported, `goAsync`) via
    `hintMuteRequested`, which takes the notice down; an engine install takes
    it down too (`cancelOfferOf`). One log line per post or suppression
    (info once per language and reason in a row, then debug: a screen reader
    repeats it per utterance), never the text. A suppressed hint asks only
    its own file, the catalog, the settings and the installer, before any
    binder call; `resolveSpeaker` guards `downloadHint` so it never costs
    speech. Strings signed off, all 8 locales
    (`strings_download_hint.xml`).
  - **"Screen reader on"** = `SpeechNotices.screenReaderOn`: touch
    exploration, or an enabled `FEEDBACK_SPOKEN` service that can explore by
    touch. Not Select to Speak (review L22, as `NoVoiceLine.screenReaderOf`);
    the grace decision keeps its own test (`ScreenReaderGrace.screenReaderOn`).
  - **Channel**: all use `first_voice` ("Voice setup"),
    `IMPORTANCE_DEFAULT`: sound and a status-bar icon, no heads-up.
    `FirstVoiceNotification.canShow` is the one check before any of them:
    notifications on for the app *and* that channel. With either off,
    nothing posts and nothing is recorded as shown: no six-hour time, no
    "told" line, no `lastMissing` (#318; `notify` to a blocked channel
    "succeeds"). Android
    can't raise an existing channel's importance, so heads-up would need a
    new channel id; not done.

  **No download without a tap; automatic updates opt-in (#270).** The only
  places a download starts: onboarding's "Install selected", the Engines tab
  and engine pages, and `install/AutoUpdates.kt`. AutoUpdates runs with
  `SettingsRepository.autoUpdateOnWifi` on (off by default) and
  `NetworkMeter.unmetered` true (default network NOT_METERED, NOT_ROAMING,
  VALIDATED, not cellular; VALIDATED since #307 L11, so a captive portal's
  Wi-Fi doesn't start a download that can only fail): it updates each installed `InstallState.Outdated` engine
  bundle and voice pack in turn (never a hidden language's, #307), never anything not installed (each target is
  re-checked right before its turn, so one removed or updated meanwhile is
  skipped), once per process per catalog sha, and cancels its running update
  when either goes false. It installs through `EngineInstaller.update(name,
  isPack, InstallStop)` and stops with `stopUpdate(stop)`, which cancels that
  install alone (#307 M1): a user's Update tap queued behind it goes on,
  where `cancelInstall` would stop every install of the target. The stop is
  read by the install's ticket, so a stop before the install starts counts;
  the cancel joins the install's clean-up. A stop keeps the stamped partial
  (`InstallTicket.userCancelled` is false), so a Wi-Fi blip loses no progress
  and the next unmetered spell resumes; a user's Cancel deletes it (#313). A download that fails on the
  network after the app left the screen (#313 M7b: Android's freezer stalls
  the socket and the read times out on thaw) isn't a try either: the stop
  carries `backgrounded` (`AppVisibility.backgroundedSince(mark)`, from
  `ActivityVisibility`, registered in `MarmaladeTtsApplication.onCreate`;
  true when no activity is started or one left since the mark, a rotation
  excepted), and the pipeline then returns `InstallInterruptedException` (a
  subclass of `InstallCancelledException`), keeps the partial, deletes the
  scratch dir and publishes the disk state, so no Failed card shows for an
  update the user never started. Only a connection loss counts
  (`isConnectionLoss`: a timeout, socket error, DNS failure or TLS failure
  (`SSLException`, #349) in the cause chain); an HTTP error status, a full disk or a sha mismatch stays a
  failure, so a persistent server error is still tried once, not refetched
  on every Wi-Fi spell. AutoUpdates itself (Fa L25) doesn't count a
  connection loss as a try even with the app on screen (that one still shows
  Failed: a Wi-Fi drop reaches the socket before the network change), and
  retries a cut-off download every `RETRY_MS` (15 min) while the network
  stays allowed, at most `MAX_CUT_OFFS` (4) times per process. **An
  automatic update never cuts speech off** (Fa M10, R3 review M1): a target
  whose engine is `EngineResidency.inUse` (a synthesis holds it: TalkBack
  per utterance, a reader session for the whole article, Speak) isn't
  started, and the final swap goes through `InstallStop.swapIfIdle` →
  `EngineResidency.swapIfIdle`, which never waits: idle, it marks the engine
  `evicting` in the same locked section and runs the renames and the release
  (a synthesis starting then waits in `awaitRelease` and loads the new
  files); in use, the install returns `InstallDeferredException`, the old
  engine stays, and the verified archive is kept (deleted only after a swap)
  so the retry every `RETRY_MS` swaps from it without the network. Only AutoUpdates' stops
  carry it: a user's download that fails stays Failed with Retry (which
  resumes), since onboarding's Installing step has no Retry for a
  NotInstalled row and couldn't continue. Nothing holds the process during a
  download (no FGS); #313's report weighs the options. Started from `MarmaladeTtsApplication`. `AndroidNetworkMeter` needs
  `ACCESS_NETWORK_STATE`, declared by the app since #270 (Max chose that over
  DownloadManager); without it, it would report metered for good. The
  switch ships in two places (Max, 2026-11-28), both writing the one
  setting: Settings' "Updates" row (`UpdatesSection`) and setup's engine step
  (`AutoUpdateRow` in `OnboardingScreen`, under the engine list). Settings
  shows the approved title (`auto_update_title`) under its label, setup the
  short `onboarding_auto_update` ("Update automatically on Wi-Fi", #367, so
  it fits one line); Settings keeps the long one because its "Updates"
  header doesn't say what updates (`strings_auto_update.xml`, all 8 locales).

  The voices-changed card (`ui/screen/VoiceChangeNotice.kt`) names what a
  waiting voice needs, and that the Engines tab downloads it (no Download
  button since #270; it shows the progress of one started there), by
  `voiceChangeDownloadKey`: a VITS voice's pack
  (`EngineInstaller.installPack`; the VITS engine is only its packs, so an
  installed English pack doesn't bring Chaowen), else the engine. An
  intended voice whose engine is installed but lacks the voice (an old
  Pocket without Kathleen) gets a plain line and no download. A move whose old
  voice's engine left the app (Kitten, the #235 VITS packs:
  `leftWithItsEngine`) carries `VoiceChangeReason.ENGINE`: its own body line
  ("no longer includes the engine some of your voices used"), never worded
  as a consent removal.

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
  off, English only till then; in no release yet: `VoiceChangeViewModel.SHOWN`
  is false in 2.0.0 (#359), so the screens' `shown` flow stays null whatever
  writes the record, a grace period's end included; the record is still
  kept and `ui` computed for #289): at the top of Speak and of the Aliases tab,
  one `VoiceChangeViewModel` each over the same record, so OK on either
  clears it. `voiceChangeNotice` (`VoiceChangeNotice.kt`) decides the lines:
  a move stays only while its alias (by name) still uses the replacement,
  and the default voice gets a line only when no alias line names the same
  voice (Speak keeps the default voice on the applied alias's). Nothing
  clears the record but OK: start-up writes it before moving the aliases, so
  a screen reading in between sees moves no alias uses yet. A move onto
  another engine that isn't installed adds that engine's download (size
  first, then the installer's progress); a move within an uninstalled engine
  doesn't. A move on a fallback whose `intended` engine is missing (#171)
  names both voices and offers the intended
  engine, saying the voice speaks meanwhile; the install's hook then moves
  the voice on and the line follows the rewritten record. "Choose another voice" opens the alias's editor with the picker
  up (from Speak via the Aliases entry's `savedStateHandle`
  `chooseVoiceFor`), or Voices for the default voice. With no primary,
  English system TTS defaults to `PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID`
  (Alba since #269, Mary before; one constant, Max's pick, the app-wide
  default voice since #235; `ENGLISH_WOMEN_DEFAULT_KEY`, Kathleen, is
  English's default for women).
  The installer's Pocket layout
  check requires the speaker projection and no voice encoder (#241). Consent rule: a shipped voice needs its speaker's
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
- **Which Pocket voices an install can speak** (#44, #241): since #241 a
  voice is speakable when the APK has its latent and the download its
  speaker projection (`engine/pocket/PocketVoiceFiles.kt`, `has` →
  `PocketVoiceLatents.has`); a download can't lack single voices any more,
  and one from before v35 speaks none. `PocketEngine.voiceToRender` speaks a
  request for a voice it can't speak with the default voice, logging once per
  voice, and system TTS (`MarmaladeTtsService.advertisableVoices`, shared
  with CHECK_TTS_DATA) lists only `PocketEngine.installedVoiceKeys()`. The
  in-app lists do the same (#45): `probeInstalledVoiceAssets` fills
  `InstalledVoiceAssets.pocketVoices` from `EngineInstaller.pocketVoiceKeys()`
  (and, since #175, `pocketLanguageVoices` per language engine from
  `pocketLanguageVoiceKeys(engine)`), and both surfaces share
  `PocketVoiceFiles.isOffered`: only a voice its engine's catalog offers
  today, so a retired or withdrawn row Room still holds after an upgrade is
  never listed. Tests model a voice the build has no latent for by narrowing
  `PocketVoiceLatents.keys` (only tests write it).
- **Each voice only on its own language's engine** (#259, Max 2026-11-23,
  for 2.0.0): **one rule, `SharedVoices.offers(voice, engine)`: a voice's
  engine is the language its reference clip is recorded in** (Max's standing
  heuristic: a voice's cloning reference clip must be in the language of its
  target engine). An accented speaker recorded in English is an English
  Pocket voice (Ramone); Rita, a Spanish speaker, is Spanish Pocket's (withheld since #385); Alba is
  English Pocket's alone; a voice whose language has no Pocket engine (the
  Bulgarian, Danish, Greek… library voices) is offered nowhere, though its
  latent and credit still ship until a sync drops it. **Why** (Max): we take
  great care that each voice clones properly, so what the app produces really
  is the consented person's voice; on another language's engine a voice may
  not clone well (a wrong accent, not sounding like them), which would
  misrepresent the person and defeat the purpose of consent. It also means
  each voice is checked on the engine it actually runs on, and each engine can
  be tuned for its own voices. Everything follows from `offers`: the lists
  (`forEngine`), `isShared` (false for all, so `TtsLocales.pocketVoiceKeyOf`
  keeps no voice across languages), each engine's default and gender fallbacks
  (`PocketLanguages.defaultVoiceKeyFor` / `fallbackKeysFor`, below), the
  retirements, the roster's `plan.py` `offered`, and the generators
  (`sync_library.py`'s `add` refuses a voice in a language no engine speaks,
  reading the engines from PocketLanguages.kt; config.json's `kept` records
  each kept voice's clip `language`, checked against its manifest, instead of
  the old per-voice `bundles` list; `render.py prune` drops audition samples
  of voices an engine stopped offering). Saved selections don't dangle:
  `SharedVoices.ownLanguageRetirements` retires every voice an engine stopped
  offering on that engine to its fallback for the voice's gender, so
  `migrateRetiredVoices` moves aliases and the default voice, `liveVoiceId`
  and `PocketEngine.voiceToRender` (Small Pocket's ids too) speak a request
  for it the same way, `canSpeakOnDisk` counts a Pocket voice only where its
  engine offers it (a retired id still has a latent), and
  the voices-changed card lists the move with its existing removal wording
  (Max's choice until he reviews the card's copy). Before #259 such a voice's
  row was only pruned, and the engine spoke its default with the alias still
  naming the dead voice. The one released case is English Pocket's Rita
  (offered there since v27) → Kathleen (Mary until #269); the Pocket languages were unreleased.
  **Reopening cross-language use** (wanted after 2.0.0, per voice x engine
  with evidence from the voice roster, #225): change `offers` alone. The
  accent-region and related-language ordering tiers, the pickers' accent note
  (`VoiceAccents`) and `pocketVoiceKeyOf`'s voice-keeping are kept, dormant,
  for that; tests check the tiers through `SharedVoices.order(engine) { _, _ ->
  true }`. **Hindi has no speakable voice on this branch** (its only voices,
  Rasa, are withheld until #200/#256 bring SYSPIN's):
  `SharedVoicesTest.HINDI HAS NO SPEAKABLE VOICE` says so; Hindi is hidden
  meanwhile.
- **Only cleared voices ship** (#274, Max 2026-11-27): a voice data-curator
  doesn't mark `ready` is out of the build, one switch each, not deleted.
  config.json's `withheld` is the switch (every `held` library voice and
  every non-ready `kept` voice must be in it, the sync checks); the sync
  writes it as `VoiceLibraryData.withheld`, and `SharedVoices.offers` is
  false for it on every engine (but a hidden language's: hidden Hindi keeps
  Rasa's rows so a request on one fails as not installed, #264), so lists, defaults, fallbacks, system TTS
  and the seeded rows drop it (the fingerprint includes the set, so the
  reseed's `pruneWithdrawnPocketVoices` deletes its rows), and
  `ownLanguageRetirements` moves an alias, default or app request on it to
  the engine's first voice of its gender, else its default, with the
  voices-changed card's removal wording. `repack_latents.py` drops its
  latent, `render.py prune` its audition sample, the sync its
  `pocket-voices.md` row; `LicenseCatalog` skips it (`shipped`). Held in
  2.0.0: aiste, aurelie, cll, edresson, edvardas, iago, mic, nic, oleksa,
  regina, sabela, sharvard_f/m, siwis, stoma_f/m, vladas (library, `held`)
  and fm44 (kept); Jenny, Ritsu and Rasa were already withheld and are now
  offered nowhere too. Clearing one: drop its `withheld` (and `held`) entry,
  resync, `build_latents.py` and the roster's gains on the build machine,
  render its sample. Portuguese's featured Edresson went, so its default is
  Cadu (first in rank).
  **A clone Max rated "no" is withheld too** (#276, Max 2026-11-27: his
  native-voices-lab ratings, `~/labs/_state/native-voices-lab.json`
  `voices.<key>.clone`, are rulings): a96a, andrea, antoine_vala, breaking_1,
  davefx, enrique, faber, flemishguy, javert, jeff, john_triguero,
  richard_cuban, rony, tugao (latents 50 -> 36). Three rated "no" ship, the
  documented exceptions in config.json's `_withheld_note`: Kathleen (rated on
  an older clip; ref8 kept) and Kurage and Ei (rated on the stock Japanese
  engine; cleared on the #154 fine-tune). Offered in 2.0.0 (shown names; key in brackets where it
  differs, "Display names" below): English Alba,
  Kathleen, Lukas (ramone); German Thorsten; French Estelle, Julien (2181), Erick;
  Spanish Javier (zerocool), Chujus; Portuguese Cadu; Italian
  Paola; Dutch Alex, Nathalie; Japanese Mahiro, Kurage, Ei; and since #283 (Max 2026-11-29, data-curator
  23d7164, its release list's `offer` column) English also Ethan (brokenhypocrite), Mitch (dwp),
  Robert, Toby (sp46) and Tyler (youfied), after Lukas in library order: 21 voices. #385 (Max's final
  listening pass) withheld Greggy, Nicolas (ssa150803), Ronnie and Pim (2026-12-09, data-curator dc35130),
  then Bertram (midlands_bedfordshire_dialect), Manahen, Matsukaze, Rita and Yesid (round 2, 2026-12-10,
  data-curator 21b1ec8, 821d4a4); their latents, gain rows and temperature locks left with them (clearing one: drop its withheld
  entry, resync, rebuild the latents, rerun temperatures.py, which skips withheld voices, and the gains), and
  start-up moves their aliases like any withheld voice's (Greggy's and Bertram's to Alba, Nicolas's to Julien,
  Spanish ones, Rita's included, to Javier, Dutch's to Alex, Matsukaze's to Mahiro). Max picked Javier as
  Spanish's default (2026-12-10: `DEFAULT_VOICE_KEYS`, config.json `featured`), so he leads Spanish and is
  also its first man. Round 2 also locked Estelle at 0.7
  (temperatures.py `LATER_PICKS`) and gave Chujus a gentler gain on Spanish, 7.3 dB instead of the solved 12.2,
  so the limiter barely works (gains.py `PICKED_GAINS_DB`, about -18.3 LUFS); both preview live
  (`VoiceSampleSet.EXCLUDED`) until re-rendered. Spanish has no woman, so its women get its default, Javier;
  Dutch and Japanese have no man, so their men get their default (Alex, Mahiro); Japanese is the one language
  with a second woman. `ClearedVoicesTest` pins the lists and targets. The latent golden voices are alba,
  kurage and mahiro (Javert's rows, and Hindi's projection only he fed, went in #276; Matsukaze's in #385,
  Kurage and Mahiro still feed Japanese's projection; Mahiro's rows are her v34 `.emb` values, which latent x
  projection matches to 1.5e-7).
- **Display names vs published names** (#381, Max 2026-12-08, the voice-names lab, his picks and
  q1-q5 in `~/labs/_state/mtts-voice-names.json`): donors published under a handle, a code or a
  description show a human name; the credits keep the published name. Keys never change (they are
  attribution, #271), so aliases, defaults and app choices keep their voice. Through the sync only:
  config.json's `name_overrides` (key -> shown name: 2181 Julien, brokenhypocrite Ethan, dwp Mitch,
  midlands_bedfordshire_dialect Bertram, sp46 Toby, youfied Tyler, ssa150803 Nicolas, zerocool Javier,
  robert Robert) and `published_names` (the published name where data-curator's `display_name_proposed`
  already shortened it: ssa150803 -> SSA150803; otherwise the published name IS `display_name_proposed`).
  The sync writes `SharedVoice.publishedName` when it differs from `displayName`; `LicenseCatalog.creditName`
  prints "<published> (shown as <name>)" when they differ beyond letter case (Max's q3; robert stays
  "robert") and pocket-voices.md does the same (`credit_name`), which also keeps "Midlands Bedfordshire
  Dialect" with Bertram (data-curator's ask, Max's q5). **The lists sort by the published name**
  (`sync_library.py`, q2): a rename moves no voice, and so no language's first man, its men's fallback
  (Spanish Chujus, French 2181; `VoiceNamesTest`). Greggy and Chujus keep their names (Max). The
  renamed voices' audition samples said the old name (or, for the five English handles, didn't exist),
  so the eight are in `VoiceSampleSet.EXCLUDED` and preview live until `render.py emulator --only`
  renders them; the 2.0.0 store shot 05 (the English list) is reshot after the rename.
  **Lukas** (#385, Max 2026-12-09): ramone, shown as Ramone since 1.x, shows as Lukas; data-curator's
  `display_name_proposed` is Lukas (600da3b) and config.json `published_names` gives floyd2026, so the
  credits print "floyd2026 (shown as Lukas)". Accent en-DE unchanged, no nationality claimed. Sorting by
  floyd2026 would move him after Mitch, so config.json `sort_names` (ramone -> Ramone) keeps his place
  (`sync_library.py`; `VoiceNamesTest`). Unlike #381's voices he had aliases named after him: start-up's
  `renameAutoNamedAliases` (`data/VoiceRenames.kt`, `RENAMED_VOICES`), once per renamed voice
  (`SettingsRepository.voiceRenamesApplied`), renames a Pocket alias on him still called "Ramone" (or
  "Ramone 2"...) to "Lukas", unique among the aliases, and leaves any other name; it runs before
  `EngineAliasRepository.ensure`, whose `untouched` check compares an alias's name with its voice's.
  His sample said the old name, so he is in `VoiceSampleSet.EXCLUDED` (#384 re-renders the renamed).
- **Consent trail** (#276, Max 2026-11-27: data-curator curates the voices;
  the app makes no consent or clearance judgment): what ships is exactly
  the `ship` rows of data-curator's release list (config.json's
  `release_list`, `research/release-2.0.0-voices.tsv`, read at its HEAD) that
  the app carries. `sync_library.py` stops on a shipped (not withheld)
  library or kept voice without a ready manifest and a `ship` row, and
  writes each one's `record` as `VoiceLibraryData.consentRecords`;
  `ConsentTrailTest` checks every voice any engine offers, in either
  flavour, has one, and that the trails are exactly the APK's latents.
  config.json's `consent_exceptions` (key -> the trail in words) is for a
  documented exception without a record; empty: Gaijin isn't in the app
  yet, and when it lands its entry reads "Max's own recording (Max is the
  speaker)" until data-curator's private record lands (also add its key to
  `ConsentTrailTest.documentedExceptions`). data-curator's release list ships
  far more voices than the app carries (165 English, Hindi's syspin_hi_m);
  adding any is `add`'s job, with Max.
- **Hidden languages** (#264, `data/HiddenLanguages.kt`, Max 2026-11-27):
  Hindi and Chinese are offered nowhere in 2.0.0, developer mode and both
  flavours included, one line each in `HiddenLanguages.CODES`. Ukrainian
  joined them in #307: data-curator holds the whole Ukrainian VITS pack (no
  speaker has cleared the replication bar), Lada included. Choke points:
  `EngineCatalog.visibleTo` (Pocket Hindi), `VoicePackCatalog.releasedForEngine`
  / `listedForEngine` / `PREFERRED_PACK` (Chaowen), `pickableVoices`,
  `MarmaladeTtsService.advertisableVoices` (so system TTS reports the language
  unsupported even with a test build's download on disk), `VoiceSampleSet`,
  `LicenseCatalog` (`Component.language`), `CheckVoiceDataActivity`,
  `FirstVoice`, and `movableRetirements` (what start-up applies), which drops
  any retirement whose target is hidden: a 1.3.x alias on a Kokoro Hindi or
  Mandarin voice is not moved and keeps its Kokoro id. `allRetirements` keeps
  those rows on purpose, so `liveVoiceId` maps the old id onto the hidden
  voice, whose engine isn't installed, and it fails as not installed (left
  unmapped, an unknown engine's voice would go to English Pocket, the default
  engine). The voices-changed card never names or offers a hidden voice. `RetiredKokoro.TARGETS` keeps Rasa and Chaowen, so
  flipping a language back moves those aliases at the next start. With
  Chaowen and the Ukrainian pack hidden the VITS engine has no listed pack, so
  `visibleTo` lists it nowhere (it lists a pack-based engine only while one
  of its packs is listed: released, or staged in F-Droid developer mode) and
  `developerModeRevealsAnything` counts only a listed staged pack; it is not
  `developerOnly`, which would also drop it from system-TTS routing and
  warm-up. Tests that needed "a released pack" now pin the hidden state; the
  view-model pack-mechanics cases skip until a pack lists again, and
  `VoicePackRowsTest` drives the grouping and counts through
  `voicePackGroups(packs, …)` / `voicePackSummary(packs, …)`.
  Scripts read the switch through `scripts/hidden_languages.py`
  (release-smoke's expected engines, speed voices and withheld check; `render.py
  prune`; the roster's `offered`). Downloads already on disk stay.
- **Empty aliases** (#294, Max 2026-11-30; CONTEXT "Empty alias"): **one
  function, `emptyVoiceOf(voiceId, filesDir)` (`data/EmptyVoice.kt`), says
  whether a voice can't speak here and why** (`EmptyVoice`: `HiddenLanguage`
  with its code, `NoVoice`, `NotDownloaded` with the engine and VITS pack).
  It judges `liveVoiceId`'s voice, so a retirement counts by its target and a
  grace user's Kokoro voice by Siwis (never empty while she speaks); cloud
  voices are never empty. Order: hidden (`HiddenLanguages.hiddenLanguageOf`),
  then unknown to the build (a Pocket key its engine doesn't offer, a VITS key
  no pack declares, an unkept grace voice, an unknown engine), then
  `canSpeakOnDisk`. View models take it as the injectable `EmptyVoiceCheck`
  (bound in `AppModule` to the files dir; tests pass a lambda). Users:
  `AliasViewModel.emptyVoices` and `editorVoice` (card + editor note,
  `ui/screen/EmptyVoiceNote.kt`, lab option b, strings in
  `strings_empty_voice.xml`, all 8 locales (#376); read on
  IO, re-read on screen entry and on every install via `EngineFilesSignal`,
  which `engineFilesChanged` ticks), `AliasTabViewModel` (the Aliases tab's
  dot, same triggers plus every tab change), **the alias pickers** (#346
  q14, Max 2026-12-05: "You shouldn't be able to pick an alias that doesn't
  have a voice"): `Persona.hasVoice` in Speak's sheet (`SpeakViewModel.voiceState`,
  one pass on `@IoDispatcher` that also checks the current voice) and the
  reader's dial (`emptyAliasIds`), where `PersonaRow` shows such a row dimmed, saying
  "No voice" as the card does, disabled (TalkBack: "disabled"); Speak's
  active alias that loses its voice hands over to the alias Speak opens with
  (`openingAlias`: `PrimaryAliases.main`, or when that has no voice the first
  primary that has one, else the first alias that has one, #364: "No voice"
  only when no alias can speak, and an alias saved while Speak is open is
  taken before its primary settles; the same correction catches a voiceless main opened
  at start) when that one can speak, else is dropped, re-checked on screen
  entry since deleting an engine ticks no signal. **Speak never names a voice
  that can't speak (#364):** with no alias in play the row falls back to the
  stored default voice (English Pocket's Alba on a fresh install), so
  `SpeakViewModel.currentVoiceSpeaks` checks that voice too, and its
  stand-in `Persona` gets `hasVoice` false when it can't speak: the row says
  "No voice" (the cards' `alias_empty_no_voice`, no subtitle), Speak is off,
  the sheet ticks nothing, and the status line shows the install link
  (`speak_install_cta_generic`, → Engines) at once, not after a failed tap.
  A hand-picked voice that loses its voice hands over to `openingAlias` the
  same way when that one can speak. "No voice" shows only when no alias can
  speak; a cloud voice is never empty, so a cloud-only user with no alias
  left still sees the stored voice if it is a cloud one; `TtsRouter.resolveAlias` reads past a named alias with no voice
  as past a deleted one, and the reader's chip follows it (never naming a
  cloud primary the router won't use); the cloud
  editor's offline-fallback list (`fallbackCandidates`) leaves such an alias
  out unless it is the fallback in use, the routing strip (an empty
  alias shows no "Route apps to …" invitation, and its sheet opens
  `removeOnly`: routed apps can go, none can be added), every path that sets
  a primary (`PrimaryAliases.of`: an empty alias is only a language's primary
  when the language has no working one; `PrimaryAliasRepository.settle` runs
  from setup's finish, at every start and after every install), and system
  TTS's `onLoadVoice` / `onIsValidVoiceName` (ERROR, so `TextToSpeech.setVoice`
  fails and the client keeps no voice it can't use; hidden and missing voices
  were already out of `advertisableVoices` and the language answers).
  **What's listed must load**: the framework's `setLanguage` loads the
  default voice name it is given, so every `advertisableVoices` row passes
  `emptyVoiceOf` (`MarmaladeTtsServiceTest` "everyListedVoiceLoads_*", per
  install state; Small Pocket is listed per voice like the other Pockets).
  **The note's "was" names the voice the user had** (#299): the card's
  "No voice · was …" and the editor's line under "No voice" come from
  `AliasViewModel.wasVoiceName`. A start-up move onto a voice the install
  can't speak (a Kokoro Siwis alias onto Pocket French's Estelle, French not
  downloaded) leaves a `RetiredVoiceOrigin` (alias id → the voice it had),
  written by `migrateRetiredVoices(canSpeak = …)` into
  `SettingsRepository.retiredVoiceOrigins`, apart from the card's
  `retiredVoiceMoves` that the 2.0.0 flow clears; `voiceTheAliasHad` picks
  it while the alias still has that target, and `pruneRetiredVoiceOrigins`
  drops it at start once the target speaks, the voice changed or the alias
  is gone. A second move keeps the first voice (`RetiredVoiceOrigin.merge`).
  A hidden language's Kokoro voice stays on its alias (#264), so it names
  itself. No "was" when `VoicePath.nameKnown` is false (an engine the build
  doesn't know, a VITS pack it no longer ships: the tidied key would be a raw
  id), nor before the record has been read. A known record is only pruned at
  start: French downloaded and deleted in one session still says "was Siwis".
  Conflicts A and B are settled (#302C, #302E, Max 2026-12-01): an alias
  that can't speak, an app's or a primary, gets a stand-in (`SpeakerResolver`,
  #319). With
  none the request fails as not installed and posts "<alias> has no voice"
  (#302B); a stand-in posts the silent notice
  ("Speech notices" under Install / download). Conflict C is settled (Max
  2026-12-02: "Download"): when the voice's engine isn't downloaded and
  Engines lists it, the note offers "Download" in place of "Pick a voice",
  opening Engines on that engine (`data/EmptyVoice.kt`'s `downloadEngineFor`,
  AppRoot's `enginesFocus`, as a notification tap does); a grace engine keeps
  "Pick a voice". The alias notices offer the same (#354 U5, "Speech
  notices"). The note's look is still open for a lab.
- **Shared Pocket voices** (#175, `data/SharedVoices.kt`): one set of
  consented voices for all the Pocket engines, each offered by its own
  language's engine (above): data-curator's `ready` voices, plus Alba
  (pending Max) and #172's own voices. `VoiceLibraryData.kt` is GENERATED: rerun
  `scripts/voice-library/sync_library.py` (reads
  `~/coding/data-curator/library/`, needs a clean commit there and a
  `library/consent.json` entry for every ready voice it ships; writes the
  Kotlin, `scripts/voice-library/library.json` and
  `LICENSES/pocket-voices.md`; #262: a clip path names its machine as
  `build-host:~/…` in the repo, and the sync maps data-curator's own host
  prefix to it, so the public tree names no host), then `build_latents.py` on the build
  machine (**since #203 the voices are the APK's latents**, see "Shared voice
  latents" below: each clip's sha256 checked against the manifest, VCTK
  refused, clips at any rate, resampled exactly like the app's former
  `PocketAudio`, which `scripts/pocket-bundle/test_make_voice_cache.py` pins
  with a table of golden values: torchaudio's kaiser_best windowed sinc, the
  app's `SincResampler.kaiserBest` ported to numpy, since #229 (#241 removed
  the Kotlin side; before #229 a pair average / linear interpolation dulled
  every non-24 kHz clip at 6-10 kHz) and commit what it writes. A voice change rebuilds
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
  VCTK recording), no share-alike, non-commercial or no-derivatives voice licence (#254), each staged archive against `SHA256SUMS` and the catalog,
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
  counts it, and pre_upload_check names it. Empty since #269 (Thorsten's pin
  went when the sync moved to data-curator HEAD, whose manifest names the same clip). **What ships, and
  syncing at data-curator HEAD** (#256): the sync ships what `library.json`
  ships now plus config.json's **`add`** list, never data-curator's whole
  ready set (238 at HEAD, vs the app's 64). Shipped voices HEAD no longer
  marks ready (its strict consent pass db50e14 holds 15 pending-max) are in
  config.json's **`held`** (key -> status, reason): since #274 each is also
  `withheld` (out of the build until Max clears it, above), and the sync stops
  when data-curator's status moves (ready again: drop both entries and
  rebuild the latents; Max ruled otherwise: update or retire). To add voices: list them in `add`,
  clone data-curator under `~/.cache/` (`git clone ~/coding/data-curator`;
  never work in its live checkout), run
  `sync_library.py --library <clone>/library --dry-run` (writes nothing;
  prints the voices it would add, `WOULD FAIL <why>` for each listed voice
  that can't ship, every already shipped voice whose generated line changes,
  `NEW` lines with the new voices' names and credits, and the APK latents
  estimate), then the same without `--dry-run`, then `build_latents.py` and
  the roster's gains (`scripts/voice-roster/run.sh`) on the build machine. A
  listed voice that can't ship stops the real run. A kept voice put in `add`
  (Alba, #172's Japanese voices) becomes a library voice, with the
  manifest's name and credit, still offered by its language's engine alone. #269 made the first sync at
  data-curator HEAD (53711cd, from a clone under `~/.cache/`): besides its own
  changes (Kathleen added; Mary and Stephen retired; Jenny's and Mary's
  `held` entries gone, Jenny being ready again and still `withheld`;
  Thorsten's pin gone, HEAD's manifest naming the same clip) it took only
  metadata (five OHF voices' gender to unknown, data-curator f37e078; Erick's
  accent to `fr-FR`; the licence table's CC0/CC BY spellings, 00f0c6b) and no
  other recording. `latents.json`'s `library_commit` must equal
  `VoiceLibraryData.SOURCE_COMMIT` (`SharedVoicesTest`); a metadata-only sync
  relabels it with `repack_latents.py` (hub). `pre_upload_check.py` notes held
  voices instead of failing them. To change one voice's recording (#237,
  #255: Thorsten), pin it here and run
  `sync_library.py --keep-keys --update-recordings --library <clone>/library`
  (before #256 the clone had to sit at 4d8558e with aed1997's table and
  3579973's genders committed on top).
  A library voice's WAV in a
  source bundle doesn't matter (build_bundles.py replaces it with the checked
  clip; only `kept` voices' source WAVs are checked). Order per engine (`forEngine`; under #259's rule
  every offered voice is a native, so only the within-group order shows): natives, then the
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
  is the guard (no Mary, donor 3973, since #269; Kathleen = her ref8 clip; no Kyutai VCTK sha; app = manifests;
  the APK's latents = every voice minus config.json's `withheld`, with the
  recordings the app names, in `latents.json`, so a resync without a latents
  rebuild fails the gate; every engine's default voice has a latent unless
  withheld; every latent voice has a notice).
  **Language exclusions** (#206, removed in #253): Saryps Labs' Hindi went
  near-silent on Jessica and Pierre, so Hindi excluded them (a
  `PocketVoiceExclusion` per voice, retired there to a same-gender voice,
  told on the voices-changed card as `VoiceChangeReason.LANGUAGE`). Both
  voices left as share-alike in #253, never released, and the mechanism went
  with them; revert #253's "Remove the #206 language-exclusion mechanism"
  commit if a voice a language can't speak turns up. Evidence: Forgejo #206.
  **No share-alike voice ships** (Max, 2026-11-21, #253): a clone carries its
  recording's licence into its speech, so `ShareAlikeVoicesTest` fails on any
  shipped voice (library, kept or own) licensed CC BY-SA, NC-SA or other
  copyleft, and `sync_library.py` stops on one (and on a kept voice's manifest
  licence or a config.json `licences` entry for one). data-curator marks them
  `blocked`. #254 adds two reasons that aren't from that ruling:
  non-commercial and research-only terms (the project's long-standing
  practice of shipping only commercial-use material; data-curator lists its
  NC voices pending-max, commercial=false, so they stay out until Max says
  otherwise) and no-derivatives (every shipped clip is edited). The rule is
  one function, `scripts/voice-library/licences.py` `restricted` (the Kotlin
  test mirrors it); `pre_upload_check.py` (step 4) and release-smoke (no override) fail
  while `LICENSES/pocket-voices.md` or `VoiceLibraryData.kt` lists such a
  voice. CC-BY-SA-4.0 stays in `LicenseCatalog` for pinyin-zh (data, not a
  voice).
- **Shared voice latents** (#203, #202's option A; `engine/pocket/PocketVoiceLatents.kt`):
  every Pocket language's `mimi_encoder` ends in a bias-free
  `MatMul(latent, W)`, W the language's `[32, 1024]` speaker projection
  (`val_419`), and the rest of the encoder carries the same weights in all
  nine (Hindi's and Japanese's exports fold a few reshape shapes into
  constants). So the APK carries each voice once as a `[frames, 32]` float32
  latent (`assets/pocket-voices/latents.bin`, 43 voices, 0.67 MB since #283; key → offset
  and frames in the generated `PocketVoiceLatentsData.kt`), and a v35
  download only its W (`speaker_proj.npy`, 128 KB; no `voices/`,
  `voice_cache/` or encoder; `bundle.json` has no `predefined_voices` and
  names `speaker_projection`; a `NOTICE.md` says it holds no voices).
  `build_latents.py` cuts one encoder before that MatMul, runs each clip
  twice (bit-identical), and checks latent × W against every language's
  embedding (the source bundle's `.emb` when its bundle.json records the same
  recording and the clip is 24 kHz, else that language's whole encoder: the
  v34 `.emb`s were baked with the pre-#229 resampler): v34 vs the cut graph is
  ≤ 6.8e-6 relative (the v34 `.emb`s were baked by another ORT build; a
  fresh whole-encoder run matches to ≤ 4.2e-7). Rebuilding on another ORT
  build moves even an unchanged clip's latent by ~1e-6 (#229's 24 kHz
  voices), which gives a different seeded take of the same voice. It writes `latents.bin`, the
  Kotlin index, `scripts/voice-library/latents.json` (shas, the projections
  it checked against) and `src/test/resources/pocket/latent-golden.json`
  (`PocketVoiceLatentsTest` checks real embedding values from it).
  `PocketEngine.embeddingForVoice`: memory → shared latent ×
  `speaker_proj.npy` (read once per load), nothing else (#241). Both install
  checks require the projection; a damaged one is Corrupt.
  config.json's `withheld` gets no latent (rasa_female, rasa_male until #200:
  data-curator #86 says no in any form; jenny and ritsu, custom licence
  terms, parked by Max 2026-11-14, #205; since #274 every held voice); the
  app keeps them in code (`SharedVoices.all`, notices) but offers none
  (`VoiceLibraryData.withheld`), so pre_upload_check fails on a withheld
  latent and release-smoke refuses to run while config.json withholds a voice
  the app's generated set doesn't (a resync missing; `--allow-withheld` for
  branch tests). An embedding differing by ~1e-6 still gives a different seeded
  take (same voice).
  **A voice the app drops while the library still marks it ready** (#269:
  Stephen, Max's call) goes in config.json's `exclude` (with the reason) and
  `retired`; one the library no longer marks ready (Mary, `blocked`) only in
  `retired` (and out of `held`).
  **A voice that leaves the library** (a donor withdraws; consent) goes in
  config.json's `retired` (key → replacement key, or null for a man's voice:
  each engine's first man, else its default; #269 Stephen: Alba on English,
  Matsukaze on Japanese since #274); the sync refuses to drop a shipped key that isn't listed. It
  becomes `VoiceLibraryData.retired` → `SharedVoices.retiredVoices` →
  `allRetirements`, so aliases move. The reseed also deletes Pocket rows
  their engine no longer offers (`pruneWithdrawnPocketVoices`; retired ids
  stay), and PocketEngine won't speak a key outside
  `PocketVoiceFiles.offeredKeys` even when the APK still has its latent. The
  scripts use explicit checks, never `assert` (`python -O` skips those).
  **Adding voices without moving the others** (#283): `build_latents.py` in a scratch copy on the build
  machine (onnxruntime 1.26.0, `--src` the v34 en/es/fr/hi/it/nl/pt bundles, whose projections are the
  downloads'; de and ja are fine-tunes, so leave them out), then on the hub
  `repack_latents.py --add <dir with that run's latents.bin + latents.json>`: voices without a latent here, or
  whose recording changed (one re-cut voice, e.g. dwp's clip), take the run's bytes; every other latent is
  copied from main, `checked_against`'s worst differences take the max, golden stays. #283's run re-encoded all
  36 old voices byte for byte anyway. Its samples: `render.py emulator --only` + `encode --only` add clips
  without re-taking the rest.
  When voices only leave (no recording changes), `repack_latents.py` (#254;
  hub, standard library) rewrites `latents.bin`, the Kotlin index and
  `latents.json` without them, copying every other latent byte for byte, so
  no encoder, download or build machine is needed; it refuses anything but a
  removal and a golden voice (alba, kurage, mahiro, matsukaze since #276), and with nothing to drop reproduces the
  committed files exactly (its test). `PocketVoiceGainData.kt` then loses
  those voices' rows and takes the new `LATENTS_SHA256`.
- **English voices reading other languages** (#329, research for #316;
  `scripts/voice-roster/english_reads_others.*`, README section there): 4
  English voices on English Pocket read one paragraph per language (Latin
  script as written, Japanese as hand-written romaji) beside a native engine's
  voice, scored by Whisper large-v3 told the language (Kana-CER for Japanese).
  Reuses the roster plan, `render.py` and `score.py`; nothing in the app.
- **Voice roster lab** (#225, `scripts/voice-roster/`, README there): every
  voice the app carries in code (library, kept, withheld) on every Pocket
  engine the catalogs name (`PocketBundleReleases.kt`, `SmallPocket.SIZE`),
  three sentences per language (`sentences.json`; model text hand-written from
  readings the unit tests pin), rendered on the heavy-work box through a
  PocketEngine port driven by each `bundle.json` (APK latent x projection; a
  withheld voice's clip through v34's encoder cut like `build_latents.py`;
  the #207/#221 gate, the #223 fade), then scored: Whisper large-v3, Kana
  Whisper (ja, Kana-CER), Nemotron streaming (hi), ECAPA and WavLM similarity
  to the voice's own clip with a same-gender impostor margin and the gap from
  its own-language engine. `run.sh` rebuilds the lab (`voice-roster-lab.html` in data-curator's
  `labs/voice-curation/`, the default `VOICE_ROSTER_LAB` since 2026-11-28: voice curation and its labs are
  data-curator's, and this tooling is the engine-rendering service it calls; it and the other hub-to-box scripts, `same_words.sh` and
  `clone-diagnosis/*.sh`, ssh to `$BUILD_HOST`, which the repo doesn't name, #262); a cache keyed by voice, engine archive, model text, seed,
  temperature and `cache.RENDERER_VERSION` (`~/build/tts/voice-roster-cache/` on the heavy-work box)
  makes a rerun render only new pairs. WavLM's scores sit close together (even
  in-language its own clip often ranks 2nd), so the lab gates identity on ECAPA
  by default and marks pairs where the two disagree. It also measures each
  render's loudness (BS.1770 integrated LUFS via pyloudnorm, true peak) into
  `<LAB>/voice-roster-lab/loudness.json`, per voice x engine and the
  spread across voices per engine: the input to #228's loudness normalization.
  A voice whose data-curator manifest licence can't ship (#254, `licences.py`:
  share-alike, non-commercial or no-derivatives; the manifest's `licence`,
  else `license`) is no candidate: `plan.py` leaves it out of the rows and the
  impostor pool, `page.py` writes that set into the page so a page rebuilt on
  an older `results.json` hides it (Max's verdicts stay in the state file),
  and `same_words.py` drops such donors and candidates (the next same-words
  export shrinks the lab once: the shrink guard then needs
  `SAME_WORDS_ALLOW_SHRINK=1`). Not by status `blocked`: that mixes reasons,
  and Max keeps voices he ruled out (Mary) visible, marked excluded
  (2026-11-18; the native voices lab's `build.py`, now in data-curator's `labs/voice-curation/`).
  Tests: `python3 -m unittest discover scripts/voice-roster`.
  **Same-words clones** (#231, `same_words.sh` + `same_words.py` /
  `same_words_remote.py`, same cache): for every voice on the native voices lab
  (#234: app voices, Kyutai donors, Max's character takes) and data-curator's
  voice-search candidates, the clone reads the words of an original
  recording, held out (another utterance from data-curator's
  `library/heldout.tsv`) where one exists, else the reference clip itself;
  Spanish/Portuguese natives also at 0.5/0.7/1.0, recut clips as a second
  clone. No scores (Max judges by ear), but an ASR verify (#247) tags a
  card whose clone or held-out original doesn't say the card's words (it
  never drops a voice), and the export brings every file to -20 LUFS
  by plain gain (#252; #247's -14 limited 99% of originals), the
  PocketLimiter port only as a safety net, an app voice's clone through its
  `PocketVoiceEq` shelf as the app plays it (#252: Thorsten's card had
  played without it), as 64 kbit/s Opus (#252: 32k's SILK/hybrid mode took
  ~2.7 dB off the highs). Output goes to `<LAB>/native-voices-lab/same-words.json` + `same-words/`, which in data-curator's lab
  are committed symlinks into its gitignored audio dir (so the export copies onto `same-words.json`, never moves). Character and donor
  audio stays in-house. `clean_clips.py` (#249) holds the gentle reference-clip
  cleanups (DeepFilterNet3, de-ess, pop ducking, WPE dereverb, close-mic EQ)
  whose results enter the lab as recuts, and the same chains as named recipes
  for any clip (`--recipe close-mic|hum|plosives|dereverb|de-ess`; exact steps and
  Max's verdicts in scripts/voice-roster/CLEANUP-RECIPES.md); recut clones get the ASR verify too.
  An `excerpt` override (#250) makes a card play part of its original
  (the read-list ARU/ARCTIC joins: first two sentences, the pause between
  them shortened) and the clone read those words, while the voice is still
  cloned from the whole clip.
  Extra pairs (#251): data-curator rows keyed `<voice>~pair2`, `~pair3`, …
  in `heldout.tsv` (a bare key stays the main pair) become more pairs on
  the same card (`pairs` in the export): that recording, and the usual
  voice's clone reading its words. The lab's "Want another pair" toggle
  saves `more: true` in the voice's picks entry.
  Other clones (#252, `alts` in the export): the card's words cloned from
  data-curator's alternative reference clips (`ref-candidates.tsv`, rows
  `<voice>~refN`) or from the usual latent pushed from the average voice
  (`PUSH_VOICES`, #242's push imported from `scripts/clone-diagnosis/push.py`)
  or from the reference at Alba's raw level by plain gain (`LEVEL_VOICES`,
  `<voice>~alba`; never past 0 dBFS, the gain applied after preprocess),
  each compared with the card's own original. Listening only.
- **Clone drift per language** (#239, `scripts/clone-diagnosis/`, write-up
  `docs/research/clone-drift-239.md`): Pocket es and pt (and de, less)
  pull clones toward their own average voice because Kyutai fine-tuned them
  on few voices (es 77 LibriVox narrators and no polish, pt 30), not because
  of our pipeline: the APK latent, `speaker_proj.npy`, layer 0 and the
  prefilled cache keep voices as far apart on es as on fr, every bundle.json
  sets the same inference settings, and on identical Spanish (and English)
  text with the same voices, en/fr/it keep the voice and es/pt don't. Don't
  chase it with temperature, EQ or app settings; the fix is retraining.
  `pull.py` measures the drift from the roster's cached embeddings ("keep",
  "alike" per engine); the roster's native-only impostor margin misses
  German's drift. No ONNX `metadata_props` in any Pocket main model (only
  `onnx.infer`). Each language's 6-layer transformer is unrelated to English's
  (weight cosine ~0.05: distilled fresh), so weight distances don't measure
  fine-tune drift; Hindi's export keeps attention fp32 (only its MLP is int8).
- **Pocket voice sources** (#30 research, #38 shipped; mary and stephen
  left the app in #269, Max 2026-11-27): v27 adds mary,
  rita, stephen, ramone (CC0 Kyutai Unmute donors `3973`,
  `spanish-limaperu`, `thepolishdane`, `floyd2026`; the published
  `voice-donations/<donor>.wav`, unchanged) and jenny (Jenny (Dioco)
  dataset, custom licence: the name must keep "Jenny", and "Jenny (Dioco)"
  where practical; shown as "Jenny (Dioco)" (#64); a 17 s reference:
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
  can ask for deletion, ToU §8).
  **Precomputed embeddings** (#38, v27 to v34; replaced by the APK's latents
  in v35, #203; no longer read since #241): those bundles shipped
  `voice_cache/<voice>.emb` per voice, made by
  `scripts/pocket-bundle/make_voice_cache.py` from the bundle's WAVs and
  `mimi_encoder` (the app's former preprocessing ported exactly), so phones
  rarely encoded. The script is in-house only now: it writes to an `--out`
  directory of its own and refuses a bundle, a release staging directory or
  an app checkout (#310), so its output can't ship. On-phone encoding cost memory roughly with the square of a
  clip's length (Pixel 6a first use: +1.09 GB for a 10 s clip, +2.65 GB for
  Jenny's 16.8 s; with the `.emb`, +0.43 GB); the history is in git before
  #241. A ~1e-7 embedding difference changes a seeded take (the sampler
  amplifies it). Reference clips are encoded as they are, never
  loudness-normalised; a clip under half a second is refused.
  **No cloning capability** (#241, Max 2026-11-19, after data-curator found
  Kyutai's English base partly trained on scraped audio: keep Pocket, but
  "never distribute a cloning capability: the app ships only precomputed
  voices from consented donors"). The APK holds no voice encoder and no code
  from audio to a voice: `PocketEngine` lost `encodePcm`/`openMimiEncoder`,
  the `.emb` read and the WAV fallback; `PocketAudio` and
  `SincResampler.kaiserBest` are gone; `PocketBundle.OnnxFiles.namesEncoder`
  only detects an encoder so that every Pocket engine
  (`PocketVoiceFiles.hasEncoder`) refuses such a download and the installer
  calls it Corrupt (Small Pocket had this rule since #219). A download from
  before v35 (encoder, WAVs, `.emb`s, no projection) can't speak: the
  installer reports `InstallState.Outdated(usable = false)` (an update that
  must be taken; `isUsableOnDisk` false, so no list, routing or first-voice
  check counts it; the Engines card still shows Update, and with no other
  engine the update's notification points to the Engines tab. The
  update-time notification and the keepalive's process-start check verify the
  disk through `FirstVoice.usableEngines`: `EngineInstaller.state()`'s first
  value only says the directory exists, which hid the notification on the
  6a), and the
  update replaces the whole directory. Its encoder goes sooner: each start
  deletes any `*encoder*.onnx` in a Pocket engine's directory
  (`RetiredEngineFiles.deletePocketEncoders`), leaving the rest (bundle.json
  still names the encoder, so the download stays Outdated, unusable). The Pocket developer
  twin ("Pocket TTS Clean", `pocket-tts-en-v2026_04-dev`, F-Droid developer
  mode) encoded its v10 archive's WAVs on the phone and is gone
  (`data/RetiredPocketDev.kt`: start-up moves its aliases to English
  Pocket's same keys via `migrateRetiredEngines` and deletes its download
  via `RetiredEngineFiles`). Guards: `NoCloningCapabilityTest` (every
  catalogued Pocket download is a v35 bundle in `bundles.json` or a small
  model, no `sameContentAs`), `PocketEngineInstallCheckTest`, and
  `scripts/release-smoke` refusing an `--apk` with an `*encoder*.onnx` entry
  or a dex naming `mimi_encoder` (`cloning_leftovers`). Cloning stays
  in-house: `scripts/voice-library` (`build_latents.py`), `scripts/voice-roster`,
  same-words and the CLI keep the encoder. #177 had already removed the
  unused clone backend (`cloneVoice`, `cloned_voices/`, `audio/Loudness.kt`);
  the CLI's cloning (marmalade-tts-cli #56) lives on there.
  Deferred to a later release, names already chosen by Max (don't ship
  yet): Kyutai donors Greggy = Greg, Roscoe = Roscoe, P0LFR = Jason,
  Andrea_(Spanish) = Andrea (no "Spanish" label), LC = Bogdan,
  Ineedthisnow = Chike, Yesid = Yesid, Jeremy_Q = Jeremy; and the
  CC-BY-SA picks G, H, J from #30's lab (OpenSLR 83 Scottish female,
  Irish male; OpenSLR 70 Nigerian male), CC0-only for now.
- **Kitten** (`kitten-direct-v0_8`, KittenML's Nano 0.8 through espeak-ng,
  English) was the small streaming engine until #235 removed it with espeak;
  its design (planner/generator split, X2 student encoder, slice doubling)
  is in git history before #235 and `v1.3.3`, its ids in `data/RetiredKitten.kt`.
- **Chunk mode: whole pieces when the engine can't keep up** (#54,
  `engine/ChunkMode.kt`). Per request the streaming engine (Pocket)
  picks a `RenderMode`: chunk mode exactly
  where the speed-up warning shows (`SpeedPerfWarning.behind`: RTF × playback
  rate > 0.6, else the static speed > 1.35 when nothing is known; while
  `SpeedGuess` is off the warning needs a measured RTF, chunk mode doesn't,
  #145), else
  stream (slices as they render, as before). The RTF is the warning's:
  `perf/RenderPace.of` (the app's measured RTF, else `EngineRecommender`'s
  prediction); `ChunkModeTest` pins that the two agree. The engines kept
  their own in-process RTF in round 1; it flipped modes between requests
  (the gate's warm-up read Kokoro, since removed, at 0.61) and the UI couldn't see it, so it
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
  piece's slice grid and a `SliceCost` fit; the gate's optional slow-slice
  margin, `PieceGate.SLOW_SLICE`, #57, was for Kitten/Kokoro, and Pocket's
  gate passes none: its `chunkRest` charges its own slow decode), in audio ms turned
  into played time at the current rate, against this request's own audio
  still ahead, `PlaybackHorizon.requestRemainingMs`: an earlier request's
  audio may have been flushed by a Stop the engine never hears of, e.g. a
  client flushing an utterance whose render had finished), else until the
  piece is fully rendered: a wait falls before a sentence or clause, never
  inside one. `TimedPieceGate` (a timer re-check, Kitten's) has no
  main-code user since #235. `SynthAudio.extraRenderMs` (render time
  chunk mode adds) is left out of the measured RTF by `SegmentRenderer`, so
  the mode can't feed its own decision.
  Pocket stays slice-granular (its deadline-cut
  slices are small). Its hold (`PocketStreamPlan.chunkRest`) assumes one
  decode per piece takes `DECODE_SAFETY` (3×) a full slice's, as its cut
  rule does (about one slice in 50 is parked on a little core): charging
  every slice 3× read as a decoder that never keeps up and held whole
  chunks (2× first sound 1.2 s instead of 0.3 s). Logs: Info `RenderMode: <engine> mode=chunk rtf=0.43
  (predicted) speed=2.00 played=0.86 path=sliced` per request, again when a
  piece's mode or speed changes (R8 keeps it;
  the release gate reads it), `StreamPerf` `<engine> chunk-mode release
  held=…ms slices=… rest=…` per held piece. Debug knob `chunkMode=on|off`
  forces a mode. The 0.6 threshold: on the 6a Kokoro v26 (RTF ~0.43, removed since)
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
    - **Pocket Japanese ends on its first crossing** (#221,
      `PocketLanguage.endsOnFirstEos`, `PocketEosGate.confirmLogitFor`): its
      real ends also come as a 1–2 frame spike that falls back below −4, which
      the gate ignored, and the chunk ran on to a later crossing. ≥ 0.64 s late
      (mean 1 s, max 2.7 s): 270 of #207's 7,500 desktop renders (3.6%), 118 of
      1,200 with a short opening merged in ("はい。", "本当？", "三時です。"; 9.8%),
      3 of 49 on the 6a (#218). Whisper on each render cut at crossing + 5:
      all 544 desktop crossings the gate ignored were the real end (#207's
      own "anil seed 15 mid-text" trace too), none mid-text, so 0 new early
      stops; 523 stops move 3–34 frames earlier (median 10).
      - Why not a shared rule: #101's pt has mid-text spikes that look like
        Japanese ends in height, position and the logit after them (emulator
        alba_s01_t3: −2.8, then −5.6 for 4 frames, 12 frames before "três";
        alba_s13: a spike at 4 frames per token). So every other language, and
        the small English models, keep the gate exactly as before.
      - Scripts and data: `~/coding/scratch/c221/` on the hub.
    - **Threshold and first frame come from the bundle** (#219):
      `eos_threshold` / `min_frames_before_eos` (−4 / 0 unless a bundle says
      otherwise; the small English models −1 / 6, see Small Pocket below).
  - **Each mini-chunk ends with a 40 ms fade-out** (#223, `pocket/PocketChunkFade`).
    Nothing else smooths a join: every chunk is decoded from a fresh mimi
    state, and its last sample is followed directly by the next chunk's first
    or by the alias's pause. A chunk of up to 4 words keeps 5 frames after its
    EOS crossing (`framesAfterEosFor`), and in the last 2 of them the model
    often starts something new near speech level (Whisper hears "no", "good",
    a syllable), which then stopped dead. Desktop port, English, temperature
    0.3, 7 voices × 4 lines × 20 seeds (classicwizard from its clip, the rest
    APK latents): 9 of 140 such chunks ended at speech level (alba 5/20, jeff
    3/20, stephen 1/20), all with the burst in frames +3/+4; 0 of 3,080 longer
    chunk ends (3 frames after the crossing). At 0.7 also a few long chunks
    (7 of 440). With the fade: 0 at both. The fade lies inside the last frame,
    2+ frames after the crossing, so no stop moves; Whisper heard every word of
    the line in all 46 checked renders before and after. The burst itself
    stays, fading instead of stopping. This geometry is any short chunk:
    "Good morning." apart under an alias's pause, French and Portuguese short
    openings (#195), a short request (a screen reader's label). Slices are
    sent as they decode and a chunk's end is known only on its last, possibly
    empty, decode job, so `SliceDecoder` holds each slice's last 40 ms back
    into the next one. Scripts and data: `~/coding/scratch/c223/` on the hub.
  - **Each voice plays at its own gain, through a limiter** (#228, #233, #285,
    `pocket/PocketPcm`, `pocket/PocketLimiter`, `pocket/PocketVoiceGainData`,
    `pocket/PocketVoiceEq`).
    A clone copies its reference clip's level: before #228, offered voices
    spread 10–17 LU per engine (Aistė loudest, Flemish Guy quietest) and 22 of
    the roster's 2,310 takes hit full scale. Now `SliceDecoder` runs each
    decoded slice through: chunk fade → `PocketPcm.scale` by the voice ×
    engine's gain (looked up once per request, logged as
    `request voice=… gain=…dB`) → the voice's **EQ**, if it has one
    (`PocketVoiceEq`, #237: a hand-set table, engine → voice → high shelf;
    today only Thorsten on German Pocket, +3.5 dB from 3 kHz, slope 1, Max's
    pick by ear; `PocketBiquad` is ffmpeg's `highshelf` biquad, direct form I
    in double, state across slices and chunks; logged as `eq=highshelf …`) →
    `PocketLimiter` → `PocketPcm.toPcm16`. The table is GENERATED by
    `scripts/voice-roster/gains.py`: **each gain is solved so the voice's
    output after that whole chain measures at one target** (#285), through
    `pocketpcm.py`'s exact port, on the roster's renders **at each voice's
    locked level** (#284: the roster renders each voice at its
    `PocketVoiceTemperatureData` lock, else 0.3, and `gains.py` refuses
    loudness taken at any other: Youfied at 1.0 measured 0–3 LU louder than at
    0.3). Within 0.1 LU per pair (median of its 3 takes), 0.1 dB steps, at
    most +24 dB. **The target is `TARGET_LUFS` in `gains.py`** (or
    `run.sh --target`; the Kotlin header names the level it was solved at);
    a new level needs only `run.sh --steps gains` (`gains.py solve` on the
    heavy-work box, then `gains.py table` on the hub; README there), then
    the previews' `render.py level` (#330). Today
    −15, a placeholder: Max picks the level by ear on his 8a against YouTube
    (#285: test APKs at −14/−15/−16/−17). The earlier rule (#233, −14 aimed
    at the render *before* the limiter, Max's by-ear pick over −16) left the
    limiter taking 0–4 LU off some voices: the output sat at −15.3 median
    with a 2.7 LU spread (p10–p90 1.6). The limiter is a look-ahead brickwall on the **true** peak: a
    4× oversampled detector (12-tap Hann-windowed sinc, 6 samples of lag)
    holds each interval's estimated peak at −1.5 dB, because Pocket's loud
    syllables alternate sign sample to sample and a sample-peak limiter let
    33 of 701 offered pairs reach up to +1.4 dBTP. 5 ms latency in all,
    100 ms release, one per request: state
    carries across slices and chunks, and a chunk's last job flushes the
    look-ahead (the chunk ends faded to silence, so nothing is lost). It
    adds 5 ms of delay to each slice's audio, not to its send time. Under
    the ceiling it is bit-exact. #228's tanh knee (−1 dBFS) is gone: the
    limiter never reaches it. `scripts/voice-roster/pocketpcm.py` is an
    exact Python port and `limited.py` measures the roster through it;
    `PocketLimiterTest` and `test_pocketpcm.py` share
    `app/src/test/resources/pocket/limiter-vector.txt` (change both
    together), and `PocketVoiceEqTest` and `test_pocketpcm.py` check the
    biquad against ffmpeg's own output (`eq-highshelf-vector.txt`;
    `test_pocketpcm.py --write-eq` regenerates it). `pocketpcm.VOICE_EQ`
    mirrors the Kotlin table (a test parses `PocketVoiceEq.kt`); the roster
    plan carries it (`voice_eq`), `export.py` measures those pairs through
    the shelf, and `gains.py` refuses a loudness file measured with another
    EQ than the app's, so the gain holds a brighter voice at the target.
    The 40 offered pairs through the port, solved at each level (#285,
    `limited.py`; `lu_cut` = loudness the limiter takes, worst take;
    "squashed" = more than 10% of a take turned down by over 3 dB):

    | Target | Spread (p10–p90) | lu_cut median / worst | squashed | max dBTP |
    |---|---|---|---|---|
    | −14 | 0.18 (0.09) LU | 3.8 / 12.6 | 28 | −1.00 |
    | −15 | 0.16 (0.08) | 2.0 / 8.6 | 17 | −1.07 |
    | −16 | 0.17 (0.11) | 1.1 / 5.3 | 6 | −1.43 |
    | −17 | 0.13 (0.10) | 0.5 / 3.3 | 1 | −1.43 |

    The louder the target, the more the limiter works on the peakiest
    voices to get there: Greggy (en, en-small), Youfied, sp46, Robert and
    DWP on English, Yesid on Spanish. 0 pairs over −1 dBTP at any level.
    Debug knob
    `pocket.outputStage=off` skips gain, EQ and limiter (`pocket.eq=off`
    only the EQ): with `pocket.seed`, the
    same audio with and without, so the device can be checked against the
    port (6a: equal to 0.01 LU). Per voice × engine, because Spanish and
    Portuguese barely follow the clip's level.
    **`PocketVoiceGainTest` fails after any latent, download or voice
    change until `scripts/voice-roster/run.sh` is rerun** (README there).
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
    job queue holds 2 slices (`DECODE_QUEUE`). When the Narrator's read-ahead
    permit closes, the render finishes the mini-chunk it is on and stops at the
    next chunk boundary, without the synth lock (`LockedRender`, #309 H1: it
    used to park in its flow's send holding the lock). Slices are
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
  WAVs). Since #259 a language offers only the voices recorded in it
  (`PocketLanguage.voices`, same keys and credits as everywhere), and since
  #261 a language may hold some of those back for now
  (`PocketLanguages.ONLY_VOICE_KEYS`: German offers only Thorsten in 2.0.0;
  Kerstin keeps her latent, credit and gains, and an alias on her moves to
  Thorsten through `SharedVoices.ownLanguageRetirements`), and its
  default is `PocketLanguages.DEFAULT_VOICE_KEYS` (through
  `defaultVoiceKeyFor`), one table that release-smoke's `speed.py` reads too
  for each language's speed voice: today the mechanical rule, its featured
  voice (config.json `featured`), else its first voice in rank order
  (German Thorsten, French Estelle, Portuguese Cadu (Edresson until #274),
  Spanish Javier (Max's pick, #385, featured; Rita until #385 withheld her), Italian Paola, Dutch Alex, Hindi Rasa Female, Japanese Mahiro (Max's
  pick, #205/#269: she leads Japanese's voices, so the rule holds); English
  Alba, Max's pick), which `PocketLanguagesTest` checks. #205 replaces the picks with
  Max's in that table. Up to #259 Kyutai's six defaulted to Alba, so
  `speed-baseline.json`'s `pocket-tts-<lang>:alba@…` rows are stale and the
  new defaults have no baseline row until the next 6a release-smoke run writes
  them (`--write-baseline`). `bundle.json` carries upstream's
  `replace_characters` / `remove_semicolons` and a `language`.
  - **Text** (`engine/pocket/PocketLanguageText.kt`): before the shared
    Pocket step, digits become words (the models were trained on spelled
    numbers; "18 Uhr" spoke as noise in all six), German through
    `phonemizer/GermanTextNormalizer` (written for Kokoro German, removed in
    #209; the one file left in `phonemizer/` since #235; a misaki port that departs from misaki
    on purpose since #138: "am vierzehnten März" after am/vom/zum/den…, and
    a yearless "28.02." as a date when a part is zero-padded or a date word
    comes before it, so "Python 3.12." stays a number; its golden vectors in
    `src/test/resources/german/fixtures.json` carry the new readings; Pocket
    German's own steps run first, in `PocketNumbers.german`, so the
    normalizer and its vectors stay Kokoro German's: "9.30 Uhr" as
    "9:30 Uhr" (#311 L12), digits split from letters, a minus read, and a zero-led run, a phone number's groups or a
    run over nine digits read digit by digit, #306), the
    others through ICU's `spellout`
    via `android.icu.text.MessageFormat` (RuleBasedNumberFormat is hidden
    from the compile SDK; ordinals and gendered cardinals through named
    rule sets like `%spellout-ordinal-feminine`, falling back to the default
    if an ICU lacks one), plus each language's words for dates (with month
    names and ICU's `%spellout-numbering-year`; a yearless "28/02" only with
    a slash, a two-digit month and a zero-padded part or a day past 12, so
    "24/7", "1/2" and a rating "8/10" stay numbers, #138),
    clock times (10.30 in it/nl/es only next to a time word, `dotClockBefore`/
    `dotClockAfter`: "alle 10.30", "a las 10.15", "10.30 uur", never after a
    currency symbol or before %/°/a currency; otherwise "12.50" is a price or
    decimal, #311 M5; 18 h 30 in French), ordinals (1er, 2ª,
    3e), prices with cents, temperatures, decimals with grouped thousands
    (1.234,56) and percent, and a minus before a number (not after a letter
    or a digit: "COVID-19", "10-20"; `MINUS`, all six and Hindi, #306); then upstream `prepare_text_prompt`'s character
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
    Japanese `mahiro` (default, first since #269), `kurage` (ITA corpus
    reference 5 since #269), `ei`, `ritsu`, `fm44`,
    `matsukaze` (Ritsu and FM44 withheld, so offered nowhere, #274; Hadou never ships: his terms ban religious or political use, Max 2026-11-21). Keys are
    voice ids, never rename them. Everything that assumed English Pocket's
    keys asks the language now: the fallback voice and install check
    (`PocketLanguages.defaultVoiceKeyFor`), installed keys
    (`PocketVoiceFiles.presentKeys(dir, keys)`), credits and names
    (`PocketLanguage.creditFor` / `displayNameFor`), and
    `TtsLocales.pocketVoiceKeyOf` returns null for them (no twin voice to
    keep). `retiredVoices` is empty for them.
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
      **Precision doesn't cost Japanese likeness** (#257, `scripts/precision-check/`):
      the all-MatMul int8 main, an MLP-only int8 main and fp32 score the same
      as data-curator's PyTorch "Before" on its likeness measure (6 voices × 10
      sentences × 3 seeds); a fresh export re-quantized reproduces the shipped
      main byte for byte, and the APK latents match a fresh PyTorch encode
      (cosine 0.999999). The same check on every shipped engine (#257, 3 seeds,
      2-5 voices each): en, de, it, nl, pt show no effect; French fp32 is
      clearly closer for some voices (Aurélie 0.445 → 0.489 held ECAPA, Erick
      0.656 → 0.689 vs his clip; Siwis flat; MLP-only int8 doesn't help); Hindi
      fp32 +0.012 on all three; Spanish borderline. Every engine but Hindi
      ships all-MatMul int8 (26 nodes: 12 MLP + 14 attention/projections),
      Hindi MLP-only; every fresh export re-quantized reproduces the shipped
      main byte for byte (Kyutai/English fp32 exports:
      `~/coding/scratch/pocket-langs-68/onnx/` on the hub). fp32 main: 303 MB
      vs 76 MB (+98 MB download), ~1.6x slower on desktop. Re-run with
      `scripts/precision-check/` (make_specs → run_langs.sh → table.py).
    - **Fine-tuned Japanese** (#258 lab build, #275 ships it in 2.0.0 as
      `pocket-tts-ja-v2026_11c.tar.gz`, engines v35; `scripts/pocket-ja-finetune/`,
      README there): data-curator #154's 1,250-step fine-tune (Max's pick,
      2026-11-23). The release archive equals #258's lab build
      `pocket-tts-ja-ft1250.tar.gz` file for file except NOTICE.md (which
      credits the training data) and the root dir's name. Same recipe as the
      v2026_11b download; `run.sh base` rebuilds
      the shipped `pocket-tts-ja-v2026_11b` archive byte for byte from the
      takuma104 blob, which is the recipe check. Use the checkpoint's **EMA** weights
      (what every render Max heard used); `ckpt_to_safetensors.py` goes
      through the trainer's own export, and its output reproduces
      data-curator's lab renders sample for sample. The fine-tune froze the
      flow head and never touched Mimi, so `flow_lm_flow.onnx`, the decoder and
      the tokenizer stay byte-identical; the main model, text conditioner,
      BOS and `speaker_proj.npy` change. The APK's shared latents still apply
      (the encoder before the projection is unchanged), but a fine-tuned
      engine needs its own projection. Parity, data-curator's lab lines (6 voices x 8
      held-out lines, 3 seeds; ECAPA cosine to the real reading of the same line):
      ONNX int8 0.646, PyTorch 0.651, data-curator's own 1,250 renders 0.650;
      the fine-tune's gain over the base survives the conversion (ONNX +0.046,
      PyTorch +0.045). Gaijin (eval only) drops as data-curator predicted
      (ref ECAPA 0.499 → 0.347 ONNX, 0.345 PyTorch). Kanji guard: JKYB-mini
      94.3 % ONNX / 94.1 % PyTorch (base 94.7 %), JSUT Kana-CER 1.92 % / 1.90 %;
      1 no-EOS row in 3,196 ONNX renders. The archive gzips to 94.9 MB vs the
      shipped 88.3 MB (installed size unchanged). Like German's, its new
      speaker projection needed `latents.json`'s `checked_against` entry:
      #275 ran `build_latents.py` with `--src` holding only the fine-tune's
      export encoder (the export's `bundle.json` has no `onnx_files`, so a
      scratch copy adds `mimi_encoder` and lists build_latents' GOLDEN
      Japanese voices, Kurage, Mahiro and Matsukaze, as predefined, so their
      golden rows come out), got `latents.bin` byte for byte, and took
      Japanese's entry and those golden rows.
    - **German on the Thorsten fine-tune** (#261, `scripts/pocket-de-finetune/`,
      README there; ships in 2.0.0 as `pocket-tts-de-v2026_11c.tar.gz`, engines
      v35): data-curator #192's run 2 (`rnew`: 30 % Thorsten-Voice, 70 % CML-TTS
      German replay), checkpoint 1000, EMA weights (Max's pick, 2026-11-27). The
      German twin of #258's recipe (shared `build_bundle.py`,
      `ckpt_to_safetensors.py`); `run.sh base` rebuilds the shipped
      `pocket-tts-de-v2026_11b` byte for byte (v27's decoder via
      `--decoder-ref`). The fine-tune froze the flow head and Mimi; main, text
      conditioner, BOS and speaker projection change; the encoder before the
      projection equals v27's, so the APK latents apply. **Its decoder is the
      export's own**, with German's latent statistics (see Known quirks, "The
      decoder graph carries the flow model's latent statistics"), which is what
      #192's PyTorch renders, and so Max's ear, used. Parity on #192's lab lines
      (3 seeds, app end rule; ECAPA cosine to Thorsten's real reading of the
      same line): ONNX int8 0.567 from his clip, 0.576 from the APK latent,
      PyTorch 0.560; base: PyTorch 0.504, shipped ONNX 0.521. With v27's
      decoder the fine-tune scores higher still (0.583), an open question for
      Max's ear. Kerstin (drift check, 4 lines): 0.554 ONNX, 0.562 PyTorch,
      base 0.531. Endings: 0 of 768 desktop clips end within 30 dB of the clip
      (last 50 ms), against 2 and 4 of 32 in #192's trainer-end renders.
      A new speaker projection also needs `latents.json`'s `checked_against`
      entry: #261 ran `build_latents.py` with `--src` holding only the
      fine-tune's export encoder (in a scratch copy; Kurage's clip pointed at
      `kurage.prev.wav`, the recorded one), got `latents.bin` byte for byte,
      and took German's entry and its `latent-golden.json` rows from that
      run. `test_pre_upload_check.py` now fails when `bundles.json` and
      `latents.json` disagree on a projection.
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
  - **Small Pocket** (#219, `data/SmallPocket.kt`, engine `pocket-tts-en-small`,
    `engine/PocketSmallEngine.kt`): Kyutai's small English models
    (`english_{18m,7m,2m}_2026-10`, pocket-tts 4.x, ungated repo @ a7056f50),
    planned as Kitten's replacement (#235 removed Kitten first). **Developer-only and
    F-Droid-only** for now (Play unchanged; not a system-TTS engine; not
    `PocketLanguages.isPocket`, so no routing ranks it); the name ("Pocket TTS
    7M") and the size are Max's. The
    production `PocketEngine` runs it; every size difference is in the
    download's `bundle.json`, so the size is one value, `SmallPocket.SIZE`
    (7M until Max picks), choosing a download from `SmallPocket.SIZES`, and any
    size's download sideloaded into `engines/pocket-tts-en-small/` speaks with
    no code change (checked on the 6a, all three, both ABIs). The keys:
    - `conditioning_dim` is the model width (512 / 224 / 112: text embeddings,
      BOS, voice embeddings, `speaker_proj.npy` `[32, d]`);
      `flow_conditioning_dim` (64) is the flow head's `c`, read by
      `readCapture` (defaults to `conditioning_dim`: the 100M models');
    - `eos_threshold` −1 and `min_frames_before_eos` 6 (pocket-tts 4.x;
      defaults −4 and 0) go into `PocketEosGate`. On 240 desktop chunks (3
      sizes × 16 sentences × 5 seeds, temperature 0.3) the gate stopped on the
      plain 4.x rule's frame every time: every crossing of −1 reached +5.2 or
      more within 3 frames. 18M ran to the frame cap on 3 short inputs ("OK.",
      "Yes. No. Maybe later."; ~2 s of run-on), 7M and 2M on none
      (`~/coding/scratch/c219/tools/trace219.py`);
    - `mimi_ring_axis` 2: the small decoders' caches are `[2,1,1000,heads,32]`
      (2M has its own smaller decoder, 17 state slots; 18M/7M 33), while the
      100M exports' ring is axis 3 (`PocketBundle.MIMI_RING_AXIS`). Reading
      axis 3 took the 4 heads for the ring and decoded one frame per batch,
      silently; with the key it is 46. `PocketMimiBatch.ringCapacity` and
      `PocketCacheShapes.mimi` take the axis.
    Flow head: one pass, already wrapped in the export as `x + flow_dir`, so
    the engine's one Euler step (s=0, t=1) is exact. Text: English Pocket's
    path and preprocessing profile (`EngineProfiles`); the bundle names no
    `replace_characters`, so dashes fold to `-` as in English Pocket (4.x
    would make them commas).
    - **No encoder, ever** (Max on #174, 2026-11-10: Kyutai left cloning out
      of the small models; since #241 the rule for every Pocket engine):
      `PocketEngine` refuses a download holding one
      (`PocketVoiceFiles.hasEncoder`: `onnx_files` names one, or any
      `*encoder*.onnx`), and the installer calls such a download Corrupt. Voices are English Pocket's
      that have a shared latent (`SmallPocket.voices`), with its
      retirements, credits and names under this engine's ids.
    - **Downloads**: `scripts/voice-library/build_small_bundles.py` (build
      machine) turns #174's exports (`~/scratch/ec166/small-pocket/bundles/`)
      into `pocket-tts-en-small-<size>-v2026_11.tar.gz`, range-reading each
      model's `speaker_proj_weight` and `bos_before_voice` from Kyutai's
      safetensors and checking the export's BOS against it exactly; 18M int8
      main + fp32 flow/decoder, 7M and 2M fp32 (#174: int8 cost them speaker
      similarity). Staged in `~/coding/scratch/c219/bundles/` on the hub,
      **not uploaded** (the catalog URL 404s until Max's yes; it points at
      `PocketBundleReleases.TAG`). Sizes: 30.4 / 25.7 / 7.3 MB download, 36.8
      / 29.3 / 8.9 MB installed.
    - **Pixel 6a** (#174's standalone harness with the app's session plan,
      Mary from the APK latent, temperature 0.3, medians of 2 ABAB rounds):
      first sound short / 11-word / ~9 s line and RTF on the ~9 s line,
      64-bit: 18M 85/78/99 ms, 0.25; 7M 70/69/75 ms, 0.17; 2M 39/43/43 ms,
      0.09 (Kitten in #174's run ~110–180 ms, 0.15; Pocket 100M 127 ms, 0.48).
      32-bit (`adb install --abi armeabi-v7a`, #216): 18M 117/126/184 ms,
      0.37; 7M 86/100/106 ms, 0.30; 2M 47/57/53 ms, 0.15; all word for word
      (Whisper). In 32-bit 7M's PSS grows ~250 → ~340 MB on a long line
      (repeatable; not in 64-bit, nor for 18M or 2M; likely malloc without
      ORT's 32-bit arena). In-app (EngineBenchService, screen-off foreground
      service, raw text): it speaks in both ABIs at every size; 64-bit first
      sound ~300–450 ms there (the first-slice hold), RTF 0.17–0.50.
    - Earlier facts from #174 still hold: the `_refl` twins retrain only the
      backbone and can't ship as is (their REFL reward model was trained on
      non-commercial data); the ungated weights zero the Mimi encoder, and
      Silencio-2's CC BY encoder is the same one, so a voice embeds without
      the gated repo (the APK's latents already did). Exports, tools and
      numbers: `~/coding/scratch/engine-contenders-166/` (hub) and
      `~/scratch/ec166/small-pocket/` (heavy-work box; #166's, read only).
  - **Routing**: every language prefers its own Pocket (the preferred-engine
    switch, `PREFERRED_ENGINE`/`prefersPocket`, went with Kokoro in #209).
    `TtsLocales.defaultVoiceFor` ranks a language's preferred VITS pack, then
    its Pocket, then the rest, and keeps the user's Pocket voice key
    (`preferVoiceKey`, from the main alias or the request's voice) where
    engines share one; the reader's `VoiceForLanguage` and system TTS's
    `SpeakerResolver` use it when no alias is primary for the language (#319).
    **Dutch is not detectable yet:** `LangDetector`'s table (trained by the
    CLI's `tools/langdetect-train`, mirrored exactly) has no `nl`, and Dutch
    text detects as `de`. A client asking for Dutch reaches Pocket Dutch
    (the request's language decides unclear text), and system TTS tells
    Dutch by its everyday words (`SpeakerResolver`'s `DUTCH_WORDS`, #319), but
    the reader sends Dutch text to a German voice if one is installed, unless
    the phone is Dutch. Retraining with Dutch is Forgejo #100.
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
  our own ORT path, no Piper code. Two packs (`VoicePackCatalog.all`):
  Ukrainian `uk-ukrainian_tts-medium` (unreleased) and Chinese Chaowen
  (released), both hidden in 2.0.0 (#264, #307), so the engine's default
  pack falls back to the first in the catalog and no list shows the engine. The frontend forks on the pack
  config's `phoneme_type` (`VitsPackConfig.VitsPhonemeType`): `text`
  (graphemes) and, since #173, **`pinyin`** (Mandarin chaowen,
  `zh-chaowen-medium`). `espeak` (IPA, also upstream's default when the
  field is absent) is rejected at load since #235; the espeak-mode packs
  (Jenny, Lada x_low, Icelandic, Swedish NST, Kazakh ISSAI) went with it:
  - `MandarinPinyin.convert(text, PinyinDictionary)` → initial/final/tone
    units; `VitsPhonemeIds.encodePinyin` pads per **syllable**
    (`^ zh ong 1 _ … 。 _ $`, no pad after `^`).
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
    installed chaowen ahead of Pocket in
    `TtsLocales.defaultVoiceFor`, and its engine first in
    `LanguageRecommender`. Installing an engine **for a language** (setup,
    the Engines screen's recommendation: `LocaleRecommendation
    .installLanguageOf`) fetches that language's released pack
    (`VoicePackCatalog.packFor`, `EngineInstaller.install(engine,
    language)`); the engine card's own Install still fetches the default
    pack (Chaowen).
- **Every engine chunks by characters** (`TextChunker.chunk` /
  `clauseChunks`; Kokoro's token plan, `planByTokens`, went with it). The
  Devanagari danda (`।`, `॥`, and "।।" as one mark; with or without spaces
  around it) is a sentence end in every `TextChunker` split, the reader's
  `splitText` and `ArticleCleanup.endsSentence` (#62).
- **Over-cap chunks**: `audio/TextChunker.splitToFit(text, fits)`
  re-splits a chunk that still overflows an engine's cap (clause
  punctuation → whitespace → hard cut, nothing dropped); VITS (pinyin
  packs) and cloud use a character predicate.
  `TtsEngine.maxInputChars` is the per-engine character cap.

### Narrator (`playback/`) — the owner of all in-app speech
The reader-session redesign (local plan `docs/release/READER-SESSION-PLAN.md`,
steps A → C1 → C2 → C3 → E → G). Since C1 every in-app read goes through the
one Narrator: the reader drives it directly (`ReaderPlaybackController`), the
Speak screen / previews / shares reach it through the service's
`ACTION_SPEAK` shim (`SpeakShim`; step E moves the in-app callers in-process),
and `MarmaladeSynthService` is its foreground host. System TTS
(`MarmaladeTtsService`) does not use it. The package itself is pure Kotlin.
- `playback/NarratorApi.kt` — `NarratorControl` (commands, one
  `StateFlow<NarratorState>`), `NarratorShell` (focus/host signals) and the
  ports the service shell will implement (`SessionResolver`,
  `SegmentPreparer`, `FocusPort`, `HostPort`, `ResidencyPort`, …).
- `playback/StartPolicy.kt` — pure start/hold: the pre-roll formula (it
  replaced `engine/PrerollGate`, now gone) minus the audio already banked,
  fed the session's RTF EWMA.
- `playback/RenderPlanner.kt` — pure "what to render next": ~60 s ahead for
  on-device voices (also while paused), cloud only this segment + the next.
  `NarratorConfig(todaysDepthOnly = true)` depth-limits every voice — how
  C1–C3 must run until G (Pocket held its lock for a whole utterance until
  #309 H1). The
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
  0.25–4, system TTS's range, for the intent's `EXTRA_SPEED`); permanent focus loss → `Paused(FocusLoss)`; 30 min paused → stopped
  (Idle, the shell stops). The same 30 min timer (`armRestTimer`, token
  `pausedToken`) runs from an article's stop, finish, failure or unplayed
  open too, and when it fires on an article still resting the article is
  retired, text and all (#347 q19): `state.article` goes null,
  `ReaderPlaybackController` drops its copy when it sees that, and a reader
  reopened afterwards fetches the page again (one still on screen hands its
  own copy back before Play, Next, Previous or a block tap: `reloadingFirst`).
  A focus request may be delayed (`FocusGrant.Delayed`: Android refuses focus
  during a call, ringing included, unless the request accepts a delayed
  gain): the hold counts as taken but suspended, like a transient loss, so
  Play during a call, or during any transient loss, leaves the session
  `Paused(Focus)` (shown as paused, not a silent Playing) until the GAIN
  resumes it (#347 q18). Previous/Next act on the article only (Next past
  the last block finishes it; from a stopped article both start playing, as
  the reader always did). `play`/`pause`/`toggle` act on the one-shot on air,
  else the article (notification, media keys); `playArticle`/`pauseArticle`
  are the reader's article-only buttons.
  A stop drops the article's audio and restarts its block on Play — a
  re-render need not cut the same chunks (an engine's cut may depend on its
  own state, as Kokoro's short first piece did).
  **Resume points** (issue #11): every rewind to "the heard chunk" (resume
  after an interrupting share, rewriting the other sessions on a flushed
  track) goes through `Session.listenerChunk()`, which steps back to the
  last chunk flagged `SynthAudio.resumePoint`. Engines that render whole
  pieces leave it true; streaming ones flag only a piece's first slice,
  so on-device voices resume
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
  A segment with an emoji's emotion streams too: each chunk goes through
  `ProsodyApplier.Stream`, which carries the resampler, tremolo and
  low-pass state across chunks (Fa M12; it used to render the segment whole).
- Device side (step C1): `di/NarratorModule.kt` builds the one `Narrator`
  (`NarratorConfig(todaysDepthOnly = true)` until G, loop on
  `Narrator.newLoopDispatcher()`, logcat tag `Narrator`) over
  `service/NarratorResolver.kt` (voice once per session: alias / installed /
  explicit / language-aware share, the no-alias fallback, rules, cloud flag;
  `NarratorPreparer` = per-segment language → `Preprocessor.prepare`; the
  phonemizer language it also resolves is vestigial since #235),
  `service/NarratorPorts.kt` (`ServiceHost` = "service is foreground now",
  `AudioFocusPort` = one `AudioFocusRequest` per hold, `NarratorStats` = TTFA
  into `VoiceLatencyTracker` + RTF into settings, `NarratorWakeLock`/`WakeLockArm`
  = held while buffering/playing, re-armed per heard chunk), `TopAppHold` (#52:
  while buffering/playing, plus a 5 s grace, holds a `TextToSpeech` session to
  the app's own engine so the process runs in `top-app`, see Known quirks),
  `EngineResidency`
  (the `ResidencyPort`), `KeepaliveCoordinator` (`KeepalivePort.onEngineSpoke`:
  once per session start, at the first chunk an on-device engine renders, so
  no voice, a failed render, a cloud voice or a voice sample keeps nothing
  warm, #369; a process
  start only brings back Persistent, with an engine installed: since #235
  every app update starts the process, #240; `MarmaladeKeepaliveService.stop`
  never stops a start still on its way to `startForeground`, which Android
  punishes with a crash: `PendingStarts` lets the service stop itself once
  foreground, C L2) and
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
  involvement). Caches under `filesDir/cloud/`; a failed cache write or
  row replace (a full disk) fails the refresh or discovery instead of
  throwing (`storeAndSync`, #312 L9); `sync` itself throws, and
  `CloudApiViewModel.setKey` shows it on the card (#318). A document with a
  non-https `baseUrl` or a provider id outside `[a-z0-9_-]+` (it names
  `voices-<id>.json` and is a part of every voice id) is refused whole, and
  the bundled list stays. The remote copy may add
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
- "Installed" = any provider key saved (`SettingsRepository.anyCloudApiKeyStored`
  → `CloudApiKeys.anyStored`: the loaded keys, else whether the key file or
  a plaintext key waiting to move exists, never the Keystore, because
  `CloudApiEngine.isInstalled` runs on the main thread, #308 L2). The keys
  themselves are `SettingsRepository.cloudApiKeys`, which reads `data/cloud/CloudApiKeys.kt`'s `EncryptedCloudApiKeys` (#128):
  `files/secrets/cloud-api-keys.bin`, AES-GCM under an Android Keystore key,
  excluded from device transfer by `res/xml/data_extraction_rules.xml`. The
  first read moves the old plaintext DataStore prefs (`cloud_api_key_<provider>`,
  legacy `cloud_api_key` as Venice) into it and deletes them. Only a file
  that can never be read (AEADBadTagException, damaged layout or contents)
  is deleted; any other failure (BACKEND_BUSY and the like, or an I/O
  error on the file or the settings DataStore mid-move) keeps it and caches
  nothing: `keys` emits empty after a few failed reads and keeps retrying,
  `set` throws `KeysUnavailable` (CloudApiViewModel shows it on the card),
  and so does `current()` (`SettingsRepository.cloudApiKeysNow`), which
  `CloudProviderStore.sync` reads so a busy Keystore at start leaves the
  cloud voice rows alone instead of dropping them as "no keys". A
  `SettingsRepository` built by hand in a test gets `InMemoryCloudApiKeys`. Configure UI: Engines tab → Cloud voices card →
  `ui/screen/CloudApiScreen.kt`.
- Key dialog (`ProviderKeyDialog`): a password field (#117). The typed
  draft lives in `CloudApiViewModel.keyDraft` (#156) so it survives a
  rotation, and never in `rememberSaveable`/`SavedStateHandle`: a secret
  must not enter the saved-instance-state Bundle. Closing the dialog
  clears it. "Show key" may stay saveable.

### Install / download
- `install/EngineCatalog.kt` — descriptors for installable engines
  (URL, sha256, archiveRoot, label, isRecommended, intro: see "Engine intro"). Single tarball
  per engine (`.tar.gz` since engines v29; the extractor still reads a
  `.tar.bz2`, picked by magic bytes).
- `install/EngineInstaller.kt` — HTTP download, sha256 verify,
  tar extract via Apache `commons-compress` (gzip through native zlib),
  crash-safe swap. Per-target `StateFlow<InstallState>` (NotInstalled /
  Downloading / Extracting / Installed / Outdated / Corrupt / Failed),
  a pack's seeded from its own folder.
  - Refuses up front (`InstallFailure.NO_SPACE`) when free space can't
    hold the remaining download + unpacked size + margin; HTTP 404/410
    maps to `InstallFailure.NOT_AVAILABLE`; a connection loss
    (`isConnectionLoss`) to `InstallFailure.CONNECTION` ("Couldn't reach the
    download server…", #349). `InstallState.Failed.failure`
    carries the kind; `ui/screen/EnginesScreen.installFailureText(state)`
    (string from `installFailureRes`)
    is the one localized rendering (engine cards, pack rows, onboarding):
    an unknown kind reads "Install failed", never `Failed.reason` (English,
    technical; logged). The same rule holds for every error the UI shows
    (Speak, effect previews, cloud cards): a string resource on screen, the
    exception's message in logcat. A progress line's TalkBack semantics
    are `progressAnnouncement` ("Downloading" / "Installing" once, not the
    byte counts).
  - An install is current when its `.install_meta.json` records the
    catalog's sha (or one of `sameContentAs`), or has no meta (only a failed
    meta write leaves none). Status checks only read it (#313): the old
    fallback stamped a missing meta from `verify`, without the target's lock,
    and could recreate the file mid-uninstall. An install that finds its
    target already current once it holds the lock returns success without
    fetching (`alreadyCurrent`, #307 M1: a tap queued behind an automatic
    update downloaded it all again), and reports no files changed. An
    install with no meta never counts as already current there, so an
    install over it downloads (#313). An outdated download counts as usable only when its layout is whole, for
    packs as for engines (`Outdated.usable`, #307 L12). No engine ships in the APK
    (#112, #235); the `contentFingerprint` path for 1.3.x's APK-copied
    Kitten went with Kitten.
  - A user's download whose connection drops retries by itself before it
    fails (#349, `downloadRetrying`): up to 3 more tries after pauses of 2,
    5 and 10 s (`DOWNLOAD_RETRY_PAUSES_MS`; the `downloadRetryPausesMs` seam
    is 0 in `TestInstaller`), each resuming from the partial through the same
    Range path. The state stays on Downloading meanwhile, so no Failed shows
    between tries, and each retry logs `Download of … dropped …; retry n`. A
    Cancel stops the pause at once (it polls the ticket every 100 ms). Only a
    connection loss retries, never an HTTP error, a full disk or a sha
    mismatch, and never an automatic update (a ticket with a `stop`):
    AutoUpdates keeps its own `RETRY_MS` policy.
  - A failed download keeps its partial archive for resume
    (`Failed.partialDownloadBytes`); "Remove download" →
    `discardDownload` / `discardPackDownload` deletes it. The partial
    survives a restart too (#313 M7a), so a download the phone froze or
    killed in the background resumes on the next tap: each download first
    writes a stamp beside it (`<name>.archive.sha256`, the catalog sha), and
    a stamp naming another sha discards the partial before resuming.
    `sweepStaleScratch` (when the installer is constructed) keeps a partial
    only while its target is still in the catalog and not a hidden
    language's, its stamp names the current sha, and it was written within
    `PARTIAL_KEEP_MS` (7 days: after a restart no screen offers Remove
    download). It deletes every other partial, orphan stamps, scratch dirs
    and other `*.tmp` names.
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
    (`drop(1)`), which would replay the old Failed under a fresh Retry, and only an engine's latest install run writes its row (`installRuns`, #150): the installer publishes Failed before `install` returns, so a Retry can start while the failed run is still finishing. `EnginesViewModel.install` (`installRuns`) and `EngineDetailViewModel.installPack` (`packInstallRuns`) drop a stale run's result the same way. An app restart clears it: flows start from the disk (a partial the
    sweep kept shows nowhere until the next tap resumes it).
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
    `<name>.old`, the scratch dir to `<name>`, then releases the engine (or
    pack) and deletes `.old`; if the second rename fails the old one moves
    back. The release comes after both renames (#313 L6): released first, a
    request waiting on the engine could reload it between the renames and
    find no folder or a half-swapped one. Renames don't disturb the loaded
    engine's open files and mmaps. The startup sweep moves a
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
  catalog's static pick, English Pocket since #235), and setup runs no phone check
  (`LanguageRecommender.recommend(guesses)`, `OnboardingViewModel`); the
  speed-up warning (alias editor, reader) shows only from a measured RTF, and
  not from the static 1.35 rule either (`SpeedPerfWarning.shouldWarn`).
  Chunk mode is playback, not a warning, so it still reads the prediction
  (`RenderPace.estimate`, ungated): without it an unused engine on a slow
  phone would stream, and stutter inside sentences, up to 1.35×, and system
  TTS never records a measured RTF, so it would stay there. An unused engine
  may therefore play whole pieces unwarned. Each use takes the switch as a defaulted `guesses`
  parameter, so the tests still cover the guessing path; the release gate's
  speed stage reads the switch from the Kotlin too. Nothing reads the probe
  while the switch is off.
- `perf/DeviceCapability.kt` — the probe, `DeviceCapability(settings)`: a
  Tier-1 CPU score from sysfs (null, "no signal", when no policy reports a
  real `cpuinfo_max_freq`: under 100 MHz counts as none, since the x86_64
  emulator's `dummy` driver reports 2 kHz, #77; a single-tier phone counts at
  most 2 cores, #309 M8, or a Snapdragon 450's 8 little cores outscored the
  6a), plus Tier 2, **read only**:
  the Kitten benchmark RTF a 1.3.x install stored
  (`SettingsRepository.kittenRtfMeasurement`, ignored if older than
  `MEASURED_SINCE_MILLIS`). Nothing measures since #235 removed Kitten, but
  the cost model stays in Kitten-probe RTF units (`DeviceProbe.measuredKittenRtf`,
  `EngineRecommender.probeKittenRtf`).
- `perf/EngineRecommender.kt` — every engine's cost is a fixed multiple of
  that probe RTF (`REFERENCE_COST`), measured once on the reference phone
  (Pixel 6a, 2026-10-09, `~/coding/scratch/engine-speed-18/`, lab
  `tts-training-research/engine-speed-lab.html`); borrowed from Marmalade
  STT's `SpeedBudget`. `recommend(probe, offered)` (#235): null without a
  probe signal or when the build offers no English Pocket, else English
  Pocket is the recommendation, wearing RECOMMENDED when predicted at
  RTF ≤ 0.6 (= `SpeedPerfWarning`'s line; 0.8 before #54) and MAY_BE_SLOW
  past 0.9 (it is the one English engine, so a slow phone gets it too);
  others are FINE up to 0.9, then MAY_BE_SLOW. Flavor-aware only through `EngineCatalog.visibleTo`; since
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
  other language takes only engines that speak it natively
  (`EngineDescriptor.languageCodes`), best first: the engine of the
  language's preferred voice pack (`VoicePackCatalog.PREFERRED_PACK`:
  Mandarin → VITS Chaowen, #173), then its own Pocket, then the rest (the
  same order `TtsLocales.defaultVoiceFor` routes by; #99's per-language
  Kokoro-or-Pocket switch went with Kokoro in #209). Then the first predicted ≤ 0.6,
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
  its bench ratio with/without that session (Pocket 1.70; table in the KDoc,
  Kitten's, Jenny's and Kokoro's rows kept as a record): on the
  6a Kokoro then predicted 0.46 (system TTS measured 0.40–0.43 in #50)
  against 0.97 under the pre-#52 screen-off `foreground` costs. Android 11 and older keep the slow placement
  (no TTS manager service, so no hold) and keep those pre-#52 costs:
  `FOREGROUND_COST`, picked by `DeviceProbe.readerOnFastCores` (=
  `TopAppHold.supported`, the hold's own SDK gate).
- Re-bench before changing a cost: costs are bench
  service RTF ÷ in-app probe RTF, and the bench must run on the reader's
  cores: `EngineBenchService --ez topApp true` holds the reader's TTS
  session for the run. **Where an engine runs decides its speed on the 6a
  (#50):** the bench service without that session (and, before #52, the
  in-app reader with the screen off) sits in the `foreground` cpuset (CPUs
  0–5: no X1); system TTS is bound by system_server with
  `BIND_SCHEDULE_LIKE_TOP_APP` and gets `top-app` (CPUs 0–7) for every
  client, TalkBack included; so does the app in front. Same text, same
  build (engines removed since): Kokoro 0.97–1.16 vs 0.40–0.43, Kitten
  0.24 vs 0.12–0.18. Fewer threads don't help
  in `foreground` (#25). Check a process's cpuset with
  `adb shell cat /proc/<pid>/cpuset`. Debug
  `devbench/DevStateService` replays onboarding and forces a probe value
  (`--ez onboarded false --ef kittenRtf <x>`: stored as if 1.3.x measured
  it; <= 0 clears it). **Checking the judgement itself (#146):**
  `EngineBenchService --ez cold true` renders the first sentence straight
  after the load, as the first Speak after a fresh start does
  (`DevStateService`'s `kittenProbeRuns` went with Kitten in #235). Findings
  (6a, 2026-11-04, with Kitten): the probe read 0.18–0.20
  with Kitten unloaded and 0.13–0.15 loaded (0.39–0.49 vs ~0.27 without the
  X1 cores), and it is stored once, so a probe taken while Kitten happens to
  be loaded leaves every prediction ~35% optimistic. On the reference phone
  every cost ratio still holds (Tier 1 +6…+24%, fresh probe −15…0%), but
  without the X1 cores Pocket slows far less than Kitten (0.32 → 0.45 vs
  0.13 → 0.26), so Tier 1 guesses it at 0.90 and the probe at 0.75: the
  fixed ratios don't carry across hardware. The engine's own second short
  sentence after a load predicted every engine near a line within −8…+17%.
  Driver, results and lab: `~/coding/scratch/mtts-speed-146/`.
- **Engine cards** (#315, Max's lab pick R2 / Plain / Icons): the Engines tab
  (`ui/screen/EnginesScreen.kt` `EngineCard`) and setup share
  `ui/components/EngineCardText.kt`. The title is the engine's language
  (`titleLanguage`, the translated `language_*` string) with
  `EngineDescriptor.familyName` under it; a developer, pack-based or
  multi-language engine is titled with its name, its languages under it. A
  missing engine is named by `EngineDescriptor.fullName` (#370): its
  `displayName`, except English Pocket, whose display name is the bare
  family "Pocket TTS": "Pocket TTS English" in "<engine> isn't on this
  phone" (alias card, the stand-in and has-no-voice notices via
  `EmptyVoice.downloadName`), the delete dialog's "last alias for <engine>"
  (`EngineAliases.slotName`), the voice-change card's downloads and intended
  engine, "<engine> engine not installed" (`EngineRegistry.displayName`), the
  reader's not-installed error and the dev Benchmark list. The
  Recommended pill ends the title line, or goes below it when the two don't
  fit (`ui/components/SplitLine.kt`, which also lays out the "Show more" line
  with the action icons). Install, Uninstall, Configure and Cancel are icons
  whose TalkBack label names the card's title; Update, Retry and Reinstall
  keep their word. No Speed or Quality on engines: `SpeedTier` and
  `EngineDescriptor.quality` are gone. Tested by `EngineCardTest`. Dialogs,
  the detail screen still say `displayName`; setup's download step uses the
  card title and `engineCardSubtitle` too (#367).
- **Engine intro: a tagline and description, or a credit line** (#301, Max
  2026-12-05): `EngineDescriptor.intro` (`install/EngineIntro.kt`) is an
  `EngineIntro.Pitch` (tagline on the card, description in the install and
  details dialogs and on the engine page) or an `EngineIntro.Credit` of two
  plurals of the voice count (q21, Max 2026-12-07, #371): the card's
  `cardRes`, under its "Pocket TTS" family line, "Text to speech engine by
  Kyutai with 10 voices", and `fullRes` for the dialogs and the page,
  "Pocket TTS, a text to speech engine by Kyutai with 10 voices". After the fine-tune credit a comma goes before "with" ("…by
  takuma104 and Marmalade, with 4 voices"). Each is a whole sentence per
  locale (`engine_pocket[_de|_ja]_card_line` / `_line`), so each language
  orders it and applies its plural rules; no " · " for a speech engine to
  name, so TalkBack reads the Text as is. Every Pocket engine has a credit
  (Small Pocket borrows English's, `POCKET_CREDIT`); only hidden Hindi (its
  #172 draft, `engine_pocket_language_tagline` + `engine_pocket_hi_desc`) and
  VITS keep a pitch. German has its own pair, crediting Marmalade's fine-tune
  in the Japanese pattern (#376, Max 2026-12-08: "…by Kyutai, fine-tuned for
  German by Marmalade, with 1 voice"); Japanese's names takuma104 and Marmalade. The count is `EngineVoiceCount.of(engine)`:
  `PocketVoiceFiles.offeredKeys` (the pickers' own set, so withheld and
  held-back voices are already out), 0 for an `fdroidOnly` engine on Play or a
  hidden language; never hand-typed. Rendered by
  `ui/components/EngineIntroText.kt` (`engineTagline` / `engineDescription`).
  Tested by `EngineCreditLineTest`.
- `install/QualityGrade.kt` — the voice packs' ranked scale, shown by
  `ui/components/QualityMeter.kt` (#78). Max's listening grades, pinned by
  QualityGradeTest; agents never change them.

### Preprocessing
- `preprocessing/Preprocessor.kt` — applies the rule set. Before each rule it
  shortens whitespace runs of 25 characters or more (`shortenLongRuns`, #318):
  linebreaks, parens and heteronym are quadratic in a run's length and stay as
  the CLI has them. The ends of a run are kept because a rule may take a
  character off them (ampersand); a property test compares every rule's output.
  Only spaces, tabs and newlines: a run of `\r\n` isn't shortened.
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
  billion" → "1.5 billion dollars") (#121), or its abbreviation glued on
  ("$1.5B", "$50M", "£2bn", "$10k"; #311 M4, not in the CLI); the CLI's
  `ts/src/preprocessing.ts` matches since its #46. The time rule writes an
  undotted am/pm in capitals and reads an hour with only a suffix ("7:05 am"
  → "seven oh five AM", "7pm" → "seven PM"; "a.m." stays as written):
  English Pocket reads a lowercase "am" as the word (#188; the CLI's
  `_time` needs the same change). The `year` rule (#191; English Pocket's
  set, and the full set VITS uses since #192; not in the CLI) runs just
  before `number_sign`/`number`: Pocket reads a digit year the way people say
  it ("1600" → "sixteen hundred", "1066" → "ten sixty-six"; Whisper on
  renders), but `number` spells everything outside 1900-2099 as a count, so
  "in 1850" became "one thousand eight hundred fifty". It writes a 1000-2099
  out as a year as a decade ("1850s"), after a capitalised month or an era,
  before an era, and (1900-2099 only) after any year word ("by", "of", "from"
  …, with a range: "from 1914 to 1918") or alone on its line. A 1000-1899
  with no month or era is a year only after "in", "since", "year" or "years"
  ("the year 1500"), or as a decade (#347 q12, Max 2026-12-05): "1234", "1850
  people", "a total of 1250.", "by 1850" read as counts. A lowercase word
  after it that isn't a small word ("in 1201 cases") leaves it to `number`
  unless it's a round hundred.
  1900-2099 with no year context still reach the engine as digits, which
  Pocket reads as a year. An amount of money isn't one (#192): `number`
  spells a 1900-2099 followed by a currency name (a scale word may come
  between: "1999 million dollars") as a count, so "$1999" → "1999 dollars" →
  "one thousand nine hundred ninety-nine dollars" (Pocket said "nineteen
  ninety-nine dollars", heard as "$19.99"); "in 2020 dollars" pays for it.
  Nor is a number with a thousands comma ("1,999 people", "2,000").
  A zero-led run ("048213", "02134", "007") or one over nine digits without
  thousands commas reads digit by digit (#311 M2; the CLI still reads them as
  quantities). A zero-led ordinal ("02nd") reads as the ordinal, unchanged.
  The slash `date` rule (#311 L13; the CLI reads every date month first)
  takes a part over 12 as the day; with both ≤ 12 it reads month first only
  for a `Locale.getDefault()` region in `MONTH_FIRST_REGIONS` (US, PH, CA …,
  or none), day first ("the fifth of December 2025") elsewhere; a date
  neither order reads stays whole (`expandNumber` skips its digits).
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
- Each rule's switch description is a string resource,
  `preprocessing_rule_<name>_desc` in `strings_preprocessing.xml` (all 8
  locales, #130A; `PreprocessingRule.descriptionRes`). A new rule needs one
  in every locale (`PreprocessingRuleDescriptionsTest`). An example shows
  what the rule really outputs, so one that writes English words keeps its
  English example in every locale.
- `preprocessing/EngineProfiles.kt` — default rule sets per engine.
  Pocket's language engines get no rule that writes English
  ("Ich <3 dich" read "Ich heart dich"); their engines read numbers and
  symbols in their own language. **A new default rule never reaches a
  customised rule set** (Forgejo #130): once someone toggles any rule for an
  engine, the stored CSV is the whole set, so e.g. `heart`/`number_sign` are
  off for them (an English profile customised before the split reads "<3"
  as "<three" again) until they tap "Reset to defaults".
  `FULL_DEFAULTS` (every rule; Kitten's set until #235) is VITS's and any
  unknown engine's. **Per utterance (#140):** a VITS pack in another
  language keeps only `EngineProfiles.STRUCTURAL` (the Pocket language set)
  among the enabled rules (`EngineProfiles.forUtterance(engine, voiceId,
  enabled, espeakLanguage)`, called by `MarmaladeTtsService` and
  `NarratorPreparer`; it reads the pack's `languageCode` from the voice id;
  `espeakLanguage` decides for the grace engines and for a cloud voice,
  where it is the text's language: a cloud voice reading another language
  than English keeps only the structural rules too, review B M9), so "9:30" or
  "#5" aren't written as English words. Kitten reading non-English narrowed
  the same way (#136, #138) until #235. Chinese digits
  become Chinese numerals for the Chaowen pack (`ChineseNumbers.expand`:
  九点三十分, 百分之七十五, 二零二六年三月十一日, 摄氏度; see VITS below);
  `lang/ChineseNumbers.isChinese` (Han, no kana, at least as many Han
  characters as other-script words) tells Chinese text apart. Pocket's
  language engines drop a bare "<" or ">".
- **Readable text (#295, Max 2026-12-02; `preprocessing/ReadableText.kt`).**
  Every path that speaks gets its text from `Preprocessor.prepare(raw, rules,
  engine, voiceId)` → `PreparedText`: rules, emoji strip, then what the voice
  can't read skipped. Callers: `MarmaladeTtsService.textFor` (streaming,
  batched, offline fallback: each for the voice that finally speaks, after
  every reroute) and `NarratorPreparer`. Never call `Preprocessor.apply`
  straight from a synthesis path.
  - `ReadableText.scriptsOf(engine, voiceId)` is the one table, from each
    engine's text front end (tokenizer pieces checked 2026-12-02): English,
    small Pocket and Kyutai's languages Latin; Japanese kana + Han + Latin
    and the one Greek letter its tokenizer has, α ("プラスα"); Hindi
    Devanagari + Latin (spelled out as Hindi letter names); Chaowen Han +
    Latin (Mandarin letter names); the Ukrainian pack Cyrillic only. Null =
    nothing skipped: cloud voices and the screen-reader grace engines
    (espeak reads many scripts). **A new engine or language needs its row.**
    English's tokenizer does hold some Greek, Cyrillic, Hebrew, Arabic,
    Devanagari and Thai letters, but the model speaks only English, and the
    rest are raw bytes it voices as noise.
  - Each run of letters of another script, marks and joiners with it, is one
    gap that `tidy` closes (empty brackets, doubled commas, 。 and । as ".").
    Text with nothing to skip is untouched. Digits of any script become ASCII
    *before* the rules (no tokenizer has pieces for the others), with Arabic's
    decimal, thousands and percent signs.
  - **A skip must not change the meaning.** Greek letters used as symbols stay,
    as before #295 ("20 μg" without μ is a million times the dose):
    `greekSymbols` keeps runs of up to 3 letters in text the voice otherwise
    reads, except the short words of a Greek phrase with a longer word. `tidy`
    keeps a number's sign and point, drops the hyphen in "Союз-10" (it would be
    minus ten; after a script written without spaces it is a minus and stays,
    "気温は-5度", except after a one-letter counter, "9時-17時"), and puts a
    comma between two numbers a gap separated ("10 500"
    is one number in French). No μ → µ mapping: English's tokenizer has a piece
    for μ U+03BC, none for µ U+00B5 or Ω, and the other tokenizers for neither.
    Still lost: a number's multiplier or unit written as a word or character of
    another script ("10万" → "10", "5 млн" → "5").
  - No letter or number left after skipping → empty text → `start()` +
    `done()`, no audio, no error (an `error()` makes TalkBack drop the item's
    later parts, #295's 6a test). With nothing skipped, only text that is all
    punctuation with no spoken value (`SILENT`: "…", "—", "?!") is silenced;
    every other symbol goes to the engine as before. A word only a rule wrote
    ("&" → "and" between two skipped words) doesn't count, nor does markup.
  - A voice that can't speak here (`emptyVoiceOf`) never turns text into
    silence: its engine still fails, so the offline fallback gets its turn. In
    the app `SegmentRenderer` still fails on an engine that isn't downloaded.
  - Nothing maps back to the source text: system TTS sends no `rangeStart`,
    and the reader highlights whole blocks by index, so a skipped run can't
    shift a highlight. If word ranges are ever added, they need an offset map
    through the rules too, not only through this.
  - Logs: `Preprocessor: skipped text <voice> can't read: DEVANAGARI×12
    nothingLeft=true`, never the text; `onSynthesizeText`'s line ends with
    the request's `lang=`, which says nothing sure about the text (Android
    fills in the default language when an app's `setLanguage` was refused).
  - `TextToSpeech.LANG_NOT_SUPPORTED` is -2, as is `STOPPED`: passing it to
    `callback.error` ends the utterance without telling the client.
- `preprocessing/EmojiProsody.kt` — detects emoji → emotion mapping
- `preprocessing/ProsodyApplier.kt` — shapes PCM for an emotion (one
  resample for pitch and rate, gain, tremolo, distortion, low-pass); `apply`
  for a whole buffer, `Stream` piece by piece with the same output
- espeak-ng's text and IPA fixups (`phonemizer/EspeakPhonemizer`,
  `EsTextFixups`, `SymbolWords`, `DegreeFixups`, `EnPhonemeFixups`, the JNI
  shim's clause-punctuation and dash re-injection, `tools/espeak-shim-check`)
  went with espeak in #235; see git history before #235 if an IPA engine
  ever comes back.

### Language of unclear text (#134)
- `lang/LanguageRoute.kt` decides the language of text that names none, for
  all three routes: system TTS (`SpeakerResolver`, which adds its own minimum length and Dutch words, #319),
  the Narrator's per-segment step (`UtteranceLanguage.resolve`, from
  `NarratorPreparer`) and the reader/share voice pick (`LanguageVoiceSelector`).
  Max's rule (2026-11-03, CLI #44): unclear text is in the **prior**'s
  language; it switches only when clearly foreign. A port of the CLI's
  `ts/src/lang_route.ts` over the same `langdetect.tab` (byte-identical, so
  the thresholds are the CLI's: 3 foreign-leaning words, 2/3 of the leaning
  words, a total cost gap of 300 over the prior; names, inner-capital
  products and words that aren't sentence-initial capitals carry no
  evidence). `LangDetector.detect` is now only the eval's "before".
- **Prior** (`priorFor(engine, stored)`): an explicit alias language
  (`UtteranceLanguage.isAuto(stored)` is true only for `LangDetector.AUTO`;
  a null column no longer means auto, that was Kokoro's rule); else the
  voice's own language when it isn't English (`PocketLanguages.byEngine
  (engine)?.code`: a Pocket language engine; #44b's case was an auto Kokoro
  `ff_siwis`); else the system locale's
  (`Locale.getDefault()`, read per decision). Who speaks is judged under the
  phone's language or the request's, whichever `SpeakerResolver` expects (#319).
- **Android's differences from the CLI policy** (agreed with the head,
  2026-11-03): (1) a locale or request language counts when
  `LangDetector.espeakCodeFor` maps it (the name outlived espeak), not only
  when the detector scores it, so Bulgarian stays bg where the CLI reads
  English; (2) text with no Latin letters (Cyrillic, Greek) gives the
  trigram table no evidence and keeps the prior; (3) on system TTS the
  request's language replaces the locale as the prior, because Android sends
  the default locale for a client that sets none, so it can't tell an
  explicit language from a default one; the CLI's explicit code is a hard
  override instead. The voice's own non-English language still comes first.
  (4) Dutch (#311 M1): every Pocket language is a route language, so a
  Dutch voice or locale is a Dutch prior. Neither table has nl trigrams, so
  Latin text under a Dutch prior is weighed against German
  (`SCORED_STAND_IN`, nl → de) and stays Dutch unless clearly a third
  language (an English article switches, and so, wrongly, do 2 to 5% of
  Dutch sentences, #319; German text stays Dutch too). The CLI routes nl as English.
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
  those on purpose. Every migration is in `MIGRATIONS`; `MigrationChainTest`
  fails when a version from v10 to the newest exported schema has none.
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
  default voice's row (English Pocket's Alba since #269; Mary before, Kitten's Bella until #235;
  never retire it without moving the check) is missing under a current stamp: Room's destructive
  fallback wipes the tables but not DataStore, which left every voice list
  empty for good (#110).
- `data/db/VoiceMeta.kt` + DAO — installed voices (engine, voice id,
  display name, gender, language, isInstalled flag)
- `data/db/VoiceAlias.kt` + DAO — user "personas" (name + engine +
  voiceId + speed + effectId + phonemizationLanguage + expressiveness).
  `phonemizationLanguage` is **vestigial since #235** (only Kitten acted on
  it): the editor saves null and shows no language field for an on-device
  voice (#346 removed English Pocket's disabled one). In 2.0.0 the screen-reader grace period's Kitten
  acts on it again (#266): `UtteranceLanguage.espeakFor` and
  `renderLanguage` have their 1.3.4 Kitten branch back (#306 L10), so a kept
  Kitten alias on auto reads the detected language, accented, and
  `UtteranceLanguage.resolve` detects only for Kitten. The column, the
  `TtsEngine` param and `espeakFor` await removal with the grace period (2.0.1).
  **A cloud alias keeps its one language in this column** (#319, Max
  2026-12-03 22:00: one language per alias), ISO-639-1 ("de"); no Room
  change. Read and write it only through `VoiceAlias.cloudLanguage`,
  `withLanguage` and `readingLanguage` (the text rules and detection prior
  see null for a cloud alias, so its rules are what they were before).
  `fallbackAliasId` holds another alias's **id** (not a FK; the editor
  writes ids since v1.1.0). `expressiveness` (v12, #36) is **unused since
  #232**: it held the alias editor's Expressiveness slider (Pocket's
  temperature, 0.2–0.7). The slider, its strings and the alias → engine
  plumbing (`EXTRA_EXPRESSIVENESS`, the `ResolvedVoice` / `OneShotVoice` /
  `SpeechPlayer` / `SynthParams` fields, the `TtsEngine` param) are gone;
  the column stays with no migration so a downgrade keeps working, and the
  editor saves null. See [Locked levels](#locked-levels-232) below.
  `sentencePauseMs` (v13, #96, `NOT NULL DEFAULT 0`) is the pause between
  sentences ([Pause between sentences](#pause-between-sentences-96) below);
  it rides to the engine on every path an alias reaches: the Narrator
  (`ResolvedVoice.sentencePauseMs` → `SegmentRenderer`), the Speak screen
  (`SpeechPlayer.speak` → `EXTRA_SENTENCE_PAUSE_MS` →
  `OneShotVoice.Explicit.sentencePauseMs`) and system TTS
  (`SynthParams.sentencePauseMs`).
- <a id="locked-levels-232"></a>**Locked levels (#232)**: each Pocket voice
  samples at one fixed temperature ("expressiveness"), picked by Max's ear
  as closest to its speaker; there is no user setting (Max, 2026-11-21).
  `engine/pocket/PocketTemperature.forVoice(key)`: the debug knob, else the
  voice's lock in the generated `PocketVoiceTemperatureData.byVoice` (voice
  key → 0.3/0.5/0.7/1.0, no clamp: 1.0 is allowed), else `DEFAULT` 0.3
  (Kyutai's recommendation; 1.1.0 always sampled at 0.7). `PocketEngine`
  (every language and Small Pocket) looks it up by the key it renders
  (`voiceToRender`, after retirements and the missing-voice fallback) and
  logs `request temperature=… (locked|default|debug knob)` per request. The
  table comes from Max's picks in the shortlist lab
  (`~/labs/_state/shortlist-lab.json`, `{"voices": {key: {"level": …}}}`):
  `python3 scripts/voice-roster/temperatures.py --picks <file>` rewrites it,
  rejecting keys not in `scripts/voice-library/latents.json` and levels off
  the four; entries without a level are skipped. The lab's file also holds
  picks for voices that aren't Pocket voices here (Siwis, d_29da): run it on
  a copy filtered to the offered voices (#284). Every explicit pick is
  locked, 0.3 included. After a lock changes, rerun the roster
  (`run.sh --voices <the latents.json keys>`, then `gains.py solve` and `table` by hand, as `scripts/voice-roster/README.md` says) and
  re-render the voice's sample: gains are measured at the lock. Debug knob
  `temperature=<t>` overrides every voice.
- `data/db/AppAliasMapping.kt` + DAO — per-app routing (packageName
  → aliasId). `aliasId` is deliberately **not a foreign key**: the alias
  upsert is a REPLACE (delete + insert), so a cascade would drop an app's
  routing on every alias edit (`text_rule.scope` has the same trap). So
  `AliasViewModel.delete` calls
  `releaseAppsRoutedTo` (making an alias primary keeps its routes since #319), `AppRoutingViewModel` runs `deleteOrphans()` when
  it starts, and its `mappings` hides rows naming a missing alias. The
  routing sheet never shows an alias id (GitHub #32 showed "Routed to
  <uuid>" and regressed once; `AppRoutingViewModelTest`,
  `AliasViewModelTest.deletingAnAlias_freesItsAppsToBeRoutedElsewhere`,
  `AppAliasMappingDaoTest` guard it).
- `data/SettingsRepository.kt` — DataStore Prefs (theme preset, theme
  mode, primary aliases, keep-engine-loaded, per-engine preprocessing
  enables, the last "What's new" notes seen — see Navigation). `keepEngineLoaded` is **stored but unused** as of v0.1.16
  — UI toggle was removed; the engines don't honour it yet.
  A file that can't be parsed starts over empty (`SettingsCorruptionHandler`,
  #312 L7) instead of every read throwing: nothing the user made is in it
  (aliases, routes and effects are Room, cloud keys their own file), but
  setup runs again and the settings reset; its KDoc lists what goes.

### Pause between sentences (#96)
An alias's `sentencePauseMs` ([`data/SentencePause.kt`](app/src/main/java/app/marmalade/tts/data/SentencePause.kt):
Natural 0 / Short 250 / Medium 500 / Long 1000; a paragraph break gets
`paragraphMs` = 1.5×) is silence added on top of the voice's own pause,
only BETWEEN sentences. Never for cloud voices (`SentencePause.appliesTo`;
the editor hides the slider and saves 0). **At Natural every engine takes
its pre-#96 path**: each check is `sentencePauseMs > 0`, pinned by
`PocketSentencePauseTest` (chunk plan identical to the old call) and the
`SentenceGapsTest` identity cases.
- **Where it goes: one rule.** `SentenceGaps.isSentenceBreak(before, after)`
  (`engine/SentenceGaps.kt`): after `. ! ? …` (and 。！？ and the danda), unless
  the next text starts lower case or with a digit ("Well… maybe", "“Wait!” she
  said", "approx. 5") or the period ends an abbreviation, an initial or
  letters joined by periods ("Fig.", "Dr.", "J.", "U.S."). Clause marks and
  word cuts never take one. A blank line takes the paragraph pause (1.5×),
  inside the same engine request. No `TextChunker` split cuts at such an
  abbreviation's period either (`SentenceGaps.isAbbreviation`): `chunk`
  for Pocket, VITS and cloud (#124). A line break after it still splits. "I" and a
  lower-case letter not before a digit ("did I.", "Così è.") are words, not
  initials (#124 review); "plan B." still reads as an initial. A German day
  before its month ("am 14. März", "3. Okt.") is no sentence end, nor a
  yearless "28.02." before lower case or a digit (#138: Kokoro German, since
  removed, cut "am 14." off as a piece of its own); `isAbbreviation` takes the text after the
  period for this (`AFTER_WINDOW`, 12 characters). Only that part of the rule, so text without an abbreviation or
  a day number chunks exactly as before. With
  the default text rules the `abbreviation` rule has already rewritten "Dr.",
  "Mr.", "St.", "U.S." and the like, so what reaches the chunkers is "Prof.",
  "Fig.", "vol.", initials, and everything when that rule is off.
- **Who adds it.** `TtsEngine.synthesize/synthesizeStream(…, sentencePauseMs)`
  carries it; each engine puts it where its audio has a sentence end:
  - Pocket and VITS (Kitten's `SentenceGaps.Follower` went in
    #235): a silence chunk (not a resume point)
    after each chunk the rule says, never the last. Their plans come from
    `SentenceGaps.byParagraph`: with a pause, each paragraph is chunked on
    its own (Pocket's preprocessing collapses blank lines) and its last chunk
    gets the paragraph pause. Pocket and VITS merge tiny sentences as at
    Natural except across a real sentence end (`TextChunker.chunk(keepApart)`),
    so "Yes. No." gets its pause while "Fig. 3" and clause marks still merge.
- **Paragraphs in the reader** are segments: `SegmentRenderer.render(…,
  pauseAfterMs)` ends every segment but the session's last with a silence
  chunk (`Narrator.paragraphPauseMs`; not a resume point). System TTS sends
  a whole utterance as one request and the engine adds the paragraph pause
  at its blank lines, so no paragraph pays a fresh first-audio wait. On the
  6a at Medium, a two-paragraph request's sentence gap grew by 500 ms and
  its paragraph gap by 750 ms (Pocket and VITS within ~120 ms, their chunk
  edges differ from mid-chunk gaps).
- **RTF.** An added pause renders in no time, so it is marked
  (`SynthAudio.addedSilence`, set by `SentenceGaps.silence`) and `SegmentRenderer` leaves it out of the measured RTF
  (`SynthAudio.renderedMs`). Counted, a Long pause made Pocket look ~25%
  faster on the 6a (per-read RTF 0.31 against 0.42 at Natural; left out,
  0.43 at both), and that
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
  (then) per read fell from 2.5–3.3 s at Natural to 0.1–0.4 s at Medium and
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
  - **Apps see aliases, not voices** (#343, Max 2026-12-05: "We don't
    expose voices to apps, we expose aliases to apps"; `service/AppVoices.kt`).
    `onGetVoices` lists the user's aliases by their own names: an on-device
    one whose live voice is on the phone (`advertisableVoices`: released,
    not hidden, downloaded), in its voice's language and region, then a cloud
    one whose provider has a key, in its Language row's language (network,
    high latency). No bare voice or cloud catalog voice is listed.
    `onIsLanguageAvailable`, `onLoadLanguage` and `CheckVoiceDataActivity`
    count a language only through an alias that speaks it (a grace user's
    Siwis alias: every language she reads, #267); a cloud alias that is no
    primary is listed, so an app may pick it, but counts for none (a cloud
    voice is never a fallback, #325). English stays the baseline: available
    whenever an on-device alias is listed, whatever its language; a cloud
    primary counts only for its own language, never English by itself
    (#351 M1, review L2), so with only cloud aliases English is available
    only through an English cloud primary, else `LANG_MISSING_DATA` (as with
    nothing listed). `onLoadVoice` (and
    `onIsValidVoiceName`) answers SUCCESS only for a listed name, so a
    client's old voice id, or a renamed or deleted alias's name, gets ERROR
    and keeps its previous voice (q10). Alias names are unique (Room index).
  - **What a request's name means** (`resolveSpeaker`): a listed alias's
    name is the app's own alias (row 1, like a route; a route wins), unless
    it is a default `onGetDefaultVoiceNameFor` named for that app (Android
    stamps the default language's default name onto every client at
    connection, the auto-fill echo): those are kept per calling uid in
    `named_default_aliases` (`<uid>:<alias name>`, outliving the process), and
    a request from that uid naming one is routed as no name. By name, the
    string Android stamped, so a renamed alias's old name given to another
    alias stays an echo for that app (#351 L2; early 2.0.0 test builds kept
    `<uid>:<alias id>`, which now match nothing). The set only grows: an
    alias once named as an app's default can't become that app's own pick
    later (#351 L1, left: the only fixes found guess `setVoice` from the order
    of binder calls, and a client's `getDefaultVoice()` asks the same thing
    without stamping it; the cost is the language's routed voice instead of
    the pick, never silence or a provider). Per app, so
    one app's echo never cancels another's pick. **The echo's locale is ours
    too (#370 rule d):** Android stamps the named alias's own locale with the
    name (Thorsten's de-DE when he stands in for English), so the language
    each entry was asked for is kept beside it (`named_default_asks`,
    `<tag> <uid>:<alias name>`, the latest per entry, outliving the process;
    written disk first, then memory, one writer, so a failed write changes
    neither; a country that isn't a region code is dropped) and an echoed
    request asks for that language instead (`askedBy`), but only while that
    language still has no voice of its own (`SpeakerResolver.hasOwnVoice`)
    and `defaultFor` would still name that alias for it. Otherwise the
    request's own language counts, as before: `setVoice(Thorsten)` and our
    echo of him are the same request, so a reader app set to Thorsten for a
    German book keeps its short German lines after English is installed or
    another stand-in would be told (review finding 3). The check shares the
    request's primaries, resolver and its one lazy scan of the installed
    voices (`resolveSpeaker`'s `onPhone`, passed to `defaultFor`/`appVoices`):
    on the 6a (R8) it cost 16.5 ms median on the stand-in path with its own
    scans, 7.2 ms shared (one scan the stand-in path makes anyway), 0.2 ms
    where the asked language has its own voice (#370 review D). Without the memory,
    short lines (under `MIN_EVIDENCE_LETTERS`) followed the stamp: the
    stand-in's own language, no "speaking for" notice. The memory is read
    when the request is spoken, so an utterance queued before the app asks
    for another language is labelled with the new ask (the request carries
    nothing from queue time to key on), and one app with two TTS instances
    that got the same name shares the latest ask. Any other name is no name:
    normal routing, no gender-matched stand-in (q10). A plain availability
    check posts no "voice not installed" (q9); a speech attempt does.
  - **Warm-up follows the loaded language** (#240): `onLoadLanguage` warms
    the engine of `warmUpVoiceFor`, who `SpeakerResolver.choose` has speak a
    request in that language with no text yet (#370: English with no voice
    warms its stand-in, not voiceless Alba; nothing when nobody would speak).
    Before #240 every language warmed the English primary's engine. Logged as
    `MarmaladeTtsService: warm-up: <engine> for lang=…`. The framework calls
    `onLoadLanguage` from `super.onCreate()` with the phone's TTS language
    (and when the user picks a language in Android's TTS settings); a
    client's `setLanguage` goes through `onLoadVoice` instead (6a, #240). So
    a cold start warms the phone language's engine before any client asks
    (the bet for TalkBack), and a first request in another language loads
    its engine beside it.
  - **Invariant: `onGetDefaultVoiceNameFor` only names a voice
    `onGetVoices` lists** (#108). The framework looks the name up in the
    list: an unlisted one makes `getDefaultVoice()`/`getVoice()` return null
    and `setLanguage()` return `LANG_NOT_SUPPORTED`, while speaking keeps
    working (reproduced on the 6a). Found chasing Samsung Routines' "Couldn't
    load voices" (GitHub #37); whether it is that report's cause is
    unconfirmed without a Samsung phone. The answer (`defaultFor`): the
    language's primary if listed, else another listed alias of the language
    (its region first), else one that reads it (Siwis), else the main alias
    when it is on-device, else the first on-device alias listed, else none;
    never a cloud alias but the language's own primary (#351 M1, #325 review
    H1). Reproduce
    a client's view with the smoke probe's `voices` mode
    (`scripts/release-smoke/README.md`).
  - **Snapshots.** The list reads the service's snapshots of the primaries
    and the keys (`followPrimaries`, `followCloudKeys`). Before they arrive
    (`onLoadLanguage` runs in `onCreate` on the main thread), one read of
    the primaries; the keys then only off the main thread (the Keystore may
    be waited on), while on it any key stored counts (`anyCloudApiKeyStored`,
    review L3). A failed read is none: a failed key read costs only the cloud
    aliases (#351 L3). `CheckVoiceDataActivity` answers on
    the main thread, so any key stored counts there.
  - **Country matches** (`TtsLocales.availability`): a language/region is
    `LANG_COUNTRY_AVAILABLE` when a listed alias carries that region;
    English with an on-device alias listed is at least `LANG_AVAILABLE`, and en-US
    always a country match (en-GB is one only with a British voice, #116).
    `TtsLocalesTest` walks every released catalog row, so a pack released in
    a language the ISO maps lack fails
    there instead of shipping as `LANG_NOT_SUPPORTED`.
  - **No voice installed** (a fresh install: the APK carries none, #112,
    #235; Android's own system voice covers accessibility meanwhile):
    English is `LANG_MISSING_DATA` (`TtsLocales.availability`, matching
    CheckVoiceDataActivity's "eng-USA unavailable"), `onGetVoices` is
    empty, `onGetDefaultVoiceNameFor` is "", and `onSynthesizeText` calls
    `error(ERROR_NOT_INSTALLED_YET)` then `done()`, no `start()` (AOSP dispatches
    the error to the client from `done()`; without it the client hears nothing). With no primary
    alias the absolute fallback is an installed voice: speech still routes
    (rows 4 and 6). Since #357 every downloaded engine has an alias from
    start-up or its install on, so this is only the moment in between; while
    it lasts, no alias means nothing is listed: English answers `LANG_MISSING_DATA`, every other language
    `LANG_NOT_SUPPORTED`, and the default name is "" (setLanguage fails;
    plain speech still works).
- `service/CheckVoiceDataActivity.kt` — Android invokes this to
  enumerate the available languages (BCP-47 → ISO-639-3 conversion): the
  aliases' languages through `AppVoices.languages`, the same rule the
  service's voice list uses, with English's baseline (any on-device alias
  listed) as `TtsLocales.availability` has it, so the two agree (q24; a
  French-only phone reported English unavailable while the service said
  available); other catalog voices' languages are reported unavailable
- `service/GetSampleTextActivity.kt` — the sample sentence for Settings'
  "Listen to an example", in the language Settings asks for (its
  `language` extra), read from that language's resources (#312 M9);
  a language with no translated `service_sample_text` (`SAMPLE_LOCALES`)
  answers `LANG_NOT_SUPPORTED`, so Settings uses its own sentence
- `service/TtsRouter.kt` — `@Singleton`: the narrator's alias by id, else the main
  alias. System TTS finds an app's own alias in `MarmaladeTtsService.resolveSpeaker`.
  Gotcha (#176): its caller package comes from
  `getNameForUid(callerUid)`, which Android 11+ package visibility filters,
  and the manifest's `<queries>` covers LAUNCHER apps only. A per-app row for
  the release-smoke probe (no launcher entry) never fired on the 6a: the
  request got the primary alias. Expect the same for TalkBack, which has no
  launcher entry either. Android's own Settings → Text-to-speech → Play
  can't be routed either: Settings runs as the shared `android.uid.system`
  uid, so `getNameForUid` never gives `com.android.settings` (a Settings row
  spoke the primary alias on the 6a, #218). Test routing with an ordinary
  launcher app.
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
  PROCESS_TEXT included → speak). A share longer than a label plus
  `MAX_URL_CHARS` is prose without a scan, and the trailing-bracket trim is
  linear (#312 L14: a crafted share froze it). Unit-tested on the JVM.
- `service/SpeakDispatcher.kt` — wraps the foreground-service start
  intent for shared text (share sheet, PROCESS_TEXT, the reader's "read
  text as-is"); marks it `EXTRA_SHARED`. Every `ACTION_SPEAK` with no
  voice named (shared or not since #325 review M4) goes to the Narrator's
  resolver as `OneShotVoice.LanguageAware`, which detects the whole
  text's language once and uses the same choice as the
  reader (`LanguageVoiceSelector`: that language's primary → installed
  on-device voice → `VoiceForLanguage`'s on-device last step; unclear text
  is the phone's language, never the main alias's), logged as `D/ShareVoice`.
  With nothing that can speak (`VoiceChoice.None`, #368) `NarratorResolver`
  throws `NoVoiceException`, the Narrator fails it as `MODEL_MISSING` with no
  engine, and `postErrorNotification` says Speak's "Tap to install a TTS
  engine" (`speak_install_cta_generic`), its tap opening Engines
  (`FirstVoiceNotification.openEnginesTap` with no engine). Explicit-voice
  callers (Speak screen, previews) and the reader are untouched. System TTS
  has its own resolver, next.

### Who speaks: one primary per language (#319)
- `data/PrimaryAliases.kt` (pure) computes each language's primary from the
  stored pointers and what is on the phone *now*: a deleted primary, or one
  whose voice went away, needs no repair, and gets its place back if the
  voice returns. `PrimaryAliasRepository` feeds it: `primaries` (a flow),
  `now()`, `settle()` (writes the computed state down: every start, after
  every install, around an alias save or delete), `make`/`release` (the
  editor's switch, applied at once). **Every alias speaks one language**
  (#319, Max 2026-12-03 22:00): an on-device one its voice's, a cloud one the
  language in its editor's Language row (`languageOf`). A cloud alias is
  primary only where the user said so, by its editor's switch: on by default
  for a new cloud alias (or one whose language changed) when its language
  has no primary, and Save sets the pointer. `settle()` never makes a cloud
  alias primary by itself; on-device ones fill in by themselves. The
  on-device switch can be turned off unless nothing else on the phone could
  speak (`canTurnOff`). A cloud primary turned off leaves the language to its
  first on-device alias, or to nobody.
- Storage: DataStore string set `primary_alias_ids` (`<language>=<alias id>`,
  plus `#one-language` once the update below has run). Old `<language>=!`
  marks read as no pointer. The old `primary_alias_id` is read until the new
  key is written, so a 1.3.x or early 2.0.0 install migrates with the
  first `settle()`. No Room change.
- **The one-language update** (`ensureOneLanguage`, run once before `stored`
  emits and before `settle()`): a cloud alias primary for several languages
  (main's `en=X,de=X,ja=X`, or 1.3.x's single cloud primary, which counted
  for all of "Languages you speak") keeps one, the phone's language if it is
  among them, else the first, and each other language gets a copy named
  `alias_copy_name` ("Nova · German", the language named in the phone's
  language): same voice, speed, effect, pause; its offline fallback only if
  that alias speaks the language, else Automatic; that language's pointer;
  app routes stay on the original. A cloud alias primary for nothing takes
  its Kokoro-style voice's language, else the phone's. A cut-off run is
  picked up on the next start: the original keeps the language it got (only
  when the run's copies exist: a first run ignores a pre-#209 value), and
  copies are found by voice, language and createdAt just after the original
  (not by name, which changes with the phone's language). While it fails
  (a Room or DataStore error) every read of `stored` fails, so system TTS
  errors until a later start succeeds. Once per install: a done run leaves
  `files/one-language-per-alias`, so a settings-file reset (which clears
  `oneLanguage` with the pointers) doesn't run it again over the copies. The
  defaults here (who keeps the original, the copy names) are Max's accepted
  defaults, easy to change. `settle()` reads Room inside the DataStore
  edit, so a choice made at the same moment isn't lost; inside an edit, never
  start another edit of the same store (it deadlocks), reading is fine.
- A screen-reader grace user's Kokoro alias is a primary in its own voice's
  language, not in French, Siwis's. Start-up settles before `grace.moves`
  rewrites the alias to Siwis, as the row no longer tells its language after.
- **One alias per downloaded engine** (#357, Max 2026-12-06 q22, revised the
  same day: no alias is locked; "whenever an installed engine ends up with no
  alias (its last alias deleted, or switched to another engine's or a cloud
  voice), the app automatically recreates a default alias for that engine",
  and "aliases that have their engine removed are left with no voice, and
  users can delete the alias or update the voice").
  `data/EngineAliases.kt` (pure) + `data/EngineAliasRepository.kt`. Nothing is
  stored: a **slot** is a download unit (a Pocket engine, Small Pocket, a grace
  engine, or a VITS pack: `slotOf`), counting while a voice of it works
  (`emptyVoiceOf` null: downloaded, not hidden, a grace voice while kept). An
  alias is on the slot of its *live* voice (`liveVoiceId`), so a retired
  Kitten alias already speaking as Kathleen counts as English Pocket's and no
  duplicate is made. `ensure()` gives each counting slot with no working alias
  one, on its first voice in `voiceOrder` for the user's languages (the voice
  setup lists first: Max's "named after its first voice"; #357 took the stored
  default first until #365), named after it (" 2" on a clash), 1.0×, no
  effect; `settle()` then makes it primary only where its language had none.
  Its candidates pass `isOfferedVoice` (`VoiceAvailability.kt`), the one
  predicate `pickableVoices` also uses (#365 M2): no alias for Small Pocket
  without F-Droid developer mode, an `fdroidOnly` engine on Play, or an
  unreleased pack, even with their files on disk.
  It runs (1) at every start in `MarmaladeTtsApplication`, after the grace
  decision and the retirements' moves and before `settle()` (before the
  decision every Kitten/Siwis voice on disk counts as kept, so `ensure` does
  nothing while `ScreenReaderGrace.read` is null), and (2) after every engine or
  pack install, in `engineFilesChanged` (`ensureAliases`, before
  `settlePrimaries`). A grace user's kept Siwis has a slot per language she
  still answers for (`ScreenReaderGrace.siwisOpenLanguages`: her kept
  languages whose Pocket doesn't speak yet, French herself without them,
  never a hidden language: a kept Hindi Kokoro voice stores `hi`, #365), as
  each alias has one language (#359 U1): an alias on her counts on its
  recorded Kokoro voice's language (`siwisOrigins`). One `ensure` makes for a
  language records a Kokoro voice of it (`kokoroOriginFor`, its first woman) in
  #359's origins file, so it lists in that language and `endSiwisStandIns`
  moves it to that language's Pocket woman at its install (#359's case: an
  en+ja phone whose 1.3.4 Japanese system voice, kept as Siwis, had no alias;
  `SiwisStandInsTest`).
  **One lock**: `ensure`, `pick` and `exclusive { … }` share
  `EngineAliasRepository`'s mutex; start-up and `engineFilesChanged` run
  `endSiwisStandIns` inside `exclusive` (`aliasLock`), because its
  `pruneSiwisOrigins` keeps only the aliases it read and would drop a record
  an `ensure` wrote in between (#365 L1).
  It also runs (3) in `AliasViewModel.delete` and `save` (`EnsureEngineAliases`,
  before their `settle()`): any alias can be deleted or given any voice, and a
  slot left with none gets a fresh alias at once (the deleted alias's app
  routes are released as before, so those apps follow the primary, which the
  fresh alias is when its language has no other). An uninstalled engine's
  aliases stay, voiceless (12-02's "No voice" note with Download), and no
  alias is made for it. The delete confirmation adds Max's sentence
  (`alias_delete_last_on_engine`, 2026-12-06) for an alias that is the only
  one on its slot (`AliasViewModel.lastOnEngine` → `EngineAliasUpkeep`, the
  engine named by `EngineAliases.slotName` as the "isn't on this phone" note
  names it), and only where `ensure` would remake it and the Engines tab
  lists the engine (`EngineCatalog.visibleTo`), since the sentence says to
  uninstall it there: a grace engine's (Kitten, a kept Siwis language) gets
  the plain dialog (#365 L2). 1.x's "the last alias can't be deleted" is gone; zero aliases
  happens only with no engine on the phone.
  **Readers wait for start-up's run**, so a screen reader binding right after
  an update sees the aliases (q24): `PrimaryAliasRepository.stored` awaits
  `EngineAliasRepository.awaitStartup` (at most `STARTUP_WAIT_MS`, 5 s; the 6a
  measured 787 ms after a 1.3.4 upgrade with TalkBack on) after
  `ensureOneLanguage`; start-up calls `startupDone()` after its `settle()`,
  and the launch's `invokeOnCompletion` calls it too, so a failed start-up
  releases them. The main thread never waits (`onMainThread`): the service's
  `onLoadLanguage` from `onCreate`, `CheckVoiceDataActivity`'s `now()`, and the
  screens' flows, which show the aliases once they are written.
- `PrimaryAliases.main` is for what carries no language: Speak's opening
  alias, an in-app read with no text language.
- `service/SpeakerResolver.kt` decides who speaks a system-TTS request, and is
  the only place that does: rows 1 to 6 (who is asked) and a to e (who stands
  in) are its KDoc; `SpeakerResolverTest` has a test per row. Built per request
  from `PrimaryAliasRepository.of`; `installedVoices()` is asked lazily, at most once.
  The service keeps the stored pointers, aliases and routes open
  (`followPrimaries`): opening the flows per request cost 60 ms on the 6a. Before the
  first emission, and after the follower failed, a request reads them itself (and then follows again).
  Detection sees a text's first `JUDGED_CHARS` = 1,000 characters.
  A language needs `MIN_EVIDENCE_LETTERS` = 30 letters of evidence to go
  against the app's alias, the request or the phone. That number was
  measured: of 117,000 texts in the six table languages, 11 changed language wrongly
  at 30, 29 with no minimum and 1 at 50, where far less foreign text than
  at 30 still reaches its own voice. The PROVISIONAL mark left in it (letters
  with no minimum) is Forgejo #319's. A routed alias, cloud or on-device,
  keeps its own language only (`keeps`): clearly other-language text goes to
  that language's primary.
  **The stand-in (#370, Max 2026-12-08)**: text in a language with no
  on-device voice of its own (row 5, row d) is read by ONE voice, short or
  long, never switching: `standInFor`, which `defaultFor` also names to apps.
  Order: the primaries of the phone's languages (`PrimaryAliases.phoneLanguages`:
  `LocaleList.getAdjustedDefault()`, the process locale `home` comes from
  first, then Android's list; not the app's "Languages you speak"), then the
  other primaries in alias-list order; on-device, working, reading the
  letters; a cloud primary's slot goes to its language's first on-device
  alias; only a voice apps are told of (`listed`: its alias is in
  `AppVoices`), so what `defaultFor` names is what reads. Same alphabet first
  (pass 1: the candidate's language is written in the text's main script, or
  the asked language's own letters for text with none), across both tiers
  (Max: German reads English before Japanese); pass 2 any that reads the
  letters (a Japanese voice reads ABC). A request's language decides unclear
  text even when it has no voice (`languageOfText`), so a no-voice
  language's short lines, names and numbers go to its stand-in as well,
  never the phone language's primary (a cloud one included; review findings
  1 and 2); the older "unclear = the phone's language" holds when the request
  asks for none, and for a routed alias's stand-in and the no-voice line. The text keeps its own language as the choice's.
  Replaced the detector's `mostProbable` choice, which split #366's English
  between German (long) and French (short).
  **The script veto** (#335 A, Max 2026-12-05: "a script can rule a language
  out even when it can't confirm one"; `SpeakerResolver.ruledOut`). Text with
  letters, none Latin and none in a script its language is written in
  (`ReadableText.lettersOfLanguage`, the one table, row 3's `isWrittenIn`
  too; `scriptsOfLanguage`, which `scriptsOf` uses for #295's skipping, is it
  plus Latin for ja/zh/hi, review F3), is clearly not a routed alias's language however short:
  it is the language of the first of the request's, the phone's and the
  user's languages that has a voice and isn't ruled out too
  (`scriptLanguage`: Cyrillic and a Ukrainian voice), else, for a cloud
  alias, `Speaker.Nobody` (line / notice); an on-device alias keeps it as
  before, and since the tables agree its voice reads none of it. Latin
  letters rule nothing out (a short name, Japanese text with "iPhone" in it;
  a Japanese or Chinese alias keeps Latin-only text). Primaries need no veto:
  row 3's `isWrittenIn` already wants most letters in the language's own
  (`lettersOfLanguage` leaves Latin out for ja/zh/hi on purpose: ABC text goes
  to the English primary), and rows 5 and 6 never pick a cloud voice.
  Text of an app routed to an on-device alias never reaches a cloud one
  (`mayReachCloud`, Max's ruling 2026-12-03 21:43): a migrated 1.3.x cloud
  primary is nobody's new choice. An app's requested language decides unclear
  text when the user has a voice for it (`requestLanguageCounts`, 21:40).
- **A cloud voice is never a fallback** (#325, Max 2026-12-03 21:53). It speaks
  only text in a language it is primary for (rows 3 and 4; unclear text counts
  as the request's or the phone's language) and text of an app routed to it
  (row 1). Rows 5 and 6 never pick one: the first on-device alias of a cloud
  primary's language takes its place there, and #295's filter, which a cloud
  voice skips (`ReadableText.scriptsOf` is null for it), keeps letters nobody
  reads quiet. With no on-device voice at all, `Speaker.Nobody`: the service
  answers start and done with no audio and posts #295's notice. Also
  `Speaker.Nobody` (#327, Max 2026-12-04): an app routed to a cloud alias
  sends text clearly in a language nobody here speaks; the cloud alias never
  reads it, nor its fallback (row 1, replacing #325 review L5's keep). The same holds
  in-app: `VoiceForLanguage`'s last step never hands a cloud main alias a
  language nothing speaks, `LanguageVoiceSelector` counts unclear text as the
  phone's language, a one-shot with no voice named follows its text's
  language, and `TtsRouter.resolveAlias` never replaces a deleted alias with
  a cloud main alias. A cloud alias the user picks (Speak,
  an app's route, a voice an app picks by name) is a choice, not a fallback.
- `onGetDefaultVoiceNameFor` answers with an alias's name (#343; the TTS
  service surface section): the language's primary when listed, never a
  cloud alias that is no primary (#325 review H1). English with no voice of
  its own (the baseline) gets its stand-in, `SpeakerResolver.standInFor`,
  the voice that then reads it (#370 rule c). Android stamps that into
  `voiceName` for any client that calls `setLanguage`; the service records
  it per calling uid (`named_default_aliases`, outliving the process), so a
  request from that app naming it is an echo, routed as no name, even once
  that alias is no longer a primary (review M1). Another alias an app names
  is its pick (row 1), a cloud one too.
- **The no-voice line** (#327, Max 2026-12-04; `service/NoVoiceLine.kt`,
  `SpeakerResolver.noVoiceLine`). A screen reader that is on (an enabled
  spoken-feedback accessibility service of the caller's package that can
  explore by touch, `NoVoiceLine.screenReaderOf`; `screenReaderLabelOf`, which
  tests replace) whose request ends in `Speaker.Nobody` with letters, or
  whose voice's `PreparedText` is blank with `unread` set, hears
  `screen_reader_no_voice_line` ("%1$s requested a language with no voice set
  up", %1$s its accessibility service's label, "TalkBack", not the app's
  "Android Accessibility Suite"; TalkBack's name comes from
  `screen_reader_talkback_spoken_name`, katakana/Devanagari where a Japanese or
  Hindi voice would spell Latin out). Who: the phone language's primary,
  on-device or cloud, in its language; else the first primary, on-device
  before cloud, in its own (Max, decided on #327); each only in a language of
  `NoVoiceLine.APP_LOCALES` (the 8 app locales) or `VOICE_ONLY_LINES`
  (German and Dutch, kept in code: `values-de`/`-nl` would turn the app's own
  text German or Dutch; Ukrainian's developer pack has none), and only if it
  can speak now.
  A cloud one's stand-in (offline at once, or after an online failure,
  `LineChoice.ifCloudFails`) must speak that language and read the line
  (rows a to c only, never row e's any-language pick); offline with none,
  the next candidate. None when the text's language, as the resolver chose it
  or as the text itself says (a voice picked by name leaves the choice in the
  phone's language), has a voice set up that reads it (`hasVoiceSetUp`: an
  offline cloud primary, or one with no voice, that couldn't speak this
  time). Its set-up failing (a binder or Room read) leaves the request quiet
  as before, never an error.
  `SynthParams.noVoiceLine` builds its parameters (speed, effect, pause and the
  cloud stand-in, as `paramsOf` does for any request) with `text` = the line;
  `MarmaladeTtsService.speak(isLine = true)` speaks it with no notices of its
  own (the request's #295 notice still posts, rate limit as ever) through
  `NeverAnError`: a failure ends start + done, never `error()`, its start-up
  throwing too (review L1). A cloud voice gets only the line. A line played
  to its end is kept in memory (`LineAudio`, the last 8, by voice, speed,
  effect, pause, reading language, text and watermark state; cleared when
  the voice rows, an engine's text rules or the primaries change, and a new
  setting that changes a line's sound must clear it too) and replayed from
  there (review N1: every
  unreadable item a swipe reaches says it, a render or a provider request
  each time). **Select to Speak** declares spoken feedback and ships in
  TalkBack's package (6a, `dumpsys accessibility`) but can't explore by
  touch: on alone it gets no line (quiet with the notice); with TalkBack on,
  their requests share a package and get TalkBack's line. Partly readable text, letterless text and every other
  caller are unchanged. Logs: `speaker: NO_VOICE line for TalkBack (text=hi) →
  en alias=… voice=… speed=…`, or `speaker: no line for TalkBack (…)`.
- **The online-voice line** (#335 B2, Max 2026-12-05; `NoVoiceLine.Line.ONLINE_VOICE_UNAVAILABLE`,
  `screen_reader_online_voice_unavailable_line`, "%1$s requested a language
  whose online voice isn't available", German and Dutch in `Line.voiceOnly`).
  When the text's alias is a cloud voice that can't be reached and no voice
  on the phone reads the text's letters (`hasFallback`: its stand-in, rows a
  to e, reads them; a voice of its language, the picked fallback whatever its
  language, review F2, or any voice, accent and all, review F1 decided by Max
  2026-12-05: "if they have the German offline voice it should just read"),
  a screen reader hears it instead of the stand-in skipping the text. Offline the resolver
  marks the choice (`SpeakerChoice.unreachable` → `SynthParams.cloudUnreachable`,
  `speak()` checks it before the #327 line); online, `speakInstead` asks after
  the call failed with no audio, before looking for a stand-in, so with none
  at all too (review F6). `SpeakerResolver.unavailableLine` picks who
  says it exactly as the no-voice line (`lineSayer`, cloud speakers and their
  stand-ins included, Max 2026-12-05 "privacy of the spoken line"), never the
  cloud alias that failed. Either line's cloud sayer failing online goes to
  its stand-in in its language, else to the first on-device voice that has
  the line, in its own (`LineChoice.ifCloudFails` returns a whole
  `LineChoice`; the service's line params carry their `text`, and
  `speakInstead` speaks a stand-in's own `text`, review F4). After a failed
  call (not offline) the line's notice is "Cloud voice for <alias> failed",
  "Nothing else could read it." (`FellBack.to` null), never "is speaking
  for", the same whether the line was rendered or replayed (review F5).
  Other apps are as before: row e's stand-in still reads for them.
- An alias's voice failing: `SynthParams.ifFails` (asked only then) speaks
  the whole utterance by the resolver's stand-in, only while no audio was
  delivered: a cloud provider's failure, or an on-device engine that won't
  load (q11, Max 2026-12-05: "in accordance with the other rules"; the
  failed engine's voices count as not working, so the stand-in is on
  another engine; the notice is "Offline voice for <alias> failed",
  `FailedVoice.ON_DEVICE`, #371).
  `service/StartAtFirstAudio` holds `callback.start()` back until the first
  audio for every alias request, so the stand-in can have another sample
  rate. #335's line is a cloud failure's only. With no network at all (`NetworkState.none`)
  the cloud isn't tried. In a language no on-device voice speaks, an on-device
  alias still speaks (row e).

### Navigation
- `ui/AppRoot.kt` — Scaffold + NavigationBar (5 tabs) + NavHost.
  Detail screens pop through `dropUnlessResumed`, so a double tap on a back
  arrow can't pop the tab under it and leave an empty NavHost.
  `ReaderRequest.of` (the exported activity's reader extras) refuses a url
  over `MAX_URL_LENGTH`: it is saved in the activity state and the route.
  The selected tab's label is bold, one line, ellipsized: the look of the
  shared library's `MarmaladeNavigationBarLabel` (marmalade-ui 99ca502, used
  by STT), copied locally because TTS doesn't depend on marmalade-ui (#95).
  Tabs: **Speak / Aliases / Effects / Engines / Settings** (Aliases
  promoted to a tab in v0.1.18; Voices left the bottom bar and Engines
  rejoined it in v0.3.0-alpha.12 — Voices is now a detail route
  `voices?engine={e}`, reached from Speak or engine-scoped from
  EngineDetailScreen). Other detail routes: EngineDetail/{name},
  CloudApi, Licenses, EffectEditor, Reader. Bottom bar hides on detail
  routes (`showBottomBar` predicate at the top of AppRoot). The Aliases
  tab's cards run primary first, then aliases routing an app, then the rest,
  creation order inside each group (`aliasCardOrder` in `AliasScreen.kt`; it
  compares alias ids, #296).
  Every card carries a plain language chip (`LanguageChip`). A primary's one
  star is the routing strip's all-apps tile (`AllAppsIcon`), after any routed
  apps' icons (three at most on a primary, `stripIconCount`), so it shows in
  every state, a primary whose voice is gone included (`showsRoutingStrip`;
  not tappable then without routes, #294) (#337, Max 2026-12-05: two stars
  on one card was too much; the 12-03 ★ in the chip, which had replaced the
  PRIMARY pill, is gone). TalkBack hears "Primary for German, Routed apps: …"
  on the strip (`routingStripSpoken`, `RoutingStripSpokenTest`), never "star". A cloud alias's editor has
  a Language row (the engines' languages, `AliasViewModel.cloudLanguages`),
  one "Primary for <language>" toggle (a rounded star since #324, Max's
  pick 2026-12-05: `PrimaryStar`, a checkbox-role toggle with the locked
  hint as its click label; "the switch" below), a fallback picker of that language's
  on-device aliases (plus a stored fallback of another language, shown as it
  is used), and "Copy for another language", which opens an unsaved copy
  (`copyForLanguage`; with unsaved edits it asks "Discard changes?" first).
  The switch is pending (Save applies it) for a new cloud alias or one whose
  voice or language changed; it starts from the real state, is locked on
  where Save couldn't turn it off, and saved off it removes the alias's
  pointer. Another voice in the same language keeps a kept fallback. The chip shows the language the switch offers
  (`offeredLanguage`).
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
  parameters on every hop (`reader/TrackingParameters`) and asks for the
  phone's languages as a browser does (`reader/AcceptLanguage`, #347 q17:
  `LocaleList` order, each tag then its bare language, deduplicated,
  q falling by 0.1, at most 8 tags, Unicode extensions dropped; JVM tests
  pass `locales`, since `LocaleList` is a stub there). The whole fetch,
  every hop and the body, has a 60 s deadline (`ArticleFetcher.DEADLINE_MS`,
  inside `ArticleLoadHold`'s 90 s), and a cancel or the deadline disconnects
  the open connection from a watcher, since blocking reads don't see a
  coroutine cancel (C L3). A name rebound to a private address between the
  check and the connect gets no request: https fails its handshake first.
  A non-2xx answer logs `W ArticleFetcher: HTTP <code> from <host>` (#353;
  host only, never the URL): the reader shows 403 and 429 alike. Each hop's
  User-Agent follows its host (`reader/ReaderUserAgent`, #358): Wikimedia's
  project domains (dot-boundary suffix match) get
  `MarmaladeTTS (+https://github.com/maxwhipw/marmalade-tts-android)`
  (`ReaderUserAgent.WIKIMEDIA_NAME`, #358 B; the app's own requests keep the
  bare `HttpLimits.USER_AGENT`), every other site a fixed
  Chrome-on-Android string (a Java UA gets 403'd by publishers' bot walls).
  With the Chrome string Wikimedia's bot filter answered 429 to any page its
  front edge didn't serve from cache (B6; 15 of 24 on the 6a, 14 of 32 in
  B's rerun), the name got 200 on all of them, bare or with the link. The
  list only picks a header, never a destination. Note `am start` of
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
  detects the article's language (`LanguageRoute` over `LangDetector` over the first ~2000
  chars: en es fr it pt de by char trigrams, ja zh hi by script; German
  joined in #59, the table's provenance is `LICENSES/langdetect.md` and it is
  trained by the CLI repo's `tools/langdetect-train/`, so the two ship the
  same table) and the
  language's primary alias reads it (`VoiceChoice.Alias` →
  `TtsRouter.resolveAlias(aliasId=…)` in `NarratorResolver`), else an installed on-device,
  pickable voice of that language (`VoiceChoice.Installed`, dry, 1.0x), else the
  main alias if its voice can speak (`EmptyVoiceCheck`, grace-aware; a
  primary of the text's language that is the main alias is judged the same
  way), else another on-device alias or installed voice, else
  **`VoiceChoice.None` (#368, Max q14: no alias that has no voice)**: the
  reader tries nothing, its error line is Speak's install link ("Tap to
  install a TTS engine", `ReaderPlaybackError.NoVoice`, shown at once; its tap
  pops the reader and opens Engines, since the reader sits on the tab it was
  opened over and restoring Engines' stack would bring it back), Play is off
  and the dial ticks nothing. `ReaderPlaybackController` refuses transport
  commands then and picks again on an engine install (`engineChanges` =
  `EngineFilesSignal`, changes only) or a primary change. **Never a cloud voice** by itself (Max's privacy
  rule): text reaches a provider only through a cloud alias the user made
  primary. Unclear text is in the phone's language when a primary or an
  installed voice speaks it, else in the main alias's (#134, #319). A rebind
  keeps the article's voice; logged as `D/ReaderVoice`.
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
  **SystemDefault and screen readers (#356, q27):** `goPast` into
  SystemDefault with a screen reader on (`ScreenReaderGrace.screenReaderOn`,
  asked at that moment, so TalkBack turned on mid-setup counts) first checks
  the disk for an on-device voice (`onDeviceVoiceInstalled`: the voice
  step's `pickableVoices` over `probeInstalledVoiceAssets` with cloud left
  out). With none, setup ends there instead: `finish()` plus `setupDone`
  (the screen's `onComplete`), or an upgrader's `completeUpgrade()`.
  Without a screen reader the step always shows (q3). Settings → "Set as
  system TTS engine" has no such gate.
  Both of its ViewModels (the fresh install's, and `UpgradeFlow`'s keyed
  `"upgrade-setup"`) are activity-scoped, outside the nav graph, so they
  outlive setup: the Room-backed `aliasCreated`, `voiceGroups` and
  `selectedVoice` run in `setupScope`, which `finish()` and
  `completeUpgrade()` cancel (#308), and `autoUpdateOnWifi` is
  `WhileSubscribed`.
  **ChooseVoice** (`ui/onboarding/VoiceStep.kt`, Max's concept A of the
  walkthrough-87 lab) lists the installed, pickable voices grouped by engine,
  each with #86's speaker sample (`VoicePreviewer` in the VM, so it plays
  through `MarmaladeSynthService`); the lead section shows 6, the others 3,
  then "Show N more". One voice is picked on arrival and "Use <voice>"
  (`useVoice` → `EngineAliasRepository.pick`) gives it to the alias the
  engine's download already made (#357, "One alias per downloaded engine"
  below), renamed after the voice (`aliasNameFor`: "Jenny (Dioco)" → "Jenny
  Dioco"), and makes it its language's primary. Only an alias nobody touched
  is edited (`untouched`: auto-named, 1.0×, no effect, natural pauses, no
  language or fallback, no app routed): a user who reaches setup again with
  their own alias there (settings reset, `SettingsCorruptionHandler`) keeps
  it, and a new one is made beside it, as when there is none (#365 M1). There is no "Finish setup" button any more: an alias always
  exists by then. The order is `ui/onboarding/FirstVoice.kt`
  (`firstVoiceGroups`, unit-tested): the engine with a voice in the phone's
  language leads, taking the phone check's engine first; within an engine,
  `EngineAliases.voiceOrder` (phone language and its region first, then
  `sortOrder`, then name), the same order an engine's automatic alias takes
  its voice by. Pocket has no best-first order yet
  (Max's ear). The defaults no longer
  come from the catalogs' `DEFAULT_VOICE_ID`s. EnginePick lists the card wearing the Recommended pill
  first (`EngineCardState.showsRecommended`: the probe's fit, else the
  catalog flag, i.e. English Pocket until the probe answers), the rest in
  catalog order (#63). **No engine is built in** (#112, #235): nothing is
  ticked until the check finishes, then its recommendations (one per user
  language), unless the user already toggled a card. **Skip is always offered (#145, Max 2026-11-04)**, so an
  offline first launch gets into the app: `skipEngineInstall` probes the disk
  and goes to the voice step when something can speak, else
  `continueWithoutVoice` (also the voice step's Skip when every download
  failed) sets `withoutVoice` and jumps to the battery step; Back there
  returns to where the user skipped from and re-arms the alias gate.
  `finish()` then completes with no alias and no primary, and
  `OnboardingScreen`'s `onComplete(withoutVoice)` makes `AppRoot` open the
  Engines tab once (`openEngines`, a saveable one-shot). Every screen copes
  with no voice: Speak says "No voice", its Speak button is off and "Tap to install a TTS engine" (→ Engines) shows (#364),
  the Aliases editor's voice sheet says to install an engine from the Engines
  tab, the reader offers "Tap to install a TTS engine" with Play off and a
  shared text's notification says the same (#368: `VoiceChoice.None`, nothing
  tried), and system TTS answers ERROR_NOT_INSTALLED_YET (#112b). While speed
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
  (`installingTitleRes`, #148); an upgrader's says "Download complete" in
  place of "Setup complete" (#290). The step is a pane titled like that title
  (#281), so TalkBack announces its arrival and how it ended. Every setup step
  does the same (#308 M7): its root carries `semantics { paneTitle = title }`
  and its title Text `heading()`, the title string reused, so `AnimatedContent`
  swapping steps under a TalkBack user's finger is announced. **Each row is
  a card like the Engines tab's** (#367, Max's lab pick A, `InstallRow`): a
  `MarmaladeCard` titled language first, the shared `DownloadProgressBar`
  (8 dp, a faint ink track: Material's default track is secondaryContainer,
  the light page colour, so it was invisible) with the tab's
  `engines_downloading_progress` line and no file name, then
  `InstalledBadge`, or the failure in an errorContainer box with Remove
  download / Retry. TalkBack hears it as the tab's cards: one merged stop,
  the progress line saying only its phase (`progressAnnouncement`), Cancel
  as a custom action and as the next stop. **A downloading row has the
  Engines tab's Cancel** (#346 q15; since #367 the shared
  `CancelDownloadButton` in `ui/components/DownloadProgress.kt`, used by the
  tab's `EngineCard` too, and `engines_cancel_download`): `vm.cancelInstall` runs
  `EngineInstaller.cancelInstall` (partial download deleted), then unpicks
  the engine; with no row left the step goes back to EnginePick, to pick
  again or Skip. **System Back (#148)** is one `BackHandler`
  in `OnboardingScreen` calling `vm.back()`, the on-screen Back's path, off
  on Welcome so Back leaves the app there. So `back()` must be right from
  every step, including those with no Back button: Installing stays put
  while a row is Downloading/Extracting (the downloads would run on behind a
  picker that can start them again), ChooseVoice returns to where it was
  entered from (`voiceStepFrom`: the picker after a Skip that found a voice
  on disk, whose progress step would list rows that never start), and
  SystemDefault skips the notification step below Android 13
  (`asksNotifications`), which would otherwise move straight back on.
  **Upgrader mode (#268)**: `startUpgrade(missing, onComplete)`, called by
  the upgrade flow, opens on EnginePick (the intro stands in for Welcome)
  and has **no voice step** (#290): `next()` from Installing goes straight to
  the permission steps, only once `installingCanContinue` (every row settled
  and one Installed; the screen's Continue uses the same rule through
  `upgrading`), and Back from the first permission step returns to Installing
  (`backBeforePermissions`). The permission steps go through
  `goPast`/`permissionStepAfter`, which show only the `missing` ones
  (`missingPermissionSteps`: battery exemption not granted,
  POST_NOTIFICATIONS not granted on 13+, Marmalade not the system TTS
  engine) and Back skips the unshown ones (`permissionStepBefore`). Setup
  writes no alias and leaves the default voice alone. The end is
  `upgradeComplete` (onboarded set, primaries settled, no alias required;
  `onComplete` runs just before it), and the system-voice step's Finish goes
  there too (`finishSetup`). The engine step and installer are onboarding's own.
- **Upgrade flow (#268, the 2.0.0 upgrade; `ui/upgrade/UpgradeFlow.kt`, lab
  `docs/design/upgrade-walkthrough-lab.html`)**. This is the one written
  spec of the flow, from Max's rulings on #267–#270 and #278–#281 (the
  latest ruling wins; checked against the code in #286):
  - **Who.** Every upgrade from 1.3.x or earlier: `AppUpgrade.recordStart` sets
    `introPending` when the version that ran before is older than
    `FIRST_AFTER_1_3_X`, or when there is no version file but a database (1.3.x).
    A fresh install never sees it (ordinary onboarding, no notification), nor
    does an upgrade from a later version (2.0.0 on, or its test builds named 1.4.0 at versionCode 10040000, #333).
  - **Notification.** That upgrade's first start posts one notification,
    the upgrade notice (`postUpgradeNotice`, approved text, no button),
    whatever is installed, screen-reader grace users included
    (`postAfterUpgrade`; the start-up posts it, not
    `PackageReplacedReceiver`). Its tap opens the flow
    (`FirstVoiceNotification.opensIntro`, only through the non-exported
    `FirstVoiceEntry`), even once the intro is no longer due
    (`openUpgradeFlow`). Any Pocket install takes it down
    (`cancelForInstalled`). With the app's notifications off nothing is
    posted, and the flow still opens at launch. While the intro is due, a
    speech attempt by someone without a screen reader posts it again when
    it isn't showing (#302A, "Speech notices" under Install / download).
  - **Reminder** (#342, Max 2026-12-05: "repeat every 12 hours … until they
    do"): `service/UpgradeReminder.check` posts it again, silently
    (`postUpgradeNotice(silent = true)`, NotificationCompat's silent group),
    when 12 h have passed since its last post (`files/upgrade-notice-at.txt`,
    written by every post, so a speech attempt's re-post restarts the
    clock), while the intro is due and no Pocket engine speaks
    (`pocketSpeaks`), screen-reader users included. Run at each process
    start (after `postAfterUpgrade`) and by a non-waking inexact alarm
    (`AlarmManager.set(RTC, …)` → non-exported `UpgradeReminderReceiver`) that
    each check re-arms; when no longer wanted it cancels the alarm. No
    WorkManager (frozen deps) and no boot permission: a reboot or force
    stop drops the alarm until the next process start, which posts at once
    when overdue.
  - **Intro.** Mascot (decorative), title, one paragraph, the video link
    (hidden while `UpgradeIntro.VIDEO_URL` is empty), the screen-reader note
    for grace users only (`ScreenReaderGrace.read` not empty), and Continue,
    its only button. Text: `strings_upgrade.xml`, all approved, all 8
    locales. No other screen and no eyebrow text.
  - **Setup in upgrader mode** (`OnboardingViewModel.startUpgrade`, above):
    the engine step with the Wi-Fi auto-update switch → the downloads → only
    the permission steps still missing → "Update completed". **No voice
    step** (#290, Max 2026-11-29: setup doesn't ask the upgrader to pick a
    voice; they edit voices on the Aliases list afterwards). Back on the
    engine step returns to the intro; Back on the first permission step
    returns to the downloads. The downloads' title says "Download complete"
    where a fresh install's says "Setup complete" (#290, Max 2026-11-29;
    `onboarding_download_complete`, approved, 8 locales). After process
    death mid-setup the stage is restored but the ViewModel isn't:
    `UpgradeFlow` re-enters upgrader mode in an effect and draws nothing
    until `upgrading` is true, which `startUpgrade` sets last, after the
    engine step (#308 L15: the fresh-install Welcome flashed for a frame).
  - **No Skip** (#287, Max 2026-11-29: installing the new engine can't be
    skipped). `OnboardingViewModel.offersSkip` is false in upgrader mode: no
    Skip on the engine step (`skipEngineInstall` and `continueWithoutVoice`
    refuse too), and the downloads' Continue is on only once every download
    settled with at least one installed (`installingCanContinue`; `next()`
    checks the same). The ways out are Retry, Back (the downloads → the
    engine step → the intro; Back on the progress step waits while a
    download runs, as for everyone) and leaving the app; the intro reopens on
    the next launch. Offline, every download fails, Continue stays off, and
    Retry or Back are left. A fresh install keeps its Skip (#145) and its
    voice step.
  - **Aliases.** The update's first start has already moved every alias,
    and the default voice, that used a removed voice to a default voice
    (`migrateRetiredVoices` with #269's `genderRetirement`: its language's
    Pocket engine, that engine's first voice of the same gender, else its
    default), unless the grace period keeps it. Setup changes no alias and
    not the default voice (#290): they keep those voices until the user
    changes them. **Aliases are never renamed.** "Update completed" tells the
    user to review them. The engine step ticks engines by the user's
    languages (phone, keyboard, "Languages you speak"), not by the languages
    their aliases use.
  - **"Update completed" → Next** (system Back too) → the **Aliases list**
    (`AppRoot`'s `openAliases`), where the user edits each alias's voice
    themselves. Speak, the nav graph's start, composes first and draws
    nothing until that navigation lands, and the list shows nothing until
    Room answers (#280).
  - **Later launches.** Until setup reaches "Update completed" (#290: the
    upgrade counts as done once the engine is downloaded and that screen is
    reached; `startUpgrade`'s `onComplete` → `AppUpgrade.clearIntro`), every
    launch opens the intro again, over everything, onboarding included.
    Afterwards the app opens normally.
  - **Voices-changed card.** Not for this upgrade: setup reaching "Update
    completed" clears its record with the intro flag
    (`OnboardingViewModel.completeUpgrade`, #290), so closing the app there
    before Next can't bring it up, and "Update completed" → Next clears it
    again (`AppRootViewModel.finishUpgradeFlow`, #287). The card is in no
    release yet; it stays for a later update that moves voices.
  - **Screen-reader grace users** (see "Screen-reader grace period"): the
    same notice and intro, plus the screen-reader note. Their kept voices
    keep speaking all through, with the ten-minute reminder; setup changes no
    alias, so they stay on kept voices until the user switches them. 2.0.1
    ends the grace period.
  - **Engine missing.** After the update, an app asking for a language whose
    Pocket isn't installed gets `FirstVoiceNotification.engineMissingFor`
    (same notification id, rate-limited), whose tap opens the Engines tab.
    While the intro is due it posts nothing (#287), so it never replaces
    the upgrade notice before the user has been through the intro; from
    "Update completed" on it works normally (#290).
  - **Not in the flow:** no What's new pop-up in 2.0.0 (#273); the
    per-engine Configure screen stays as it is (its switches move to Settings
    in 2.0.1, #130).
  - The setup ViewModel has its own key (`upgrade-setup`), so it is never
    the fresh-install wizard's.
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
  The notes are `WhatsNew.CURRENT_NOTES` (a `Notes(version, title string,
  items array)`), **`null` for a release without notes** (#273; 2.0.0 is one:
  its upgrade intro and "Update completed" screens, #268, are the what's-new
  surface): then nothing pops
  up, nothing is recorded and the Settings row is hidden. The rule is
  `ui/whatsnew/WhatsNew.decide`, run once per process when
  `AppRootViewModel` is created: no notes → nothing; stored
  `SettingsRepository.whatsNewSeenVersion` (DataStore
  `whats_new_seen_version`) ≥ the notes' version → nothing; else not
  onboarded at launch → fresh install, record the version unshown; else
  (a 1.1.0 user has no key but is onboarded) → show, and any dismissal
  records it. Settings → About → "What's new" (shown only with notes) opens
  the same dialog and records nothing. Tests build the ViewModel with their
  own notes through its internal constructor. **New notes for a release:**
  add a title string and items array to `res/values*/strings_whats_new.xml`
  (8 locales; public text) and set `CURRENT_NOTES` to them with that
  release's versionCode without the ABI digit (steps in `WhatsNew.kt`).

### DI
- `di/AppModule.kt` — single Hilt module. Provides:
  - `MarmaladeDb` + 3 DAOs
  - `SettingsRepository`
  - `EngineFilesDir` (typealias `() -> File`)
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
- `ui/theme/Color.kt` — palette + `ThemePreset` enum (each preset's chip label is a string resource, `labelRes`)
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
    list row inside needs a transparent container or it paints the page
    colour over the sheet; it pads its content by the navigation bar, so a
    sheet adds no `navigationBarsPadding()` of its own; a sheet whose rows
    can pass half the screen takes `skipPartiallyExpanded = true`, or its
    last rows open below the fold: #366), `MarmaladeMenu` (an `ExposedDropdownMenu` can't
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
- `ui/components/MarmaladeListItem.kt` (#298) — every list row: Material's
  `ListItem` measured narrower than its padding and icons crashes (Known
  quirks, "A list row at width 0"); `ListItemWidthGuardTest` fails on a bare
  `ListItem(` anywhere in `src/main`.
- `ui/components/SliderMarks.kt` (#84) — `SteppedSliderTrack`, the track of
  every stepped slider (`SpeedSlider`, the alias editor's pause between sentences):
  Material's dot per detent read as a dotted line, so it draws no marks
  (Max's pick over one mark at 1× or faint dots); each new stop gives a
  `TextHandleMove` haptic tick. Onboarding's speed slider is
  the shared `SpeedSlider`.

## Data flow (mermaid-free, just text)

**External app calls TTS** → Android binds `MarmaladeTtsService` →
`onSynthesizeText` resolves voice via cache (or `runBlocking` DAO
miss) → `SpeakerResolver` picks who speaks →
`runSynthesisPipeline(text, engine, voiceId, speed, rules, preset, synthLambda)` →
the engine's `synthesize`/`synthesizeStream` (looked up in
`EngineRegistry`) → PCM16 written back to the framework callback.

**App start** (`MarmaladeTtsApplication.onCreate`, one IO coroutine) →
catalog reseed when `needsCatalogSeed` says so (`CATALOG_VERSION`, the voice
library fingerprint; prunes withdrawn Pocket voices) →
`migrateRetiredEngines` (the Kokoro streaming prototype, Kitten Mini, the Pocket twin) →
`ScreenReaderGrace.updateAtStart` (#266: decide once, then shrink) →
`migrateRetiredVoices` over `resolveRetirements(allRetirements - kept, canSpeak)`
(Kokoro's and Kitten's voices included) → `promoteRetiredVoiceFallbacks` →
`deleteRetiredPacks()` → `RetiredEngineFiles.delete` + `deleteEspeakData`
(removed engines' downloads, 1.3.x's espeak-ng data) →
`RetiredEngineFiles.deletePocketEncoders` (a 1.3.x Pocket download's encoder) → debug engine rows
upserted.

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
- **Engine names**: each catalog's `ENGINE` constant
  (`PocketVoiceCatalog.ENGINE`, `VitsVoiceCatalog.ENGINE`,
  `PocketLanguages.engineNames`, …); `EngineRegistry` is the one dispatch
  table. Never a string literal or another `when (engineName)`.
- **TalkBack semantics** (#352): a screen's title Text is a `heading()`
  (Speak, whose bar shows the wordmark, names itself with a `paneTitle`
  on its Scaffold instead). A single choice among chips is
  `MarmaladeChoiceChips` (`ui/MarmaladeChips.kt`: a `selectableGroup` of
  chips with `Role.RadioButton`), never a row of bare FilterChips, which
  TalkBack reads as check boxes. A row that opens a page or link is
  `clickable(role = Role.Button)`. A control that speaks its own name and
  value (a slider with contentDescription + stateDescription, a
  `PickerField`) hides the visible caption beside it with
  `clearAndSetSemantics {}`, or TalkBack reads both.
  `View.moveAccessibilityFocusTo(tag)` (`ui/AccessibilityFocus.kt`) puts
  TalkBack's focus on a `testTag`ged node (the Engines Uninstall button
  after its dialog is cancelled). Tests read semantics through
  `withSemantics` (test `ui/ComposeSemanticsHarness.kt`).
- **Every translatable string is in all 8 locales**: `TranslationCoverageTest`
  (#376) fails on any `values/` string, plural or array missing from a locale,
  or a translation that drops one of the English placeholders. Its
  `UNTRANSLATED` set holds the English-only drafts (wording not signed off,
  not shown in 2.0.0); translating one means taking it off the set.
- **`@string/app_name` is "Marmalade TTS"** (proper case since
  v0.1.17). Package names and applicationId stay lowercase
  (`app.marmalade.tts`).

## Decided: onnxruntime-direct, no sherpa-onnx

Every engine runs its ONNX graphs directly on
`com.microsoft.onnxruntime:onnxruntime-android` (MIT), with the TTS layer
written in-app; the vendored `libs/sherpa-onnx-*.aar` is gone. Sherpa's
config quirks (lexicon paths, `lang`, int8/fp32 pairing, hidden
`speaker_speed_priors`) caused the Kokoro (since removed) and Kitten quality regressions
that drove the switch. Stay at ORT 1.28 or lower (see "Engines" and #126).

- **Phonemizer:** none for Pocket and the remaining VITS packs (text,
  pinyin). espeak-ng (GPL) left with Kitten in #235 and is back in 2.0.0
  only for the screen-reader grace period's Kitten and Kokoro (#266), so
  2.0.0's APK is GPL-3.0-or-later again; 2.0.1 removes it. The OpenPhonemizer
  path (Maise, BSD-3 weights) is no way back: its weights were trained on
  espeak-generated CC-BY-SA-4.0 data (found 2026-10-12), so treat anything
  derived from it as share-alike.
- **GPL boundary:** `woheller69/ttsengine` (SherpaTTS) is GPL-3.0. Observe
  its behaviour only; don't read its source into a context that writes
  Marmalade code.

## Known quirks / recent gotchas

- **The app's own HTTP requests** (cloud speech, the provider and voice
  lists, engine downloads) send `HttpLimits.USER_AGENT`, never Android's
  default, which names the phone model and build (Fa M7). A request that
  carries an API key follows a redirect only by hand, on the same scheme,
  host and port (Fa L12); bodies read whole are capped
  (`HttpLimits.readCapped`; 16 MB for compressed speech, which also may
  decode to at most 10 minutes, 8 MB for JSON), and a download stops once
  10% past the catalog's `sizeBytes` (Fa L13; the sizes are exact, checked
  against the files for 2.0.0, and the SHA-256 is what proves the bytes). The reader's
  article fetch keeps its own browser headers and redirect handling.

- **A list row at width 0 crashes Material 3 1.3.1's `ListItem`** (#298).
  It takes its padding and leading/trailing widths off the width it gets
  without stopping at zero, so its supporting text gets a negative width and
  every `Text`'s `graphicsLayer` throws "maxWidth(-189) must be >= than
  minWidth(0)" from `minIntrinsicHeight`. Settings hit it once on the 6a
  as dark mode came on (a chevron row's 72 dp is exactly 189 px there, so the
  row was measured at width 0 for a frame). M3 1.4 clamps at zero, but the
  Compose versions are frozen with the build inputs, so every row goes
  through `MarmaladeListItem`, which never lets the row be measured
  narrower than 120 dp. Testing a width in Robolectric: the root is measured
  at a fixed width, so `Modifier.width(0.dp)` is stretched to it; use
  `requiredWidth`.

- **Compose semantics on one node: the outermost modifier wins** (#352).
  Semantics modifiers on the same layout node apply innermost first, so a
  `Modifier.semantics { role = … }` passed into a Material component
  overrides the component's own (how `MarmaladeChoiceChips` turns
  FilterChip's Checkbox into RadioButton), and a `clearAndSetSemantics`
  passed in wipes the component's own semantics too (its role, selected
  state and click action; re-add `onClick` if the node must stay
  actionable, as the reader's contents entries do). A `clickable` row
  merges its children's text, but TalkBack only sees `heading()` set on
  the row itself, not on a merged child Text (the reader's section rows).
  Compose never moves TalkBack's focus itself, and on the 6a TalkBack did
  not follow a `FocusRequester` (a clickable takes input focus only in
  non-touch mode anyway): `moveAccessibilityFocusTo` performs
  `ACTION_ACCESSIBILITY_FOCUS` through the view's accessibility provider
  instead, after the dialog's window has gone.
- **Testing with TalkBack on: no `uiautomator`, real gestures only** (#281).
  Every `uiautomator dump` (adb-nav's `dump`, `tap-text`, `wait-for`)
  connects a UiAutomation, which suspends TalkBack for its length: it says
  "TalkBack off" / "TalkBack on", ignores gestures meanwhile, and restarts
  its TTS session afterwards (re-negotiating its voice). A polling helper
  keeps it off almost the whole time, which is how the 2.0.0 upgrade
  re-recording looked like "TalkBack silent". `adb shell input` swipes are
  read as explore-by-touch, not gestures, and `sendevent` is denied by
  SELinux. What works: a virtual touchscreen through the platform's
  `uinput` tool (`adb shell uinput -` fed JSON register/inject/delay
  commands; a finger stroke of ~10 moves 12 ms apart is a TalkBack swipe,
  two taps 90 ms apart a double-tap), and `exec-out screencap` for
  screenshots. To see what TalkBack said, log the request text in a
  throwaway build's `onSynthesizeText` (never in a committed one).
- **Backtick test names can't hold `. ; [ ] / < > : \`** on the JVM: a
  name like ``fun `held alias: fails`()`` kills the run at test compile on the
  build box (three child runs in one day, 2026-11-27). `tts-remote-build`
  now refuses such names on the hub before copying (exit 3). Use words or a
  dash instead.
- **The decoder graph carries the flow model's latent statistics** (#261).
  KevinAHM's exporter bakes `flow_lm.emb_mean` / `emb_std` into
  `mimi_decoder.onnx` (Pocket decodes `latent * std + mean`), so a decoder is
  per model, not per codec. #68 shipped v27's (English) decoder byte for byte
  in Kyutai's six languages, so they decode with English Pocket's statistics
  (German's own differ by up to 0.22 in the mean and 0.27 in the std; the
  codec weights are identical). The German fine-tune's download uses its own.
  The other five (and Hindi, which also took v27's decoder) still decode with
  English's; whether that's audible is untested. `build_bundle.py
  --decoder-ref` reports the difference.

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
  (`UncaughtExceptionsBeforeTest`). The same goes for a VM's
  `flowOn(Dispatchers.IO).stateIn(viewModelScope, WhileSubscribed(…))`: they
  fuse, so the sharing coroutine and its stop timer run on real IO and fire
  after the test (#314). Inject `@IoDispatcher` (`di/IoDispatcher.kt`) and
  pass the test's `mainDispatcherRule.dispatcher`, as `AliasViewModel` does.

- **A reordered lazy list hides its new first item (#99).** `LazyColumn`
  keeps the previously first visible key in view, so when the phone check
  answers late and moves another engine to the top, the recommended card sits
  above the viewport. Setup's engine step and the Engines tab scroll back to
  item 0 when the recommendation changes; the Engines tab skips that on a
  return from an engine's details, so the reader keeps their place.

- **An engine language with no entry in `languageNameResOrNull` reads as
  "English"** on its card (Pocket Dutch did, #68). `EngineLanguageNamesTest`
  fails until every catalog language has a name and a flag.

- **A Pocket voice's `VoiceMeta.languageCode` is its engine's, not the
  speaker's** (`en-US` for every English Pocket voice). Routing and Android's
  voice list use it; a voice row's label goes through `voiceLanguageTag`
  (`ui/components/LanguageNames.kt`, #382): the speaker's own tag from the
  library (`SharedVoice.accent`) when it is a variety of the engine's language
  with a name in `languageNameResOrNull` (`en-GB` → "English (UK)"), else the
  bare language ("English" for `en`, `en-DE`, `en-IE`, no tag).
  `VoiceLanguageTagTest` pins it.
  The row's gender is the subtitle's first word, capitalised ("Male · English (UK)"; es/fr/it/pt-BR
  too, hi/ja/zh have no case), with no symbol beside the name (#381, Max 2026-12-08). It's the only
  place a voice's gender shows (the alias sheet's row and setup's voice step have none);
  `VoiceRowGenderTest` checks TalkBack reads it.

- **`EngineResidency.awaitRelease` (and `beginSynth`, which calls it) can
  block (#119).** The sweep marks an engine `evicting` in the same locked
  section where it decides the engine is idle, and `awaitRelease` waits until
  that release finishes, so a new synthesis never runs into a release
  (`PocketEngine.release()` aborts a running synthesis). The wait lasts as
  long as that release (closing the engine's sessions, after any load, warmup
  or benchmark holding its locks): seconds. So the Narrator splits it (#306
  M8): its loop only `markSynth`s (never blocks; from then on no sweep
  releases the engine), and the render job calls `awaitRelease` on the work
  dispatcher before it touches the engine, so Stop, Pause and focus changes
  never queue behind a release. System TTS calls the blocking `beginSynth`
  on its binder thread.

- **A synthesis can queue on an engine's synth lock behind a `release()`
  (#142).** It passed the loaded check (`env != null`) before the release
  began, so clearing fields in another order can't help. Pocket takes
  `synthLock` through `LockedRender.lockLoaded` (`engine/LockedRender.kt`),
  which rechecks `env` under the lock and loads again if a release ran
  meanwhile. The developer twin
  (gone since #241) NPE'd on `bundle!!`; Pocket's old `.emb` read threw inside
  a catch-all that deleted the voice's `.emb`. VITS takes the lock per ORT call and
  read fields with `?: error(...)` (VITS's captured pack hits ORT's own
  closed-session check), so theirs fails as an ordinary error, like a release
  between chunks. `PocketReleaseRaceTest` fakes a loaded engine on the JVM:
  `ShadowOrtEnvironment` (Robolectric, `instrumentedPackages =
  ["ai.onnxruntime"]`) skips ORT's native static init, and an
  `OrtEnvironment` allocated without its constructor stands in as `env`.

- **A Pocket render never waits on its consumer holding `synthLock` (#309
  H1).** It used to send into its flow under the lock, so while the reader's
  read-ahead permit was closed or the article paused, the render parked there
  holding it: TalkBack on the same engine went silent and `release()` (an
  update's swap, an uninstall) hung until the article resumed. Now its audio
  goes through `LockedRender` (`engine/LockedRender.kt`): `put` never
  suspends, and a forwarder outside the lock does the sends. Between two
  mini-chunks the render lets go of the lock if the forwarder is parked on
  the consumer or anyone waits for the lock (`SynthLock` counts waiters), once
  the decoder has finished the chunk; it takes it back when the consumer has
  taken everything. With a parked consumer the render's own queue holds at
  most about two mini-chunks beyond the consumer's buffer (`backedUp` is read
  before a chunk's tail is decoded), and a TalkBack request that arrives just
  after a boundary waits for the next mini-chunk. Uncontended and keeping up,
  it keeps the lock and its
  decode/AR overlap across chunks. Safe because each mini-chunk starts from
  fresh flow_lm and mimi state (the EQ and limiter are the request's own).
  On taking the lock back, if the engine was released meanwhile (`releases`
  counter: an update's swap or a reinstall during a paused read; idle and
  pressure sweeps skip an engine a paused article holds) it loads it again
  and carries on, failing only if the reload's `PocketBundle` differs
  (`StateSpec` compares shapes by content for this); the decoder reads
  `mimiState` per chunk, so it picks up the reload's. It also re-sets
  `noiseStd` and restarts its horizon if another render ran. Only the render that last took the lock writes the
  engine's `PlaybackHorizon` (`HorizonTurns`, #309 review): a handed-over
  render's forwarder still delivers audio, and its Stop can land, while
  another render holds the lock, and neither may count in that render's
  chunk-mode cover. Two renders on one engine (the reader and TalkBack)
  therefore take turns by mini-chunk; the debug `pocket.seed` knob is only
  bit-exact without such interleaving. Logcat: `StreamPerf` `pocket
  hand-over before chunk=N backedUp=…` when it lets go and `pocket retook
  the lock before chunk=N` when it has it back, and `PocketEngine` `engine released
  while a render waited …` for a reload. `LockedRenderTest` covers the
  boundary (`LockedRender.boundary`); the Pocket wiring needs a device (no
  ORT on the JVM).

- **Never call `TtsEngine.release()` on an engine that may be reading.**
  VITS checks `env` per chunk and Pocket aborts, so a release between
  chunks kills the read (the Narrator's `failed` line). Residency's sweep checks `inFlight`. A setting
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
  still read true while USER_PRESENT is delivered) and re-renders on each
  change. SCREEN_ON only turns the quote back on when the keyguard isn't
  locked (`afterBroadcast`, #308 L5): a screen woken inside the lock delay
  never locked, so no USER_PRESENT comes.
  Its receiver is registered **exported**: SystemUI, under its own uid, sends
  USER_PRESENT, and a `RECEIVER_NOT_EXPORTED` receiver never gets it.
  The quote (the first 40 characters, `ServiceUi.snippet`) also shows only
  while playing (`ServiceUi.Text.Speaking`): buffering says "Preparing…",
  paused "Paused", and finished or stopped leave the air, which removes the
  notification (#344 q7, pinned by `MarmaladeSynthServiceNotificationTest`).
  Power-menu **Lockdown** can't be handled: it locks with the screen on, apps
  get no broadcast (CLOSE_SYSTEM_DIALOGS goes to system/SystemUI only), and
  the lock-screen player freezes on what it showed when Lockdown was tapped,
  ignoring later notification updates and session metadata (Android 16
  emulator, 2026-11-04).

- **Headphones unplugged pause the read (#309 M3).** `service/NoisyWatch`
  registers an `ACTION_AUDIO_BECOMING_NOISY` receiver while
  `ServiceUi.wakeLock` says something is buffering or playing, and calls
  `narrator.pause()` (the one-shot on air, else the article). The receiver is
  exported like `LockScreenWatch`'s (a protected broadcast, so only the system
  can send it). adb can't send it (SecurityException), so the 6a check is the
  registration in `dumpsys activity broadcasts` while a read plays.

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

- **At most three engines stay resident, and a nearly full Java heap
  empties the rest (#181).** Outside Persistent, a sweep keeps the
  `MAX_RESIDENT` (3) most recently used engines (selected and mid-synthesis
  ones count and are never evicted; Kitten stood outside the cap as
  `alwaysWarm` until #235, none is exempt now), and releases the least recently used
  one beyond that, however recently it spoke (logcat `evicting <engine>: least
  recently used of more than 3`; a "not in use" eviction logs only when the
  engine was loaded, #353: every sweep runs `release()` on each untouched
  catalog engine, a no-op, and logged 13 lines per speech start). Persistent is not capped: its warm-all would
  reload whatever the cap evicted. In every mode, once our Java heap is over
  75 % of its cap (`HEAP_LOW_FRACTION`; `Runtime`, a limit the system's
  low-memory signal never reports) a sweep releases all but the
  selected and mid-synthesis engines (`Java heap nearly full, Java heap
  <used>/<max> MB`). The sweep a synthesis starts runs while that engine
  loads, so the new arrival is what pushes the oldest out. An engine released
  under pressure (low memory or the heap guard) is skipped by Persistent's
  warm-all (`EngineWarmup` asks `EngineResidency.mayWarm`) until a synthesis
  or a Speak-screen selection asks for it again; otherwise warm-all reloaded
  it and the next sweep released it, round and round. Why: each Pocket
  engine holds ~290 MB native, and before #181 also ~25 MB of Java heap; #176
  rendered all nine Pocket engines (and Kitten) within a minute (Smart keeps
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
  0–5, no X1), where Kokoro (since removed) rendered at RTF ~0.95 and stalled at 1.0×. Android's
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
- **Cancelling a stream aborts the ONNX run in flight** (VITS; Kitten did too): every `session.run` goes through
  `engine/AbortableInference.kt`, which gives the run its own
  `RunOptions` and calls `setTerminate(true)` when the collecting
  coroutine is cancelled; the resulting OrtException comes back as a
  CancellationException (logcat: `StreamPerf: <engine> inference aborted
  (cancelled)`). Without it the abandoned chunk ran to completion under
  synthLock and the service's synth mutex, and a reader tap paid for it.
  A new ORT engine should route its runs through it too, consuming and
  closing the `Result` inside the block. Pocket's decoder runs go through it
  since #309 L1 (`PocketEngine.abortableRun`): a cancelled render used to
  wait for a decoder slice in flight (up to ~1 s for a 46-frame slice on a
  6a) before releasing `synthLock`. Its results are handed to a
  `PocketStateCarry`, so `abortableRun` closes one itself when the job was
  cancelled just after its run finished. Pocket's AR runs (flow_lm_main,
  flow_lm_flow, the text conditioner) stay plain: the wrapper costs
  ~0.3-0.6 ms a run on the 6a, 10-20% of the 3 ms flow step every frame,
  and the AR loop checks for cancellation between frames anyway.
- **User `speed` is a time-stretch, not a model parameter**: Pocket's
  ONNX graphs are autoregressive with no speed input, and Kitten's and
  Kokoro's `speed` tensors saturated (~1.85x for both 2.5x and 3.0x) while
  slurring articulation — so every on-device engine sets
  `TtsEngine.supportsNativeSpeed = false`.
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
- **A refused Save scrolls to its error and says it (#318):**
  `ui/components/RefusedSave.kt`, used by the alias and effect editors, which
  count refusals (`save()` returns false). It announces instead of using a live
  region, which stays silent when the text doesn't change (the same mistake
  twice, or the alias name's help line that only turns red). Call it inside
  the sheet's content, so it speaks from the sheet's window.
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
  `openEditor` filled in (moved on when the row changes underneath:
  `followRow`, #362, gives each untouched field the row's new value, voice,
  engine and language as one, and keeps the user's edits, still unsaved). Also note `confirmValueChange` runs again when any
  hide animation settles, so close a dirty editor by dropping its state
  (`dismissEditor`), not by `hide()`.
- **Built-in effect names are seeded in English**: the `effect` rows of
  the built-ins (`BuiltinEffects`) keep English names, the CLI's. Show any
  effect's name through `effectDisplayName` (`ui/components/EffectNames.kt`)
  (the Effects tab, the effect editor, and the Aliases cards and picker),
  which reads a built-in's name from `effects_preset_*` strings by id and
  keeps a custom effect's own name; and list them in `effectDisplayOrder`, as
  the DAO sorts built-ins by the English name (#118 UI-1).
- **Voice list filtering**: Room holds every catalog voice, so disk
  state decides what's pickable. `data/VoiceAvailability.kt`:
  `probeInstalledVoiceAssets` (engine `verify` + per-pack `verifyPack`)
  → `pickableVoices(assets, showDeveloper)` — on disk (a VITS voice needs
  its own pack, a built-in Pocket voice its latent and the download's projection) and, outside developer mode, not a developer-only engine
  or unreleased pack. Never a removed engine's voice (`RetiredEngineFiles.ENGINES`,
  #274): the grace period's Kitten and Kokoro voices, Siwis included, keep
  speaking but are never offered to pick. The Play flavor has no developer mode at all: its
  toggle is hidden, and `EngineCatalog.effectiveDeveloperMode` (applied by
  `SettingsRepository.showDeveloperEngines` and `pickableVoices`) turns a
  stored `true` — F-Droid data carried over — into false there. It also
  hides unreleased packs (`VoicePackCatalog.showsUnreleased`, also used by
  the Engines/EngineDetail pack lists). Shared by `VoicePickerViewModel`, the alias
  editor, onboarding's alias step and the reader/share voice choice
  (`LanguageVoiceSelector`). "On disk" means `isUsableOnDisk` (Installed
  or Outdated) for engines and packs alike (#45): an Outdated download
  still speaks, and an engine update (1.2 re-published Pocket, and Kokoro
  then) makes most users' downloads Outdated, so an `is Installed` test
  there empties the pickers after an app update. Keep `is InstallState.Installed` for install actions only
  (onboarding's skip-download guard, the Engines card's buttons).
  Tests that need a pack listed must assume one is (`listedForEngine`, plus
  `showsUnreleased(...)` for a staged one; none is in 2.0.0: Chaowen hidden by
  #264, the Ukrainian pack by #307): Play hides staged packs even with
  developer mode on, and a `flow.first { … }` waiting for one hangs into an
  `UncompletedCoroutinesError` after a minute instead of failing fast.
- **Voice credit lines** (#37): both pickers (`VoicePickerScreen`'s and
  `VoicePickerSheet`'s `VoiceRow`) show `VoiceCreditLine` under a voice,
  from `data/VoiceCredit.kt` (`VoiceCredits.forVoice`). The data sits next
  to each catalog: `PocketVoiceCatalog.creditFor(key)` (small Pocket
  shares it), `PocketLanguage.creditFor` (Hindi, Japanese own voices),
  `VoicePack.credit` per pack. Cloud voices have none on purpose (no
  documented source to credit). Keep it in step with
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
  session=… <asset> <n>ms decoded in <m>ms`. **A clip plays at its voice's
  live level** (#330, `audio/VoiceSampleLevel.kt`): the decoder applies the
  manifest's `gainDb` for the clip, then `PocketLimiter`, the live output
  stage (logcat `VoiceSampleDecoder: sample <asset> gain=…dB`). The #204 set
  was rendered before #228's gains, at the cloned recording's own level
  (−18 to −29.5 LUFS against live speech's −15), and later clips at older
  gain tables, so each clip carries its own gain rather than the voice's
  live one. `render.py level` solves it (clips untouched: a re-encode would
  be a second lossy generation each time the target moves) through
  `pocketpcm.py` to `PocketVoiceGainData.TARGET_LUFS`; `encode` runs it at
  the end. `VoiceSamplesTest` fails when the target moves or a clip has no
  gain, and `VoiceSampleLevelTest` pins the Kotlin chain to the port. The set is
  `VoiceSampleSet.voices` (every engine neither developer-only nor
  F-Droid-only, released packs only, no Pocket voice without an APK latent,
  i.e. none `scripts/voice-library/config.json` withholds, minus `EXCLUDED`
  (#283: five English handles whose sample would say a name Max is still picking in #271; they
  preview live) and `EXCLUDED_PACKS` (Jenny (Dioco), retired since #235), each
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
  `PreviewLinesTest` checks every seeded catalog row. Effect previews (the
  editor and the Effects tab) speak the default voice's preview line too
  (`effectPreviewLine`, #312 M10), not a fixed English pangram.
- **Kokoro-architecture ONNX files carry a broken inverse STFT** (issue #6,
  2026-10-05; Kitten was one). Kokoro's export-friendly `CustomSTFT`
  (`disable_complex=True`) never doubles the one-sided middle bins and never
  divides by the window overlap, so DC and Nyquist come out 2× too strong.
  The fix is data, not code: scale the two fp32 initializers
  `kmodel.decoder.generator.stft.weight_backward_{real,imag}` (rows 1..9 ×2,
  all ÷1.5; `~/coding/scratch/kokoro-upstream-ab/patch_istft.py`). **Check
  per model:** one trained through this STFT compensates for it, and the
  patch makes it worse (Kitten was). On Kokoro-82M (removed in #209) Max
  couldn't hear the patch in a blind listen, so it never shipped. Kitten's
  trainability and ~8 kHz band limit (#7, #8) are in
  `~/coding/scratch/kitten-trainable-k0/README.md`.
- **R8 strips a dependency's classes but not its Java resources.** Whether a
  library ships is a question for the release APK (`unzip -l`), not only the
  mapping: commons-codec has no class in the mapping, yet its 128 rule-table
  `.txt` files are in every APK, so it has licence entries (#307 L17).

## Where the docs live

- `CHANGELOG.md` — per-version changes (kept current; check before
  assuming a "recent change" is on main)
- `SPEC.md` — original v0.1 spec
- `ROADMAP.md` — planned v0.2+ work
- `STUBS.md` — known deferred items (some closed in v0.1.16's "Keep
  engine loaded" toggle removal)
- `PRIVACY.md`, `SECURITY.md` — what the app does and doesn't access
  (PRIVACY.md is also the in-app policy, `ui/screen/PrivacyPolicyScreen.kt`,
  whose small renderer knows only the Markdown PRIVACY.md uses; a relative
  link there leads to the file on GitHub)
- `LICENSES/pocket-tts.md`, `LICENSES/pocket-voices.md`,
  `LICENSES/vits-marmalade.md`, `LICENSES/runtime-libraries.md`,
  `LICENSES/audioseal.md`, `LICENSES/langdetect.md` (the
  language-detection table's training books) — per-component licenses.
  The source is MIT. 2.0.0's APK compiles in espeak-ng and Open JTalk
  again for the screen-reader grace period (#266), so it is
  GPL-3.0-or-later, as 1.3.x was; `kitten-direct.md`, `kokoro-direct.md`,
  `kokoro-de.md` and `open-jtalk.md` describe what grace users keep.
  2.0.1 drops them and the APK goes back to a permissive licence.
  NOTICE.md is the authority on the licensing posture.
- `fastlane/metadata/android/<locale>/` — store text in 8 locales, one
  version for both stores: F-Droid reads it from here, and the Play push
  copies `full_description.txt` into its own listing dir (Play's title and
  short description differ from these; Play's es-419 listing gets es-ES's
  text). F-Droid keeps only the first 4,000 characters of the file, **HTML
  tags and newlines included** (fdroidserver `update.py`,
  `char_limits['description']`), and silently drops the rest; its website
  strips `<p>` and turns every newline into `<br>`, and its apps do the
  same. So the files use the lightest HTML that renders right everywhere:
  `<b>` on headings and bullet labels only, "• " bullet lines, the heading
  on its own line above its paragraph, a blank line between sections.
  `scripts/test_fastlane_metadata.py` is the gate (≤ 4,000 raw characters,
  only `<b>`, title and short limits): the end of the file, the
  open-source/GPL paragraph, is what an over-long file loses. Keep every
  locale's sections and bullets in the same order as en-US (ja-JP and
  zh-CN keep sentences the others cut for length), and use the app's own
  terms for that locale (alias, primary alias, effect preset names, the
  share action's label).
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
