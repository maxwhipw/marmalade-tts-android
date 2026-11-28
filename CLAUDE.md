# marmalade-tts-android — project notes for Claude

## Orientation: read REPO-MAP.md first

Vocabulary (alias, voice pack, expressive voice, chunk mode …) is in
`CONTEXT.md`. Use its terms, and add an entry when a concept is new.

`REPO-MAP.md` at the project root is the orientation pass for this
codebase. It covers module structure, key files by concern, data
flow, conventions, and known quirks (TTS engine registration
requirements, nested-Scaffold inset handling, Hilt + ComponentActivity
constraint, the runBlocking hot-path cache pattern, etc.). Read it
before doing exploratory Grep/Glob work.

When spawning a subagent for investigation or implementation in this
repo, include **"Read REPO-MAP.md first"** in the briefing. The
subagent inherits this CLAUDE.md but won't read the map unless told.

Keep `REPO-MAP.md` current — when you discover a new gotcha or
architectural choice a future agent should know, update the map in
the same commit as the change.

## Sessions: one head per workspace

This repo has its own workspace and runs the `head-session` pattern: one
head session talks to Max and spawns child sessions in their own
worktrees; its recovery record is the `## Head ledger` section of
HANDOFF.md (gitignored). CLI work belongs in the marmalade-tts-cli repo
and its own sessions, not here.

## Guardrails that have bitten before

- **No Gradle on the hub at all, not even one test class** (the hub
  hosts Max's voice assistant and every session; a full child build pushed
  it to load 30 and 28 GB swap, 2026-11-02, and a single niced test class
  added to a 26 GB swap squeeze on 2026-11-03). Every build, gate and test
  runs on the heavy-work box through the local helper
  `tts-remote-build <checkout> <gradle args>`: it copies the checkout's
  tracked + untracked-not-ignored files over, runs Gradle there under its
  build lock (`--no-daemon -Pkotlin.compiler.execution.strategy=in-process`),
  copies `app/build/outputs` and `test-results` back (install on the 6a
  from the hub as before). Builds run even while Max games (Max,
  2026-11-07: "you can run builds. Just don't hog all the cores"): the
  helper pins Gradle to half the box's cores at nice 19. Emulators and
  other long non-build work there still check `~/.local/bin/game-running`
  before each heavy step (exit 0 = a game: wait; errors count as a game).
  Never fall back to the hub. Hosts: the global `max-machines` skill.
  Never `./gradlew --stop`: it kills every session's daemon.
- **Clean up the heavy-work box when you finish** (Max, 2026-11-06: its
  disk hit 98%, 63 GB of them leftover per-child build copies). The helper
  leaves a copy of each checkout in `~/build/tts/<checkout dir name>` there.
  Each run mirrors the checkout into that copy and **deletes any other file
  in it**, so keep scratch (renders, sweeps, venvs) in a separate directory.
  #207's first sweep was wiped this way on 2026-11-14. A child deletes its own copy, and any emulator (AVD), Gradle home, cache
  or scratch it made only for itself, right after it sends its report
  (a review fix just re-copies). The head checks for leftovers before
  every merge or close, and sweeps `~/build/tts` for orphans when idle.
  Keep only main's copy, a release candidate until it ships, and running
  children's copies.
- **Benches and automated device tests run on the Pixel 6a** (agents'
  test phone, always connected; see global CLAUDE.md). The Pixel 8a is
  Max's daily phone: install there only builds Max is to test himself.
- **Never run `connectedAndroidTest` against the daily phone.** It
  uninstalls the app under test and wipes Max's data. Before any device
  install, snapshot the app's DB and datastore, and install with
  `adb install -r` (keeps data).
