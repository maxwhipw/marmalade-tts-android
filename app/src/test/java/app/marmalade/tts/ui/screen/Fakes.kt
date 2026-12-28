package app.marmalade.tts.ui.screen

import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectChain
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.data.BuiltinEffects
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.PrimaryPointers
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.RetiredVoiceOrigin
import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.Effect
import app.marmalade.tts.data.db.EffectDao
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.preprocessing.EngineProfiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Shared hand-rolled fakes for the ViewModel tests in this package.
 *
 * No mockito / mockk in this project — the trade-off is a few more lines
 * of plumbing here in exchange for keeping the test dependency footprint
 * to junit + kotlinx-coroutines-test only.
 */

/**
 * SpeechPlayer that records every call and lets each test inject the
 * Result it wants back. `cancel()` increments a counter instead of doing
 * any real work — both ViewModels use cancel() defensively before /
 * after speak() and we want to observe that.
 *
 * `Call` is a data class (not a Pair) so tests can assert against speed /
 * effect blocks as well as text / voiceId. Destructuring `val (text, voiceId)
 * = …` still works via the generated component1 / component2.
 */
internal data class Call(
    val text: String,
    val voiceId: String,
    val speed: Float,
    val effectBlocks: List<EffectBlock>,
    val phonemizationLanguage: String? = null,
    val sentencePauseMs: Int = 0,
)

internal class RecordingPlayer(
    private val behaviour: () -> Result<Unit> = { Result.success(Unit) },
) : SpeechPlayer {
    val calls = mutableListOf<Call>()

    /** Phrases that came in as a preview ([SpeechPlayer.preview], #204); each also lands in [calls]. */
    val previews = mutableListOf<String>()
    var cancelCount = 0
        private set

    override suspend fun preview(phrase: String, voiceId: String): Result<Unit> {
        previews += phrase
        return speak(phrase, voiceId)
    }

    override suspend fun speak(
        text: String,
        voiceId: String,
        speed: Float,
        effectBlocks: List<EffectBlock>,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): Result<Unit> {
        calls += Call(text, voiceId, speed, effectBlocks, phonemizationLanguage, sentencePauseMs)
        if (holdUntilCancel) CompletableDeferred<Unit>().also { held = it }.await()
        return behaviour()
    }

    override fun cancel() {
        cancelCount += 1
        held?.complete(Unit)
        held = null
    }

    /**
     * When true, [speak] keeps "playing" until [cancel], as the real player
     * does for a sample nobody stops. Without it a plain fake finishes inside
     * the call, so a Playing state is never observable.
     */
    var holdUntilCancel: Boolean = false
    private var held: CompletableDeferred<Unit>? = null

    /** Records preload calls so tests can assert on Speak-screen pre-load behaviour. */
    val preloadCalls = mutableListOf<String>()

    /** What [preload] should report — flip to false to simulate a missing model. */
    var preloadResult: Boolean = true

    /**
     * When non-null, [preload] suspends on this before returning. Under
     * the unconfined test dispatcher a plain fake resolves the whole
     * speak() chain inside the `speak()` call, so a transient state like
     * "Loading" is unobservable without a gate the test controls.
     */
    var preloadGate: CompletableDeferred<Unit>? = null

    override suspend fun preload(voiceId: String): Boolean {
        preloadCalls += voiceId
        preloadGate?.await()
        return preloadResult
    }

    /**
     * What [isWarm] reports. Defaults to warm so existing tests take the
     * straight-to-Speaking path; flip to false to exercise the cold
     * "Loading <engine>…" branch.
     */
    var warm: Boolean = true
    override fun isWarm(voiceId: String): Boolean = warm
}

/**
 * [EffectResolver] that maps the built-in effect ids to their canonical
 * [EffectChain] block lists directly — no Room, no `org.json`. Lets the
 * plain-JVM ViewModel tests verify that an alias's effect reaches the player
 * without standing up Robolectric for the JSON round-trip (decode is a stub
 * on the JVM). Unknown / null ids resolve to the dry chain, same as prod.
 */
