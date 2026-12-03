package app.marmalade.tts.data

import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.lang.UserLanguageRepository
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.lang.VoiceForLanguage
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** What the primaries are computed from ([PrimaryAliasRepository.of]), as stored; [aliases] oldest first. */
data class StoredPrimaries(
    val pointers: PrimaryPointers,
    val aliases: List<VoiceAlias>,
    val routes: List<AppAliasMapping>,
)

/**
 * Who each language's primary alias is (#319): reads what
 * [PrimaryAliases.of] needs and stores the user's choices. Everything that
 * used to ask for "the primary alias" asks here.
 */
@Singleton
class PrimaryAliasRepository internal constructor(
    private val settings: SettingsRepository,
    private val aliasDao: VoiceAliasDao,
    private val mappingDao: AppAliasMappingDao,
    private val voiceDao: VoiceMetaDao,
    signal: EngineFilesSignal,
    /** Whether a voice can speak here ([emptyVoiceOf]). */
    private val works: (voiceId: String) -> Boolean,
    /** The voice that speaks for an id ([liveVoiceId]). */
    private val live: (voiceId: String) -> String,
    /** The phone's language, or English ([LanguageRoute.localeLanguage]). */
    private val home: () -> String,
    /** "Languages you speak", as language codes. */
    private val spokenByUser: suspend () -> Set<String>,
) {

    @Inject
    constructor(
        settings: SettingsRepository,
        aliasDao: VoiceAliasDao,
        mappingDao: AppAliasMappingDao,
        voiceDao: VoiceMetaDao,
        signal: EngineFilesSignal,
        files: EngineFilesDir,
        route: LanguageRoute,
        languages: UserLanguageRepository,
    ) : this(
        settings = settings,
        aliasDao = aliasDao,
        mappingDao = mappingDao,
        voiceDao = voiceDao,
        signal = signal,
        works = { emptyVoiceOf(it, files.get()) == null },
        live = { liveVoiceId(it, files.get()) },
        home = route::localeLanguage,
        spokenByUser = { languages.languages.first().mapTo(LinkedHashSet(), UserLanguages::code) },
    )

    /**
     * The stored state, followed. Opening it costs about 60 ms on a Pixel 6a,
     * so system TTS keeps it open and asks [of] per request.
     */
    val stored: Flow<StoredPrimaries> =
        combine(settings.primaryPointers, aliasDao.getAll(), mappingDao.getAll(), ::StoredPrimaries)

    /** The primaries, followed through alias, routing and download changes. */
    val primaries: Flow<PrimaryAliases> = combine(stored, signal.changes) { stored, _ -> of(stored) }

    suspend fun now(): PrimaryAliases = of(stored.first())

    /** The primaries of [stored], with the voices on the phone and its language as they are now. */
    suspend fun of(stored: StoredPrimaries): PrimaryAliases {
        // Asked per language below, and each answer stats files: once per voice.
        val languages = HashMap<String, String?>()
        val working = HashMap<String, Boolean>()
        return PrimaryAliases.of(
            stored.pointers, stored.aliases, stored.routes.mapTo(HashSet()) { it.aliasId }, home(),
            languageOf = { languages.getOrPut(it.voiceId) { languageOf(it) } },
            works = { working.getOrPut(it.voiceId) { works(it.voiceId) } },
            userLanguages = { userLanguages(stored.aliases) },
        )
    }

    /**
     * Write down what is computed ([PrimaryAliases.settled]): at every start,
     * after an engine or pack install, and around an alias's save or delete.
     * This is also what migrates the one primary of older versions; until it
     * has run, [primaries] reads the old one the same way. The aliases are
     * read inside the edit, so a choice made at the same moment isn't judged
     * by the list from before it.
     */
    suspend fun settle() {
        settings.updatePrimaryPointers { stored ->
            val now = of(StoredPrimaries(stored, aliasDao.getAll().first(), mappingDao.getAll().first()))
            PrimaryAliases.settled(stored, now, ::languageOf, { works(it.voiceId) }) { userLanguages(now.ordered) }
        }
    }

    /** Make [aliasId] the primary of [language]. */
    suspend fun make(aliasId: String, language: String) {
        settle()
        settings.updatePrimaryPointers {
            PrimaryPointers(it.byLanguage.orEmpty() + (language to aliasId), turnedOff = it.turnedOff - language)
        }
    }

    /**
     * The editor's switch turned off: [language]'s cloud primary steps down.
     * The first on-device alias that speaks the language takes its place, if
     * there is one; else the language has no primary, and it stays so
     * ([PrimaryPointers.turnedOff]). False, and nothing changed, where
     * [canTurnOff] says no.
     */
    suspend fun release(language: String): Boolean {
        val now = now()
        val alias = now.byLanguage[language] ?: return false
        if (!canTurnOff(alias)) return false
        settle()
        settings.updatePrimaryPointers {
            if (it.byLanguage?.get(language) != alias.id) it
            else PrimaryPointers(it.byLanguage - language, turnedOff = it.turnedOff + (language to alias.id))
        }
        settle()
        return true
    }

    /**
     * Whether the editor's "Primary for" switch can be turned off on [alias],
     * a primary. An on-device one can't: a language with an alias always has
     * a primary, and a tap says to make another alias primary instead (Max
     * 2026-12-03). A cloud one can, unless nothing on the phone could speak
     * without it.
     */
    suspend fun canTurnOff(alias: VoiceAlias): Boolean = PrimaryAliases.isCloud(alias) &&
        (aliasDao.getAll().first().any { !PrimaryAliases.isCloud(it) && works(it.voiceId) } || installedLanguages().isNotEmpty())

    /**
     * The languages the editor offers a switch for on [alias]: its own (and,
     * on a grace user's Siwis alias, the one it is primary of), or the user's
     * for a multilingual cloud voice.
     */
    suspend fun offeredLanguages(alias: VoiceAlias, now: PrimaryAliases): Set<String> =
        languageOf(alias)?.let { now.languagesOf(alias.id).toSet().ifEmpty { setOf(it) } }
            ?: (userLanguages(now.ordered) + now.byLanguage.keys).ifEmpty { setOf(now.home) }.toSortedSet()

    /** [alias]'s language (ISO-639-1), null for a multilingual cloud voice. */
    fun languageOf(alias: VoiceAlias): String? {
        if (PrimaryAliases.isCloud(alias)) return CloudApiVoiceCatalog.languageOf(alias.voiceId)
        val live = live(alias.voiceId)
        // A grace user's Kokoro alias is in its own voice's language, not in
        // that of Siwis, who speaks for it (#267).
        val own = if (live == ScreenReaderGrace.SIWIS) ScreenReaderGrace.languageOf(alias.voiceId) else PrimaryAliases.onDeviceLanguageOf(live)
        // A voice this build doesn't know counts as the phone language's, so
        // its alias still gets its "has no voice" notice.
        return own ?: home()
    }

    /**
     * The languages a multilingual cloud voice can be primary for: the
     * on-device aliases', the installed voices' and "Languages you speak",
     * as far as this build has an on-device voice for them (a language
     * without one is #320, undecided).
     */
    private suspend fun userLanguages(aliases: List<VoiceAlias>): Set<String> {
        val catalog = EngineCatalog.visibleTo(showDeveloper = false).flatMap { it.languageCodes }.mapTo(HashSet(), UserLanguages::code)
        val ofAliases = aliases.filterNot(PrimaryAliases::isCloud).mapNotNull(::languageOf)
        return (ofAliases + installedLanguages() + spokenByUser()).filterTo(sortedSetOf()) { it in catalog }
    }

    /** The languages of the on-device voices that can speak here. */
    private suspend fun installedLanguages(): List<String> =
        voiceDao.getAll().first().filter { it.engine != CloudApiVoiceCatalog.ENGINE }
            .groupBy { VoiceForLanguage.languageOf(it.languageCode) }
            .filterValues { voices -> voices.any { works(it.id) } }.keys.filterNotNull()
}
