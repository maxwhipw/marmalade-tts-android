package app.marmalade.tts.data

import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.audio.EffectPreset
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.lang.UserLanguageRepository
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Makes each downloaded engine's alias ([EngineAliases], #357).
 *
 * [ensure] runs at every start, after the screen-reader grace decision and
 * the retirements' moves (so a grace engine counts only for a screen-reader
 * user, and a moved alias is judged by its new voice), and after every engine
 * or pack install ([app.marmalade.tts.di.engineFilesChanged]): whatever the
 * walkthrough did or didn't do, an engine on the phone has an alias, so
 * system TTS offers its language (#343: apps see aliases only; q24).
 *
 * Readers of the aliases wait for start-up's first run ([awaitStartup],
 * bounded), so a screen reader that binds to the service right after an
 * update, before anyone opens the app, already sees them.
 *
 * [ensure], [pick] and what runs in [exclusive] (the Siwis stand-ins'
 * end, which prunes the origins file to the aliases it read) hold one lock,
 * so none of them sees the aliases half-way through another (#365 L1).
 */
@Singleton
class EngineAliasRepository internal constructor(
    private val aliasDao: VoiceAliasDao,
    private val voiceDao: VoiceMetaDao,
    /** Whether a voice can speak here ([emptyVoiceOf]). */
    private val works: (voiceId: String) -> Boolean,
    /** The voice that speaks for an id ([liveVoiceId]). */
    private val live: (voiceId: String) -> String,
    /** The grace period's kept voices ([ScreenReaderGrace.read]), null while undecided. */
    private val graceKept: () -> Set<String>?,
    /** The user's languages, first first ([UserLanguageRepository.languages]). */
    private val languages: suspend () -> List<Locale>,
    /** Developer mode as it takes effect ([SettingsRepository.showDeveloperEngines]). */
    private val showDeveloper: suspend () -> Boolean = { false },
    /** Whether an app is routed to an alias, by alias id ([AppAliasMappingDao]). */
    private val routed: suspend (aliasId: String) -> Boolean = { false },
    /** The languages a kept Siwis still answers for ([ScreenReaderGrace.siwisOpenLanguages]). */
    private val siwisLanguages: () -> List<String> = { emptyList() },
    /** The Kokoro voices the aliases on Siwis stand in for ([ScreenReaderGrace.siwisOrigins]). */
    private val siwisOrigins: () -> Map<String, String> = { emptyMap() },
    /** Add records to [ScreenReaderGrace.SIWIS_ORIGINS_FILE] ([ScreenReaderGrace.addSiwisOrigins]). */
    private val addSiwisOrigins: (Map<String, String>) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val flavor: String = BuildConfig.FLAVOR,
) {

    @Inject
    constructor(
        aliasDao: VoiceAliasDao,
        voiceDao: VoiceMetaDao,
        mappingDao: AppAliasMappingDao,
        files: EngineFilesDir,
        settings: SettingsRepository,
        languages: UserLanguageRepository,
    ) : this(
        aliasDao, voiceDao, files, { languages.languages.first() },
        showDeveloper = { settings.showDeveloperEngines.first() },
        routed = { id -> mappingDao.getAll().first().any { it.aliasId == id } },
    )

    /** On the install under [files]: what the app runs, and the tests that run its start-up steps on a directory. */
    internal constructor(
        aliasDao: VoiceAliasDao,
        voiceDao: VoiceMetaDao,
        files: EngineFilesDir,
        languages: suspend () -> List<Locale>,
        showDeveloper: suspend () -> Boolean = { false },
        routed: suspend (aliasId: String) -> Boolean = { false },
    ) : this(
        aliasDao = aliasDao,
        voiceDao = voiceDao,
        works = { emptyVoiceOf(it, files.get()) == null },
        live = { liveVoiceId(it, files.get()) },
        graceKept = { ScreenReaderGrace.read(files.get()) },
        languages = languages,
        showDeveloper = showDeveloper,
        routed = routed,
        siwisLanguages = { ScreenReaderGrace.siwisOpenLanguages(files.get()) },
        siwisOrigins = { ScreenReaderGrace.siwisOrigins(files.get()) },
        addSiwisOrigins = { ScreenReaderGrace.addSiwisOrigins(files.get(), it) },
    )

    private val lock = Mutex()

    private val startup = CompletableDeferred<Unit>()

    /**
     * Give every counting slot that has no working alias one, on its first
     * voice: the first in [EngineAliases.voiceOrder] for the user's languages,
     * the voice setup's voice step offers first (Max, q22: "named after its
     * first voice"). Named after the voice. Only a voice this build offers
     * ([isOfferedVoice], as the pickers): no alias for a developer-only engine
     * without developer mode, an `fdroidOnly` engine on Play or an unreleased
     * pack (#365 M2). Returns what it made. Nothing while the grace period is undecided (start-up decides
     * it first, then runs this): before then every Kitten or Kokoro voice on
     * disk counts as kept, which would give a user without a screen reader
     * an alias on an engine start-up is about to delete.
     */
    suspend fun ensure(): List<VoiceAlias> = lock.withLock {
        val kept = graceKept() ?: return emptyList()
        val aliases = aliasDao.getAll().first()
        val origins = siwisOrigins()
        val missing = EngineAliases.missing(candidates(kept), ::voiceSlot, aliases) { aliasSlot(it, origins) }
        if (missing.isEmpty()) return emptyList()
        val taken = aliases.mapTo(HashSet()) { it.name }
        val made = missing.map { voice -> newAlias(voice, EngineAliases.uniqueName(voice, taken).also { taken += it }) }
        // Recorded before the aliases are saved, as start-up records its moves (recordSiwisOrigins).
        val standIns = made.zip(missing).mapNotNull { (alias, voice) -> siwisOriginOf(voice)?.let { alias.id to it } }
        addSiwisOrigins(standIns.toMap())
        made.zip(missing).forEach { (alias, voice) ->
            aliasDao.upsert(alias)
            Log.i(TAG, "made the alias of ${voiceSlot(voice)}: voice=${voice.id}")
        }
        made
    }

    private fun newAlias(voice: VoiceMeta, name: String) = VoiceAlias(
        id = VoiceAlias.newId(),
        name = name,
        engine = voice.engine,
        voiceId = voice.id,
        speed = 1.0f,
        effectPreset = EffectPreset.NONE.name,
        createdAt = now(),
    )

    /**
     * The slot of candidate [voice]: Siwis's per language (a row of hers
     * with that language, [candidates]), any other voice's its engine's
     * ([EngineAliases.slotOf]).
     */
    private fun voiceSlot(voice: VoiceMeta): String? =
        if (voice.id == ScreenReaderGrace.SIWIS) siwisSlot(Locale.forLanguageTag(voice.languageCode).language)
        else EngineAliases.slotOf(voice.id)

    /**
     * The slot [alias] counts on ([EngineAliases.aliasSlot]); on Siwis, the
     * one of the language it stands in for: its recorded Kokoro voice's
     * ([origins]), else its own voice's (French for Siwis herself), the
     * language [PrimaryAliasRepository.languageOf] gives it.
     */
    private fun aliasSlot(alias: VoiceAlias, origins: Map<String, String>): String? {
        val slot = EngineAliases.aliasSlot(alias, live, works) ?: return null
        if (live(alias.voiceId) != ScreenReaderGrace.SIWIS) return slot
        return siwisSlot(ScreenReaderGrace.languageOf(origins[alias.id] ?: alias.voiceId) ?: return slot)
    }

    private fun siwisSlot(language: String) = "${KokoroDirectVoiceCatalog.ENGINE}/$language"

    /** The Kokoro voice an alias made on Siwis row [voice] stands in for, null when it is Siwis herself (French). */
    private fun siwisOriginOf(voice: VoiceMeta): String? =
        if (voice.id != ScreenReaderGrace.SIWIS) null
        else ScreenReaderGrace.kokoroOriginFor(Locale.forLanguageTag(voice.languageCode).language)

    /**
     * [voice], picked in setup's voice step, for its engine's alias: the
     * oldest alias on [voice]'s slot that the app made and nobody touched
     * ([untouched]) takes it, with its name ("Alba" → "Kathleen"). Any other
     * alias there is the user's and stays as it is (#365 M1: a user whose
     * settings were reset reaches setup again with "Work" on Kathleen at
     * 1.4×), so a new one is made beside it, as it is when the slot has none
     * (start-up's or the install's [ensure] hasn't run: a download whose hook
     * failed). Back, then Use again, edits the alias the first Use saved.
     * Returns the alias as saved.
     */
    suspend fun pick(voice: VoiceMeta): VoiceAlias = lock.withLock {
        val aliases = aliasDao.getAll().first()
        val slot = EngineAliases.slotOf(voice.id)
        val alias = aliases.firstOrNull { EngineAliases.aliasSlot(it, live, works) == slot && untouched(it) }
        val taken = aliases.filter { it.id != alias?.id }.mapTo(HashSet()) { it.name }
        val name = EngineAliases.uniqueName(voice, taken)
        val saved = alias?.copy(engine = voice.engine, voiceId = voice.id, name = name) ?: newAlias(voice, name)
        aliasDao.upsert(saved)
        saved
    }

    /**
     * Whether [alias] is as [ensure] made it: named after its voice ([aliasNameFor],
     * " 2" allowed), at 1.0×, no effect, natural pauses, no language or
     * fallback of its own, and no app routed to it.
     */
    private suspend fun untouched(alias: VoiceAlias): Boolean {
        val voice = voiceDao.findById(alias.voiceId) ?: return false
        return alias.name.replace(NUMBERED, "") == aliasNameFor(voice) &&
            alias.speed == 1.0f &&
            alias.effectId == null &&
            alias.effectPreset == EffectPreset.NONE.name &&
            alias.sentencePauseMs == 0 &&
            alias.phonemizationLanguage == null &&
            alias.fallbackAliasId == null &&
            !routed(alias.id)
    }

    /**
     * Run [block] holding the lock [ensure] and [pick] hold: start-up and the
     * install hook end the Siwis stand-ins in it ([endSiwisStandIns]), whose
     * prune of the origins file keeps only the aliases it read, so a record
     * [ensure] writes meanwhile can't be lost (#365 L1).
     */
    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

    /**
     * The on-device voices that speak here, as themselves (not retired, not
     * a stand-in), best first: the voice table's, plus the grace period's
     * kept voices ([kept]), which may have no row. Siwis comes once per
     * language she still answers for ([siwisLanguages]), as a row of hers
     * in that language.
     */
    private suspend fun candidates(kept: Set<String>): List<VoiceMeta> {
        val rows = voiceDao.getAll().first().filter { it.engine != CloudApiVoiceCatalog.ENGINE }
        val grace = kept.mapNotNull { id -> rows.firstOrNull { it.id == id } ?: graceRows.firstOrNull { it.id == id } }
        val developer = showDeveloper()
        val (siwis, others) = (rows + grace).distinctBy { it.id }
            .filter { live(it.id) == it.id && works(it.id) && isOfferedVoice(it, developer, flavor) }
            .partition { it.id == ScreenReaderGrace.SIWIS }
        val siwisByLanguage = siwis.flatMap { row -> siwisLanguages().map { row.copy(languageCode = it) } }
        return (others + siwisByLanguage).sortedWith(EngineAliases.voiceOrder(languages()))
    }

    /**
     * Of [aliases], each that is its engine's last, with the engine's name
     * ([EngineAliases.soleOnSlot]), for the delete confirmation's sentence:
     * only where [ensure] would make a fresh alias and the Engines tab lists
     * the engine, where that sentence sends the user to uninstall it (#365
     * L2). A grace engine (Kitten, Kokoro) is on no Engines tab, so it gets
     * the plain confirmation.
     */
    suspend fun lastOnEngine(aliases: List<VoiceAlias>): Map<String, String> {
        val kept = graceKept() ?: return emptyMap()
        val origins = siwisOrigins()
        val remade = candidates(kept).mapNotNullTo(HashSet(), ::voiceSlot)
        val listed = EngineCatalog.visibleTo(showDeveloper(), flavor).mapTo(HashSet()) { it.name }
        return EngineAliases.soleOnSlot(aliases) { aliasSlot(it, origins) }
            .filterValues { it in remade && it.substringBefore('/') in listed }
            .mapValues { EngineAliases.slotName(it.value) }
    }

    /** This, as the Aliases page uses it. */
    val upkeep: EngineAliasUpkeep = object : EngineAliasUpkeep {
        override suspend fun ensure() {
            this@EngineAliasRepository.ensure()
        }

        override suspend fun lastOnEngine(aliases: List<VoiceAlias>) = this@EngineAliasRepository.lastOnEngine(aliases)
    }

    /** Start-up's [ensure] is done, or failed: readers stop waiting ([awaitStartup]). */
    fun startupDone() {
        if (startup.complete(Unit)) {
            // What STARTUP_WAIT_MS is set from.
            Log.i(TAG, "start-up's engine aliases ready ${SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()} ms after process start")
        }
    }

    /**
     * Wait for start-up's [ensure] ([startupDone]), at most [timeoutMs]. Never
     * from the main thread: the service's `onLoadLanguage` reads without it.
     */
    suspend fun awaitStartup(timeoutMs: Long = STARTUP_WAIT_MS) {
        if (withTimeoutOrNull(timeoutMs) { startup.await() } == null) {
            Log.w(TAG, "start-up's engine aliases not ready after $timeoutMs ms; reading without them")
        }
    }

    companion object {
        private const val TAG = "EngineAliases"

        /** The " 2" [EngineAliases.uniqueName] adds on a name clash. */
        private val NUMBERED = Regex(" \\d+$")

        /**
         * How long a reader waits for start-up's [ensure]. Measured on the
         * Pixel 6a (#357): 787 ms after process start on the first start after
         * a 1.3.4 upgrade with TalkBack on (the grace decision and its moves
         * included), 164 to 185 ms on later starts; this leaves a slow or busy
         * phone over six times that.
         */
        const val STARTUP_WAIT_MS = 5_000L

        /** The grace engines' voices, for a kept voice the voice table lacks. */
        private val graceRows: List<VoiceMeta> by lazy {
            KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices.filter { it.id == ScreenReaderGrace.SIWIS } +
                KokoroGermanVoiceCatalog.voices
        }
    }
}