- **Reproducible-build inputs are frozen** unless Max says otherwise:
  `app/build.gradle.kts` dependency/version/signing blocks (the
  `ndkVersion` pin included: AGP strips ONNX Runtime's `.so` with it),
  `gradle/`, and the release workflow. The espeak submodule, the CMake build
  and `generateEspeakData` are back for 1.4.0 exactly as v1.3.4 had them
  (#266; `git diff v1.3.4` is empty for them): don't change them. A fresh
  worktree's submodule clone can fail on the shared config's stale path:
  clone it from the main checkout's `.git/modules/third_party/espeak-ng`
  (`git -c protocol.file.allow=always -c submodule.third_party/espeak-ng.url=<that dir> submodule update --init third_party/espeak-ng`).
  F-Droid verifies our signed APK against its own rebuild.
- **Planning docs stay local.** HANDOFF.md, `*-PLAN.md`, labs and design
  notes are gitignored; never add them to the tracked tree.
- **All public text needs Max's sign-off in final form**: fastlane
  metadata, README, PRIVACY, in-app copy, and any prose in
  NOTICE/LICENSES. **Except the CHANGELOG** (Max, 2026-10-10: "You don't
  need to ask me about changelog as long as no sensitive info is
  released") **and factual licence entries** (NOTICE rows, LICENSES/ source
  lists, CREDITS lines; global CLAUDE.md, Max 2026-09-26) **and the store
  note of a small bug-fix release** (fastlane `changelogs/<versionCode>.txt`,
  Play's release notes; Max, 2026-11-07). A release with bigger features
  most users will notice needs Max's input on how its note is framed:
  bring him a draft. Write the exempt ones factually, check them for
  personal, infrastructure and security details, and commit them without
  a sign-off card. The GitHub push and the Play upload still each need his
  explicit yes.
- **New user-visible strings go in all 8 locales** (`values`, `-es`,
  `-fr`, `-hi`, `-it`, `-ja`, `-pt-rBR`, `-zh-rCN`).
- **All in-app playback goes through `MarmaladeSynthService`.** Android
  16 mutes a bare activity's AudioTrack.

## Remotes

**github is authoritative — and PUBLIC.** The repo is live at
github.com/maxwhipw/marmalade-tts-android with users' eyes on it
(issues enabled; Settings → Report a bug links straight to it, and the
privacy policy is served from it).

```
github   https://github.com/maxwhipw/marmalade-tts-android.git   (public, authoritative)
origin   <local-forgejo>/marmalade-tts-android.git   (Forgejo, local)
```

Push posture (Max, 2026-07-27): **Forgejo (`origin`) may be pushed
loosely** — it's local infrastructure, low consequence. **github is
heavily vetted**: every push there needs Max's explicit all-clear,
with the usual pre-push review (secrets, personal/infra details,
half-finished work) — an all-clear for one push does not carry to the
next.

## Versioning

Bump `versionCode` + `versionName` in `app/build.gradle.kts` per
release, following the scheme in its comment
(`MAJOR*10_000_000 + MINOR*10_000 + PATCH*10 + ABI`; 1.1.0 = `10010000`).
Debug builds install as `app.marmalade.tts.debug`; R8 smoke builds
(`-PsmokeRelease`) as `app.marmalade.tts.rc`, never distributed. Commits of the form `vX.Y.Z: ...` mark a version
bump.

When working on a batch of changes that would warrant separate
logical commits, split them — even if the work was done in one
session (recent v0.1.15/16/17 splits used `git stash` to peel apart
mixed working trees cleanly).

## Working patterns that have produced good results

These are conventions Max + Claude have converged on; following them
reproduces the rhythm that landed v0.3.0-alpha.7's perf work.

### Letter-named feature atoms

When working through a multi-step optimization or refactor, name each
discrete change by a single letter (A, B, C, …) and reuse those names
through the conversation, commits, and task descriptions. Lets both of
us track parallel threads at a glance — "did we land C yet?" beats
"the per-device thread autodetect change with the setting."

When you discover a follow-up to an already-named change after the
fact, suffix the digit: `A2` for "extension of A". Don't reflow letters.
Always keep the letter assignments in your task tracker.

### One change → compile → install → test → iterate

Land each lettered atom *individually* on the device before moving to
the next. Each step is small enough that:
- Compile-check via `tts-remote-build . :app:compileFdroidDebugKotlin`
  catches trivially-bad refactors before the longer `assembleFdroidDebug`;
  the unit suite is `testFdroidDebugUnitTest` (same helper: no Gradle on
  the hub).
- Per-change logcat traces let you attribute deltas correctly. Bundling
  A+B+C into one APK and seeing a 40% speedup tells you nothing about
  *which* change earned it.

### Adaptive auto-detection + manual override

For per-device tunables, pair a runtime autodetect with a manual
override. Auto handles the 95% case; the override exists for the long
tail (exotic SoCs, benchmarks). Same pattern fits intra-op spinning,
XNNPACK toggles, EP selection, etc. Decide per tunable whether users
see the override: thread count (`CpuClusterDetector`) started with a
Settings-screen override, but #157 (Max, 2026-11-07) removed it because
more threads were rarely faster and users would slow the app down
without knowing. Its override is now debug-only (the `threads` knob in
`EngineDevKnobs`, read through `EngineThreads`).

### Make on-device behavior identifiable from logs

When the build state has multiple dimensions a future you might want
to attribute behavior to (precision variant, EP choice, thread count,
quantization strategy), log the active selection at engine load. The
goal isn't a particular log format — it's that when comparing a synth
that sounds good against one that doesn't, you should be able to tell
from logcat alone which build state produced each.

### Trust on-device evidence over speculation

The session that landed the perf work moved fast because each
hypothesis was verified on the device before committing to the next
step — even when the model said "this should help." XNNPACK looked
like it was regressing per-frame time until logcat surfaced the
spinning-contention warning; F (Euler tensor reuse) turned out to be
below measurement noise, which we'd never have known without
shipping it alone. Default to measuring rather than assuming.

### Compare at the model boundary when integrations diverge

When two integrations of the same model disagree on audio quality
(e.g. sherpa-Kitten vs KittenDirect, both running the identical
KittenML ONNX), the difference is in the **inputs**, not the model.
Inspect, in order: ONNX `metadata_props` for baked-in priors (this is
how we found sherpa's hidden `speaker_speed_priors: 0.8,...,0.9`), the
exact token sequence reaching the model, the voice/style indexing
logic, and the scalar reaching the `speed` input. Days of code
investigation won't find what one `onnx.load(...).metadata_props` will.

## Distribution flavors — `play` vs `fdroid`

Two product flavors share one applicationId, one signing config and one
feature set. Every feature is free in both; there is no billing
dependency and no paywall (the Pro IAP was removed in 1.0.0-beta.1).
Neither flavor has its own source set. The only differences are driven
by `BuildConfig.FLAVOR`:

- **Engine catalog:** engines marked `fdroidOnly` (today the Pocket
  developer twin and, while it's in developer mode, Small Pocket (#219);
  Pocket itself ships on both since 2026-10-09) are hidden
  from every user-facing list in the Play build, so its catalog matches
  its store listing. Routing still resolves them by name
  (`EngineCatalog.visibleTo` vs `byName`).
- **Voice packs:** unreleased packs (`VoicePack.released = false`) are
  never listed in the Play build, developer mode included
  (`VoicePackCatalog.showsUnreleased`). With that, developer mode reveals
  nothing on Play, so Advanced settings hides its toggle there
  (`EngineCatalog.developerModeRevealsAnything`).
- **Bug reports:** the Settings "Report a bug" link records the flavor.
- **Sponsors link:** Settings links to GitHub Sponsors only outside Play
  (`showsSponsorLink`, Max 2026-10-23). Play's Payments policy bars in-app
  links to non-Play payment pages for digital goods; its billing exceptions
  (§3.2) cover "tax exempt donations", which a GitHub Sponsors tip isn't, and
  Play enforced it against AnkiDroid's donate link in 2026. Tips, paid packs
  and creator payouts: #167's lab and the wiki publishing note.
  A Play-billing supporter purchase is Forgejo #97.

The release workflow builds `bundlePlayRelease`/`assemblePlayRelease`;
fdroiddata's recipe needs `gradle: [fdroid]`.

## Engine bundle licensing

The Marmalade **source repo is MIT**. The **1.4.0 APK is GPL-3.0-or-later
again**, as 1.3.x was (#266, Max 2026-11-27): it compiles in espeak-ng
(GPL-3.0-or-later, pinned submodule, commit 96f0dbfb) and Open JTalk for the
screen-reader grace period, which keeps Kitten and Kokoro working for
screen-reader users who already have them (`data/ScreenReaderGrace.kt`).
#235 had removed both (the APK was briefly MIT, Max 2026-11-18); #266 restored
them and the native build exactly as v1.3.4 had them, nothing more. **1.4.1
removes the grace period and goes back to MIT or Apache-2.0 (Max's choice,
undecided)**: then delete the engines, the native build and the submodule
again and flip `APK_CARRIES_GPL` in `scripts/release-smoke`, which in 1.4.0
fails an APK that LACKS espeak/Open JTalk (and afterwards one that has them).
Play forbids runtime-downloading `.so` files, so any GPL library has to live
in the APK. Ask Max before anything GPL/LGPL beyond 1.3.4's set could reach
the APK (global GPL rule).

**Engine bundles and voice packs** (downloaded after user opt-in into
`${filesDir}/engines/`) carry models and pronunciation data only, never
executable code. There is **no built-in voice** (#235): a fresh install has
no engine until the user downloads one, and Android's system voice covers
accessibility meanwhile. Kitten (#235) and Kokoro and Kokoro German (#209)
are in no catalog, picker or download list; the app deletes their old
downloads, and the `espeak-ng-data` copy 1.3.x unpacked, on start
(`RetiredEngineFiles`), except for a screen-reader grace user's kept voices
(#266) until they switch.
[NOTICE.md](NOTICE.md) is the authority on the licensing posture; keep it,
`LICENSES/`, CREDITS.md and the in-app catalog (`data/LicenseCatalog.kt`)
in agreement.

A dictionary-only phonemizer (BSD-3 OpenPhonemizer ONNX + a CMUDict-derived
IPA dictionary) was explored for Kitten and deferred; if a phonemizer ever
comes back, not OpenPhonemizer: its weights are BSD-3, yet it was trained on
espeak-generated CC-BY-SA-4.0 data (found 2026-10-12).


## Android app publishing — knowledge base TODO

We are building a durable knowledge base on Android app publishing (Play
Console process, tester requirements, ASO, launch channels, F-Droid) in
the **agent-wiki, under the coding section** — started 2026-07-27 at
`~/.nexus/agent-wiki/tech/coding/android-app-publishing.md`. When a
session learns something durable about publishing (a policy detail, a
review outcome, a channel that worked or didn't), record it THERE, not
only in this repo's docs — repo docs hold Marmalade-specific plans, the
wiki holds the reusable knowledge.
