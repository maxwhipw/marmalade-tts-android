package app.marmalade.tts.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import app.marmalade.tts.audio.DefaultEffectResolver
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.audio.Synthesizer
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.EffectDao
import app.marmalade.tts.data.db.MIGRATIONS
import app.marmalade.tts.data.db.MarmaladeDb
import app.marmalade.tts.data.db.OversizedCloudVoices
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.data.cloud.CloudJsonHttp
import app.marmalade.tts.data.RetiredSettingsMigration
import app.marmalade.tts.data.SettingsCorruptionHandler
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.canSpeakOnDisk
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasRepository
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.data.endSiwisStandIns
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.promoteRetiredVoiceFallbacks
import app.marmalade.tts.data.VoiceLatencySource
import app.marmalade.tts.data.VoiceLatencyTracker
import app.marmalade.tts.data.cloud.CloudProviderDirectory
import app.marmalade.tts.data.cloud.CloudProviderStore
import app.marmalade.tts.data.cloud.UrlCloudJsonHttp
import app.marmalade.tts.engine.api.CloudSpeechHttp
import app.marmalade.tts.engine.api.CompressedAudioDecoder
import app.marmalade.tts.engine.api.MediaCodecAudioDecoder
import app.marmalade.tts.engine.api.UrlCloudSpeechHttp
import app.marmalade.tts.install.EngineFilesChanged
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.service.FirstVoiceNotification
import app.marmalade.tts.service.AliasNotices
import app.marmalade.tts.service.SpeechNotices
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.install.HttpFetcher
import app.marmalade.tts.install.NativeEngineHandle
import app.marmalade.tts.install.UrlHttpFetcher
import app.marmalade.tts.perf.DeviceCapability
import app.marmalade.tts.reader.LanguageAwareReaderVoicePicker
import app.marmalade.tts.reader.ReaderVoicePicker
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.preprocessing.Preprocessor
import app.marmalade.tts.preprocessing.PreprocessingRules
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

