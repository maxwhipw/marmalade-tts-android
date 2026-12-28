package app.marmalade.tts.service

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.preprocessing.ReadableText
import java.lang.Character.UnicodeScript

/** Who speaks: an alias, or a voice no alias uses. */
internal sealed interface Speaker {
    data class OfAlias(val alias: VoiceAlias) : Speaker

    /**
     * @property like     the alias whose speed, effect and pause it speaks with; null: 1.0x and dry.
     * @property anyLanguage a screen-reader grace user's kept voice standing in
     *   for any language: it reads the text's own (#306 L10).
     */
    data class OfVoice(val voiceId: String, val name: String, val like: VoiceAlias?, val anyLanguage: Boolean = false) : Speaker

    /**
     * Nobody on the phone may read the text: no on-device voice at all, and
     * it isn't a cloud voice's (Max 2026-12-03, #325); or an app routed to a
     * cloud alias sent text clearly in a language nobody speaks (Max
     * 2026-12-04, #327). Quiet, with #295's "couldn't read some text"; a
     * screen reader hears #327's line.
     */
    data object Nobody : Speaker
}

/** One system-TTS request, as far as choosing who speaks needs it. */
internal data class SpeechAsk(
    val text: String,
    /** The app's own alias: the one the user routed it to, else the one it picked by name (#343). */
    val appAlias: VoiceAlias? = null,
    /** The request's language and country as Android sends them (ISO-639-1 or -3). */
    val language: String? = null,
    val country: String? = null,
    /** The text may be an app's that the user keeps on the phone, so no cloud voice gets it (#472). */
    val onDeviceOnly: Boolean = false,
)

/**
 * [SpeakerResolver]'s answer.
 *
 * @property language  the text's language.
 * @property standsFor the alias [speaker] speaks for because it has no voice: the silent notice names both (#302).
 * @property empty     the alias asked for has no voice and nobody stands in: it speaks, fails, and gets "has no voice".
 * @property unreachable the cloud alias asked for is offline and no voice of [language] stands in for it
 *   (#335 B2): [speaker] is row e's stand-in, or the cloud alias itself when there is none.
 * @property unreadLanguage for [Speaker.Nobody]: the language Latin-letter text is clearly in
 *   ([SpeakerResolver.MIN_EVIDENCE_LETTERS]), which #295's notice names (#354 F1); null when the
 *   text doesn't say, or its letters say it themselves ([app.marmalade.tts.lang.UnreadLanguage]).
 */
internal data class SpeakerChoice(
    val speaker: Speaker,
    val language: String,
    val standsFor: VoiceAlias? = null,
    val empty: VoiceAlias? = null,
    val unreachable: VoiceAlias? = null,
    val unreadLanguage: String? = null,
)

/**
 * Who says a spoken line ([SpeakerResolver.noVoiceLine], [SpeakerResolver.unavailableLine]),
 * and the request it speaks: [ask]'s text is the line, in [choice]'s language.
 * [ifCloudFails]: who says it instead when a cloud voice fails (its own
 * line, in its language); null: nobody, and it ends quietly.
 */
internal class LineChoice(val choice: SpeakerChoice, val ask: SpeechAsk, val ifCloudFails: () -> LineChoice? = { null })

/**
 * Everyday Dutch words that are no words of English, German, French, Spanish,
 * Italian or Portuguese: the detection table has no Dutch, so it takes some
 * Dutch text for English or German. [DUTCH_NOT_ENGLISH]: more of them, which
 * only tell Dutch from English.
 */
private val DUTCH_WORDS = setOf(
    "het", "een", "ik", "niet", "voor", "ook", "maar", "naar", "zijn", "deze", "wordt", "heeft", "hebben", "bij", "uit",
    "geen", "mijn", "moet", "waar", "kunnen", "vandaag", "nog", "zal", "aan", "dat", "wel", "veel", "omdat", "jij", "gaat",
)
private val DUTCH_NOT_ENGLISH = setOf("de", "van", "en", "te", "je")

