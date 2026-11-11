package app.marmalade.tts.perf

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PreferredEngine
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.UserLanguages
import java.util.Locale

/**
 * The engine recommended for one of the user's languages (#99).
 *
 * @property language The user's language as their system lists it (`de-AT`).
 * @property native   False when no offered engine speaks [language]:
 *                    [engine] is then the English pick, and the UI says so.
 */
data class LanguagePick(
    val language: Locale,
    val engine: String,
    val native: Boolean,
)

/**
 * What setup and the Engines screen recommend and list for this user on
 * this phone.
 *
 * @property picks    One per distinct language in the user's list that an
 *                    offered engine speaks, in its order; when none is, one
 *                    English pick per language (the fallback, [fallback]).
 * @property speed    This phone's speed verdict ([EngineRecommender.recommend]);
 *                    null when the probe gave no signal.
 * @property probe    What the verdict was computed from; null with no probe.
 * @property unspoken The user's languages no offered engine speaks.
 * @property listed   The offered engines for the user's languages, or the
 *                    English-capable ones in the [fallback] (#155). Others
 *                    are listed directly only when installed or active;
 *                    the rest wait behind "Show more" ([split]).
 */
data class LocaleRecommendation(
    val picks: List<LanguagePick>,
    val speed: EngineRecommendation?,
    val probe: DeviceProbe? = null,
    val unspoken: List<Locale> = picks.filter { !it.native }.map { it.language },
    val listed: Set<String> = picks.mapTo(HashSet()) { it.engine },
) {
    /** The recommended engines, de-duplicated, in the order of the languages they serve. */
    val engines: List<String> = picks.map { it.engine }.distinct()

    /** No offered engine speaks any of the user's languages: English engines stand in, and the screen says so. */
    val fallback: Boolean = picks.isNotEmpty() && picks.none { it.native }

    /** The user's languages [engine] is recommended for, when it speaks them. */
    fun languagesOf(engine: String): List<Locale> =
        picks.filter { it.engine == engine && it.native }.map { it.language }

    /**
     * The language ([UserLanguages.code]) to install [engine] for: the first
     * user language it's recommended for, so a pack-based engine fetches that
     * language's pack (#173). Null when it's recommended for none.
     */
    fun installLanguageOf(engine: String): String? = languagesOf(engine).firstOrNull()?.let(UserLanguages::code)

    /**
     * Whether the pill should say which language an engine is for: only
     * when the recommendations serve more than one language. A one-language
     * user sees the plain pill, as before #99.
     */
    val namesLanguages: Boolean = picks.count { it.native } > 1

    /** Predicted to stutter here ([EngineRecommender.FINE_MAX_RTF]); never Kitten. */
    fun mayBeSlow(engine: String): Boolean {
        if (engine == KittenDirectVoiceCatalog.ENGINE) return false
        val rtf = probe?.let { EngineRecommender.predictedRtf(engine, it) } ?: return false
        return rtf > EngineRecommender.FINE_MAX_RTF
    }

    /**
     * The card's fit: [EngineFit.RECOMMENDED] for a pick, else
     * [EngineFit.MAY_BE_SLOW] or [EngineFit.FINE] by speed. A pick can also
     * be slow (the one engine that speaks a language); [mayBeSlow] says so.
     */
    fun fitOf(engine: String): EngineFit = when {
        engine in engines -> EngineFit.RECOMMENDED
        mayBeSlow(engine) -> EngineFit.MAY_BE_SLOW
        else -> EngineFit.FINE
    }

    /**
     * The list (#155, on Max's #30 order): the recommended engines first, in
     * [engines] order, then the ones [kept] (installed, mid-install or
     * active: the user's own), then the rest of [listed], each in [items]
     * order. Everything else in [items], the engines for other languages
     * (and in developer mode the developer engines), is the second list,
     * behind "Show more" for everyone (Max, 2026-11-07: "people won't like
     * it if they can't reach another engine for some reason").
     */
    fun <T> split(items: List<T>, name: (T) -> String, kept: (T) -> Boolean): Pair<List<T>, List<T>> {
        val picked = engines.mapNotNull { e -> items.firstOrNull { name(it) == e } }
        val own = items.filter { it !in picked && kept(it) }
        val first = picked + own + items.filter { it !in picked && it !in own && name(it) in listed }
        return first to items.filter { it !in first }
    }
}

