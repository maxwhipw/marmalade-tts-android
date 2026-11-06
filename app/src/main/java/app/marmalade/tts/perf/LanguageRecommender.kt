package app.marmalade.tts.perf

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PreferredEngine
import app.marmalade.tts.install.EngineDescriptor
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
 * What setup and the Engines screen recommend for this user on this phone.
 *
 * @property picks One per distinct language in the user's list, in its order.
 * @property speed This phone's speed verdict ([EngineRecommender.recommend]);
 *                 null when the probe gave no signal.
 * @property probe What the verdict was computed from; null with no probe.
 */
data class LocaleRecommendation(
    val picks: List<LanguagePick>,
    val speed: EngineRecommendation?,
    val probe: DeviceProbe? = null,
) {
    /** The recommended engines, de-duplicated, in the order of the languages they serve. */
    val engines: List<String> = picks.map { it.engine }.distinct()

    /** The user's languages no offered engine speaks. */
    val unspoken: List<Locale> = picks.filter { !it.native }.map { it.language }

    /** The user's languages [engine] is recommended for, when it speaks them. */
    fun languagesOf(engine: String): List<Locale> =
        picks.filter { it.engine == engine && it.native }.map { it.language }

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
     * Max's #30 design: the recommended engines first, in [engines] order,
     * then the ones [kept] (installed, or mid-install: the user's own), in
     * [items] order; everything else goes behind "Show more" (the second
     * list), in [items] order.
     */
    fun <T> split(items: List<T>, name: (T) -> String, kept: (T) -> Boolean): Pair<List<T>, List<T>> {
        val picked = engines.mapNotNull { e -> items.firstOrNull { name(it) == e } }
        val first = picked + items.filter { it !in picked && kept(it) }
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
 *    2026-09-20). Best first: a Kokoro trained on the language alone (Kokoro
 *    German), then the multilingual Kokoro, then the language's own Pocket,
 *    then anything else. Pocket moves to the front for a language that
 *    [PocketLanguages.PREFERRED_ENGINE] sets to Pocket or leaves out (#99
 *    decision 1, open). The first predicted to keep up
 *    ([EngineRecommender.RECOMMENDED_MAX_RTF]) is the pick; when none does,
 *    the fastest, because an engine that speaks the language beats one that
 *    can't (the card then also warns that it may be slow). With no probe
 *    signal, the best.
 *  - **A language nothing speaks** gets the English pick, flagged
 *    ([LanguagePick.native] false), so the UI can say so.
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
        val distinct = languages.distinctBy { it.language }.ifEmpty { listOf(Locale.ENGLISH) }
        val picks = distinct.map { locale ->
            if (locale.language == "en") return@map LanguagePick(locale, english, native = true)
            val native = offered.filter { d -> !isCantonese(locale) && d.languageCodes.any { languageOf(it) == locale.language } }
                .sortedBy { preference(it, PocketLanguages.prefersPocket(locale.language, preferred)) }
            val pick = when {
                native.isEmpty() -> null
                signal == null -> native.first()
                else -> {
                    val rtf = { d: EngineDescriptor -> EngineRecommender.predictedRtf(d.name, signal) ?: Double.MAX_VALUE }
                    native.firstOrNull { rtf(it) <= EngineRecommender.RECOMMENDED_MAX_RTF } ?: native.minBy(rtf)
                }
            }
            if (pick == null) LanguagePick(locale, english, native = false) else LanguagePick(locale, pick.name, native = true)
        }
        return LocaleRecommendation(picks, speed, signal)
    }

    /**
     * Lower is better among the engines that speak a language: its Pocket
     * and the Kokoros (one-language Kokoro German before Kokoro) first, in
     * the order [PocketLanguages.prefersPocket] gives ([pocketFirst]).
     */
    private fun preference(d: EngineDescriptor, pocketFirst: Boolean): Int {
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

    private fun languageOf(tag: String): String = Locale.forLanguageTag(tag).language

    /**
     * Hong Kong and Macau Chinese is Cantonese, which Kokoro's Mandarin
     * voices don't speak; Taiwan's is Mandarin, which they do.
     */
    private fun isCantonese(locale: Locale): Boolean =
        locale.language == "yue" || (locale.language == "zh" && locale.country in setOf("HK", "MO"))

    private const val KITTEN = KittenDirectVoiceCatalog.ENGINE
}