internal class FakeEffectResolver(
    private val mapping: Map<String, List<EffectBlock>> = mapOf(
        BuiltinEffects.CAVE_ID to EffectChain.CAVE_BLOCKS,
        BuiltinEffects.TELEPHONE_ID to EffectChain.TELEPHONE_BLOCKS,
    ),
) : EffectResolver {
    override suspend fun blocksFor(effectId: String?): List<EffectBlock> =
        effectId?.let { mapping[it] } ?: emptyList()
}

/**
 * In-memory [SettingsRepository] for tests.
 *
 * The real class is `open` so we can override its two members directly
 * and avoid the DataStore dependency. The base constructor still requires
 * a `DataStore<Preferences>` instance — we satisfy it with a no-op
 * implementation whose data Flow is never collected.
 */
internal class FakeSettings(
    initialId: String,
    initialOnboarded: Boolean = true,
) : SettingsRepository(
    dataStore = NoOpPreferencesDataStore,
) {
    private val state = MutableStateFlow(initialId)
    private val onboardedState = MutableStateFlow(initialOnboarded)
    override val defaultVoiceId: Flow<String> = state
    override suspend fun setDefaultVoiceId(id: String) {
        state.value = id
    }

    override val onboarded: Flow<Boolean> = onboardedState
    override suspend fun setOnboarded(value: Boolean) {
        onboardedState.value = value
    }

    val renamesApplied = MutableStateFlow<Set<String>>(emptySet())
    override val voiceRenamesApplied: Flow<Set<String>> = renamesApplied
    override suspend fun addVoiceRenamesApplied(keys: Set<String>) {
        renamesApplied.value = renamesApplied.value + keys
    }

    val autoUpdate = MutableStateFlow(false)
    override val autoUpdateOnWifi: Flow<Boolean> = autoUpdate
    override suspend fun setAutoUpdateOnWifi(value: Boolean) {
        autoUpdate.value = value
    }

    val voiceMoves = MutableStateFlow<List<RetiredVoiceMove>>(emptyList())
    override val retiredVoiceMoves: Flow<List<RetiredVoiceMove>> = voiceMoves
    override suspend fun addRetiredVoiceMoves(moves: List<RetiredVoiceMove>) {
        if (moves.isNotEmpty()) voiceMoves.value = (voiceMoves.value + moves).distinct()
        pendingMoves.value = (pendingMoves.value + moves.filter { it.intended != null }).distinct()
    }
    private val pendingMoves = MutableStateFlow<List<RetiredVoiceMove>>(emptyList())
    override val pendingRetiredVoicePromotions: Flow<List<RetiredVoiceMove>> = pendingMoves
    override suspend fun finishRetiredVoicePromotions(done: List<RetiredVoiceMove>, applied: List<RetiredVoiceMove>) {
        pendingMoves.value = pendingMoves.value - done.toSet()
        voiceMoves.value = voiceMoves.value.map { if (it in applied) it.copy(to = it.intended!!, intended = null) else it }
    }
    override suspend fun clearRetiredVoiceMoves() {
        voiceMoves.value = emptyList()
    }

    val voiceOrigins = MutableStateFlow<Map<String, RetiredVoiceOrigin>>(emptyMap())
    override val retiredVoiceOrigins: Flow<Map<String, RetiredVoiceOrigin>> = voiceOrigins
    override suspend fun addRetiredVoiceOrigins(origins: List<RetiredVoiceOrigin>) {
        voiceOrigins.value = RetiredVoiceOrigin.merge(voiceOrigins.value, origins)
    }
    override suspend fun forgetRetiredVoiceOrigins(aliasIds: Collection<String>) {
        voiceOrigins.value = voiceOrigins.value - aliasIds.toSet()
    }

    // The primary pointers (#319), in memory. Fresh fixtures have none.
    val pointers = MutableStateFlow(PrimaryPointers())
    override val primaryPointers: Flow<PrimaryPointers> = pointers
    /** Runs before the next edit of the pointers, as a save racing it would. */
    var beforeEdit: (suspend () -> Unit)? = null

    override suspend fun updatePrimaryPointers(change: suspend (PrimaryPointers) -> PrimaryPointers) {
        beforeEdit?.also { beforeEdit = null }?.invoke()
        pointers.value = change(pointers.value)
    }

    /** The one primary an install from before #319 has stored. */
    fun setOldPrimary(id: String) {
        pointers.value = PrimaryPointers(legacyId = id)
    }

    // Backed by NoOpPreferencesDataStore, the real implementations of these
    // two never emit — and any flow that `combine`s one of them then never
    // emits either, which is a hang rather than a failure. Override with
    // real state so consumers like VoicePickerViewModel.voices are testable.
    private val developerEngines = MutableStateFlow(false)
    override val showDeveloperEngines: Flow<Boolean> = developerEngines

    // The real setter writes to the no-op DataStore, so the flow above would
    // never see it — a test that turns developer engines on needs this.
    override suspend fun setShowDeveloperEngines(value: Boolean) {
        developerEngines.value = value
    }

    // "Languages you speak" (#155): the engine lists read it through
    // UserLanguageRepository, and a never-emitting flow would hang them.
    private val languageChoices = MutableStateFlow(app.marmalade.tts.lang.LanguageChoices())
    override val userLanguageChoices: Flow<app.marmalade.tts.lang.LanguageChoices> = languageChoices
    override suspend fun updateUserLanguageChoices(
        change: (app.marmalade.tts.lang.LanguageChoices) -> app.marmalade.tts.lang.LanguageChoices,
    ) {
        languageChoices.update(change)
    }

    private val cloudKeySet = MutableStateFlow(false)
    override val anyCloudApiKeySet: Flow<Boolean> = cloudKeySet

    // CloudProviderStore reads these (blocking) on its first provider load;
    // on the NoOp store they would throw instead of emitting.
    private val cloudKeys = MutableStateFlow<Map<String, String>>(emptyMap())
    override val cloudApiKeys: Flow<Map<String, String>> = cloudKeys
    override suspend fun cloudApiKeysNow(): Map<String, String> = cloudKeys.value
    override fun anyCloudApiKeyStored(): Boolean = cloudKeys.value.isNotEmpty()
    private val cloudKeyUrls = MutableStateFlow<Map<String, String>>(emptyMap())
    override val cloudApiKeyBaseUrls: Flow<Map<String, String>> = cloudKeyUrls
    /** Set to make every key save fail as the real store does when the Keystore is unavailable. */
    var keysUnavailable = false
    /** What a key save throws, as the settings file does on a full disk (#318). */
    var keySaveError: java.io.IOException? = null
    override suspend fun setCloudApiKey(providerId: String, value: String, baseUrl: String) {
        keySaveError?.let { throw it }
        if (keysUnavailable) throw app.marmalade.tts.data.cloud.KeysUnavailable(java.security.KeyStoreException("BACKEND_BUSY"))
        if (value.isBlank()) {
            cloudKeys.value -= providerId
            cloudKeyUrls.value -= providerId
        } else {
            cloudKeys.value += providerId to value.trim()
            cloudKeyUrls.value += providerId to baseUrl
        }
    }
    override suspend fun recordCloudApiKeyBaseUrls(urls: Map<String, String>) {
        cloudKeyUrls.value = urls + cloudKeyUrls.value
    }

    // Same reason: CloudApiViewModel gates its whole screen on this, so a
    // never-emitting flow would leave the gate stuck on its null state.
    private val disclaimerAccepted = MutableStateFlow(false)
    override val cloudDisclaimerAccepted: Flow<Boolean> = disclaimerAccepted
    override suspend fun acceptCloudDisclaimer() {
        disclaimerAccepted.value = true
    }

    // "What's new" seen version (#41). Null = never stored, as on every
    // install from before 1.2 and on a fresh one; AppRootViewModel reads it
    // once at creation.
    private val whatsNewSeenState = MutableStateFlow<Int?>(null)
    override val whatsNewSeenVersion: Flow<Int?> = whatsNewSeenState
    override suspend fun setWhatsNewSeenVersion(version: Int) {
        whatsNewSeenState.value = version
    }

    // Reader display settings. Same trap as above — ReaderViewModel combines
    // all three, so leaving them on the NoOp store would freeze its `display`
    // flow at the constructor default. Null = "user hasn't chosen", which is
    // the real fresh-install state.
    private val readerBackgroundState = MutableStateFlow<String?>(null)
    override val readerBackground: Flow<String?> = readerBackgroundState
    override suspend fun setReaderBackground(value: String) {
        readerBackgroundState.value = value
    }

    private val readerFontState = MutableStateFlow<String?>(null)
    override val readerFont: Flow<String?> = readerFontState
    override suspend fun setReaderFont(value: String) {
        readerFontState.value = value
    }

    private val readerFontSizeState = MutableStateFlow<Int?>(null)
    override val readerFontSizeSp: Flow<Int?> = readerFontSizeState
    override suspend fun setReaderFontSizeSp(value: Int) {
        readerFontSizeState.value = value
    }

    // Per-engine preprocessing-rule sets. Defaults to "nothing stored"
    // — `enabledRules(engine)` falls back to EngineProfiles.defaultsFor.
    // Tests that want to start from a stored set can call
    // setEnabledRules() in @Before.
    private val rulesByEngine =
        MutableStateFlow<Map<String, Set<String>>>(emptyMap())

    override fun enabledRules(engineName: String): Flow<Set<String>> =
        rulesByEngine.map { stored ->
            stored[engineName] ?: EngineProfiles.defaultsFor(engineName)
        }

    override suspend fun setEnabledRules(engineName: String, rules: Set<String>) {
        rulesByEngine.value = rulesByEngine.value + (engineName to rules)
    }

    // Per-engine rolling RTF. AliasViewModel + ReaderViewModel combine this
    // into their speed-warning flow, so the NoOp store's never-emitting flow
    // would freeze the warning; back it with real state. Seed via
    // setEngineRtfForTest / the real recordEngineRtf (EMA) both work.
    private val engineRtfState = MutableStateFlow<Map<String, Double>>(emptyMap())
    override val engineRtf: Flow<Map<String, Double>> = engineRtfState
    override suspend fun recordEngineRtf(engineName: String, sampleRtf: Double, language: String?) {
        val previous = engineRtfState.value[engineName]
        engineRtfState.value = engineRtfState.value +
            (engineName to app.marmalade.tts.perf.RollingRtf.update(previous, sampleRtf))
    }

    override suspend fun clearEngineRtf(engineName: String) {
        engineRtfState.value = engineRtfState.value - engineName
    }

    /** Directly seed a measured RTF without going through the EMA. */
    fun setEngineRtfForTest(engineName: String, rtf: Double) {
        engineRtfState.value = engineRtfState.value + (engineName to rtf)
    }
}