// DataStore singleton — one instance per process via extension property
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "marmalade_settings",
    corruptionHandler = SettingsCorruptionHandler,
    produceMigrations = { listOf(RetiredSettingsMigration) },
)

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context,
    ): MarmaladeDb {
        // Seeding has moved out of the Room callback and into
        // `MarmaladeTtsApplication.onCreate` so the seed coroutine is
        // attached to an application-scoped CoroutineScope rather than a
        // process-lived one captured by an anonymous Room callback. See
        // Major #4 in the v0.1 whole-project review.
        return Room.databaseBuilder(
            context,
            MarmaladeDb::class.java,
            MarmaladeDb.NAME,
        )
            // v1→v2 is destructive (v1 was a placeholder with no user data).
            // v2→v3 prefers MIGRATION_2_3 so user-toggled isInstalled flags
            // on voice_meta survive the alias-table add; v3→v4 prefers
            // MIGRATION_3_4 (additive CREATE TABLE only — no other tables
            // touched). Fallback stays as a belt-and-braces option for any
            // future hash drift.
            .addMigrations(*MIGRATIONS)
            // v10 re-keyed voice_alias from its display name to a UUID and
            // repointed every reference at it. A migration for that is four
            // statements of correlated-subquery SQL whose failure mode is
            // silently mis-linked routing — and Max, the only user pre-1.0,
            // would rather reinstall than carry that risk in the codebase.
            // So there is deliberately no 9→10 migration: any pre-10
            // database has no complete path and this fallback resets it.
            // (Room forbids pairing fallbackToDestructiveMigrationFrom(9)
            // with a migration that ENDS at 9 — crashed at first launch —
            // and the scoped variant bought nothing: without 9→10, older
            // versions have no complete path either way.) A later version
            // without its migration would be wiped the same way, so
            // MigrationChainTest fails the build when one is missing (R4 Fa L6).
            .fallbackToDestructiveMigration()
            .addCallback(OversizedCloudVoices)
            .build()
    }

    @Provides
    @Singleton
    fun provideVoiceMetaDao(db: MarmaladeDb): VoiceMetaDao = db.voiceMetaDao()

    @Provides
    @Singleton
    fun provideEffectDao(db: MarmaladeDb): EffectDao = db.effectDao()

    @Provides
    @Singleton
    fun provideVoiceAliasDao(db: MarmaladeDb): VoiceAliasDao = db.voiceAliasDao()

    @Provides
    @Singleton
    fun provideAppAliasMappingDao(db: MarmaladeDb): AppAliasMappingDao =
        db.appAliasMappingDao()

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> {
        return context.dataStore
    }

    // -- v0.1 UI plumbing -----------------------------------------------------
    //
    // SettingsRepository is `@Singleton` + `@Inject constructor` so Hilt finds
    // it without an explicit @Provides. The SpeechPlayer binding below is the
    // only thing we *have* to declare — Kotlin's `: SpeechPlayer` interface
    // implementation on Synthesizer isn't enough for Hilt to auto-route
    // SpeechPlayer requests to the concrete class. Unscoped: each ViewModel
    // gets its own client, so its Stop reaches its own request (#421).

    @Provides
    fun provideSpeechPlayer(impl: Synthesizer): SpeechPlayer = impl

    /** Whether the network may carry an automatic update (#270); an interface so AutoUpdates' tests can fake it. */
    @Provides
    @Singleton
    fun provideNetworkMeter(
        impl: app.marmalade.tts.install.AndroidNetworkMeter,
    ): app.marmalade.tts.install.NetworkMeter = impl

    /** Whether the user can see the app (#313 M7b); an interface so AutoUpdates' tests can fake it. */
    @Provides
    @Singleton
    fun provideAppVisibility(
        impl: app.marmalade.tts.install.ActivityVisibility,
    ): app.marmalade.tts.install.AppVisibility = impl

    /**
     * Which voice reads an article — the primary alias unless its voice
     * doesn't speak the article's language. An interface so ReaderViewModel's
     * tests can fake the choice.
     */
    @Provides
    @Singleton
    fun provideReaderVoicePicker(
        impl: LanguageAwareReaderVoicePicker,
    ): ReaderVoicePicker = impl

    /**
     * The launchable-app roster behind the alias screen's routing sheet.
     * An interface so [app.marmalade.tts.ui.screen.AppRoutingViewModel] can be
     * unit-tested without a PackageManager.
     */
    @Provides
    @Singleton
    fun provideInstalledAppsProvider(
        impl: app.marmalade.tts.ui.screen.PackageManagerAppsProvider,
    ): app.marmalade.tts.ui.screen.InstalledAppsProvider = impl

    /**
     * Resolves an alias's `effectId` to the playable [EffectBlock] chain.
     * Wraps [EffectDao] + JSON decode behind the [EffectResolver] seam so the
     * synth-path callers don't depend on Room/org.json directly.
     */
    @Provides
    @Singleton
    fun provideEffectResolver(
        effectDao: EffectDao,
    ): EffectResolver = DefaultEffectResolver(effectDao)

    /**
     * Engine install root — wraps the app's private `filesDir` so the
     * installer doesn't pull in a full Context dependency (lets unit
     * tests stand the installer up against a TemporaryFolder).
     */
    @Provides
    @Singleton
    fun provideEngineFilesDir(@ApplicationContext ctx: Context): EngineFilesDir =
        EngineFilesDir { ctx.filesDir }

    /** Whether an alias's voice can't speak on this install (#294, [emptyVoiceOf]). */
    @Provides
    fun provideEmptyVoiceCheck(files: EngineFilesDir): EmptyVoiceCheck =
        EmptyVoiceCheck { emptyVoiceOf(it, files.get()) }

    /** A fresh alias for each downloaded engine left with none, and which alias is an engine's last (#357). */
    @Provides
    fun provideEngineAliasUpkeep(engineAliases: EngineAliasRepository): EngineAliasUpkeep = engineAliases.upkeep

    /** Takes an alias's notices down when the user fixes it in the app (#302 review F10). */
    @Provides
    fun provideAliasNotices(@ApplicationContext ctx: Context): AliasNotices = SpeechNotices.aliasNotices(ctx)

    /** See [engineFilesChanged]. */
    @Provides
    @Singleton
    fun provideEngineFilesChanged(
        @ApplicationContext ctx: Context,
        settings: SettingsRepository,
        aliases: VoiceAliasDao,
        files: EngineFilesDir,
        signal: EngineFilesSignal,
        primaryAliases: PrimaryAliasRepository,
        engineAliases: EngineAliasRepository,
    ): EngineFilesChanged = engineFilesChanged(settings, aliases, files, signal, primaryAliases::settle, { engineAliases.ensure() }, { engineAliases.exclusive(it) }) {
        FirstVoiceNotification.cancelForInstalled(ctx, it)
        // So does an offer of this engine in "couldn't read some text" (#295).
        SpeechNotices.cancelOfferOf(ctx, it)
        // "<alias> has no voice" goes once the voice it was posted for speaks (#302B).
        SpeechNotices.cancelIfSpeaks(ctx)
    }

    /**
     * Routes the installer's `NativeEngineHandle` to the live engine
     * singletons so installs, updates and uninstalls can release JNI handles
     * before replacing or deleting model files. Only the engine being touched
     * is released, and for a voice pack only that pack (#119): releasing all
     * of them aborted whatever unrelated engine
     * was mid-read (and could pull a Pocket session out from under a running
     * synthesis). See [NativeEngineHandle.routing] for the unknown-name
     * fallback. Unit tests substitute a no-op.
     */
    @Provides
    @Singleton
    fun provideNativeEngineHandle(engines: EngineRegistry): NativeEngineHandle =
        NativeEngineHandle.routing(
            engines.onDevice.associate { it.engineName to it::release },
            engines.onDevice.associate { it.engineName to it::releasePack },
        )

    /**
     * Device capability probe seam. Concrete impl needs an ORT session +
     * sysfs; ViewModel unit tests hand in a canned [DeviceProbe] instead.
     */
    @Provides
    @Singleton
    fun provideDeviceProbeSource(impl: DeviceCapability): DeviceProbeSource = impl

    /**
     * Synthesis POST seam for the Cloud API engine. Tests substitute a
     * fake that serves a canned WAV stream.
     */
    @Provides
    @Singleton
    fun provideCloudSpeechHttp(): CloudSpeechHttp = UrlCloudSpeechHttp()

    /**
     * Compressed→PCM decode seam for the cloud engine's MP3 and the voice
     * samples' Opus (#204). Real impl is MediaCodec;
     * unit tests inject a fake because MediaCodec has no plain-JVM
     * implementation (and Robolectric's shadow doesn't actually decode).
     */
    @Provides
    @Singleton
    fun provideCompressedAudioDecoder(
        @ApplicationContext context: Context,
    ): CompressedAudioDecoder = MediaCodecAudioDecoder(context.cacheDir)

    /**
     * GET seam for [app.marmalade.tts.data.cloud.CloudProviderStore]
     * (provider-list refresh + voice discovery). Tests serve canned JSON.
     */
    @Provides
    @Singleton
    fun provideCloudJsonHttp(): CloudJsonHttp = UrlCloudJsonHttp()

    /** The engine's narrow view of the provider store (base-URL lookup). */
    @Provides
    @Singleton
    fun provideCloudProviderDirectory(store: CloudProviderStore): CloudProviderDirectory = store

    /** The UI's read-only view of measured + seeded voice latency. */
    @Provides
    @Singleton
    fun provideVoiceLatencySource(tracker: VoiceLatencyTracker): VoiceLatencySource = tracker

    /**
     * HTTP fetcher used by [EngineInstaller]. Production uses
     * `java.net.HttpURLConnection`; tests inject a fake fetcher that
     * serves bytes from a synchronous in-memory map.
     */
    @Provides
    @Singleton
    fun provideHttpFetcher(): HttpFetcher = UrlHttpFetcher

    /**
     * Single shared [Preprocessor], which runs the static
     * [PreprocessingRules.ALL] catalog. Stateless.
     */
    @Provides
    @Singleton
    fun providePreprocessor(): Preprocessor = Preprocessor()

    /**
     * Shared language detector, parsed once from `assets/langdetect.tab`.
     * [LangDetector.load] caches internally too, so the three synthesis
     * routes share one table however they get hold of it.
     */
    @Provides
    @Singleton
    fun provideLangDetector(@ApplicationContext context: Context): LangDetector =
        LangDetector.load(context)
}

