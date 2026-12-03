package app.marmalade.tts.data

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

/**
 * Who each language's primary alias is (#319): reads what
 * [PrimaryAliases.of] needs and stores the user's choices. Everything that
 * used to ask for "the primary alias" asks here.
 */
@Singleton
class PrimaryAliasRepository internal constructor(
    private val settings: SettingsRepository,
    aliasDao: VoiceAliasDao,
    mappingDao: AppAliasMappingDao,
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

    /** The primaries, followed through alias, routing and download changes. */
    val primaries: Flow<PrimaryAliases> = combine(
        settings.primaryPointers,
        aliasDao.getAll(),
        mappingDao.getAll(),
        signal.changes,
    ) { pointers, aliases, mappings, _ ->
        PrimaryAliases.of(
            pointers, aliases, mappings.mapTo(HashSet()) { it.aliasId }, home(),
            ::languageOf, { works(it.voiceId) }, { userLanguages(aliases) },
        )
    }

    suspend fun now(): PrimaryAliases = primaries.first()

    /**
     * Write down what is computed ([PrimaryAliases.settled]): at every start,
     * after an engine or pack install, and around an alias's save or delete.
     * This is also what migrates the one primary of older versions; until it
     * has run, [primaries] reads the old one the same way.
     */
    suspend fun settle() {
        val now = now()
        settings.updatePrimaryPointers { stored ->
            PrimaryAliases.settled(stored, now, ::languageOf, { works(it.voiceId) }) { userLanguages(now.ordered) }
        }
    }

    /** Make [aliasId] the primary of [language]. */
    suspend fun make(aliasId: String, language: String) {
        settle()
        settings.updatePrimaryPointers { PrimaryPointers(it.byLanguage.orEmpty() + (language to aliasId)) }
    }

    /**
     * Hand [language] on to the next alias that can be its primary
     * ([PrimaryAliases.successorOf]); the editor's switch turned off. False,
     * and nothing changed, when there is none.
     */
    suspend fun release(language: String): Boolean {
        val next = now().successorOf(language, ::languageOf) { works(it.voiceId) } ?: return false
        make(next.id, language)
        return true
    }

    /**
     * Whether the editor's "Primary for" switch can be turned off on [alias],
     * [language]'s primary (Max 2026-12-03): a cloud one can, if another alias
     * takes over ([release]); an on-device one can't, because a language with
     * an alias always has a primary, and a tap says to make another alias
     * primary instead.
     */
    fun canTurnOff(alias: VoiceAlias, language: String, now: PrimaryAliases): Boolean =
        PrimaryAliases.isCloud(alias) && now.successorOf(language, ::languageOf) { works(it.voiceId) } != null

    /** The languages the editor offers a switch for on [alias]: its own, or the user's for a multilingual cloud voice. */
    suspend fun offeredLanguages(alias: VoiceAlias, now: PrimaryAliases): Set<String> =
        languageOf(alias)?.let(::setOf)
            ?: (userLanguages(now.ordered) + now.byLanguage.keys).ifEmpty { setOf(now.home) }.toSortedSet()

    /** [alias]'s language (ISO-639-1), null for a multilingual cloud voice. */
    fun languageOf(alias: VoiceAlias): String? {
        if (PrimaryAliases.isCloud(alias)) return CloudApiVoiceCatalog.languageOf(alias.voiceId)
        // A voice this build doesn't know counts as the phone language's, so
        // its alias still gets its "has no voice" notice.
        return PrimaryAliases.onDeviceLanguageOf(live(alias.voiceId)) ?: home()
    }

    /**
     * The languages a multilingual cloud voice can be primary for: the
     * on-device aliases', the installed voices' and "Languages you speak",
     * as far as this build has an on-device voice for them (a language
     * without one is #320, undecided).
     */
    private suspend fun userLanguages(aliases: List<VoiceAlias>): Set<String> {
        val catalog = EngineCatalog.visibleTo(showDeveloper = false).flatMap { it.languageCodes }.mapTo(HashSet(), UserLanguages::code)
        val installed = voiceDao.getAll().first().filter { it.engine != CloudApiVoiceCatalog.ENGINE }
            .groupBy { VoiceForLanguage.languageOf(it.languageCode) }
            .filterValues { voices -> voices.any { works(it.id) } }.keys.filterNotNull()
        val ofAliases = aliases.filterNot(PrimaryAliases::isCloud).mapNotNull(::languageOf)
        return (ofAliases + installed + spokenByUser()).filterTo(sortedSetOf()) { it in catalog }
    }
}