/**
 * Who speaks one system-TTS request (#319). The only place that decides it;
 * built per request from what is on the phone now.
 *
 * **Who is asked** ([choose]; the first that applies):
 *  1. The app's own alias: the one the user routed it to, else the one it
 *     named (#343: apps see aliases; the service drops a name Android
 *     stamped on as our default, and any name that is no alias). Unclear or short text (a name) always stays with
 *     it, ahead of the request's language, which Android stamps on by itself.
 *     Text with no letters of its language's scripts, and no Latin ones, is
 *     clearly not its language however short ([ruledOut], Max 2026-12-05):
 *     it is the language those letters are of, if the user has a voice of
 *     it, else for a cloud alias nobody's, and an on-device one keeps it
 *     (its voice reads none of it: #295 keeps it quiet).
 *     Text clearly in a language it doesn't speak ([clearLanguage]) goes on to
 *     rows 3 and 4 for that language, and stays with an on-device alias when
 *     nobody speaks it (Max 2026-12-03); a cloud alias never reads it:
 *     [Speaker.Nobody] (Max 2026-12-04, #327). From an on-device alias it never goes to a cloud one
 *     ([mayReachCloud]): the first on-device alias of the language takes it
 *     instead of a cloud primary. Letters its voice can't read go to an on-device primary
 *     whose voice reads them.
 *  (2, a voice the app picked by name, went with #343: apps pick aliases now,
 *  which row 1 takes. The numbers are kept, as code and tests cite them.)
 *  3. The primary of the text's language ([languageOfText]: the one it is
 *     clearly in, else the request's, else the phone's).
 *  4. With no alias in it: an installed on-device voice of it, then a grace
 *     user's Siwis for a language she reads (her alias if there is one).
 *  5. Otherwise the language's stand-in ([standInFor], #370): one voice for
 *     all of a language's text, short or long, which stays in its own
 *     language (the choice's, for the notices and lines). Never a cloud one: the text
 *     isn't in a language it is primary for (rows 3 and 4 had it), and a
 *     cloud voice is never a fallback (Max 2026-12-03, #325).
 *  6. Nobody reads the letters: the phone language's on-device primary, or
 *     that place's taker, else another on-device primary, else an installed
 *     on-device voice, and #295 keeps it quiet. Never a cloud voice: with no
 *     on-device voice at all, [Speaker.Nobody].
 *
 * **Who stands in** when the one asked can't speak ([standIn]), never a cloud
 * voice (Max 2026-12-02):
 *  a. its own offline fallback, if it works and speaks the language;
 *  b. the language's primary if on-device, else the first working on-device
 *     alias in the list that speaks it;
 *  c. an installed voice that speaks it (an engine's default), or Siwis;
 *  d. for an on-device alias: the language's stand-in ([standInFor], row 5's),
 *     else another on-device primary, then a grace user's kept voice;
 *  e. for a cloud alias, in a language no on-device voice speaks (#320): its
 *     picked fallback, whatever it speaks, else who speaks the phone's
 *     language (rows b and c), else the first working on-device alias in the
 *     list, else an installed voice: the first that reads the letters, or the
 *     first of the aliases, which #295 then keeps quiet.
 * Each of a to c must read the text's letters.
 *
 * @param works whether a voice id can speak here ([app.marmalade.tts.data.emptyVoiceOf]); true for cloud voices.
 * @param live  a voice id's live one ([app.marmalade.tts.data.liveVoiceId]).
 * @param installed what system TTS lists; a file scan, so asked at most once and only off the common path.
 * @param offline whether Android reports no network.
 * @param listed  whether apps are told of an on-device voice (a live id): [AppVoices] lists its alias. A
 *   stand-in is only one of those, so the voice apps are told reads (#370).
 */
