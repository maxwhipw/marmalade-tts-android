package app.marmalade.tts

import android.app.Application
import android.util.Log
import app.marmalade.tts.data.cloud.CloudProviderStore
import app.marmalade.tts.data.RetiredPocketDev
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.BuiltinEffects
import app.marmalade.tts.data.RetiredEngineFiles
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.AutoUpdates
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.service.FirstVoiceNotification
import app.marmalade.tts.service.UpgradeReminder
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceLibraryData
import app.marmalade.tts.data.movableRetiredVoices
import app.marmalade.tts.data.endSiwisStandIns
import app.marmalade.tts.data.migrateRetiredEngines
import app.marmalade.tts.data.migrateRetiredVoices
import app.marmalade.tts.data.renameAutoNamedAliases
import app.marmalade.tts.data.movableRetirements
import app.marmalade.tts.data.pruneWithdrawnPocketVoices
import app.marmalade.tts.data.canSpeakOnDisk
import app.marmalade.tts.data.promoteRetiredVoiceFallbacks
import app.marmalade.tts.data.pruneRetiredVoiceOrigins
import app.marmalade.tts.data.EngineAliasRepository
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.resolveRetirements
import app.marmalade.tts.data.db.EffectDao
import app.marmalade.tts.data.db.MarmaladeDb
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.service.KeepaliveCoordinator
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   onCreate
//     │
//     ├── super.onCreate()  (Hilt populates @Inject fields here)
//     │
//     └── applicationScope.launch
//             │
//             ▼
//        last = settings.catalogVersion.first()
//             │
//             ▼
//        if (last < CATALOG_VERSION || catalog rows missing) {   (#110)
//             dao.upsertAll(PocketVoiceCatalog.voices)
//             … (every shipped catalog)
//             settings.setCatalogVersion(CATALOG_VERSION)
//        }
//
//   Pre-v0.1.19 the seed was "upsert if engine's rows are absent". That
//   fixed the fresh-install case but left users stranded when a catalog
//   *expanded* — a Kokoro 11 → 53 voice expansion wouldn't reach existing
//   installs because Kokoro rows already existed, so the per-engine check
//   skipped the upsert. The catalog-version stamp replaces that with a
//   monotonic gate: any time we ship new/changed catalog rows, bump
//   CATALOG_VERSION and the next cold start picks them up via Room's
//   REPLACE-on-conflict upsert.
// -----------------------------------------------------------------------------

/**
 * Application entry point.
 *
 * Owns the voice-catalog seed: on every cold start, compares the on-disk
 * "last seeded catalog version" against the [CATALOG_VERSION] shipped in
 * this build. If the shipped version is newer, every catalog is re-upserted
 * via Room's REPLACE-on-conflict path, then the stamp is updated.
 *
 * Seeding lives here (not in `RoomDatabase.Callback.onCreate`) because the
 * callback's coroutine was fire-and-forget on a private scope, so
 * `SpeakViewModel.currentVoice` could read the DAO before the seed
 * completed and get a stale null forever (DataStore didn't re-emit). See
 * Blocker #2 + Major #4 in the v0.1 whole-project review.
 *
 * Doing the seed here:
 *  - uses a monotonic CATALOG_VERSION gate that handles both the
 *    fresh-install case and catalog *expansions* (the v0.1.19 multi-lang
 *    Kokoro upgrade is the first such expansion);
 *  - uses an application-scoped [CoroutineScope] tied to this Application
 *    instance (one per process, by definition);
 *  - runs before `SpeakViewModel` is constructed in practice — the seed
 *    coroutine launches in `onCreate`, the first VM is built when
 *    `MainActivity` starts, and even if the suspend points overlap,
 *    `SpeakViewModel.currentVoice` now combines `voiceDao.getAll()` so it
 *    re-resolves once the seed lands.
 */
@HiltAndroidApp
class MarmaladeTtsApplication : Application() {

    /**
     * Provider so the field can be safely held without forcing eager DB
     * construction at field-population time. By the time the seed coroutine
     * suspends + resumes on IO, Hilt has the graph ready; `.get()` triggers
     * Room's `databaseBuilder.build()` which is already off the main thread.
     */
    @Inject
    lateinit var voiceDao: Provider<VoiceMetaDao>