/** Canned [DeviceProbeSource] — the real one needs an ORT session + sysfs. */
internal class FakeDeviceProbe(
    private val result: app.marmalade.tts.perf.DeviceProbe =
        app.marmalade.tts.perf.DeviceProbe(measuredKittenRtf = null, computeScore = null),
) : app.marmalade.tts.perf.DeviceProbeSource {
    override suspend fun probe(): app.marmalade.tts.perf.DeviceProbe = result
}

/**
 * Minimal in-memory [VoiceMetaDao].
 *
 * Read-only — both ViewModels only consume the Flow / suspend lookup
 * surfaces. Write methods throw so a test that touches them fails loudly
 * instead of silently no-op'ing.
 */
internal class FakeDao(private val voices: List<VoiceMeta>) : VoiceMetaDao {
    override fun getAll() = flowOf(voices)
    override fun getByEngine(engine: String) =
        flowOf(voices.filter { it.engine == engine })
    override suspend fun findById(id: String): VoiceMeta? =
        voices.firstOrNull { it.id == id }
    override suspend fun count(): Int = voices.size
    override suspend fun upsert(voice: VoiceMeta) {
        throw UnsupportedOperationException("read-only fake")
    }
    override suspend fun upsertAll(voices: List<VoiceMeta>) {
        throw UnsupportedOperationException("read-only fake")
    }
    override suspend fun deleteByEngine(engine: String) {
        throw UnsupportedOperationException("read-only fake")
    }
    override suspend fun deleteById(id: String) {
        throw UnsupportedOperationException("read-only fake")
    }
}