internal class SpeakerResolver(
    private val primaries: PrimaryAliases,
    private val languageOf: (VoiceAlias) -> String?,
    private val works: (voiceId: String) -> Boolean,
    private val live: (voiceId: String) -> String,
    installed: () -> List<VoiceMeta>,
    private val route: LanguageRoute,
    private val offline: () -> Boolean,
    private val listed: (liveVoiceId: String) -> Boolean = { true },
) {
    private val advertised by lazy(LazyThreadSafetyMode.NONE, installed)
    private val home get() = primaries.home

    fun choose(ask: SpeechAsk): SpeakerChoice {
        // 1
        ask.appAlias?.let { return routed(it, ask) }
        // 3 and 4
        val inText = languageOfText(ask, voicelessToo = true)
        val language = inText.code
        ofLanguage(language, ask, cloudToo = !ask.onDeviceOnly)?.let { return it }
        // 5: the stand-in reads it with its own voice; the text stays in its own language (#370).
        standInFor(language, ask.text)?.let { (_, alias) -> return asked(alias, ask, language) }
        // 6: never a cloud voice (Max 2026-12-03, #325)
        val ofHome = primaries.byLanguage[home]?.takeUnless(::isCloud)
            ?: primaries.ordered.firstOrNull { !isCloud(it) && languageOf(it) == home && speaks(it) }
        val probable = ofHome ?: primaries.ordered.firstOrNull { it.id in primaries.ids && !isCloud(it) }
        if (probable != null) return asked(probable, ask, language)
        anyInstalledVoice(ask)?.let { return SpeakerChoice(Speaker.OfVoice(it, it, like = null), language) }
        // Only cloud aliases, and the text is in no language they are primary for (or none is a primary).
        if (primaries.ordered.isNotEmpty()) return nobody(language, ask.text, clear = inText.clear)
        // No alias and no on-device voice at all (setup unfinished): it fails, and the engine-missing notice says so.
        val voice = advertised.firstOrNull { it.engine != CloudApiVoiceCatalog.ENGINE }?.id ?: PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID
        return SpeakerChoice(Speaker.OfVoice(voice, voice, like = null), language)
    }

    /**
     * Who tells a screen reader that nothing in [ask]'s text, in [textLanguage],
     * can be read here (#327, Max 2026-12-04), and in which language; null:
     * nobody, and it stays quiet with #295's notice.
     *
     * The phone language's primary, on-device or cloud, in its language; else
     * the first primary in the list, on-device before cloud, in its own (Max,
     * decided on #327). Each only in a language [lineIn] has the line in, and
     * only if it can speak now: an on-device voice that works and reads the
     * line, a cloud one online or, offline, with an on-device stand-in that
     * speaks its language and reads the line (rows a to c; the same stands
     * in if it fails online, else the first on-device voice that has the
     * line, in its own, review F4). A cloud voice gets only the line, never
     * the user's text.
     *
     * Nobody when the text's language ([textLanguage], or the one the text
     * itself says) has a voice set up that reads it (rows 3 and 4 would find
     * one): it couldn't speak this time (offline, or its voice is gone), which
     * the line wouldn't tell right; its own notices do.
     */
    fun noVoiceLine(ask: SpeechAsk, textLanguage: String, lineIn: (language: String) -> String?): LineChoice? {
        if (hasVoiceSetUp(textLanguage, ask) || hasVoiceSetUp(languageOfText(ask).code, ask)) return null
        return lineSayer(lineIn)
    }

    /**
     * Who tells a screen reader that [cloud], the alias asked for text in
     * [language], can't be reached (offline, or its call failed) and no voice
     * on the phone reads the text's letters (#335 B2, Max 2026-12-05):
     * "TalkBack requested a language whose online voice isn't available".
     * Null when one does ([hasFallback]: it reads the text as ever), or
     * nobody can say the line. Said as #327's line is ([lineSayer]), never by
     * [cloud] itself.
     */
    fun unavailableLine(cloud: VoiceAlias, ask: SpeechAsk, language: String, lineIn: (language: String) -> String?): LineChoice? {
        if (hasFallback(cloud, ask, language)) return null
        return lineSayer(lineIn, except = cloud)
    }

    /**
     * Whether someone reads [ask]'s text for [cloud] when it can't be
     * reached, so no line is due: its stand-in ([standIn], rows a to e), if
     * it reads the letters. A voice of [language], the fallback the user
     * picked whatever its language (review F2), or any voice here, accent
     * and all (review F1, decided by Max 2026-12-05: "if they have the
     * German offline voice it should just read"; never leave a
     * screen-reader user stuck when some voice could read it).
     */
    private fun hasFallback(cloud: VoiceAlias, ask: SpeechAsk, language: String, instead: Speaker? = standIn(cloud, ask, language)): Boolean =
        instead != null && readsAny(instead, ask.text)

    /** Whether [speaker]'s voice reads the letters most of [text] is in. */
    private fun readsAny(speaker: Speaker, text: String): Boolean = when (speaker) {
        is Speaker.OfAlias -> reads(speaker.alias, text)
        is Speaker.OfVoice -> live(speaker.voiceId).let { ReadableText.readsLetters(mainScripts(text), it.substringBefore(':'), it) }
        Speaker.Nobody -> false
    }

    /**
     * Who says a line, in which language ([noVoiceLine]'s order: the phone
     * language's primary, then the primaries on-device first), [except] that
     * alias, and only on-device ones with [onDevice]; null: nobody can.
     */
    private fun lineSayer(lineIn: (language: String) -> String?, except: VoiceAlias? = null, onDevice: Boolean = false): LineChoice? {
        val main = primaries.ordered.filter { it.id in primaries.ids }.sortedBy(::isCloud)
        val candidates = (
            listOfNotNull(primaries.byLanguage[home]?.let { home to it }) +
                main.flatMap { alias -> primaries.languagesOf(alias.id).map { it to alias } }
            ).filter { it.second.id != except?.id && !(onDevice && isCloud(it.second)) }
        for ((language, alias) in candidates) {
            val line = lineIn(language) ?: continue
            if (!isCloud(alias) && !(speaks(alias) && reads(alias, line))) continue
            val lineAsk = SpeechAsk(line, language = language)
            if (!isCloud(alias)) return LineChoice(SpeakerChoice(Speaker.OfAlias(alias), language), lineAsk)
            // A cloud one's stand-in says the line in its language; offline with none, the next candidate does.
            val inItsOwn = { inItsLanguage(alias, lineAsk, language)?.let { LineChoice(SpeakerChoice(it, language), lineAsk) } }
            if (offline()) return inItsOwn() ?: continue
            // Failing online with none, the first on-device voice that has the line, never silence (review F4).
            return LineChoice(SpeakerChoice(Speaker.OfAlias(alias), language), lineAsk) {
                inItsOwn() ?: lineSayer(lineIn, except, onDevice = true)
            }
        }
        return null
    }

    /**
     * The language [choice]'s voice reads [ask]'s text in without speaking it
     * (#334, Max 2026-12-05), for the download hint; null when there's none.
     * The text is clearly ([clearLanguage], the same evidence rule) in a
     * language other than that of the voice that reads it, in letters that
     * voice reads (a Japanese voice reads Latin, an English one no kana: text
     * it can't read isn't read, and #295's notice covers it), and no alias (a
     * cloud one, or one whose voice is gone, included) or installed voice
     * speaks that language. Any language the detector names counts, English
     * included (#339, Max 2026-12-05: "a lot of our users are non-native
     * English speakers"); whether this build has an engine for it is the
     * notice's question ([SpeechNotices.offerFor]). Who speaks doesn't change:
     * this only asks. A screen-reader grace user's any-language voice reads
     * the text's own language, so it gets none, and nobody reading gets none.
     */
    fun downloadHint(ask: SpeechAsk, choice: SpeakerChoice): String? {
        val reader = when (val speaker = choice.speaker) {
            Speaker.Nobody -> return null
            is Speaker.OfAlias -> languageOf(speaker.alias)
            is Speaker.OfVoice -> if (speaker.anyLanguage) return null else PrimaryAliases.onDeviceLanguageOf(live(speaker.voiceId))
        } ?: home
        if (choice.empty != null) return null
        val language = clearLanguage(ask.text, reader)
        if (language == reader || !readsAny(choice.speaker, ask.text)) return null
        if (primaries.ordered.any { languageOf(it) == language } || hasVoiceFor(language, ask)) return null
        return language
    }

    /** Whether the user has a voice for [language] that reads [ask]'s letters: rows 3 and 4 would find one. */
    private fun hasVoiceSetUp(language: String, ask: SpeechAsk): Boolean {
        if (!isWrittenIn(language, ask.text)) return false
        val primary = primaries.byLanguage[language] ?: return installedVoice(language, ask, like = null, prefer = emptyList()) != null
        return mayRead(primary, ask.text)
    }

    /** Row 1: [own], the calling app's alias, or who takes over from it. */
    private fun routed(own: VoiceAlias, ask: SpeechAsk): SpeakerChoice {
        val ownLanguage = languageOf(own)
        var language = ownLanguage?.let { clearLanguage(ask.text, it) }
        if (language != null && language == ownLanguage && ruledOut(language, ask.text)) {
            // Letters its language is never written in: clearly not its, even short (Max 2026-12-05, #335).
            language = scriptLanguage(ask)
                ?: if (isCloud(own)) return SpeakerChoice(Speaker.Nobody, languageOfText(ask).code) else language
        }
        if (language == null || keeps(own, language)) {
            if (!reads(own, ask.text)) {
                standInFor(null, ask.text, except = own)?.let { (its, alias) -> return asked(alias, ask, its) }
            }
            // For its stand-in: the request's language where nobody else speaks the alias's own.
            val its = language?.takeIf { (!isCloud(own) && speaks(own)) || inItsLanguage(own, ask, it) != null }
            return asked(own, ask, its ?: languageOfText(ask).code)
        }
        ofLanguage(language, ask, cloudToo = mayReachCloud(own))?.let { return if (speaks(own)) it else it.copy(standsFor = own) }
        // A cloud alias never reads clearly other-language text nobody speaks,
        // nor does its fallback (Max 2026-12-04, #327): "the English cloud
        // alias must NOT read it".
        if (isCloud(own)) return nobody(language, ask.text, clear = true)
        return asked(own, ask, language)
    }

    /** [Speaker.Nobody] for text in [language], which [clear] says the text itself is in ([SpeakerChoice.unreadLanguage]). */
    private fun nobody(language: String, text: String, clear: Boolean) =
        SpeakerChoice(Speaker.Nobody, language, unreadLanguage = language.takeIf { clear && mainScripts(text) == LATIN })

    /**
     * Whether a routed alias keeps text clearly in [language]: it speaks it.
     * Every alias speaks one language, a cloud one too (Max 2026-12-03 22:00),
     * so a routed cloud alias hands such text on like an on-device one. A
     * grace user's Siwis alias keeps what she reads, as it did.
     */
    private fun keeps(routed: VoiceAlias, language: String): Boolean =
        languageOf(routed) == language ||
            live(routed.voiceId) == ScreenReaderGrace.SIWIS && language in ScreenReaderGrace.SIWIS_LANGUAGES

    /**
     * Whether text of an app routed to [routed] may be handed to a cloud
     * primary of its language. Not from an on-device alias: a cloud primary
     * carried over from 1.3.x became one without a new tap, so text that
     * stays on the phone today would leave it after an update. Max's ruling
     * (2026-12-03 21:43), asked whether such text should ever go to a cloud
     * voice: "Yeah, that would, I agree with the head on that." (never).
     */
    private fun mayReachCloud(routed: VoiceAlias): Boolean = isCloud(routed)

    /**
     * Rows 3 and 4: the primary of [language], else an installed voice of it;
     * null when there's neither, or it can't read the letters. Without
     * [cloudToo] the first on-device alias of the language takes a cloud
     * primary's place.
     */
    private fun ofLanguage(language: String, ask: SpeechAsk, cloudToo: Boolean = true): SpeakerChoice? {
        val primary = primaries.byLanguage[language]?.let {
            if (cloudToo || !isCloud(it)) it else firstOnDevice(primaries.ordered, language, ask)
        }
        if (!isWrittenIn(language, ask.text)) return null
        if (primary != null) {
            if (!mayRead(primary, ask.text)) return null
            return asked(primary, ask, language).let { choice ->
                // The alias the user made primary has no voice, and the next one speaks for it.
                if (choice.standsFor == null && choice.empty == null) choice.copy(standsFor = primaries.replaced[language]) else choice
            }
        }
        val main = primaries.main
        val voice = installedVoice(language, ask, like = main, prefer = listOfNotNull(main)) ?: return null
        // The user's main alias has no voice and no alias of theirs speaks this: the voice speaks for it.
        return SpeakerChoice(voice, language, standsFor = main?.takeUnless(::speaks))
    }

    /** [alias] speaks, or its stand-in does. */
    private fun asked(alias: VoiceAlias, ask: SpeechAsk, language: String): SpeakerChoice {
        if (isCloud(alias)) {
            if (!offline()) return SpeakerChoice(Speaker.OfAlias(alias), language)
            // No network: straight to the fallback, with no notice (Max 2026-12-02).
            val instead = standIn(alias, ask, language)
            val unreachable = alias.takeUnless { hasFallback(it, ask, language, instead) }
            return SpeakerChoice(instead ?: Speaker.OfAlias(alias), language, unreachable = unreachable)
        }
        if (speaks(alias)) return SpeakerChoice(Speaker.OfAlias(alias), language)
        val instead = standIn(alias, ask, language)
        return if (instead != null) SpeakerChoice(instead, language, standsFor = alias)
        else SpeakerChoice(Speaker.OfAlias(alias), language, empty = alias)
    }

    /** Rows a to e of the class comment: who speaks for [alias], always on-device; null: nobody. */
    fun standIn(alias: VoiceAlias, ask: SpeechAsk, language: String): Speaker? {
        // A cloud alias asked in a language no on-device voice speaks: as before #319 (#320).
        if (!(isCloud(alias) && languageIsForeign(ask))) inItsLanguage(alias, ask, language)?.let { return it }
        if (isCloud(alias)) {
            val picked = pickedFallback(alias)
            if (picked != null && reads(picked, ask.text)) return Speaker.OfAlias(picked)
            inItsLanguage(alias, ask, home)?.let { return it }
            val onDevice = (listOfNotNull(picked, primaries.byLanguage[home]) + primaries.ordered).filter { !isCloud(it) && speaks(it) }
            return (onDevice.firstOrNull { reads(it, ask.text) } ?: onDevice.firstOrNull())?.let(Speaker::OfAlias)
                ?: anyInstalledVoice(ask)?.let { Speaker.OfVoice(it, nameOf(it), like = alias) }
        }
        val others = primaries.byLanguage.values.filter { it.id != alias.id && !isCloud(it) && speaks(it) }
        (standInFor(language, ask.text, except = alias)?.second ?: others.firstOrNull { it.id == primaries.main?.id } ?: others.firstOrNull())
            ?.let { return Speaker.OfAlias(it) }
        return MarmaladeTtsService.graceStandIn(language, advertised, works)
            ?.let { Speaker.OfVoice(it.id, it.displayName, like = alias, anyLanguage = true) }
    }

    /** An on-device voice for text whose language has none: English's default, else the first. */
    private fun anyInstalledVoice(ask: SpeechAsk): String? = advertised.filter { it.engine != CloudApiVoiceCatalog.ENGINE }.let { voices ->
        MarmaladeTtsService.englishDefaultVoiceId(null, ask.country, voices) ?: voices.firstOrNull()?.id
    }

    private fun nameOf(voiceId: String): String = advertised.firstOrNull { it.id == voiceId }?.displayName ?: voiceId

    /** Rows a to c: who else speaks [language] for [alias]. */
    private fun inItsLanguage(alias: VoiceAlias, ask: SpeechAsk, language: String): Speaker? {
        val candidates = listOfNotNull(pickedFallback(alias), primaries.byLanguage[language]) + primaries.ordered
        return firstOnDevice(candidates.filter { it.id != alias.id }, language, ask)?.let(Speaker::OfAlias)
            ?: installedVoice(language, ask, like = alias, prefer = listOfNotNull(alias, primaries.main))
    }

    /** The first of [aliases] whose on-device voice works, speaks [language] and reads the letters. */
    private fun firstOnDevice(aliases: List<VoiceAlias>, language: String, ask: SpeechAsk): VoiceAlias? =
        firstOnDevice(aliases, language, ask.text)

    private fun firstOnDevice(aliases: List<VoiceAlias>, language: String, text: String): VoiceAlias? =
        aliases.firstOrNull {
            !isCloud(it) && (languageOf(it) == language || primaries.byLanguage[language]?.id == it.id) && speaks(it) && reads(it, text)
        }

    /** The alias's own offline fallback, when it can speak here. */
    private fun pickedFallback(alias: VoiceAlias): VoiceAlias? = alias.fallbackAliasId
        // The editor stored the fallback's name instead of its id until v1.1.0.
        ?.let { ref -> primaries.ordered.firstOrNull { it.id == ref } ?: primaries.ordered.firstOrNull { it.name == ref } }
        ?.takeIf { it.id != alias.id && !isCloud(it) && speaks(it) }

    /** An installed on-device voice of [language] that reads the letters, else Siwis for a language she reads (her alias, if there is one). */
    private fun installedVoice(language: String, ask: SpeechAsk, like: VoiceAlias?, prefer: List<VoiceAlias>): Speaker? {
        val voice = MarmaladeTtsService.languageStandIn(
            language,
            ask.country,
            advertised,
            preferEngines = prefer.mapNotNull { EngineRegistry.enginePrefixOf(it.voiceId) },
            speaks = works,
        )
        if (voice != null && voice.id != ScreenReaderGrace.SIWIS && ReadableText.readsLetters(mainScripts(ask.text), voice.engine, voice.id)) {
            return Speaker.OfVoice(voice.id, voice.displayName, like)
        }
        val siwis = ScreenReaderGrace.siwisFor(language, advertised)?.takeIf { works(it.id) } ?: return null
        return primaries.ordered.firstOrNull { live(it.voiceId) == siwis.id }?.let(Speaker::OfAlias)
            ?: Speaker.OfVoice(siwis.id, siwis.displayName, like)
    }

    /**
     * The stand-in for [language], which has no on-device voice of its own
     * (#370, Max 2026-12-08): the one voice that reads all of its text, short
     * or long, with its own accent, and the one apps are told reads it
     * ([MarmaladeTtsService]'s default name); with the language it is primary
     * of. Null when no on-device voice reads [text]'s letters.
     *
     * The primaries of the phone's languages in the phone's order, the system
     * language's first; then the other primaries in the alias list's order
     * (Max: "a super rare edge case"). Each only if its voice works and reads
     * the letters and apps are told of ([listed]), never a cloud one: the
     * first on-device alias of a cloud primary's language takes its place. A voice whose language is written
     * in the text's letters comes first, the language's own letters for text
     * with none ([text] empty: an app asking which voice reads it): a German
     * voice reads English before a Japanese one. [except]: the alias another
     * one is looked for.
     */
    fun standInFor(language: String?, text: String, except: VoiceAlias? = null): Pair<String, VoiceAlias>? {
        val others = primaries.ordered.filter { it.id != except?.id }
        val inOrder = primaries.phoneLanguages + primaries.ordered.filter { it.id in primaries.ids }.flatMap { primaries.languagesOf(it.id) }
        val readers = inOrder.distinct().mapNotNull { its ->
            val alias = primaries.byLanguage[its] ?: return@mapNotNull null
            val who = if (isCloud(alias)) firstOnDevice(others, its, text) else alias.takeIf { it.id != except?.id && speaks(it) && reads(it, text) }
            who?.takeIf { listed(live(it.voiceId)) }?.let { its to it }
        }
        val letters = mainScripts(text).ifEmpty { language?.let(ReadableText::lettersOfLanguage).orEmpty() }
        return readers.firstOrNull { (its, _) -> letters.isEmpty() || letters.any { it in ReadableText.lettersOfLanguage(its) } }
            ?: readers.firstOrNull()
    }

    /** @property clear the text itself says so; else the request or the phone does. */
    private class TextLanguage(val code: String, val clear: Boolean)

    /**
     * The language of a text: the one it is clearly in, else the request's,
     * else the phone's (Max 2026-12-03: "yes the phones language"; Android
     * stamps the phone's language on a request that asks for none). Max
     * (2026-12-03 21:40): "if the app asked for a specific language, then
     * that's probably what we air towards". The request's language counts
     * when the user has a voice for it, and for an app with no alias of its
     * own ([voicelessToo], rows 3 to 6) also when it has none: its stand-in
     * then reads it (row 5), as it reads the language's longer text (#370,
     * Max 2026-12-08: "one voice must read all of it"; before, short text
     * there went to the phone language's primary, a cloud one too). A routed
     * alias's stand-in and the no-voice line keep the phone's language there.
     */
    private fun languageOfText(ask: SpeechAsk, voicelessToo: Boolean = false): TextLanguage {
        val unclear = TtsLocales.toIso2Language(ask.language)?.takeIf { voicelessToo || hasVoiceFor(it, ask) } ?: home
        val language = clearLanguage(ask.text, unclear)
        return TextLanguage(language, clear = language != unclear)
    }

    /**
     * Whether [language] has a voice of its own that can speak here: a
     * working primary (a cloud one too), another working on-device alias of
     * it, or an installed voice of it. False for a language only a stand-in
     * reads (#370).
     */
    fun hasOwnVoice(language: String, country: String?): Boolean =
        primaries.byLanguage[language]?.let { isCloud(it) || speaks(it) } == true ||
            primaries.ordered.any { !isCloud(it) && languageOf(it) == language && speaks(it) } ||
            MarmaladeTtsService.languageStandIn(language, country, advertised, emptyList(), works) != null

    /**
     * The language [text] is clearly in when that isn't [expected], else
     * [expected]: [LanguageRoute]'s test plus [MIN_EVIDENCE_LETTERS]. Letters
     * that settle the language by themselves (kana, Han, Devanagari) need no
     * minimum: PROVISIONAL (#319, not put to Max). Which letters a text is in
     * is asked of all of it, its language of the start ([judgedPart]).
     *
     * Dutch is told by its words: two [DUTCH_WORDS] make a text Dutch, and one
     * is enough not to take it for something else than [expected]. The one-word
     * rule was chosen on the texts it was measured on, with no untouched half;
     * a language identifier (#100) is the proper fix.
     */
    private fun clearLanguage(text: String, expected: String): String {
        // Rows and the download hint ask the same question of one request's text: one detection each.
        clear?.takeIf { it.first === text && it.second == expected }?.let { return it.third }
        return judgeLanguage(text, expected).also { clear = Triple(text, expected, it) }
    }

    /** [clearLanguage]'s last answer: the text, the language expected, the answer. */
    private var clear: Triple<String, String, String>? = null

    private fun judgeLanguage(text: String, expected: String): String {
        if (mainScripts(text) != LATIN) return route.utteranceLanguage(text, expected)
        val start = judgedPart(text)
        val words = WORD.findAll(start).map { it.value.lowercase() }.toList()
        val judged = when (words.count { it in DUTCH_WORDS }) {
            0 -> route.judge(start, expected)
            1 -> return expected
            else -> LanguageRoute.Judged("nl", route.evidenceLetters(start, "nl"))
        }
        if (expected == "nl" && judged.language == "en" && words.any { it in DUTCH_NOT_ENGLISH }) return expected
        return if (judged.evidenceLetters >= MIN_EVIDENCE_LETTERS) judged.language else expected
    }

    private var scripts: Pair<String, Set<UnicodeScript>>? = null

    /** [ReadableText.mainScripts], kept for the request's text: a scan of all of it, and most rows ask. */
    private fun mainScripts(text: String): Set<UnicodeScript> =
        scripts?.takeIf { it.first === text }?.second ?: ReadableText.mainScripts(text).also { scripts = text to it }

    /**
     * The script veto (Max 2026-12-05, #335): "a script can rule a language
     * out even when it can't confirm one". Text with letters, none of them
     * Latin and none in a script [language] is written in
     * ([ReadableText.lettersOfLanguage], row 3's table too), is clearly not
     * in [language], however short: Russian or Korean letters are never
     * English. Latin letters rule nothing out: short Latin text says too
     * little (a name, a product), and Japanese, Chinese and Hindi text mixes
     * them in. An on-device voice of a language ruled out would have
     * skipped all of the text's letters (#295's table is a superset).
     *
     * Asked of a routed alias only: a primary already gets only text mostly
     * in its language's letters ([ofLanguage]'s [isWrittenIn]), and rows 5
     * and 6 never give a cloud voice anything.
     */
    private fun ruledOut(language: String, text: String): Boolean {
        val scripts = letterScripts(text)
        return scripts.isNotEmpty() && UnicodeScript.LATIN !in scripts && scripts.none { it in ReadableText.lettersOfLanguage(language) }
    }

    /**
     * The language of text [ruledOut] for its routed alias's: the first of
     * the request's, the phone's and the user's other languages that has a
     * voice and isn't ruled out too (Cyrillic and a Ukrainian voice); null
     * when none is (Korean, or Russian with no Cyrillic voice).
     */
    private fun scriptLanguage(ask: SpeechAsk): String? =
        (listOfNotNull(TtsLocales.toIso2Language(ask.language), home) + primaries.byLanguage.keys)
            .distinct()
            .firstOrNull { !ruledOut(it, ask.text) && hasVoiceFor(it, ask) }

    private var letters: Pair<String, Set<UnicodeScript>>? = null

    /** [ReadableText.letterScripts], kept for the request's text like [mainScripts]. */
    private fun letterScripts(text: String): Set<UnicodeScript> =
        letters?.takeIf { it.first === text }?.second ?: ReadableText.letterScripts(text).also { letters = text to it }

    /** Whether [language] is written in the letters most of [text] is in; true with no letters. */
    private fun isWrittenIn(language: String, text: String): Boolean {
        val main = mainScripts(text)
        return main.isEmpty() || main.any { it in ReadableText.lettersOfLanguage(language) }
    }

    private fun hasVoiceFor(language: String, ask: SpeechAsk): Boolean =
        language in primaries.byLanguage ||
            MarmaladeTtsService.languageStandIn(language, ask.country, advertised, emptyList(), works) != null

    /** The request is labelled with a language this app has no on-device voice for, and its letters don't say otherwise. */
    private fun languageIsForeign(ask: SpeechAsk): Boolean =
        !ask.language.isNullOrBlank() && TtsLocales.toIso2Language(ask.language) == null &&
            mainScripts(ask.text).let { it.isEmpty() || it == LATIN }

    private fun isCloud(alias: VoiceAlias) = PrimaryAliases.isCloud(alias)

    private fun speaks(alias: VoiceAlias) = works(alias.voiceId)

    private fun reads(alias: VoiceAlias, text: String): Boolean = live(alias.voiceId).let { voice ->
        ReadableText.readsLetters(mainScripts(text), voice.substringBefore(':'), voice)
    }

    /**
     * Row 3's letter check. A cloud voice reads every script, so it gets
     * only text in the letters of the language the user chose it for
     * ([ofLanguage] checked those).
     */
    private fun mayRead(alias: VoiceAlias, text: String): Boolean = isCloud(alias) || reads(alias, text)

    companion object {
        /**
         * The letters of evidence ([LanguageRoute.evidenceLetters]) a text
         * needs before it decides its own language against the app's alias,
         * the request or the phone (Max 2026-12-03: "only ... after a certain
         * length").
         */
        const val MIN_EVIDENCE_LETTERS = 30

        /**
         * A longer text's language is judged on this many characters of its
         * start: detection on a whole 4,000-character text held the speech
         * back by 200 ms. A text that goes on in another language keeps the
         * first one's speaker.
         */
        const val JUDGED_CHARS = 1000

        /** [text]'s first [JUDGED_CHARS], cut at a word. */
        private fun judgedPart(text: String): String {
            if (text.length <= JUDGED_CHARS) return text
            val cut = (JUDGED_CHARS downTo 1).firstOrNull { text[it].isWhitespace() } ?: JUDGED_CHARS
            return text.substring(0, cut)
        }

        private val LATIN = setOf(UnicodeScript.LATIN)
        private val WORD = Regex("\\p{L}+")
    }
}