    @Inject
    lateinit var settings: Provider<SettingsRepository>

    @Inject
    lateinit var aliasDao: Provider<VoiceAliasDao>

    @Inject
    lateinit var primaryAliases: Provider<PrimaryAliasRepository>

    @Inject
    lateinit var engineAliases: Provider<EngineAliasRepository>

    @Inject
    lateinit var effectDao: Provider<EffectDao>

    @Inject
    lateinit var keepalive: Provider<KeepaliveCoordinator>

    @Inject
    lateinit var cloudProviders: Provider<CloudProviderStore>

    @Inject
    lateinit var residency: Provider<app.marmalade.tts.service.EngineResidency>

    @Inject
    lateinit var autoUpdates: Provider<AutoUpdates>

    @Inject
    lateinit var activityVisibility: app.marmalade.tts.install.ActivityVisibility

    /** Critically low on memory: release idle engines, even under "Keep engine loaded: Always" (#128). */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Level first: the first get() builds the residency, the engine
        // registry and every engine, on the main thread, for routine levels
        // like UI_HIDDEN too (#306 L3).
        if (app.marmalade.tts.service.EngineResidency.isMemoryPressure(level)) residency.get().onTrimMemory(level)
    }

    /**
     * Application-lifetime scope. SupervisorJob stops a failed launch from
     * cancelling its siblings, but does NOT swallow the exception — an
     * uncaught throw in a root launch still reaches the default handler and
     * kills the process. The handler below turns any startup-task failure
     * into a log line instead: every task here is a best-effort seed/re-arm
     * that retries next launch, and none is worth crashing the app for.
     * The Application instance lives for the duration of the process, so we
     * don't cancel this scope — there's no later point where doing so would
     * be correct.
     */
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Log.e("MarmaladeTtsApplication", "startup task failed", t)
        },
    )

    override fun onCreate() {
        // Hilt populates @Inject fields during super.onCreate() — must run
        // before any access to `voiceDao` / `settings`.
        super.onCreate()
        // Before any activity starts, so its count is right (#313 M7b).
        registerActivityLifecycleCallbacks(activityVisibility)
        // Upgrade or fresh install (#267): read before anything opens the
        // database, whose existence marks a 1.3.x install.
        AppUpgrade.recordStart(filesDir, BuildConfig.VERSION_CODE.toLong(), getDatabasePath(MarmaladeDb.NAME).exists())
        // An RC build fetching downloads from a mirror (#263) says so once, so
        // logcat shows the route. The constant is empty in every other build.
        if (BuildConfig.RC_DOWNLOAD_BASE.isNotEmpty()) {
            Log.i("MarmaladeTtsApplication", "rc download base: ${BuildConfig.RC_DOWNLOAD_BASE}")
        }
        // Moved here from another phone (#445): its measurements and app uids go.
        applicationScope.launch {
            settings.get().forgetOtherPhone(packageManager.getPackageInfo(packageName, 0).firstInstallTime)
        }
        // Bring Persistent keepalive back after a process death (its
        // foreground service and warm models). Smart and Off do nothing here:
        // a process start isn't use, and every app update starts one (#240).
        applicationScope.launch { keepalive.get().onProcessStart() }
        // Updates of what is already downloaded, only when the user turned
        // them on and only on an unmetered network (#270); off by default.
        applicationScope.launch { autoUpdates.get().run() }
        // No engine ships in the APK (#112, #235): setup downloads one, and
        // the system voice speaks until it has.
        applicationScope.launch {
            val dao = voiceDao.get()
            val prefs = settings.get()
            if (needsCatalogSeed(prefs.catalogVersion.first(), dao, prefs.voiceLibrarySeeded.first())) {
                // REPLACE-on-conflict upsert is idempotent: existing rows
                // get their columns refreshed (e.g. a voice's languageCode
                // flipping from "en-US" to "ja-JP" in the multi-lang
                // expansion) without ever wiping the table.
                dao.upsertAll(PocketVoiceCatalog.voices)
                PocketLanguages.all.forEach { dao.upsertAll(it.voices) }
                dao.upsertAll(SmallPocket.voices)
                dao.upsertAll(VitsVoiceCatalog.voices)
                // A shared voice that left the library (#175) loses its rows;
                // its aliases move with the retirements below.
                pruneWithdrawnPocketVoices(dao)
                // Built-in effects. REPLACE-on-conflict refreshes them on each
                // bump; user-created effects (other ids) are untouched, and
                // built-ins are read-only in the UI so this can't clobber user
                // edits. Prune drops built-ins removed from the catalog (e.g.
                // Whisper/Slow deep/Fast high in v9) so they don't linger on
                // upgrades.
                effectDao.get().upsertAll(BuiltinEffects.seedRows)
                effectDao.get().pruneBuiltinsNotIn(BuiltinEffects.seedIds)
                prefs.setCatalogVersion(CATALOG_VERSION)
                prefs.setVoiceLibrarySeeded(VoiceLibraryData.FINGERPRINT)
            }
            // Whatever pointed at a retired engine moves to its replacement:
            // the debug build's Kokoro streaming prototype onto Kokoro's same
            // keys (#13), Kitten Mini (1.0.0-beta.1) onto Kitten's same eight
            // voices, which the voice retirements below then move on (#235),
            // and the Pocket developer twin onto English Pocket's same keys
            // (#241). Every start, idempotent.
            migrateRetiredEngines(
                mapOf(
                    RetiredKokoro.STREAM_DEV_ENGINE to RetiredKokoro.ENGINE,
                    RetiredKitten.MINI_ENGINE to RetiredKitten.ENGINE,
                    RetiredPocketDev.ENGINE to PocketVoiceCatalog.ENGINE,
                ),
                aliasDao.get(),
                dao,
                prefs,
            )
            // An alias the app named after a voice Max since renamed takes the
            // new name, once (#385: "Ramone" -> "Lukas"); a name the user gave
            // stays. Before ensure() below, which judges an alias by its name.
            renameAutoNamedAliases(aliasDao.get(), prefs)
            // The screen-reader grace period (#266, #342): decided here on every
            // start while Kitten or Kokoro is on disk, after Kitten Mini's
            // aliases moved onto Kitten and before anything below retires a
            // voice or deletes a file. With a screen reader on, a Kitten or
            // Kokoro voice in use stays out of the retirements and its engine's
            // files stay, until nothing names it or its replacement Pocket
            // speaks; with none on (or none left) the files go below.
            // This can wait for a screen reader that is restarting (#422), so it
            // comes before anything is read. The aliases' readers wait for
            // ensure() below meanwhile, so the screen reader finds its aliases
            // when it is back; in a long wait they are let go.
            val screenReaderOn = ScreenReaderGrace.settledScreenReaderOn(this@MarmaladeTtsApplication) { engineAliases.get().startupDone() }
            val storedDefault = prefs.storedDefaultVoiceId.first()
            val defaultVoice = ScreenReaderGrace.defaultVoiceAtUpdate(storedDefault, filesDir) ?: prefs.defaultVoiceId.first()
            // Kokoro speaks only as Siwis (#267): her row must be there for
            // system TTS to offer her, whatever the 1.3.x database held.
            if (ScreenReaderGrace.siwisMayBeKept(filesDir)) {
                dao.upsertAll(KokoroDirectVoiceCatalog.voices.filter { it.id == ScreenReaderGrace.SIWIS })
            }
            // System TTS's voice for each of the phone's other languages.
            val advertisable = ScreenReaderGrace.advertisableAtStart(dao.getAll().first(), filesDir)
            val firstDecision = ScreenReaderGrace.read(filesDir) == null
            val grace = ScreenReaderGrace.updateAtStart(
                filesDir,
                // Kitten's Bella too while none of these can speak (#302G).
                referenced = ScreenReaderGrace.withBellaWhenNothingSpeaks(
                    aliasDao.get().getAll().first().mapTo(HashSet()) { it.voiceId } + defaultVoice +
                        ScreenReaderGrace.systemVoices(
                            ScreenReaderGrace.phoneLocales(),
                            advertisable,
                            siwisLanguages = ScreenReaderGrace.siwisLanguagesKept(filesDir),
                        ),
                    filesDir,
                ),
                screenReaderOn = { screenReaderOn },
            )
            val kept = grace.kept
            // The call in onCreate couldn't know of a voice kept only now (#446).
            if (firstDecision && kept.isNotEmpty()) keepalive.get().onProcessStart()
            // 1.3.x's unset default was Kitten's Bella, 2.0.0's is Pocket's
            // Alba (#269). Bella is stored, so a kept Bella keeps speaking and
            // any other moves to English's default for women, Kathleen, below,
            // like an alias on Bella (Max, 2026-11-27: an old English voice
            // lands on the default of its gender), instead of turning into a
            // man's voice.
            if (storedDefault == null && ScreenReaderGrace.isGraceEngineVoice(defaultVoice)) prefs.setDefaultVoiceId(defaultVoice)
            // A kept Kokoro voice is kept as Siwis (#267): its aliases and the
            // default voice move there, before the retirements below would
            // move them to Pocket.
            // Before they move: an alias on an English Kokoro voice is English's
            // primary, which its new voice, French Siwis, no longer says (#319).
            if (grace.moves.isNotEmpty()) primaryAliases.get().settle()
            // What each alias moving onto Siwis had, so it keeps its language
            // and later goes where that voice retires (#359).
            ScreenReaderGrace.recordSiwisOrigins(
                filesDir,
                aliasDao.get().getAll().first().associate { it.id to it.voiceId },
                prefs.defaultVoiceId.first(),
                grace.moves,
            )
            migrateRetiredVoices(grace.moves, aliasDao.get(), dao, prefs)
            // An alias Siwis stood in for whose own language's Pocket speaks
            // now goes to it, before the retirements below would send it to
            // hers, French (#359). Under the engine aliases' lock, so an
            // install hook's alias and origin record made meanwhile aren't
            // pruned (#365 L1).
            engineAliases.get().exclusive { endSiwisStandIns(filesDir, aliasDao.get(), prefs) }
            // Retired voices (issue #19: Pocket's `marius`; #160, #171: the
            // unconsented ones and Kokoro) move onto their replacement on every
            // start, release builds too, and after the reseed so no catalog row
            // can come back. Outside the gate so an install whose catalog stamp
            // is already current still migrates; idempotent, so later starts
            // find nothing to do. Each goes to its target, or the first
            // fallback this install can speak (an English woman → Kathleen, the
            // next English woman when it can't); a fallback moves on once its
            // target arrives.
            val canSpeak = { voiceId: String -> canSpeakOnDisk(filesDir, voiceId) }
            migrateRetiredVoices(
                // Not onto a hidden language's voice (#264): those aliases keep their old voice.
                resolveRetirements(movableRetirements - kept, canSpeak),
                aliasDao.get(),
                dao,
                prefs,
                intended = movableRetiredVoices - kept,
                // An alias landing on a voice it can't speak keeps a record of
                // the one it had, for its empty note (#299).
                canSpeak = canSpeak,
            )
            promoteRetiredVoiceFallbacks(canSpeak, aliasDao.get(), prefs)
            pruneRetiredVoiceOrigins(canSpeak, aliasDao.get(), prefs)
            // Each engine on the phone has an alias (#357), whether or not the
            // walkthrough ran: after the grace decision and the moves above, so
            // a grace engine counts only while kept and a moved alias is judged
            // by its new voice. Readers of the aliases wait for this (bounded).
            engineAliases.get().ensure()
            // Each language's primary alias, the single one of older versions included (#319).
            primaryAliases.get().settle()
            engineAliases.get().startupDone()
            deleteRetiredPacks()
            // After the moves above, nothing points at a removed engine's
            // voices any more: its download goes (#209: Kokoro, Kokoro German;
            // #235: Kitten, Kitten Mini; #241: the Pocket developer twin), and
            // so does the espeak-ng data tree
            // older builds unpacked for them, except what a screen-reader
            // user's grace period still speaks with (#266).
            val espeakFreed = if (kept.isEmpty()) RetiredEngineFiles.deleteEspeakData(filesDir) else 0L
            (RetiredEngineFiles.delete(filesDir, RetiredEngineFiles.deletable(ScreenReaderGrace.protectedEngines(kept))) + espeakFreed)
                .takeIf { it > 0 }
                ?.let { freed -> Log.i("MarmaladeTtsApplication", "deleted retired engine files: $freed bytes") }
            // A 1.3.x Pocket download's voice encoder (#241): 2.0.0 never runs it.
            RetiredEngineFiles.deletePocketEncoders(filesDir, EngineCatalog.all.filterNot { it.isPackBased }.map { it.name })
                .takeIf { it > 0 }
                ?.let { freed -> Log.i("MarmaladeTtsApplication", "deleted Pocket voice encoders: $freed bytes") }
            // Cloud API voices are not seeded from a static catalog — the
            // provider store owns those rows (descriptors + live discovery)
            // and rebuilds them from its local caches on every start. This
            // also purges the CATALOG_VERSION-25 static seed's stale
            // 2-part-id rows on upgrade.
            cloudProviders.get().sync()
            // The first start after an update: the upgrade notice (#268) while an
            // upgrade from 1.3.x or earlier isn't set up. Never anything else (#293).
            FirstVoiceNotification.postAfterUpgrade(this@MarmaladeTtsApplication)
            // The upgrade notice again every 12 hours until the upgrade is set up (#342).
            UpgradeReminder.check(this@MarmaladeTtsApplication)
        }.invokeOnCompletion {
            // A start-up that failed before its engine aliases mustn't keep readers waiting.
            engineAliases.get().startupDone()
        }
    }

    /**
     * Delete what is left on disk of a voice pack the catalog dropped
     * ([VitsVoiceCatalog.RETIRED_PACK_IDS]): the pack and any half-finished
     * install or moved-aside copy of it: every name `<id>` or `<id>.…`, which
     * covers `<id>.tmp`, `<id>.archive.tmp`, `<id>.old` and the
     * `<id>.old-<nanos>.tmp` a stuck `.old` is renamed to (the installer's
     * startup sweep deletes the `.tmp` ones too). With the pack gone from the
     * catalog no screen lists it, so the user couldn't remove it. Every start;
     * one directory listing when there is nothing to do.
     */
    private fun deleteRetiredPacks() {
        val packs = File(filesDir, "engines/${VitsVoiceCatalog.ENGINE}/${EngineInstaller.PACKS_DIR_NAME}")
        for (id in VitsVoiceCatalog.RETIRED_PACK_IDS) {
            packs.listFiles { file -> file.name == id || file.name.startsWith("$id.") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    companion object {
        /**
         * Whether the catalog seed must run on this start: the shipped
         * catalog is newer than [lastSeeded], or the rows a seed writes are
         * gone. Room's destructive fallback (a database version this build
         * has no path from) drops every table but leaves the DataStore stamp
         * current, so the stamp alone would leave every voice list empty
         * until the user cleared app data (#110). English Pocket's default
         * voice's row (Alba; Mary until #269) stands for the seed: every seed writes it and
         * nothing deletes it (Kitten's Bella did until #235). One indexed
         * lookup per start. Never retire that voice id without moving this
         * check to another row: a retired row is deleted after each seed, and
         * the gate would reseed on every start. The shared
         * voice library ([VoiceLibraryData], #175) changes without a
         * [CATALOG_VERSION] bump, so a new [VoiceLibraryData.FINGERPRINT]
         * than [lastLibrary] reseeds as well.
         */
        internal suspend fun needsCatalogSeed(
            lastSeeded: Int,
            dao: VoiceMetaDao,
            lastLibrary: String = VoiceLibraryData.FINGERPRINT,
        ): Boolean =
            lastSeeded < CATALOG_VERSION ||
                lastLibrary != VoiceLibraryData.FINGERPRINT ||
                dao.findById(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID) == null

        /**
         * Bump every time the shipped voice catalogs change (add/remove
         * voices, change a language code, rename a display name, etc.).
         * Existing installs whose DataStore-stored
         * [SettingsRepository.catalogVersion] is below this number will
         * re-seed on next cold start.
         *
         * History:
         *  - v1: Introduced in v0.1.19 alongside the Kokoro 11 → 53 voice
         *    expansion (multi-lang). The pre-v0.1.19 schema didn't have a
         *    stamp; everyone defaults to 0 on read and so re-seeds on
         *    first launch of v0.1.19.
         *  - v2: v0.2.0 — Kokoro + Kitten split into v1.0/v1.1 and Nano/Mini
         *    engines with new IDs (`kokoro-v1_0`, `kitten-mini-v0_8`, …).
         *  - v3: v0.3.0-alpha.1 — added Pocket TTS catalog (8 voices,
         *    `pocket-tts-en-v2026_04:<name>`).
         *  - v4: v0.3.0-alpha.10 — added Kokoro Direct catalog (53 voices,
         *    `kokoro-direct-v1_0:<name>`).
         *  - v7: v0.3.0-alpha.11 — seed the built-in effects (Cave/Robot/
         *    Telephone) into the new `effect` table (E-C). (v5/v6 were the
         *    Kitten Direct + Kitten Direct Mini catalog bumps.)
         *  - v8: v0.3.0-alpha.11 — effects rebuilt to mirror the CLI's sox
         *    presets (E-I): Cave/Robot/Telephone recipes changed + 7 presets
         *    added (Chipmunk/Deep/Whisper/Stadium/Megaphone/Slow deep/Fast
         *    high). REPLACE-on-conflict refreshes the built-in rows.
         *  - v9: v0.3.0-alpha.11 — preset refinement: Robot pitch −300→−100,
         *    Megaphone vol 2.0→1.5, and Whisper/Slow deep/Fast high removed
         *    (pruneBuiltinsNotIn drops the stale rows on upgrade).
         *  - v10: v0.3.0-alpha.11 — 11 curated voice stackups (Broadcaster/
         *    Podcast/Trailer/Audiobook/Walkie-talkie/Vintage radio/Intercom/
         *    Underwater/Ethereal/Alien/Demon) + 3 Android-only ones (Cyborg/
         *    8-bit/Glitch) using the new Bitcrush/RingMod blocks.
         *  - v11: v0.3.0-alpha.11 — Dragon preset added; Ghost renamed to
         *    Ethereal (new id, old `builtin:ghost` pruned); Vol makeup added to
         *    8-bit/Underwater/Glitch.
         *  - v12: v0.3.0-alpha.11 — Demon removed (pruned); Vintage radio
         *    redesigned for a more authentic AM-radio feel (narrower band,
         *    heavier saturation + compression, deeper wobble, cabinet reverb).
         *  - v13: v0.3.0-alpha.11 — Vintage radio further differentiated from
         *    Walkie-talkie: wow-and-flutter chorus, lighter leveling
         *    compression, slower deeper tremolo throb, bigger cabinet reverb.
         *  - v14: v0.3.0-alpha.11 — Vintage radio rewritten to match the
         *    canonical Audacity AM Radio preset (HP 400 / LP 4k / +12 dB
         *    mid honk @ 1 kHz). Removed chorus — references confirm wow-and-
         *    flutter is a tape/turntable cue, not a radio cue.
         *  - v15: v0.3.0-alpha.11 — Sardonic preset added (Android-only, uses
         *    Bitcrush + RingMod): deadpan synthetic AI voice with multi-voice
         *    chorus doubling + slight pitch up + clean-room reverb.
         *  - v16: v0.3.0-alpha.11 — Monotone block added (YIN pitch detect +
         *    dynamic shifter); Sardonic recipe now uses it for true flat-pitch
         *    deadpan instead of static pitch + chorus alone.
         *  - v17: v0.3.0-alpha.11 — Sardonic renamed to AI (id `builtin:ai`,
         *    old `builtin:sardonic` pruned), plus Pitch(+200) after Monotone
         *    for an octave-ish lift. Robot gets Vol(0.7) makeup to tame
         *    overdrive loudness.
         *  - v18: v0.3.0-alpha.11 — AI's post-Monotone Pitch bumped 200→300
         *    cents; Monotone smoothing tuned (glide 200 ms + 30-cent
         *    hysteresis) to suppress turntable-wow on intra-utterance pitch
         *    variations.
         *  - v19: v0.3.0-alpha.11 — Monotone2 (phase-vocoder shifter) added,
         *    plus a new Synth preset mirroring AI but using Monotone2. The
         *    Monotone preset is intentionally kept untouched for A/B.
         *  - v20: v0.3.0-alpha.11 — Monotone2 + Synth removed after the A/B
         *    (the original Monotone-based AI was preferred). `builtin:synth`
         *    is pruned and the Monotone2 block + Fft DSP retired.
         *  - v22: v0.3.0-alpha.11 — added Pocket ExecuTorch dev catalog (8
         *    voices, `pocket-tts-en-v2026_04-et:<name>`) for the on-device
         *    ExecuTorch-vs-ORT RTF A/B.
         *  - v23: 1.0.0-beta.1 — removed the Pocket ExecuTorch dev catalog;
         *    the ExecuTorch experiment was dropped from the app (preserved on
         *    the `experimental/executorch` branch). Pre-existing ET voice rows
         *    are inert — the engine is gone — and harmlessly linger until a
         *    reinstall; we don't prune them.
         *  - v24: 1.0.0-beta.1 — removed sherpa-onnx entirely; the four sherpa
         *    catalogs (Kokoro v1.0/v1.1, Kitten Nano/Mini) are gone, so they're
         *    no longer seeded. Their stale `voice_meta` rows are deleted by
         *    [app.marmalade.tts.data.db.MIGRATION_7_8] rather than left to
         *    linger (the engine that backed them is gone).
         *  - v25: Cloud API engine (hosted Venice tts-kokoro) voices seeded.
         *  - (no bump): Cloud API voices left the static seed —
         *    [app.marmalade.tts.data.cloud.CloudProviderStore.sync] owns
         *    those rows now and runs unconditionally on every start, so no
         *    version gate applies to them.
         *  - v26: 8-bit recipe retuned — Bitcrush 6-bit/6× → 8-bit/8× and the
         *    anti-alias low-pass 4000 → 3450 Hz.
         *  - v27: 1.0.0-beta.1 — device-tuned preset pass. Robot removed
         *    (pruned, and the legacy `EffectPreset.ROBOT` bridge with it);
         *    Alien renamed to AI, taking over `builtin:ai` (the Monotone-based
         *    AI chain is retired and `builtin:alien` is pruned); Chipmunk is
         *    Pitch(+900) alone; Telephone/Megaphone/Intercom Vol trimmed to
         *    1.3/1.1/1.2; 8-bit is low-pass-first at 3446 Hz + 7-bit/8× crush
         *    with no makeup; Walkie-talkie gains hard drive + 11-bit crush;
         *    Dragon rebuilt reverb-first with Pitch(−649) + Tempo(0.85).
         *  - v28: 1.0.0-beta.1 — Dragon's no-op Bass(0) dropped, and seven
         *    trial presets seeded for audition under "<name> - test" names
         *    (Cassette / Crooner / Deadpan / Fine print / Next room / Bedtime /
         *    Tiles). Those are provisional: approving one means renaming it and
         *    mirroring it into the CLI, rejecting one means deleting the row and
         *    letting the prune drop it.
         *  - v29: 1.0.0-beta.1 — trial batch judged on device. Next room is
         *    promoted to `builtin:next_room` and mirrored into the CLI;
         *    Deadpan to `builtin:deadpan`, stripped to the bare Monotone(160)
         *    block and Android-only (Monotone has no sox equivalent). Cassette,
         *    Crooner, Fine print, Bedtime and Tiles are rejected — their
         *    `builtin:test_*` rows are pruned. Megaphone Vol 1.1 → 0.8 and
         *    Intercom 1.2 → 0.9; both were still too hot.
         *  - v30: 1.0.0-beta.1 — second listening pass. Next room dropped from
         *    both repos after all. Deadpan becomes two presets, `Monotone
         *    female` (160 Hz) and `Monotone male` (90 Hz) — one target can't
         *    serve both registers, and two thirds of the cloud voices carry no
         *    gender to resolve it from. `builtin:deadpan` and
         *    `builtin:next_room` are pruned.
         *  - v31: 1.0.0-beta.1 — Kitten Mini (`kitten-direct-mini-v0_8`)
         *    retired. Upstream KittenML only ever exported micro/mini 0.8 as
         *    dynamic-int8, which is audibly worse *and* slower than the fp32
         *    nano it was billed as a step up from. Aliases and the default
         *    voice moved to the matching Nano voice, the `voice_meta` rows
         *    went, and the on-disk bundle was deleted (every start since
         *    #235, with Kitten's own retirement).
         *  - v32: curated voice ordering (`sortOrder`: Kitten best-first per
         *    Max's 2026-08-07 pick, Kokoro speaker-id order) and Kokoro
         *    display names go pretty (`af_bella` → `🇺🇸 Bella`; ids keep the
         *    raw key). Reseed refreshes both columns on existing installs.
         *  - v33: Pocket display names capitalized (`marius` → `Marius`;
         *    ids and `voices/<name>.wav` filenames keep the lowercase key).
         *  - v34: VITS Marmalade arrives with its first voice pack
         *    (`uk-lada-x_low`), seeded from [VitsVoiceCatalog].
         *  - v35: four Icelandic Talrómur packs + the Swedish NST pack. The
         *    reseed also backfills the per-pack `sampleRate` (22.05 kHz for
         *    the `medium` tier, not the 16 kHz v34 hardcoded for every row)
         *    and the documented speaker genders.
         *  - v36: the first multi-speaker VITS packs (Kazakh ISSAI ×6,
         *    Norwegian NVCC ×10). A multi-speaker pack seeds one row per
         *    speaker, id `<engine>:<packId>#<sid>`; single-speaker voice ids
         *    are unchanged.
         *  - v37: the grapheme ("text" phoneme_type) Ukrainian pack
         *    `uk-ukrainian_tts-medium` ×3 speakers. `uk-lada-x_low`'s label
         *    becomes "Lada (Ukrainian, small)" so the two Ladas are tellable
         *    apart; its id — and any alias pointing at it — is unchanged.
         *  - v38: VITS rows get a language-grouped `sortOrder` so the picker
         *    lists the 25 voices language by language (the two Ukrainian packs
         *    sit at opposite ends of the catalog and used to bracket every
         *    other language). Ids, names and genders are unchanged — the
         *    reseed exists only to rewrite the sort key.
         *  - v39: the native German Kokoro engine `kokoro-de-v1_0` arrives
         *    with its one trained voice (Thorsten, de-DE), seeded from
         *    `KokoroGermanVoiceCatalog` (gone since #209). A separate engine, not a
         *    voice pack — the German fine-tune can't share weights with the
         *    multilingual Kokoro.
         *  - v40: the VITS Marmalade catalog gains its first English voice
         *    pack, `en-jenny_dioco-medium` ("Jenny (Dioco)", en-GB), so the
         *    reseed adds its VoiceMeta row (25 → 26 VITS voices).
         *  - v41: Pocket's v27 bundle adds five voices (Mary, Rita, Stephen,
         *    Ramone, Jenny; issue #38), so the reseed adds their rows (5 → 10
         *    Pocket voices). The developer twin doesn't get them: its own v10
         *    archive has no WAV for them.
         *  - v42: the two Jennys get names that tell them apart (issue #64):
         *    the VITS pack's voice "Jenny (Dioco)" → "Jenny (Dioco, VITS)",
         *    Pocket's "Jenny" → "Jenny (Dioco)". Ids are unchanged, so aliases
         *    and system-TTS clients keep working; an installed pack's row is
         *    this same catalog row, so it is renamed too.
         *  - v43: Pocket's language engines (#68, [PocketLanguages]): German,
         *    French, Spanish, Portuguese, Italian and Dutch, each with English
         *    Pocket's ten voices under its own engine id (60 rows).
         *  - v44: the community Pocket languages (#172): Hindi's two Rasa
         *    voices and Japanese's six presets, under `pocket-tts-hi` and
         *    `pocket-tts-ja` (8 rows).
         *
         * No bump for #209: Kokoro's and Kokoro German's catalogs are gone, and
         * their rows go with the voice retirements on every start
         * ([app.marmalade.tts.data.RetiredKokoro]). None for #235 either:
         * Kitten's, Jenny's and the espeak packs' rows go the same way
         * ([RetiredKitten], [VitsVoiceCatalog.retiredVoices]).
         *
         * The shared Pocket voices (#175, [VoiceLibraryData]) reseed through
         * [VoiceLibraryData.FINGERPRINT] instead, with no bump here: every
         * sync of data-curator's library that changes a voice or the order.
         */
        const val CATALOG_VERSION: Int = 44
    }
}
