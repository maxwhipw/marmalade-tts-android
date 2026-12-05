# marmalade-tts-android — project notes for Claude

This file holds the rules in force, edited in place when they change.
Max's rulings, dated and in his words where a source quotes them, are in
the private agent-wiki note `~/.nexus/agent-wiki/projects/marmalade-tts-max-rulings.md`
(this repo is public, so they don't live here). That file is the reference;
this one is the rule. Voice curation rulings (consent, clearance, which voices ship) are data-curator's (below).

## Orientation

- **Read `REPO-MAP.md` first**: module structure, key files by concern,
  data flow, conventions and known quirks. It saves the exploratory
  Grep/Glob pass. Keep it current: a new gotcha or architectural choice goes
  into the map in the same commit as the change.
- **Vocabulary is in `CONTEXT.md`** (alias, voice pack, expressive voice,
  chunk mode …). Use its terms, and add an entry when a concept is new.
- **Subagent briefs say "Read REPO-MAP.md first".** A subagent inherits
  this file but won't read the map unless told.
- **One head per workspace.** This repo runs the `head-session` pattern:
  one head talks to Max and spawns children in their own worktrees; its
  recovery record is the `## Head ledger` in HANDOFF.md (gitignored). CLI
  work belongs in the marmalade-tts-cli repo and its sessions.

## Machines and devices

- **No Gradle on the hub, not even one test class.** It hosts Max's voice
  assistant and every session, and even one niced test class has pushed it
  into heavy swap. Every build, gate and test runs on the heavy-work box
  through `tts-remote-build <checkout> <gradle args>`: it copies the
  checkout's tracked and untracked-not-ignored files over, runs Gradle there
  under its build lock (`--no-daemon -Pkotlin.compiler.execution.strategy=in-process`,
  pinned to half the box's cores at nice 19), and copies `app/build/outputs`
  and `test-results` back. Never fall back to the hub. Never `./gradlew --stop`:
  it kills every session's daemon. Hosts: the global `max-machines` skill.
- **Builds may run while Max games; other heavy work waits.** Emulators and
  other long non-build work on the box check `~/.local/bin/game-running`
  before each heavy step (exit 0 = a game: wait; an error counts as a game).
- **The helper's copy is a mirror, not a workspace.** It leaves a copy of
  each checkout in `~/build/tts/<checkout dir name>` on the box, and each run
  deletes any file there that isn't in the checkout. Keep renders, sweeps and
  venvs in a separate directory.
- **Clean up the box when you finish.** A child deletes its own build copy,
  and any emulator, Gradle home, cache or scratch it made only for itself,
  right after it reports (a review fix just re-copies). The head checks for
  leftovers before every merge or close and sweeps `~/build/tts` for orphans
  when idle, keeping only main's copy, a release candidate until it ships,
  and running children's copies.
- **Benches and automated device tests run on the Pixel 6a**, the agents'
  shared test phone. The Pixel 8a is Max's daily phone: install there only
  builds Max is to test himself.
- **Never wipe a user's data.** Never run `connectedAndroidTest` against the
  daily phone (it uninstalls the app under test). Before any device install,
  snapshot the app's DB and datastore, and install with `adb install -r`.

## Repo and release guardrails

- **Reproducible-build inputs are frozen** unless Max says otherwise:
  `app/build.gradle.kts` dependency, version and signing blocks (the
  `ndkVersion` pin included: AGP strips ONNX Runtime's `.so` with it),
  `gradle/`, and the release workflow. F-Droid verifies our signed APK
  against its own rebuild. For 2.0.0 the espeak submodule, the CMake build
  and `generateEspeakData` are back exactly as v1.3.4 had them (#266;
  `git diff v1.3.4` shows only one reworded comment in the
  `generateEspeakData` block): don't change them. A fresh
  worktree's submodule clone can fail on the shared config's stale path:
  clone it from the main checkout's `.git/modules/third_party/espeak-ng`
  (`git -c protocol.file.allow=always -c submodule.third_party/espeak-ng.url=<that dir> submodule update --init third_party/espeak-ng`).
  Never commit the generated `espeak-ng-data` (GPL; `.gitignore` guards it).
- **Built-in effect presets mirror the CLI's `BUILTIN_PRESETS`**
  (`data/BuiltinEffects.kt`): change both repos together, and bump
  `CATALOG_VERSION` for any built-in change. The Trailer preset is signed
  off by Max: don't retune it without him.
- **Planning docs stay local.** HANDOFF.md, plans, labs and design notes are
  gitignored; never add them to the tracked tree (add an ignore rule if a new
  one isn't covered).
- **Public text that speaks for Max needs his sign-off in final form;
  verified facts don't.** Needs sign-off: README, PRIVACY, fastlane listing
  text, any prose in NOTICE/LICENSES, and in-app prose (explanations,
  walkthrough and notification copy, What's new). No sign-off, written
  factually and checked for personal, infrastructure and security details:
  the CHANGELOG, factual licence entries (NOTICE rows, LICENSES/ source
  lists, CREDITS lines), short functional UI strings (labels, setting
  names, plain errors), and the store note of a small bug-fix release
  (fastlane `changelogs/<versionCode>.txt`, Play release notes). A release
  with bigger features most users will notice needs Max's input on how its
  note is framed: bring him a draft. Release notes list only what users care
  about and wouldn't notice for themselves.
- **Every GitHub push and every Play upload needs Max's explicit yes**, each
  time (see Remotes).
- **New user-visible strings go in all 8 locales** (`values`, `-es`, `-fr`,
  `-hi`, `-it`, `-ja`, `-pt-rBR`, `-zh-rCN`).
- **All in-app playback goes through `MarmaladeSynthService`.** Android 16
  mutes a bare activity's AudioTrack.
- **Split mixed work into logical commits**, even when it was done in one
  session.

## Remotes

**github is authoritative and PUBLIC**: github.com/maxwhipw/marmalade-tts-android,
with users' eyes on it (issues enabled; Settings → Report a bug links to it,
and the privacy policy is served from it).

```
github   https://github.com/maxwhipw/marmalade-tts-android.git   (public, authoritative)
origin   <local-forgejo>/marmalade-tts-android.git   (Forgejo, local)
```

- **Forgejo (`origin`) may be pushed freely**: it's local, low consequence.
- **Every github push needs Max's explicit all-clear**, after a pre-push
  review for secrets, personal and infrastructure details, and half-finished
  work. An all-clear covers one push.

## Versioning

Bump `versionCode` + `versionName` in `app/build.gradle.kts` per release,
following the scheme in its comment
(`MAJOR*10_000_000 + MINOR*10_000 + PATCH*10 + ABI`; 1.1.0 = `10010000`).
Debug builds install as `app.marmalade.tts.debug`; R8 smoke builds
(`-PsmokeRelease`) as `app.marmalade.tts.rc`, never distributed. Commits of
the form `vX.Y.Z: ...` mark a version bump.

## Working patterns

- **Give each change a short stable name and reuse it** in conversation,
  commits and the task tracker: the issue number, and within one issue a
  letter per discrete step (A, B, C; a later follow-up to A is A2, never a
  reflow). With Max, lead with what he'd notice, and use a name only once he
  has seen it.
- **One change at a time, measured on the device.** Land each step alone:
  compile-check with `tts-remote-build . :app:compileFdroidDebugKotlin`
  before the longer `assembleFdroidDebug`; the unit suite is
  `testFdroidDebugUnitTest` and `testPlayDebugUnitTest`. Bundling several
  changes into one APK hides which one earned (or cost) a delta. Trust
  on-device evidence over what "should" help.
- **Make on-device behaviour identifiable from logs.** When the build state
  has several dimensions (precision variant, EP, thread count,
  quantization), log the active selection at engine load, so logcat alone
  tells which state produced a result.
- **Per-device tunables: runtime autodetect, plus an override.** Decide per
  tunable whether users see the override. Thread count's override is
  debug-only (`EngineDevKnobs` → `EngineThreads`): more threads were rarely
  faster and users would slow the app without knowing.
- **Adaptive machinery must be solid or simple.** Prefer the simple fixed
  behaviour over flaky switching.
- **When two integrations of one model disagree, compare the inputs at the
  model boundary**, in order: ONNX `metadata_props` (baked-in priors), the
  exact token sequence, the voice/style indexing, and the scalars reaching
  inputs like `speed`.

## Product rules

- **Every feature is free in both flavours**; there's no billing dependency
  and no paywall.
- **The Play build's catalog matches its store listing**: `fdroidOnly`
  engines and unreleased voice packs never show in it, developer mode
  included. How the flavours differ in code: REPO-MAP, "Distribution flavours".
- **No in-app Sponsors link on Play.** Play's Payments policy bars links to
  outside payment pages for digital goods; the F-Droid build may link GitHub
  Sponsors.
- **No built-in voice.** A fresh install has no engine until the user
  downloads one; Android's system voice covers accessibility meanwhile, and
  first-run setup must work with TalkBack on it.
- **Nothing downloads without the user's tap.** Automatic engine or voice
  updates happen only on Wi-Fi and only if the user opts in (off by default).
- **The app never carries a cloning capability**: the APK and every download
  hold only precomputed voices, with no encoder and no path from audio to a
  voice, developer mode included. Cloning stays in-house.
- **Data-curator curates the voices; this app ships its list** (Max,
  2026-11-27). Which voices are consented, cleared and good enough to ship,
  and every provenance, consent and licence verdict for models, datasets and
  voices, belong to the data-curator desk (`~/coding/data-curator`:
  `REGISTRY.md`, its records, its `research/max-rulings.md`), working with
  Max. Never make a consent or clearance judgment here: ask data-curator for
  the consented voices and ship exactly those, and send it any voice
  question (or Max ruling about a voice) instead of settling it here.
  **Every shipped voice has a consent trail back to its data-curator
  record.** A voice not on its list leaves the build through its `withheld`
  switch (`scripts/voice-library/config.json`), not by deletion, so a change
  on its side is a data flip here.
- **In 2.0.0 each voice is offered only by its own language's pack** (the
  language its clip is recorded in), so what we produce is really the
  consented person's voice. Cross-language use is a later feature, per voice
  and engine, with evidence.

## Licensing

The Marmalade **source repo is MIT**. The **2.0.0 APK is GPL-3.0-or-later**,
as 1.3.x was (#266): it compiles in espeak-ng (GPL-3.0-or-later, pinned
submodule, commit 96f0dbfb) and Open JTalk for the screen-reader grace
period, which keeps Kitten and Kokoro working for screen-reader users who
already have them (`data/ScreenReaderGrace.kt`). Its store and F-Droid text
says GPL. **2.0.1 removes the grace period and goes back to MIT or
Apache-2.0 (Max's choice at 2.0.1; he leans Apache-2.0 for its patent
grant)**: then delete the engines, the native
build and the submodule again and flip `APK_CARRIES_GPL` in
`scripts/release-smoke`, which in 2.0.0 fails an APK that LACKS
espeak/Open JTalk (and afterwards one that has them). Play forbids
runtime-downloading `.so` files, so any GPL library has to live in the APK.
Ask Max before anything GPL/LGPL beyond 1.3.4's set could reach the APK or
our code (the global GPL rule): the concern is contamination of our code and
models, not GPL itself.

**Engine bundles and voice packs** (downloaded after the user's tap into
`${filesDir}/engines/`) carry models and pronunciation data only, never
executable code. Kitten (#235) and Kokoro and Kokoro German (#209) are in
no catalog, picker or download list; the app deletes their old downloads,
and the `espeak-ng-data` copy 1.3.x unpacked, on start
(`RetiredEngineFiles`), except a screen-reader grace user's kept voices
until they switch.

[NOTICE.md](NOTICE.md) is the authority on the licensing posture; keep it,
`LICENSES/`, CREDITS.md and the in-app catalog (`data/LicenseCatalog.kt`)
in agreement.

## Publishing knowledge goes to the wiki

Durable knowledge about Android app publishing (Play Console process, tester
requirements, ASO, launch channels, F-Droid) goes in the agent-wiki at
`~/.nexus/agent-wiki/tech/coding/android-app-publishing.md`, not only in
this repo's docs. Repo docs hold Marmalade-specific plans.
