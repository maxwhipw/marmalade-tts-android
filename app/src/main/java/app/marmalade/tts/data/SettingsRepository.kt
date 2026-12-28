package app.marmalade.tts.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.data.cloud.CloudApiKeys
import app.marmalade.tts.data.cloud.EncryptedCloudApiKeys
import app.marmalade.tts.data.cloud.InMemoryCloudApiKeys
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.lang.LanguageChoices
import app.marmalade.tts.net.BearerAuth
import app.marmalade.tts.perf.KittenRtfMeasurement
import app.marmalade.tts.perf.RollingRtf
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.service.KeepaliveMode
import app.marmalade.tts.ui.theme.ThemePreset
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   UI / ViewModel
//     │
//     ├── reads:  SettingsRepository.<flag>  ──► Flow<T>
//     │             │                              │
//     │             ▼                              │
//     │           DataStore<Preferences>.data ─ map { it[KEY] ?: FALLBACK }
//     │
//     └── writes: SettingsRepository.set<Flag>(value)
//                   │
//                   ▼
//                 DataStore.edit { it[KEY] = value }
//
//   Per-engine preprocessing rule sets:
//     enabledRules(engine)        ──► Flow<Set<String>>
//        falls back to EngineProfiles.defaultsFor(engine) when unset.
//     setEnabledRules(engine, …)  ──► CSV-joined string stored under
//                                       "preprocessing_rules_<engine>"
// -----------------------------------------------------------------------------

/**
 * Persists user settings backed by the `marmalade_settings` DataStore.
 *
 * Keeping these in DataStore (instead of Room) matches the SPEC's split:
 * Room for content (voices, aliases, history), DataStore for preferences.
 *
 * The fallback voice is [PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID]
 * (English Pocket's Alba; Mary until #269). We don't seed DataStore on first launch; the Flow's map applies
 * the fallback transparently until the user picks something explicit.
 */