/**
 * What an install does after it puts new files under an engine. New files can
 * run at a different speed, so it drops the engine's measured RTF and the
 * speed-up warning re-learns it (#40). And a voice that start-up could only
 * move to a fallback may now have its intended voice, so it moves there at
 * once rather than at the next start (#171: a download in setup, the
 * upgrade flow's included, or on the Engines screen), as does a screen-reader
 * grace user's alias on Siwis whose own language's Pocket this is (#359,
 * [endSiwisStandIns]). And a Pocket engine takes the
 * update's install-Pocket notification down ([installed], #267). And
 * an engine with no alias gets one ([ensureAliases], #357), [signal] tells
 * the screens showing what can speak to re-read it, and a language whose
 * alias speaks now gets its primary ([settlePrimaries], #319). The Siwis
 * stand-ins end inside [aliasLock] ([EngineAliasRepository.exclusive], #365 L1).
 */
internal fun engineFilesChanged(
    settings: SettingsRepository,
    aliases: VoiceAliasDao,
    files: EngineFilesDir,
    signal: EngineFilesSignal = EngineFilesSignal(),
    settlePrimaries: suspend () -> Unit = {},
    ensureAliases: suspend () -> Unit = {},
    aliasLock: suspend (suspend () -> Unit) -> Unit = { it() },
    installed: (engine: String) -> Unit = {},
): EngineFilesChanged = EngineFilesChanged { engine ->
    settings.clearEngineRtf(engine)
    promoteRetiredVoiceFallbacks({ canSpeakOnDisk(files.get(), it) }, aliases, settings)
    // A grace user's alias on Siwis whose own language's Pocket this was speaks it now (#359).
    aliasLock { endSiwisStandIns(files.get(), aliases, settings) }
    // After those moves, so an engine is judged by what speaks now (#357).
    ensureAliases()
    signal.changed()
    settlePrimaries()
    installed(engine)
}