/**
 * In-memory [VoiceAliasDao] used by both [SpeakViewModel] and
 * [AliasViewModel] tests.
 *
 * Originally read-only (SpeakViewModel only consumes `getAll()` /
 * `findByName`). Extended for [AliasViewModelTest] to support writes —
 * the alias editor exercises upsert + delete, and tests assert on the
 * recorded calls. The state Flow also reflects writes so subsequent
 * `aliases.value` reads inside the ViewModel see the updated list.
 *
 * The recorded-call lists ([upsertedAliases], [deletedNames]) are
 * append-only; tests inspect them after the ViewModel coroutine has
 * settled (UnconfinedTestDispatcher + viewModelScope.launch resolves
 * synchronously under `runTest`).
 */
internal class FakeAliasDao(
    private val initial: List<VoiceAlias> = emptyList(),
) : VoiceAliasDao {
    private val state = MutableStateFlow(initial)
    val upsertedAliases = mutableListOf<VoiceAlias>()
    val deletedIds = mutableListOf<String>()

    override fun getAll() = state

    /** Collectors of [getAll] right now. */
    val subscribers: Int get() = state.subscriptionCount.value
    override suspend fun findById(id: String): VoiceAlias? =
        state.value.firstOrNull { it.id == id }
    override suspend fun findByName(name: String): VoiceAlias? =
        state.value.firstOrNull { it.name == name }

    override suspend fun upsert(alias: VoiceAlias) {
        upsertedAliases += alias
        // Keyed on the id, as the real one — so a rename
        // updates a row here exactly as it does in Room, rather than
        // leaving the old name behind and hiding the bug this fixes.
        // In place: Room lists by createdAt, which an update keeps.
        val rows = state.value
        val at = rows.indexOfFirst { it.id == alias.id }
        state.value = if (at < 0) rows + alias else rows.toMutableList().also { it[at] = alias }
    }

    // Only the real upsert, which this replaces, calls these.
    override suspend fun insert(alias: VoiceAlias) = upsert(alias)
    override suspend fun update(alias: VoiceAlias): Int = 0

    override suspend fun delete(id: String) {
        deletedIds += id
        state.value = state.value.filterNot { it.id == id }
    }

    override suspend fun repointEngine(fromEngine: String, toEngine: String) {
        state.value = state.value.map { alias ->
            if (alias.engine != fromEngine) alias
            else alias.copy(
                engine = toEngine,
                voiceId = toEngine + alias.voiceId.removePrefix(fromEngine),
            )
        }
    }

    override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) {
        state.value = state.value.map { alias ->
            if (alias.voiceId == fromVoiceId) alias.copy(voiceId = toVoiceId, engine = toEngine) else alias
        }
    }
}

