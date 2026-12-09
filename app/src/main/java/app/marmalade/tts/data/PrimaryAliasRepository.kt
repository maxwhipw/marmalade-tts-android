package app.marmalade.tts.data

import android.content.Context
import android.os.Looper
import android.util.Log
import app.marmalade.tts.R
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
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.io.File
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    /** The Kokoro voice an alias Siwis stands in for had ([ScreenReaderGrace.siwisOriginOf], #359). */
    private val siwisOrigin: (aliasId: String) -> String? = { null },
    /** The phone's language, or English ([LanguageRoute.localeLanguage]). */
    private val home: () -> String,
    /** "Languages you speak", as language codes. */
    private val spokenByUser: suspend () -> Set<String>,
    /** A copy's name, "%1$s · %2$s" ([copyName]): the string resource, in the phone's language. */
    private val copyPattern: () -> String = { "%1\$s · %2\$s" },
    /**
     * Present once [ensureOneLanguage] has run on this install, outside the
     * settings file, so a reset of that file ([SettingsCorruptionHandler])
     * doesn't run it again; null: none (tests).
     */
    private val oneLanguageMarker: File? = null,
    /**
     * Waits for start-up's automatic engine aliases ([EngineAliasRepository.awaitStartup],
     * #357), so [stored]'s first answer has them; nothing to wait for in tests.
     */
    private val engineAliasesReady: suspend () -> Unit = {},
    /** Whether this is the main thread, where [stored] never waits for [engineAliasesReady]. */
    private val onMainThread: () -> Boolean = { false },
    /** The phone's languages in its order, [home]'s first ([PrimaryAliases.phoneLanguages], #370). */
    private val phoneLanguages: () -> List<String> = { listOf(home()) },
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
        engineAliases: EngineAliasRepository,
        @ApplicationContext context: Context,
    ) : this(
        settings = settings,
        aliasDao = aliasDao,
        mappingDao = mappingDao,
        voiceDao = voiceDao,
        signal = signal,
        works = { emptyVoiceOf(it, files.get()) == null },
        live = { liveVoiceId(it, files.get()) },
        siwisOrigin = { ScreenReaderGrace.siwisOriginOf(files.get(), it) },
        home = route::localeLanguage,
        spokenByUser = { languages.languages.first().mapTo(LinkedHashSet(), UserLanguages::code) },
        copyPattern = { context.getString(R.string.alias_copy_name) },
        oneLanguageMarker = File(context.filesDir, ONE_LANGUAGE_MARKER),
        engineAliasesReady = { engineAliases.awaitStartup() },
        onMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        // Android's list with the process's own locale first, the one [home] is read from.
        phoneLanguages = { ScreenReaderGrace.phoneLocales().map { it.language } },
    )

    /**
     * The stored state, followed. Opening it costs about 60 ms on a Pixel 6a,
     * so system TTS keeps it open and asks [of] per request. Nothing is read
     * before every cloud alias has one language ([ensureOneLanguage]), nor,
     * off the main thread and for a few seconds at most, before start-up has
     * given each downloaded engine its alias ([engineAliasesReady], #357): a
     * screen reader's first binder calls after an update then see them. The
     * main thread never waits (system TTS's `onLoadLanguage` from the
     * service's `onCreate`, `CheckVoiceDataActivity`, the screens, whose flows
     * show the aliases as they are written).
     */
    val stored: Flow<StoredPrimaries> = flow {
        ensureOneLanguage()
        if (!onMainThread()) engineAliasesReady()
        emitAll(combine(settings.primaryPointers, aliasDao.getAll(), mappingDao.getAll(), ::StoredPrimaries))
    }

    /** The primaries, followed through alias, routing and download changes. */
    val primaries: Flow<PrimaryAliases> = combine(stored, signal.changes) { stored, _ -> of(stored) }

    suspend fun now(): PrimaryAliases = of(stored.first())

    /** The primaries of [stored], with the voices on the phone and its language as they are now. */
    suspend fun of(stored: StoredPrimaries): PrimaryAliases {
        // Asked per language below, and each answer stats files: once per alias
        // (a cloud alias and its copies share a voice, not a language).
        val languages = HashMap<String, String?>()
        val working = HashMap<String, Boolean>()
        return PrimaryAliases.of(
            stored.pointers, stored.aliases, stored.routes.mapTo(HashSet()) { it.aliasId }, home(),
            languageOf = { languages.getOrPut(it.id) { languageOf(it) } },
            works = { working.getOrPut(it.voiceId) { works(it.voiceId) } },
            userLanguages = { userLanguages(stored.aliases) },
            phoneLanguages = phoneLanguages(),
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
        // A cloud alias without its one language would lose its pointers here.
        ensureOneLanguage()
        settings.updatePrimaryPointers { stored ->
            val now = of(StoredPrimaries(stored, aliasDao.getAll().first(), mappingDao.getAll().first()))
            PrimaryAliases.settled(stored, now, ::languageOf, { works(it.voiceId) }) { userLanguages(now.ordered) }
        }
    }

    /** Make [aliasId] the primary of [language]. */
    suspend fun make(aliasId: String, language: String) {
        settle()
        settings.updatePrimaryPointers { it.copy(byLanguage = it.byLanguage.orEmpty() + (language to aliasId)) }
    }

    /**
     * The editor's switch turned off: [language]'s cloud primary steps down.
     * The first on-device alias that speaks the language takes its place, if
     * there is one; else the language has no primary, and it stays so, as a
     * cloud alias never becomes one by itself. False, and nothing changed,
     * where [canTurnOff] says no.
     */
    suspend fun release(language: String): Boolean {
        val now = now()
        val alias = now.byLanguage[language] ?: return false
        if (!canTurnOff(alias)) return false
        settle()
        settings.updatePrimaryPointers {
            if (it.byLanguage?.get(language) != alias.id) it else it.copy(byLanguage = it.byLanguage - language)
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
     * The language the editor offers a switch for on [alias]: its own, or on
     * a grace user's Siwis alias the one it is primary of.
     */
    fun offeredLanguage(alias: VoiceAlias, now: PrimaryAliases): String =
        now.languagesOf(alias.id).firstOrNull() ?: languageOf(alias)

    /**
     * [alias]'s language (ISO-639-1). Every alias speaks one (Max 2026-12-03
     * 22:00): an on-device one its voice's, a cloud one the language it was
     * given ([VoiceAlias.cloudLanguage]), else its one-language voice's, else
     * the phone's.
     */
    fun languageOf(alias: VoiceAlias): String {
        if (PrimaryAliases.isCloud(alias)) return alias.cloudLanguage ?: CloudApiVoiceCatalog.languageOf(alias.voiceId) ?: home()
        val live = live(alias.voiceId)
        // A grace user's Kokoro alias is in its own voice's language, not in
        // that of Siwis, who speaks for it (#267), also once start-up moved it
        // onto her (#359: the voice it had is recorded).
        val own = if (live == ScreenReaderGrace.SIWIS) {
            ScreenReaderGrace.languageOf(siwisOrigin(alias.id) ?: alias.voiceId)
        } else {
            PrimaryAliases.onDeviceLanguageOf(live)
        }
        // A voice this build doesn't know counts as the phone language's, so
        // its alias still gets its "has no voice" notice.
        return own ?: home()
    }

    /**
     * The languages a cloud alias primary before one language per alias was
     * primary for, when it was the single primary of 1.3.x: the on-device
     * aliases', the installed voices' and "Languages you speak", as far as
     * this build has an on-device voice for them.
     */
    private suspend fun userLanguages(aliases: List<VoiceAlias>): Set<String> {
        val catalog = cloudLanguages().toSet()
        val ofAliases = aliases.filterNot(PrimaryAliases::isCloud).map(::languageOf)
        return (ofAliases + installedLanguages() + spokenByUser()).filterTo(sortedSetOf()) { it in catalog }
    }

    /**
     * The languages a cloud alias can have: those the app can tell apart in
     * a text, its engines' (Max 2026-12-03, as "Languages you speak" offers),
     * even where the provider speaks more.
     */
    fun cloudLanguages(): List<String> =
        EngineCatalog.visibleTo(showDeveloper = false).flatMap { it.languageCodes }.map(UserLanguages::code).distinct().sorted()

    private val oneLanguage = Mutex()

    @Volatile
    private var hasOneLanguage = false

    /**
     * One language per alias (Max 2026-12-03 22:00), once per install: each
     * cloud alias from before it gets one. Who is primary is read first as
     * it was (a 1.3.x cloud primary for all the user's languages, an early
     * 2.0.0 one for the languages it was switched on for). A cloud alias
     * primary for several languages keeps the phone's (else the first) and
     * gets a copy per other language, "Nova · German", with its voice,
     * speed, effect and pause, and its fallback where that speaks the
     * language (else Automatic); each copy is its language's primary. App
     * routes stay on the original. Primary for one language: that one; for
     * none: its one-language voice's, else the phone's. Nothing anyone
     * hears changes. These three are Max's defaults, easy to change here.
     *
     * The pointers and [PrimaryPointers.oneLanguage] are written in one edit
     * after the aliases. A run cut off before that edit is picked up on the
     * next start: the original keeps the language that run gave it, and a
     * copy it already made is found again by its voice, language and place
     * just after the original (its name may read differently once the
     * phone's language changed), not made twice (#325 review L8). While Room
     * or DataStore fails here every read of [stored] fails with it, so system
     * TTS errors until a later start succeeds.
     *
     * Once per install, not once per settings file (R4 Fa L4): a reset of
     * that file clears [PrimaryPointers.oneLanguage], and running again then
     * read every copy as an alias of its own and gave it its voice's
     * language or the phone's ("Nova · German" became English). With
     * [oneLanguageMarker] there, the aliases keep their languages; the
     * pointers start over like the rest of the settings.
     */
    suspend fun ensureOneLanguage() {
        if (hasOneLanguage) return
        oneLanguage.withLock {
            if (hasOneLanguage) return
            settings.updatePrimaryPointers { pointers ->
                when {
                    pointers.oneLanguage -> pointers
                    oneLanguageMarker?.exists() == true -> pointers.copy(oneLanguage = true)
                    else -> splitCloudAliases(pointers)
                }
            }
            oneLanguageMarker?.let { marker ->
                runCatching { marker.createNewFile() }.onFailure { Log.w(TAG, "couldn't create ${marker.name}", it) }
            }
            hasOneLanguage = true
        }
    }

    /** [ensureOneLanguage]'s work, inside the pointers' edit; returns the pointers to store. */
    private suspend fun splitCloudAliases(pointers: PrimaryPointers): PrimaryPointers {
        val aliases = aliasDao.getAll().first()
        val routes = mappingDao.getAll().first()
        val cloud = aliases.filter(PrimaryAliases::isCloud)
        // Who is primary as it was: a cloud alias's language is its voice's, or none (multilingual).
        val asItWas: (VoiceAlias) -> String? = { if (PrimaryAliases.isCloud(it)) CloudApiVoiceCatalog.languageOf(it.voiceId) else languageOf(it) }
        val worksOf = { alias: VoiceAlias -> works(alias.voiceId) }
        val before = PrimaryAliases.of(
            pointers, aliases, routes.mapTo(HashSet()) { it.aliasId }, home(), asItWas, worksOf,
            userLanguages = { userLanguages(aliases) },
        )
        val byLanguage = PrimaryAliases.settled(pointers, before, asItWas, worksOf) { userLanguages(aliases) }
            .byLanguage.orEmpty().toMutableMap()
        val taken = aliases.mapTo(HashSet()) { it.name }
        // Copies given their language here, so a cut-off run's copy isn't handled again as an alias of its own.
        val copies = HashSet<String>()
        for (alias in cloud) {
            if (alias.id in copies) continue
            val languages = before.languagesOf(alias.id).filter { byLanguage[it] == alias.id }
            val after = alias.createdAt + 1..alias.createdAt + languages.size
            fun madeFor(language: String) = aliases.firstOrNull {
                it.id != alias.id && it.id !in copies && it.voiceId == alias.voiceId &&
                    it.phonemizationLanguage == language && it.createdAt in after
            }
            // Resumed: a cut-off run already made copies. Only then is the
            // original's stored language that run's choice; on a first run it
            // can be a value from before #209 (review N6), which is ignored.
            val resumed = languages.any { madeFor(it) != null }
            val own = when {
                languages.isEmpty() -> CloudApiVoiceCatalog.languageOf(alias.voiceId) ?: home()
                // A cut-off run's choice, kept even if the phone's language changed since.
                resumed && alias.phonemizationLanguage in languages -> alias.phonemizationLanguage!!
                home() in languages -> home()
                else -> languages.first()
            }
            aliasDao.upsert(alias.withLanguage(own))
            for ((n, language) in (languages - own).withIndex()) {
                val copy = madeFor(language)
                    ?: alias.copy(
                        id = VoiceAlias.newId(),
                        name = uniqueCopyName(alias.name, language, taken),
                        createdAt = alias.createdAt + n + 1,
                        fallbackAliasId = alias.fallbackAliasId?.takeIf { ref -> fallbackSpeaks(ref, language, aliases) },
                    ).also { taken += it.name }
                aliasDao.upsert(copy.withLanguage(language))
                copies += copy.id
                byLanguage[language] = copy.id
            }
        }
        return PrimaryPointers(byLanguage, oneLanguage = true)
    }

    /** Whether the fallback [ref] (an id, or a name from before v1.1) names an on-device alias of [language]. */
    private fun fallbackSpeaks(ref: String, language: String, aliases: List<VoiceAlias>): Boolean {
        val fallback = aliases.firstOrNull { it.id == ref } ?: aliases.firstOrNull { it.name == ref } ?: return false
        return !PrimaryAliases.isCloud(fallback) && languageOf(fallback) == language
    }

    /**
     * [copyName] if no alias in [taken] has it, else with " 2", " 3" …, the
     * alias's name cut to keep the whole within an alias name's length.
     */
    fun uniqueCopyName(name: String, language: String, taken: Set<String>): String =
        copyName(name, language).takeIf { it !in taken }
            ?: generateSequence(2) { it + 1 }.map { n -> copyName(name, language, reserve = " $n".length) + " $n" }.first { it !in taken }

    /** The languages of the on-device voices that can speak here. */
    private suspend fun installedLanguages(): List<String> =
        voiceDao.getAll().first().filter { it.engine != CloudApiVoiceCatalog.ENGINE }
            .groupBy { VoiceForLanguage.languageOf(it.languageCode) }
            .filterValues { voices -> voices.any { works(it.id) } }.keys.filterNotNull()

    /**
     * A cloud alias's copy for another language: "Nova · German", the
     * language named in the phone's language (Max 2026-12-03), the alias's
     * name cut to keep it within an alias name's length.
     */
    fun copyName(name: String, language: String, ui: Locale = Locale.getDefault(), reserve: Int = 0): String {
        val languageName = Locale.forLanguageTag(language).getDisplayLanguage(ui).replaceFirstChar { it.titlecase(ui) }
        val pattern = copyPattern()
        val room = VoiceAlias.MAX_NAME_LENGTH - reserve - pattern.format("", languageName).length
        return pattern.format(name.take(room.coerceAtLeast(1)).trimEnd(), languageName)
    }

    companion object {
        private const val TAG = "PrimaryAliases"

        /** [oneLanguageMarker]'s name, in `filesDir`. */
        const val ONE_LANGUAGE_MARKER = "one-language-per-alias"
    }
}