/**
 * Picks an engine for each of the user's languages (#99, Max on GitHub #30):
 * language fit first, then this phone's speed.
 *
 * Pure logic, like [EngineRecommender], which it builds on.
 *
 *  - **English** keeps [EngineRecommender]'s policy: Pocket where it keeps up,
 *    else Kitten (#19). With no probe signal, the catalog's
 *    static pick (Kitten).
 *  - **Any other language**: only engines that speak it natively
 *    ([EngineDescriptor.languageCodes]); the accented tier
 *    ([EngineDescriptor.partialLanguageCodes]) is never recommended (Max,
 *    2026-09-20). Best first: the engine of the language's preferred voice
 *    pack (Mandarin: VITS with chaowen, #173), then a Kokoro trained on the
 *    language alone (Kokoro German), then the multilingual Kokoro, then the language's own Pocket,
 *    then anything else. Pocket moves to the front for a language that
 *    [PocketLanguages.PREFERRED_ENGINE] sets to Pocket or leaves out (#99
 *    decision 1, open). The first predicted to keep up
 *    ([EngineRecommender.RECOMMENDED_MAX_RTF]) is the pick; when none does,
 *    the fastest, because an engine that speaks the language beats one that
 *    can't (the card then also warns that it may be slow). With no probe
 *    signal, the best.
 *  - **A language nothing speaks** gets no pick and is named in
 *    [LocaleRecommendation.unspoken]. When that is every language, each
 *    gets the English pick, flagged ([LanguagePick.native] false), and the
 *    English engines are listed instead (the fallback).
 *
 * Languages match by [UserLanguages.code]: the primary language, legacy
 * codes normalised, Cantonese apart from Mandarin. Which engines are listed
 * is the shared rule with the STT app (#155): [LocaleRecommendation.listed].
 *
 * Speed counts only while [SpeedGuess] is on (#145): off, the probe is
 * ignored and every pick is the no-signal one above.
 */
object LanguageRecommender {

    fun recommend(
        languages: List<Locale>,
        probe: DeviceProbe?,
        offered: List<EngineDescriptor>,
        preferred: Map<String, PreferredEngine> = PocketLanguages.PREFERRED_ENGINE,
        guesses: Boolean = SpeedGuess.ENABLED,
    ): LocaleRecommendation {
        val speed = probe?.takeIf { guesses }?.let { EngineRecommender.recommend(it, offered.map { d -> d.name }) }
        val signal = probe.takeIf { speed != null }
        val english = speed?.recommended
            ?: offered.firstOrNull { it.isRecommended }?.name
            ?: KITTEN
        val distinct = languages.distinctBy { UserLanguages.code(it) }.ifEmpty { listOf(Locale.ENGLISH) }
        val speakers = distinct.associateWith { locale -> offered.filter { speaks(it, UserLanguages.code(locale)) } }
        val picks = distinct.mapNotNull { locale ->
            val code = UserLanguages.code(locale)
            if (code == "en") return@mapNotNull LanguagePick(locale, english, native = true)
            val native = speakers.getValue(locale).sortedBy { preference(it, code, PocketLanguages.prefersPocket(code, preferred)) }
            val pick = when {
                native.isEmpty() -> return@mapNotNull null
                signal == null -> native.first()
                else -> {
                    val rtf = { d: EngineDescriptor -> EngineRecommender.predictedRtf(d.name, signal) ?: Double.MAX_VALUE }
                    native.firstOrNull { rtf(it) <= EngineRecommender.RECOMMENDED_MAX_RTF } ?: native.minBy(rtf)
                }
            }
            LanguagePick(locale, pick.name, native = true)
        }
        val unspoken = distinct.filter { UserLanguages.code(it) != "en" && speakers.getValue(it).isEmpty() }
        if (picks.isNotEmpty()) {
            val listed = speakers.values.flatten().mapTo(HashSet()) { it.name } + picks.map { it.engine }
            return LocaleRecommendation(picks, speed, signal, unspoken, listed)
        }
        // The fallback: nothing speaks any of them, so English stands in.
        val englishEngines = offered.filter { speaks(it, "en") }.mapTo(HashSet()) { it.name } + english
        return LocaleRecommendation(distinct.map { LanguagePick(it, english, native = false) }, speed, signal, unspoken, englishEngines)
    }

    /** [d] natively speaks the language [code] ([UserLanguages.code]); never the accented tier. */
    private fun speaks(d: EngineDescriptor, code: String): Boolean =
        d.languageCodes.any { UserLanguages.code(it) == code }

    /**
     * Lower is better among the engines that speak a language [code]: the
     * engine of its preferred voice pack first ([VoicePackCatalog.PREFERRED_PACK]:
     * Mandarin's chaowen, which installing for the language fetches, #173),
     * then its Pocket and the Kokoros (one-language Kokoro German before
     * Kokoro), in the order [PocketLanguages.prefersPocket] gives ([pocketFirst]).
     */
    private fun preference(d: EngineDescriptor, code: String, pocketFirst: Boolean): Int {
        if (VoicePackCatalog.PREFERRED_PACK[code]?.let { VoicePackCatalog.packFor(d.name, code)?.id == it } == true) return -1
        val kokoro = when {
            !d.name.startsWith("kokoro") -> null
            d.languageCodes.size == 1 -> 0
            else -> 1
        }
        return when {
            PocketLanguages.isPocket(d.name) -> if (pocketFirst) 0 else 2
            kokoro != null -> kokoro + if (pocketFirst) 1 else 0
            else -> 3
        }
    }

    private const val KITTEN = KittenDirectVoiceCatalog.ENGINE
}