/**
 * In-memory [EffectDao]. Seeded with a couple of built-ins (dummy `blocksJson`
 * — the alias editor's picker only needs id + name, and a real chain would pull
 * in `org.json`, a JVM stub). `BuiltinEffects.*_ID` are `const` so referencing
 * them here doesn't trigger that object's lazy seed-row encode.
 */
internal class FakeEffectDao(
    initial: List<Effect> = listOf(
        Effect(BuiltinEffects.CAVE_ID, "Cave", isBuiltin = true, blocksJson = "[]", createdAt = 0L),
        Effect(BuiltinEffects.TELEPHONE_ID, "Telephone", isBuiltin = true, blocksJson = "[]", createdAt = 0L),
    ),
) : EffectDao {
    private val state = MutableStateFlow(initial)
    override fun getAll() = state
    override suspend fun findById(id: String): Effect? = state.value.firstOrNull { it.id == id }
    override suspend fun upsert(effect: Effect) {
        state.value = state.value.filterNot { it.id == effect.id } + effect
    }
    override suspend fun upsertAll(effects: List<Effect>) {
        val ids = effects.map { it.id }.toSet()
        state.value = state.value.filterNot { it.id in ids } + effects
    }
    override suspend fun deleteCustom(id: String) {
        state.value = state.value.filterNot { it.id == id && !it.isBuiltin }
    }
    override suspend fun pruneBuiltinsNotIn(keepIds: Collection<String>) {
        state.value = state.value.filterNot { it.isBuiltin && it.id !in keepIds }
    }
}

/**
 * In-memory [AppAliasMappingDao]. Same shape as [FakeAliasDao]: a
 * MutableStateFlow standing in for Room's Flow, plus append-only call
 * records so a test can assert what the ViewModel actually wrote.
 */