@Singleton
open class SettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    /** This build's versionCode; stamps the measured RTFs ([engineRtf]). */
    private val appVersionCode: Int,
    /** The cloud API keys' own encrypted file (#128); in memory when a test builds this by hand. */
    private val apiKeys: CloudApiKeys = InMemoryCloudApiKeys(),
) {
    @Inject constructor(dataStore: DataStore<Preferences>, apiKeys: EncryptedCloudApiKeys) :
        this(dataStore, BuildConfig.VERSION_CODE, apiKeys)

    internal constructor(dataStore: DataStore<Preferences>) : this(dataStore, BuildConfig.VERSION_CODE)

    /**
     * Emits the persisted default voice ID, falling back to
     * [PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID] when nothing is stored.
     *
     * Cold Flow — every collector triggers a fresh read; downstream
     * `stateIn(...)` in ViewModels caches the latest value.
     *
     * `open` so JVM unit tests can subclass with an in-memory backing
     * store instead of standing up a real DataStore. (Hilt is fine with
     * the open modifier — final isn't required for `@Inject` providers.)
     */
    open val defaultVoiceId: Flow<String> = dataStore.data.map { prefs ->
        // Default to English Pocket's Alba (#269; Mary before, Kitten's Bella until #235). The
        // APK carries no engine (#112), so it may not be installed: readers
        // must treat a missing engine as "no voice yet", not as an error to
        // crash on.
        prefs[KEY_DEFAULT_VOICE_ID] ?: PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID
    }

    /**
     * The stored default voice ID, null when the user never picked one.
     * 1.3.x stored nothing until then and meant Kitten's Bella; the
     * screen-reader grace period's decision needs to tell that apart from
     * a stored choice ([ScreenReaderGrace.defaultVoiceAtUpdate]).
     */
    open val storedDefaultVoiceId: Flow<String?> = dataStore.data.map { prefs -> prefs[KEY_DEFAULT_VOICE_ID] }

    /**
     * Persists [id] as the new default voice. Suspending because DataStore's
     * edit is async; callers should run from a coroutine scope.
     */
    open suspend fun setDefaultVoiceId(id: String) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_VOICE_ID] = id
        }
    }

    /**
     * True once the user has completed (or dismissed) the onboarding flow.
     *
     * Defaults to `false` for fresh installs — `AppRoot` reads this to
     * decide whether to route to the onboarding wizard or straight to the
     * Speak screen. Flipped to `true` exactly once, on the last step of
     * onboarding (even if the user chose to install zero engines — they
     * can install later from the Engines tab).
     */
    open val onboarded: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_ONBOARDED] ?: false
    }

    /**
     * Marks onboarding as complete. Should be called from the final
     * onboarding step's "Continue" button handler. Idempotent — calling
     * it on an already-onboarded user is a successful no-op.
     */
    open suspend fun setOnboarded(value: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_ONBOARDED] = value
        }
    }

    /**
     * The stored primary aliases, one per language (#319), and the single one
     * older versions kept. Read it through [PrimaryAliasRepository], which
     * also knows what works on this phone.
     *
     * A preference rather than a column on `VoiceAlias`, so the alias table
     * has no flag to keep consistent. Each value is a `VoiceAlias.id`; a
     * deleted alias's id is no pointer.
     */
    open val primaryPointers: Flow<PrimaryPointers> = dataStore.data.map(::pointersIn)

    /** Change the stored primaries in one edit; writing them removes the single one of older versions. */
    open suspend fun updatePrimaryPointers(change: suspend (PrimaryPointers) -> PrimaryPointers) {
        dataStore.edit { prefs ->
            val changed = change(pointersIn(prefs))
            prefs[KEY_PRIMARY_ALIAS_IDS] =
                changed.byLanguage.orEmpty().mapTo(HashSet()) { (language, id) -> "$language=$id" } +
                listOfNotNull(ONE_LANGUAGE.takeIf { changed.oneLanguage })
            prefs.remove(KEY_PRIMARY_ALIAS_ID)
        }
    }

    /**
     * The alias names system TTS gave each app as its default (#343), as
     * `<app uid>:<alias name>` (#351 L2; early 2.0.0 test builds kept
     * `<app uid>:<alias id>`, which match no request): a request of that app
     * naming one is Android's echo of it, never the app's pick. Kept on disk, because a client keeps
     * the name it was given across the service process's death. Only grows,
     * by one entry at a time.
     */
    open val namedDefaults: Flow<Set<String>> = dataStore.data.map { it[KEY_NAMED_DEFAULTS].orEmpty() }

    /** Add [entry] to [namedDefaults]; drops what 2.0.0 test builds kept before it (#325's cloud voice ids). */
    open suspend fun addNamedDefault(entry: String) {
        dataStore.edit {
            it[KEY_NAMED_DEFAULTS] = it[KEY_NAMED_DEFAULTS].orEmpty() + entry
            it.remove(KEY_CLOUD_DEFAULT_VOICES)
        }
    }

    /**
     * The language each app last asked for when it was given a
     * [namedDefaults] name, as `<language tag> <app uid>:<alias name>` (#370):
     * Android stamps the named alias's own locale on the app's requests,
     * which then count as asking for this one. One entry per name and app,
     * replaced when the app asks for another language; kept on disk like
     * [namedDefaults].
     */
    open val namedDefaultAsks: Flow<Set<String>> = dataStore.data.map { it[KEY_NAMED_DEFAULT_ASKS].orEmpty() }

    /** Record that the app of [entry] (`<uid>:<name>`, as in [namedDefaults]) was given it for [tag]. */
    open suspend fun setNamedDefaultAsk(entry: String, tag: String) {
        dataStore.edit { prefs ->
            prefs[KEY_NAMED_DEFAULT_ASKS] = prefs[KEY_NAMED_DEFAULT_ASKS].orEmpty().filterNot { it.substringAfter(' ') == entry }.toSet() + "$tag $entry"
        }
    }

    /**
     * The [namedDefaults] an app has since picked itself (#465), as the same
     * `<app uid>:<alias name>`: kept on disk like them, since the client keeps
     * its pick across the service process's death.
     */
    open val pickedDefaults: Flow<Set<String>> = dataStore.data.map { it[KEY_PICKED_DEFAULTS].orEmpty() }

    /** Add [entry] to [pickedDefaults], or take it out. */
    open suspend fun setPickedDefault(entry: String, picked: Boolean) {
        dataStore.edit { it[KEY_PICKED_DEFAULTS] = it[KEY_PICKED_DEFAULTS].orEmpty().let { kept -> if (picked) kept + entry else kept - entry } }
    }

    /**
     * The languages whose download hint the user turned off with "Don't
     * remind me for <language>" (#334, Max 2026-12-05), as ISO-639-1 codes.
     * Only grows, a language at a time.
     */
    open val downloadHintMuted: Flow<Set<String>> = dataStore.data.map { it[KEY_DOWNLOAD_HINT_MUTED].orEmpty() }

    /** Add [language] to [downloadHintMuted]. */
    open suspend fun muteDownloadHint(language: String) {
        dataStore.edit { it[KEY_DOWNLOAD_HINT_MUTED] = it[KEY_DOWNLOAD_HINT_MUTED].orEmpty() + language }
    }

    private fun pointersIn(prefs: Preferences): PrimaryPointers {
        val stored = prefs[KEY_PRIMARY_ALIAS_IDS]
        // An early 2.0.0 build's "<language>=!" (a cloud primary turned off) is
        // no pointer: that alias isn't the language's primary.
        val pointers = stored?.filter { it != ONE_LANGUAGE }?.map { it.substringBefore('=') to it.substringAfter('=') }
        return PrimaryPointers(
            byLanguage = pointers?.filter { (_, id) -> id != OLD_TURNED_OFF }?.toMap(),
            legacyId = prefs[KEY_PRIMARY_ALIAS_ID],
            oneLanguage = stored?.contains(ONE_LANGUAGE) == true,
        )
    }

    /**
     * Emits the persisted theme preset name (one of [ThemePreset.name]),
     * falling back to [ThemePreset.MARMALADE]'s name when nothing is stored.
     *
     * Stored as a string (not an int ordinal) so reordering the enum in a
     * future release doesn't silently re-skin existing installs.
     *
     * Default changed from SYSTEM → MARMALADE in v0.1.10: the orange palette
     * is the brand identity, and System (Material You) felt arbitrary as
     * the default for new installs.
     */
    open val themePreset: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_THEME_PRESET] ?: ThemePreset.MARMALADE.name
    }

    /** Persists [value] (a [ThemePreset.name]) as the new theme preset. */
    open suspend fun setThemePreset(value: String) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_PRESET] = value
        }
    }

    /**
     * Emits the user's dark-mode override: `"system"` / `"light"` / `"dark"`.
     * Defaults to `"system"` (follow the OS).
     *
     * Decoupled from [themePreset] — preset is the color *family* (Marmalade,
     * Midnight, etc.) and themeMode is the *brightness* (light/dark/auto).
     * Resolved at the theme-application site via
     * [app.marmalade.tts.ui.theme.resolveThemeIsDark].
     */
    open val themeMode: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_THEME_MODE] ?: "system"
    }

    /** Persists the dark-mode override. Caller is responsible for normalising the input. */
    open suspend fun setThemeMode(value: String) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = value
        }
    }

    /**
     * True when the synth engine should stay loaded between utterances
     * (faster speak-onset, costs ~40 MB resident memory). Default is
     * `true` — matches the v0.1.x behavior pre-toggle.
     *
     * TODO(v0.2): the `false` branch (release engine between utterances)
     * is not yet wired into the engines. The Settings
     * UI toggle was *hidden in v0.1.16* because the engines ignored this
     * flag — surfacing a dead control as a real Switch was misleading.
     * The storage stays in place (cheap, doesn't hurt, keeps the key
     * stable across the rename) so we can re-add the UI without a
     * migration when the engines start honouring it.
     */
    open val keepEngineLoaded: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_KEEP_LOADED] ?: true
    }

    /** Persists the keep-engine-loaded toggle. */
    open suspend fun setKeepEngineLoaded(value: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_KEEP_LOADED] = value
        }
    }

    /**
     * P-K — engine keepalive mode. Drives [MarmaladeKeepaliveService]:
     *
     *   - [KeepaliveMode.Off]:        no service
     *   - [KeepaliveMode.Smart]:      service starts after each synth,
     *                                 stops after 10 minutes of idle
     *   - [KeepaliveMode.Persistent]: service runs forever (opt-in)
     *
     * Defaults to [KeepaliveMode.Smart] — sub-realtime synth on Pocket
     * (per P-V) makes the 1-second cold load the dominant felt-latency
     * for second-and-later synths, so smoothing it over a 10-minute
     * window is a near-pure win at zero long-term cost.
     */
    open val keepaliveMode: Flow<KeepaliveMode> = dataStore.data.map { prefs ->
        prefs[KEY_KEEPALIVE_MODE]?.let { name ->
            KeepaliveMode.entries.firstOrNull { it.name == name }
        } ?: KeepaliveMode.Smart
    }

    /** Persist the keepalive mode. */
    open suspend fun setKeepaliveMode(mode: KeepaliveMode) {
        dataStore.edit { prefs ->
            prefs[KEY_KEEPALIVE_MODE] = mode.name
        }
    }

    /**
     * The catalog version that the on-device DB was last seeded against.
     *
     * `MarmaladeTtsApplication.onCreate` compares this against the current
     * [app.marmalade.tts.MarmaladeTtsApplication.CATALOG_VERSION] constant
     * and re-runs `voiceDao.upsertAll(...)` for every catalog whose
     * version increased. That keeps users on the same DB-row set as the
     * shipped app, without ever destructively wiping the table — Room's
     * REPLACE-on-conflict upsert just refreshes the metadata.
     *
     * Stored as an integer rather than a hash so the upgrade path is
     * monotonic and trivially comparable; bump by 1 in
     * `MarmaladeTtsApplication` every time a catalog's voice rows change
     * (add/remove a voice, change a language code, etc.).
     *
     * Defaults to 0 — fresh installs go through the same code path as an
     * upgrade and pick up the latest catalog on first run.
     */
    open val catalogVersion: Flow<Int> = dataStore.data.map { prefs ->
        prefs[KEY_CATALOG_VERSION] ?: 0
    }

    /** Persist [version] as the latest catalog version seeded into Room. */
    open suspend fun setCatalogVersion(version: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_CATALOG_VERSION] = version
        }
    }

    /**
     * The shared voice library's fingerprint ([VoiceLibraryData.FINGERPRINT],
     * #175) at the last catalog seed: library voices come and go by rerunning
     * its sync script, with no [catalogVersion] bump, so a new value reseeds
     * too. Empty until the first seed.
     */
    open val voiceLibrarySeeded: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_VOICE_LIBRARY_SEEDED] ?: ""
    }

    open suspend fun setVoiceLibrarySeeded(fingerprint: String) {
        dataStore.edit { prefs ->
            prefs[KEY_VOICE_LIBRARY_SEEDED] = fingerprint
        }
    }

    /** The renamed voices whose auto-named aliases already took the new name ([renameAutoNamedAliases], #385). */
    open val voiceRenamesApplied: Flow<Set<String>> = dataStore.data.map { prefs ->
        prefs[KEY_VOICE_RENAMES_APPLIED] ?: emptySet()
    }

    open suspend fun addVoiceRenamesApplied(keys: Set<String>) {
        dataStore.edit { prefs ->
            prefs[KEY_VOICE_RENAMES_APPLIED] = (prefs[KEY_VOICE_RENAMES_APPLIED] ?: emptySet()) + keys
        }
    }

    /**
     * The notes version (a versionCode, see
     * [app.marmalade.tts.ui.whatsnew.WhatsNew.Notes.version]) of the last
     * "What's new" pop-up the user dismissed, or that a fresh install
     * skipped. `null` on installs from before 1.2, which never stored it;
     * [app.marmalade.tts.ui.whatsnew.WhatsNew.decide] tells those apart from
     * fresh installs by the onboarded flag. A release without notes leaves
     * it untouched.
     */
    open val whatsNewSeenVersion: Flow<Int?> = dataStore.data.map { prefs ->
        prefs[KEY_WHATS_NEW_SEEN_VERSION]
    }

    /** Persist [version] as the last "What's new" notes the user has seen. */
    open suspend fun setWhatsNewSeenVersion(version: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_WHATS_NEW_SEEN_VERSION] = version
        }
    }

    /**
     * What start-up moved off a retired voice for this user (#160), for a
     * one-time notice: oldest first, empty when nothing of theirs moved.
     * [migrateRetiredVoices] adds to it only when it moves something; the
     * notice clears it ([clearRetiredVoiceMoves]).
     */
    open val retiredVoiceMoves: Flow<List<RetiredVoiceMove>> = dataStore.data.map { prefs ->
        RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_MOVES])
    }

    /**
     * Append [moves] to [retiredVoiceMoves], skipping any already there. A
     * move that landed on a fallback also goes to
     * [pendingRetiredVoicePromotions], which the card's OK doesn't clear.
     */
    open suspend fun addRetiredVoiceMoves(moves: List<RetiredVoiceMove>) {
        if (moves.isEmpty()) return
        dataStore.edit { prefs ->
            val stored = RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_MOVES])
            prefs[KEY_RETIRED_VOICE_MOVES] = RetiredVoiceMove.encode((stored + moves).distinct())
            val pending = moves.filter { it.intended != null }
            if (pending.isNotEmpty()) {
                val waiting = RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_PENDING])
                prefs[KEY_RETIRED_VOICE_PENDING] = RetiredVoiceMove.encode((waiting + pending).distinct())
            }
        }
    }

    /**
     * The moves still on a fallback, waiting for their intended voice (#171):
     * what [promoteRetiredVoiceFallbacks] finishes once that voice can speak.
     * Kept apart from [retiredVoiceMoves] so dismissing the card doesn't
     * cancel them.
     */
    open val pendingRetiredVoicePromotions: Flow<List<RetiredVoiceMove>> = dataStore.data.map { prefs ->
        RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_PENDING])
    }

    /**
     * [done] is settled: drop it from [pendingRetiredVoicePromotions]. Of
     * those, [applied] actually moved an alias or the default voice onto its
     * intended voice, so the card's record says that voice now; one the user
     * had since changed keeps its line as it was.
     */
    open suspend fun finishRetiredVoicePromotions(done: List<RetiredVoiceMove>, applied: List<RetiredVoiceMove>) {
        if (done.isEmpty()) return
        dataStore.edit { prefs ->
            val waiting = RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_PENDING]) - done.toSet()
            if (waiting.isEmpty()) prefs.remove(KEY_RETIRED_VOICE_PENDING)
            else prefs[KEY_RETIRED_VOICE_PENDING] = RetiredVoiceMove.encode(waiting)
            val stored = RetiredVoiceMove.decode(prefs[KEY_RETIRED_VOICE_MOVES])
            if (stored.isNotEmpty()) {
                prefs[KEY_RETIRED_VOICE_MOVES] = RetiredVoiceMove.encode(
                    stored.map { move -> if (move in applied) move.copy(to = move.intended!!, intended = null) else move },
                )
            }
        }
    }

    /** Forget [retiredVoiceMoves], once the user has seen them. */
    open suspend fun clearRetiredVoiceMoves() {
        dataStore.edit { prefs -> prefs.remove(KEY_RETIRED_VOICE_MOVES) }
    }

    /**
     * The voices start-up moved aliases off onto ones the install couldn't
     * speak (#299), by alias id ([RetiredVoiceOrigin]). Nothing clears it
     * but [forgetRetiredVoiceOrigins].
     */
    open val retiredVoiceOrigins: Flow<Map<String, RetiredVoiceOrigin>> = dataStore.data.map { prefs ->
        RetiredVoiceOrigin.decode(prefs[KEY_RETIRED_VOICE_ORIGINS]).associateBy { it.aliasId }
    }

    /** Record [origins], one per alias ([RetiredVoiceOrigin.merge]). */
    open suspend fun addRetiredVoiceOrigins(origins: List<RetiredVoiceOrigin>) {
        if (origins.isEmpty()) return
        dataStore.edit { prefs ->
            val stored = RetiredVoiceOrigin.decode(prefs[KEY_RETIRED_VOICE_ORIGINS]).associateBy { it.aliasId }
            prefs[KEY_RETIRED_VOICE_ORIGINS] = RetiredVoiceOrigin.encode(RetiredVoiceOrigin.merge(stored, origins).values)
        }
    }

    /** Drop the [retiredVoiceOrigins] of [aliasIds]. */
    open suspend fun forgetRetiredVoiceOrigins(aliasIds: Collection<String>) {
        dataStore.edit { prefs ->
            val kept = RetiredVoiceOrigin.decode(prefs[KEY_RETIRED_VOICE_ORIGINS]).filter { it.aliasId !in aliasIds }
            if (kept.isEmpty()) prefs.remove(KEY_RETIRED_VOICE_ORIGINS)
            else prefs[KEY_RETIRED_VOICE_ORIGINS] = RetiredVoiceOrigin.encode(kept)
        }
    }

    /**
     * The set of enabled text-preprocessing rule names for [engineName].
     *
     * Stored as a comma-separated string under
     * `preprocessing_rules_<engineName>` to avoid pulling in
     * kotlinx-serialization just for this — rule names are stable
     * identifiers from `PreprocessingRules.ALL` (no commas, no special
     * chars to escape).
     *
     * Falls back to [EngineProfiles.defaultsFor] when nothing is
     * persisted yet. That gives a fresh install the CLI's per-engine
     * defaults without us having to seed DataStore on first launch
     * (the seed would race with first-read collectors in the UI).
     *
     * The empty-string case is treated as "user disabled everything"
     * (returns the empty set), distinct from "nothing stored yet"
     * (returns the defaults).
     */
    open fun enabledRules(engineName: String): Flow<Set<String>> {
        val key = preprocessingKeyFor(engineName)
        return dataStore.data.map { prefs ->
            val stored = prefs[key]
            when {
                stored == null -> EngineProfiles.defaultsFor(engineName)
                stored.isEmpty() -> emptySet()
                else -> stored.split(",").filter { it.isNotBlank() }.toSet()
            }
        }
    }

    /**
     * Persist [rules] as the enabled set for [engineName]. Stored
     * verbatim as a comma-joined string; the empty set is stored as
     * `""` (not removed) so the "user disabled everything" state
     * round-trips correctly.
     */
    open suspend fun setEnabledRules(engineName: String, rules: Set<String>) {
        val key = preprocessingKeyFor(engineName)
        dataStore.edit { prefs ->
            prefs[key] = rules.joinToString(",")
        }
    }

    private fun preprocessingKeyFor(engineName: String) =
        stringPreferencesKey("preprocessing_rules_$engineName")

    /**
     * Whether developer-only engines (currently the Pocket clean-reference
     * diagnostic build) are surfaced in the engine lists. They stay in the
     * catalog for A/B comparison but are hidden from normal users by default.
     *
     * Defaults to [BuildConfig.DEBUG]: shown in debug builds (so we keep the
     * A/B affordance), hidden in release builds where they're an explicit
     * opt-in. The user can flip it either way; routing never consults this
     * flag, so an alias already pointing at a hidden engine keeps
     * synthesizing even while the engine is hidden.
     *
     * This is the EFFECTIVE value ([EngineCatalog.effectiveDeveloperMode]):
     * always false in the Play build, where the toggle is hidden, whatever
     * is stored.
     */
    open val showDeveloperEngines: Flow<Boolean> = dataStore.data.map { prefs ->
        EngineCatalog.effectiveDeveloperMode(prefs[KEY_SHOW_DEVELOPER_ENGINES] ?: BuildConfig.DEBUG)
    }

    /**
     * Per-provider API keys for the Cloud API engine, keyed by
     * [app.marmalade.tts.data.cloud.CloudProvider.id]. Empty map = engine
     * unconfigured, which the app treats as "not installed"
     * ([app.marmalade.tts.engine.api.CloudApiEngine.isInstalled]).
     *
     * They live in their own Keystore-encrypted file, which never moves to a
     * new phone ([EncryptedCloudApiKeys], #128), not in this DataStore.
     * Never log these values.
     */
    open val cloudApiKeys: Flow<Map<String, String>> = apiKeys.keys

    /**
     * The keys, throwing [app.marmalade.tts.data.cloud.KeysUnavailable] while
     * they can't be read, where [cloudApiKeys] reports none (#308 L2).
     */
    open suspend fun cloudApiKeysNow(): Map<String, String> = apiKeys.current()

    /**
     * Whether any cloud provider has a key, without the Keystore: safe on the
     * main thread ([app.marmalade.tts.engine.api.CloudApiEngine.isInstalled]).
     */
    open fun anyCloudApiKeyStored(): Boolean = apiKeys.anyStored()

    /** One provider's Cloud API key; blank when unconfigured. */
    open fun cloudApiKeyFor(providerId: String): Flow<String> =
        cloudApiKeys.map { it[providerId] ?: "" }

    /** True when at least one cloud provider has a key. */
    open val anyCloudApiKeySet: Flow<Boolean> = cloudApiKeys.map { it.isNotEmpty() }

    /**
     * True once the user has read and accepted the cloud disclaimer — that
     * choosing a cloud voice sends the text to be spoken to a third party.
     *
     * Gates the Cloud voices configure screen: no key can be entered until
     * this is true, so acceptance always precedes the first byte leaving the
     * device. Deliberately **not** cleared when the last key is removed —
     * this records "was told," not "is using," and re-prompting someone who
     * already read it trains people to click through disclaimers.
     */
    open val cloudDisclaimerAccepted: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_CLOUD_DISCLAIMER_ACCEPTED] ?: false
    }

    /**
     * Automatic updates of the engines and voice packs already downloaded,
     * on an unmetered network only ([app.marmalade.tts.install.AutoUpdates],
     * #270). Off by default (Max, 2026-11-27): an update is then only
     * offered, never fetched without the user's tap.
     */
    open val autoUpdateOnWifi: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_AUTO_UPDATE_ON_WIFI] ?: false
    }

    open suspend fun setAutoUpdateOnWifi(value: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_AUTO_UPDATE_ON_WIFI] = value }
    }

    /** Records acceptance of the cloud disclaimer. One-way by design. */
    open suspend fun acceptCloudDisclaimer() {
        dataStore.edit { prefs ->
            prefs[KEY_CLOUD_DISCLAIMER_ACCEPTED] = true
        }
    }

    /**
     * Persist [providerId]'s Cloud API key, together with the [baseUrl] the
     * provider had when the user saved it; blank removes both. The key is
     * saved without the line breaks and spaces a copy can add ([BearerAuth.cleanKey], #423).
     *
     * The URL is the pin for providers the app doesn't bundle: a later
     * downloaded provider list may move such a provider only within that
     * URL's site ([cloudApiKeyBaseUrls],
     * [app.marmalade.tts.data.cloud.CloudProviders.pinKeyedSites]).
     *
     * Two files, so the order matters (#445): the URL is there before the key
     * and goes after it. A full disk or a killed process in between then
     * leaves at most a URL without a key, never a key without its pin.
     *
     * Throws [app.marmalade.tts.data.cloud.KeysUnavailable], with the saved
     * keys unchanged, when the Keystore can't open them right now.
     */
    open suspend fun setCloudApiKey(providerId: String, value: String, baseUrl: String) {
        val key = BearerAuth.cleanKey(value)
        val urlKey = stringPreferencesKey("$CLOUD_API_KEY_BASE_URL_PREFIX$providerId")
        if (key.isEmpty()) {
            apiKeys.set(providerId, key)
            dataStore.edit { prefs -> prefs.remove(urlKey) }
        } else {
            dataStore.edit { prefs -> prefs[urlKey] = baseUrl }
            apiKeys.set(providerId, key)
        }
    }

    /**
     * The `baseUrl` each saved cloud API key was saved for, keyed by provider
     * id — where the user agreed to send that key. Keys saved before these
     * were recorded (1.1.0 and earlier) have none until
     * [recordCloudApiKeyBaseUrls] fills it in on the next provider load.
     */
    open val cloudApiKeyBaseUrls: Flow<Map<String, String>> = dataStore.data.map { prefs ->
        val urls = mutableMapOf<String, String>()
        for ((key, value) in prefs.asMap()) {
            val providerId = key.name.removePrefix(CLOUD_API_KEY_BASE_URL_PREFIX)
            if (providerId != key.name && value is String && value.isNotBlank()) {
                urls[providerId] = value
            }
        }
        urls
    }

    /**
     * Trust-on-first-use migration for keys that predate
     * [cloudApiKeyBaseUrls]: record [urls] (provider id → its current
     * `baseUrl`) for providers that have no recorded URL yet. Never
     * overwrites one.
     */
    open suspend fun recordCloudApiKeyBaseUrls(urls: Map<String, String>) {
        dataStore.edit { prefs ->
            for ((providerId, url) in urls) {
                val urlKey = stringPreferencesKey("$CLOUD_API_KEY_BASE_URL_PREFIX$providerId")
                if (prefs[urlKey].isNullOrBlank()) prefs[urlKey] = url
            }
        }
    }

    /**
     * Measured time-to-first-audio samples, keyed by
     * [app.marmalade.tts.data.latencyKeyFor]. Values are the raw
     * milliseconds of the last few runs, newest last.
     *
     * Stored as one comma-separated string per key rather than a structured
     * blob: Preferences has no list type, the window is ~10 small integers,
     * and a malformed entry should degrade to "no data" rather than take the
     * settings file down — hence the lenient parse.
     */
    open val latencySamples: Flow<Map<String, List<Int>>> = dataStore.data.map { prefs ->
        val out = mutableMapOf<String, List<Int>>()
        for ((key, value) in prefs.asMap()) {
            val name = key.name.removePrefix(LATENCY_PREFIX)
            if (name == key.name || value !is String) continue
            val samples = value.split(',').mapNotNull { it.trim().toIntOrNull() }
            if (samples.isNotEmpty()) out[name] = samples
        }
        out
    }

    /** Append one sample for [key], keeping at most [keep] most-recent. */
    open suspend fun recordLatencySample(key: String, millis: Int, keep: Int) {
        dataStore.edit { prefs ->
            val prefKey = stringPreferencesKey("$LATENCY_PREFIX$key")
            val existing = prefs[prefKey]
                ?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull() }
                .orEmpty()
            prefs[prefKey] = (existing + millis).takeLast(keep).joinToString(",")
        }
    }

    /**
     * Take one of [key]'s [perWeek] sampling slots for [week], returning
     * false when the week's budget is already spent.
     *
     * Claim-and-check in a single `edit` so two concurrent utterances can't
     * both read the same count and both spend the last slot; DataStore
     * serialises the transform.
     */
    open suspend fun claimLatencyQuota(key: String, week: Long, perWeek: Int): Boolean {
        var claimed = false
        dataStore.edit { prefs ->
            val prefKey = stringPreferencesKey("$LATENCY_QUOTA_PREFIX$key")
            val parts = prefs[prefKey]?.split(':')
            val storedWeek = parts?.getOrNull(0)?.toLongOrNull()
            val used = if (storedWeek == week) parts?.getOrNull(1)?.toIntOrNull() ?: 0 else 0
            if (used >= perWeek) return@edit
            claimed = true
            prefs[prefKey] = "$week:${used + 1}"
        }
        return claimed
    }

    /**
     * The one-off Kitten benchmark result a 1.3.x install stored, or null.
     * Nothing measures it since #235 removed Kitten (only the debug
     * DevStateService writes it); [app.marmalade.tts.perf.DeviceCapability]
     * reads it. The timestamp lets a reader decide a stored measurement is
     * too old to trust ([app.marmalade.tts.perf.DeviceCapability.MEASURED_SINCE_MILLIS]).
     *
     * Both halves are read as one atomic snapshot — a value without a
     * timestamp is treated as absent rather than half-trusted.
     */
    open val kittenRtfMeasurement: Flow<KittenRtfMeasurement?> = dataStore.data.map { prefs ->
        val rtf = prefs[KEY_KITTEN_RTF] ?: return@map null
        val at = prefs[KEY_KITTEN_RTF_AT] ?: return@map null
        KittenRtfMeasurement(rtf = rtf, measuredAtMillis = at)
    }

    /** Records the device benchmark. Overwrites any previous measurement. */
    open suspend fun setKittenRtfMeasurement(rtf: Double, measuredAtMillis: Long) {
        dataStore.edit { prefs ->
            prefs[KEY_KITTEN_RTF] = rtf
            prefs[KEY_KITTEN_RTF_AT] = measuredAtMillis
        }
    }

    /** Forgets the device benchmark; the probe then falls back to the CPU score. */
    open suspend fun clearKittenRtfMeasurement() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_KITTEN_RTF)
            prefs.remove(KEY_KITTEN_RTF_AT)
        }
    }

    /**
     * Rolling measured warm RTF per engine name (rendered-audio seconds ÷
     * wall-clock render time), fed by the synth service on every completed
     * utterance. Drives the speed-up performance warning once a few
     * utterances have accrued; before that the warning runs on
     * [app.marmalade.tts.perf.EngineRecommender]'s probe prediction.
     *
     * Purely derived data — safe to drop, and it repopulates from use — so
     * it is deliberately not part of the semver-frozen settings surface.
     * One key per engine, mirroring the latency window's per-model layout.
     *
     * Values measured by a different app version are stale (engine code
     * changes between releases: 1.2's streaming made Pocket several times
     * faster), so they read as absent and the next [recordEngineRtf] wipes
     * them. An engine's own value goes when its files change
     * ([clearEngineRtf]).
     */
    open val engineRtf: Flow<Map<String, Double>> = dataStore.data.map { prefs ->
        measuredRtfs(prefs, ENGINE_RTF_PREFIX)
    }

    /** Engine name to value of the RTFs stored under [prefix]; none when another app version measured them. */
    private fun measuredRtfs(prefs: Preferences, prefix: String): Map<String, Double> {
        if (prefs[KEY_ENGINE_RTF_VERSION_CODE] != appVersionCode) return emptyMap()
        val out = mutableMapOf<String, Double>()
        for ((key, value) in prefs.asMap()) {
            val name = key.name.removePrefix(prefix)
            if (name != key.name && value is Double) out[name] = value
        }
        return out
    }

    /** Before a measured RTF is written: another app version's go, all of them. */
    private fun dropStaleRtfs(prefs: MutablePreferences) {
        if (prefs[KEY_ENGINE_RTF_VERSION_CODE] == appVersionCode) return
        prefs.asMap().keys
            .filter { key -> MEASURED_RTF_PREFIXES.any { key.name.startsWith(it) } }
            .forEach { prefs.remove(it) }
        prefs[KEY_ENGINE_RTF_VERSION_CODE] = appVersionCode
    }

    /**
     * How fast each engine rendered for system TTS on this phone (#404):
     * render ms per audio ms at 1.0×, counted from a piece's first slice on
     * ([app.marmalade.tts.engine.RenderMeter]), so not comparable with
     * [engineRtf], which counts the whole segment. Only system TTS's chunk
     * mode reads it ([app.marmalade.tts.perf.RenderPace]). Dropped with
     * [engineRtf]: on an app update, or new engine files ([clearEngineRtf]).
     */
    open val systemTtsRtf: Flow<Map<String, Double>> = dataStore.data.map { prefs ->
        measuredRtfs(prefs, SYSTEM_TTS_RTF_PREFIX)
    }

    /**
     * Fold one request's [sampleRtf] into [engineName]'s average. [systemTtsRtf]
     * follows the average only once it has clearly moved ([RollingRtf.settle]).
     * The average starts from [seed], the figure used until now
     * ([app.marmalade.tts.perf.RenderPace]'s), so a first reading weighs what
     * any later one does; without one it starts at the reading. Returns the
     * figure in use from now on.
     */
    open suspend fun recordSystemTtsRtf(engineName: String, sampleRtf: Double, seed: Double?): Double {
        val key = doublePreferencesKey("$SYSTEM_TTS_RTF_PREFIX$engineName")
        return dataStore.edit { prefs ->
            dropStaleRtfs(prefs)
            val averageKey = doublePreferencesKey("$SYSTEM_TTS_AVERAGE_RTF_PREFIX$engineName")
            val average = RollingRtf.update(prefs[averageKey] ?: seed, sampleRtf)
            prefs[averageKey] = average
            prefs[key] = RollingRtf.settle(prefs[key], average)
        }.let { checkNotNull(it[key]) }
    }

    /**
     * Fold one measured RTF [sampleRtf] for [engineName], rendering in
     * [language] (the phonemizer language, null for the engine's default),
     * into its rolling average (see [RollingRtf]). Read-modify-write inside
     * a single DataStore edit so concurrent utterances can't clobber each
     * other's update.
     *
     * The average restarts when the language changes: one engine renders
     * languages at different speeds, and a blend of two would flip the
     * speed warning and chunk mode (#54) back and forth between reads.
     */
    open suspend fun recordEngineRtf(engineName: String, sampleRtf: Double, language: String? = null) {
        dataStore.edit { prefs ->
            dropStaleRtfs(prefs)
            val key = doublePreferencesKey("$ENGINE_RTF_PREFIX$engineName")
            val languageKey = stringPreferencesKey("$ENGINE_RTF_LANGUAGE_PREFIX$engineName")
            val lang = language.orEmpty()
            val previous = if (prefs[languageKey].orEmpty() == lang) prefs[key] else null
            prefs[key] = RollingRtf.update(previous, sampleRtf)
            prefs[languageKey] = lang
        }
    }

    /**
     * Drop [engineName]'s measured RTF: its bundle or a voice pack was just
     * installed or updated, and the new files may run at a different speed.
     * The warning falls back to the probe prediction until it is re-measured.
     */
    open suspend fun clearEngineRtf(engineName: String) {
        dataStore.edit { prefs ->
            prefs.remove(doublePreferencesKey("$ENGINE_RTF_PREFIX$engineName"))
            prefs.remove(stringPreferencesKey("$ENGINE_RTF_LANGUAGE_PREFIX$engineName"))
            prefs.remove(doublePreferencesKey("$SYSTEM_TTS_RTF_PREFIX$engineName"))
            prefs.remove(doublePreferencesKey("$SYSTEM_TTS_AVERAGE_RTF_PREFIX$engineName"))
        }
    }

    /**
     * Forget what describes another phone (#445): Android's device-to-device
     * transfer copies this file whole, and the old phone's speed measurements
     * and app uids mean nothing here. [installedAt] is the package's first
     * install time, which updates keep and a new phone doesn't, so it tells
     * the two apart. Settings, aliases and everything the user chose stay.
     *
     * A file from before this was recorded has nothing to compare and is taken
     * as this phone's, except a 1.3.x benchmark older than the install.
     */
    open suspend fun forgetOtherPhone(installedAt: Long) {
        dataStore.edit { prefs ->
            val moved = prefs[KEY_INSTALLED_AT].let { it != null && it != installedAt }
            if (moved) {
                prefs.asMap().keys
                    .filter { key -> PHONE_PREFIXES.any { key.name.startsWith(it) } }
                    .forEach { prefs.remove(it) }
                prefs.remove(KEY_NAMED_DEFAULTS)
                prefs.remove(KEY_NAMED_DEFAULT_ASKS)
                prefs.remove(KEY_PICKED_DEFAULTS)
            }
            if (moved || (prefs[KEY_KITTEN_RTF_AT] ?: Long.MAX_VALUE) < installedAt) {
                prefs.remove(KEY_KITTEN_RTF)
                prefs.remove(KEY_KITTEN_RTF_AT)
            }
            prefs[KEY_INSTALLED_AT] = installedAt
        }
    }

    /**
     * Reader-mode background preset, stored as a
     * [app.marmalade.tts.ui.reader.ReaderBackground] name.
     *
     * Emits `null` until the user picks one — the reader then follows the
     * app's own light/dark instead (see `ReaderDisplayPrefs.resolveBackground`).
     * Deliberately not defaulted here: baking a value in at first read would
     * pin a user who later switches the app to dark onto a white page.
     *
     * These are display settings, not article content — the reader's
     * "nothing about a fetched page is persisted" rule covers the article.
     */
    open val readerBackground: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_READER_BACKGROUND]
    }

    /** Persist the reader background preset (a `ReaderBackground.name`). */
    open suspend fun setReaderBackground(value: String) {
        dataStore.edit { prefs ->
            prefs[KEY_READER_BACKGROUND] = value
        }
    }

    /**
     * Reader-mode font family, stored as a
     * [app.marmalade.tts.ui.reader.ReaderFont] name. `null` ⇒ Sans, the app's
     * own face; the caller applies that default.
     */
    open val readerFont: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_READER_FONT]
    }

    /** Persist the reader font family (a `ReaderFont.name`). */
    open suspend fun setReaderFont(value: String) {
        dataStore.edit { prefs ->
            prefs[KEY_READER_FONT] = value
        }
    }

    /**
     * Reader-mode body text size in sp. `null` ⇒ the theme's body size; the
     * caller applies that default and clamps to the supported range.
     */
    open val readerFontSizeSp: Flow<Int?> = dataStore.data.map { prefs ->
        prefs[KEY_READER_FONT_SIZE]
    }

    /** Persist the reader body text size, in sp. */
    open suspend fun setReaderFontSizeSp(value: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_READER_FONT_SIZE] = value
        }
    }

    /**
     * The user's edits to "Languages you speak" (#155): languages added and
     * languages unticked, as [app.marmalade.tts.lang.UserLanguages.code]s.
     * Per app, in this DataStore (Max, 2026-11-07); none stored is no edits.
     */
    open val userLanguageChoices: Flow<LanguageChoices> = dataStore.data.map(::userLanguageChoicesIn)

    /** Change the choices in one read-and-write, so quick taps can't overwrite each other. */
    open suspend fun updateUserLanguageChoices(change: (LanguageChoices) -> LanguageChoices) {
        dataStore.edit { prefs ->
            val choices = change(userLanguageChoicesIn(prefs))
            prefs[KEY_USER_LANGUAGES_ADDED] = choices.added.joinToString(",")
            prefs[KEY_USER_LANGUAGES_UNTICKED] = choices.unticked.sorted().joinToString(",")
        }
    }

    private fun userLanguageChoicesIn(prefs: Preferences) = LanguageChoices(
        added = prefs[KEY_USER_LANGUAGES_ADDED].orEmpty().split(',').filter { it.isNotBlank() },
        unticked = prefs[KEY_USER_LANGUAGES_UNTICKED].orEmpty().split(',').filter { it.isNotBlank() }.toSet(),
    )

    /** Persist the show-developer-engines toggle. */
    open suspend fun setShowDeveloperEngines(value: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_SHOW_DEVELOPER_ENGINES] = value
        }
    }

    companion object {
        // Stable key names: renaming one loses that setting for every existing
        // install on update. Don't rename.
        private val KEY_DEFAULT_VOICE_ID = stringPreferencesKey("default_voice_id")

        // Onboarding completion flag — part of the same stability contract.
        // Removing this would cause every existing install to re-run
        // onboarding after an update; renaming would do the same.
        private val KEY_ONBOARDED = booleanPreferencesKey("onboarded")

        // Theme preset name (stored as ThemePreset.name, not ordinal — see
        // [themePreset] kdoc).
        private val KEY_THEME_PRESET = stringPreferencesKey("theme_preset")

        // Dark-mode override: "system" / "light" / "dark". Decoupled from
        // theme preset so the user can pick "Marmalade + always dark" etc.
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")

        // Keep-engine-loaded toggle; default true preserves pre-toggle behavior.
        private val KEY_KEEP_LOADED = booleanPreferencesKey("keep_engine_loaded")

        // One primary alias per language (#319), as "<language>=<alias id>".
        private val KEY_PRIMARY_ALIAS_IDS = stringSetPreferencesKey("primary_alias_ids")
        private val KEY_NAMED_DEFAULTS = stringSetPreferencesKey("named_default_aliases")
        private val KEY_NAMED_DEFAULT_ASKS = stringSetPreferencesKey("named_default_asks")
        private val KEY_PICKED_DEFAULTS = stringSetPreferencesKey("picked_default_aliases")

        /** Test builds of 2.0.0 only: replaced by [KEY_NAMED_DEFAULTS], removed on its first write. */
        private val KEY_CLOUD_DEFAULT_VOICES = stringSetPreferencesKey("cloud_default_voices")
        private val KEY_DOWNLOAD_HINT_MUTED = stringSetPreferencesKey("download_hint_muted_languages")

        /** In place of an alias id in it, from early 2.0.0 builds: the user turned that language's cloud primary off. Read as no pointer. */
        private const val OLD_TURNED_OFF = "!"

        /**
         * An entry of it saying every cloud alias has one language
         * ([PrimaryPointers.oneLanguage]): written in the same edit as the
         * pointers the update changes.
         */
        private const val ONE_LANGUAGE = "#one-language"

        // The single primary of 1.3.x and of 2.0.0 test builds before #319
        // (a VoiceAlias.id since db v10): read until the key above is written.
        private val KEY_PRIMARY_ALIAS_ID = stringPreferencesKey("primary_alias_id")

        // Last-seeded catalog version. v0.1.19 introduces this so that
        // expanding a voice catalog (e.g. Kokoro 11 → 53 voices for
        // multi-lang) automatically re-seeds existing installs whose DB
        // still has the pre-expansion rows.
        private val KEY_CATALOG_VERSION = intPreferencesKey("catalog_version")
        private val KEY_VOICE_LIBRARY_SEEDED = stringPreferencesKey("voice_library_seeded")
        private val KEY_VOICE_RENAMES_APPLIED = stringSetPreferencesKey("voice_renames_applied")

        // Last "What's new" notes version seen (#41, 1.2). Absent on every
        // install from before 1.2. Stable key: renaming it would show the
        // current notes to everyone again.
        private val KEY_WHATS_NEW_SEEN_VERSION = intPreferencesKey("whats_new_seen_version")

        // What start-up moved off a retired voice (#160), RetiredVoiceMove.encode.
        private val KEY_RETIRED_VOICE_MOVES = stringPreferencesKey("retired_voice_moves")

        // Moves on a fallback, waiting for their intended voice (#171), same encoding.
        private val KEY_RETIRED_VOICE_PENDING = stringPreferencesKey("retired_voice_pending")

        // The voice each alias had before a move onto a voice the install
        // couldn't speak (#299), RetiredVoiceOrigin.encode.
        private val KEY_RETIRED_VOICE_ORIGINS = stringPreferencesKey("retired_voice_origins")

        // Show the legacy sherpa engines in the engine lists. Absent ⇒
        // BuildConfig.DEBUG (shown in debug, hidden in release). v0.3.0-alpha.10.Z.
        private val KEY_SHOW_DEVELOPER_ENGINES = booleanPreferencesKey("show_developer_engines")
        private val KEY_AUTO_UPDATE_ON_WIFI = booleanPreferencesKey("auto_update_on_wifi")

        // "Languages you speak" (#155): comma-joined language codes.
        private val KEY_USER_LANGUAGES_ADDED = stringPreferencesKey("user_languages_added")
        private val KEY_USER_LANGUAGES_UNTICKED = stringPreferencesKey("user_languages_unticked")

        // The baseUrl each cloud key was saved for, "cloud_key_base_url_<id>".
        // Must not start with "cloud_api_key_": the keys' old plaintext prefix,
        // which EncryptedCloudApiKeys moves out of this file by prefix (#128).
        private const val CLOUD_API_KEY_BASE_URL_PREFIX = "cloud_key_base_url_"

        // Cloud disclaimer acceptance. Absent ⇒ never shown, so existing
        // installs that already keyed a provider see it once on next visit.
        private val KEY_CLOUD_DISCLAIMER_ACCEPTED =
            booleanPreferencesKey("cloud_disclaimer_accepted")

        // Measured latency window, one key per model. Purely derived data —
        // safe to drop, and it repopulates itself from use.
        private const val LATENCY_PREFIX = "voice_latency_"

        // "<weekIndex>:<samplesTaken>" per model. A stale week is simply
        // overwritten, so nothing needs sweeping. Deliberately NOT prefixed
        // with LATENCY_PREFIX — [latencySamples] scans by prefix, and a
        // quota key nested under it would be picked up as a sample list.
        private const val LATENCY_QUOTA_PREFIX = "latency_quota_"

        // Device benchmark (Feature P). Derived data — safe to drop; the
        // probe then falls back to the CPU score (nothing re-measures since
        // #235). Deliberately NOT semver-frozen for that reason.
        private val KEY_KITTEN_RTF = doublePreferencesKey("device_kitten_rtf")
        private val KEY_KITTEN_RTF_AT = longPreferencesKey("device_kitten_rtf_at")

        // Rolling per-engine measured warm RTF, one key per engine. Derived
        // data — safe to drop; repopulates from use — so not semver-frozen.
        private const val ENGINE_RTF_PREFIX = "engine_rtf_"

        // The language each engine's stored RTF was measured in (#54). Starts
        // with ENGINE_RTF_PREFIX so the version sweep takes it too; it holds
        // a String, so [engineRtf] skips it.
        private const val ENGINE_RTF_LANGUAGE_PREFIX = "${ENGINE_RTF_PREFIX}language_"

        // What system TTS measured (#404): the figure in use per engine, and
        // the rolling average behind it. Derived data too.
        private const val SYSTEM_TTS_RTF_PREFIX = "system_tts_rtf_"
        private const val SYSTEM_TTS_AVERAGE_RTF_PREFIX = "system_tts_average_rtf_"

        private val MEASURED_RTF_PREFIXES = listOf(ENGINE_RTF_PREFIX, SYSTEM_TTS_RTF_PREFIX, SYSTEM_TTS_AVERAGE_RTF_PREFIX)

        // The versionCode that measured the stored engine RTFs (#40); any
        // other value marks them stale. Deliberately NOT prefixed with one of
        // MEASURED_RTF_PREFIXES, which [dropStaleRtfs] removes.
        private val KEY_ENGINE_RTF_VERSION_CODE = intPreferencesKey("measured_rtf_version_code")

        // What only describes the phone that measured it ([forgetOtherPhone]).
        private val PHONE_PREFIXES = MEASURED_RTF_PREFIXES + LATENCY_PREFIX + LATENCY_QUOTA_PREFIX

        // The first install time of the phone this file was last used on ([forgetOtherPhone]).
        private val KEY_INSTALLED_AT = longPreferencesKey("installed_at")

        // Reader display settings (step G). All three are absent until the
        // user changes them; the reader applies its own defaults on read.
        private val KEY_READER_BACKGROUND = stringPreferencesKey("reader_background")
        private val KEY_READER_FONT = stringPreferencesKey("reader_font")
        private val KEY_READER_FONT_SIZE = intPreferencesKey("reader_font_size_sp")

        // P-K — keepalive mode, stored as KeepaliveMode.name string.
        // Absent ⇒ Smart (default). Stable key; semver-protected.
        private val KEY_KEEPALIVE_MODE = stringPreferencesKey("keepalive_mode")
    }
}