internal class FakeAppAliasMappingDao(
    initial: List<AppAliasMapping> = emptyList(),
    /** The alias table [deleteOrphans] checks against, like Room's subquery. */
    private val aliases: FakeAliasDao? = null,
) : AppAliasMappingDao {
    private val state = MutableStateFlow(initial)
    val upserted = mutableListOf<AppAliasMapping>()
    val deleted = mutableListOf<String>()
    val released = mutableListOf<String>()
    var orphanSweeps = 0

    override fun getAll() = state

    override suspend fun upsert(mapping: AppAliasMapping) {
        upserted += mapping
        // REPLACE semantics: packageName is the PK, so an app that moves to
        // another alias replaces its old row rather than adding a second.
        state.value = state.value.filterNot { it.packageName == mapping.packageName } + mapping
    }

    override suspend fun delete(packageName: String) {
        deleted += packageName
        state.value = state.value.filterNot { it.packageName == packageName }
    }

    override suspend fun releaseAppsRoutedTo(aliasId: String) {
        released += aliasId
        state.value = state.value.filterNot { it.aliasId == aliasId }
    }

    override suspend fun deleteOrphans() {
        orphanSweeps++
        val live = aliases?.getAll()?.value?.mapTo(HashSet()) { it.id } ?: return
        state.value = state.value.filter { it.aliasId in live }
    }
}

/** Roster stub — returns whatever the test seeds, with no PackageManager. */
internal class FakeInstalledAppsProvider(
    private val apps: List<InstalledApp> = emptyList(),
) : InstalledAppsProvider {
    override suspend fun load(): List<InstalledApp> = apps
}

/** Pro entitlement pinned to a fixed answer (F-Droid behaves as `true`). */
/**
 * A `DataStore<Preferences>` that does nothing. [FakeSettings] passes
 * this to its parent constructor purely to satisfy nullability — the
 * parent's `defaultVoiceId` field is shadowed by the override so the
 * upstream `data.map { … }` flow is never collected.
 */
internal val NoOpPreferencesDataStore =
    object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
        override val data: Flow<androidx.datastore.preferences.core.Preferences> = emptyFlow()

        override suspend fun updateData(
            transform: suspend (
                androidx.datastore.preferences.core.Preferences,
            ) -> androidx.datastore.preferences.core.Preferences,
        ): androidx.datastore.preferences.core.Preferences =
            throw UnsupportedOperationException("test stub")
    }

/** A [PrimaryAliasRepository] over fakes, on an English phone unless [home] says otherwise; every voice works unless [works] says no. */
internal fun fakePrimaryAliases(
    settings: SettingsRepository,
    aliasDao: VoiceAliasDao,
    mappingDao: AppAliasMappingDao = FakeAppAliasMappingDao(),
    voiceDao: VoiceMetaDao = FakeDao(emptyList()),
    signal: EngineFilesSignal = EngineFilesSignal(),
    works: (String) -> Boolean = { true },
    spokenByUser: Set<String> = emptySet(),
    home: () -> String = { "en" },
    live: (String) -> String = { it },
    oneLanguageMarker: java.io.File? = null,
    siwisOrigin: (String) -> String? = { null },
) = PrimaryAliasRepository(
    settings, aliasDao, mappingDao, voiceDao, signal, works, live = live, siwisOrigin = siwisOrigin, home = home, spokenByUser = { spokenByUser },
    oneLanguageMarker = oneLanguageMarker,
)

/**
 * An [app.marmalade.tts.data.EngineAliasRepository] over fakes (#357): grace
 * period decided with nothing kept unless [graceKept] says otherwise.
 */
internal fun fakeEngineAliases(
    aliasDao: VoiceAliasDao,
    voiceDao: VoiceMetaDao = FakeDao(emptyList()),
    works: (String) -> Boolean = { true },
    live: (String) -> String = { it },
    graceKept: () -> Set<String>? = { emptySet() },
    languages: List<java.util.Locale> = listOf(java.util.Locale.US),
    showDeveloper: Boolean = false,
    routed: Set<String> = emptySet(),
    siwisLanguages: List<String> = listOf("fr"),
    now: () -> Long = { 1L },
    flavor: String = app.marmalade.tts.BuildConfig.FLAVOR,
) = app.marmalade.tts.data.EngineAliasRepository(
    aliasDao, voiceDao, works, live, graceKept, { languages },
    showDeveloper = { showDeveloper }, routed = { it in routed },
    siwisLanguages = { siwisLanguages }, now = now, flavor = flavor,
)
