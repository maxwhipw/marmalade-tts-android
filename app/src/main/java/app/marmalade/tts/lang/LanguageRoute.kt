package app.marmalade.tts.lang

import app.marmalade.tts.data.PocketLanguages
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The language of text that comes with none (#134, Max's rule of
 * 2026-11-03, decided on the CLI's #44): **where the language is unclear,
 * it is the prior's**, and text switches away from the prior only when it
 * is clearly in another language. A port of the CLI's policy
 * (marmalade-tts-cli `ts/src/lang_route.ts`, `fragmentLang` and
 * `priorLang`); the two read the same detection table byte for byte, so its
 * thresholds hold unchanged here.
 *
 * The **prior** ([priorFor]): an alias's explicit language; else the voice's
 * own language when it isn't English (#44b: an auto-detecting French voice
 * reads "Bonjour." as French); else the system locale's language.
 * A locale language no voice speaks (ko, ru) counts as English: a prior
 * nothing can route would only show up on the fragments with no evidence
 * ("42.", names), flipping them alone. Every Pocket language counts, Dutch
 * included (#311 M1: Dutch text went to an English or German voice). Unlike
 * the CLI, Bulgarian stays: the detector can't score it, but
 * `LangDetector.espeakCodeFor` lists it (for the grace period's Kitten).
 *
 * A **switch** ([fragmentLanguage]) weighs several signals rather than one
 * detector threshold:
 *
 * - **script**: kana, Han and Devanagari decide on their own; Latin text
 *   under a prior the trigram stage can't score (ja, bg) is weighed against
 *   English, except under Dutch, a Latin-script language the table lacks
 *   (the CLI's table has no nl either): it is weighed against German, its
 *   nearest scored language ([SCORED_STAND_IN]), and stays Dutch unless
 *   clearly in another language: never German, but some Dutch does switch
 *   away (2 to 5% of sentences, #319's measurement; #100 is the fix). An
 *   English article switches. Text in a script the table has no trigrams for
 *   (Cyrillic, Greek) is no evidence and keeps the context.
 * - **names**: capitalised words that don't start a sentence, and words with
 *   inner capitals (MiMo, iPhone, NASA), are names or products and carry no
 *   evidence. Neither does a fragment made only of them.
 * - **words**: the foreign verdict needs [MIN_WORDS] words that each lean the
 *   foreign way, and [MIN_SHARE] of the words that lean at all, so a lone
 *   loanword ("cappuccino") or a look-alike ("sent") never does it.
 * - **strength**: the evidence must favour the foreign language over the
 *   PRIOR (not over the runner-up) by [MIN_GAP] in total, so a short fragment
 *   needs much more evidence per trigram than a long one.
 * - **context**: the previous fragment's language is the prior for the next
 *   one ([Utterance]); a foreign stretch returns home once a fragment leans
 *   home.
 *
 * An explicit language never reaches this class: the callers return it
 * first. The "auto" setting runs exactly this.
 */
@Singleton
class LanguageRoute internal constructor(
    private val detector: LangDetector,
    /** The system locale, read per decision; injected so tests can set it. */
    private val locale: () -> Locale,
) {

    @Inject
    constructor(detector: LangDetector) : this(detector, Locale::getDefault)

    /** The system locale's language, or English when no voice can phonemize it. */
    fun localeLanguage(): String = known(locale().language) ?: "en"

    /**
     * A system TTS request's language ([requested], ISO-639-1) when a voice
     * can phonemize it, else [localeLanguage]. Android can't tell a
     * language a client set from the default one it sends when it sets
     * none, so the request's language is the prior in the locale's place: a
     * client that sets nothing gets the locale, one that asks for Bulgarian
     * keeps it, and clearly foreign text still switches.
     */
    fun requestOrLocale(requested: String?): String = requested?.let(::known) ?: localeLanguage()

    /**
     * The prior for a voice of [engine] with the alias's stored
     * phonemization language [stored]: the alias's explicit language, else
     * [voiceLanguage] when it isn't English, else [base] (the locale's, or a
     * system TTS request's: [requestOrLocale]). A voice in
     * one non-English language (Pocket German) is a deliberate choice of language; an English voice is
     * not, so the locale decides there.
     */
    fun priorFor(
        engine: String,
        stored: String?,
        voiceLanguage: String? = voiceLanguageOf(engine),
        base: String = localeLanguage(),
    ): String {
        if (!UtteranceLanguage.isAuto(stored)) {
            stored?.let { known(it.substringBefore('-')) }?.let { return it }
        }
        val voice = voiceLanguage?.let { known(VoiceForLanguage.languageOf(it).orEmpty()) }
        return if (voice != null && voice != "en") voice else base
    }

    /** The language of one utterance read on its own, under [prior]. */
    fun utteranceLanguage(text: String, prior: String): String = fragmentLanguage(text, prior, prior)

    /**
     * The language of one fragment: [ctx] is the language of the utterance
     * so far, [home] its prior. Always a language: [ctx] when nothing is
     * clear.
     */
    fun fragmentLanguage(text: String, ctx: String, home: String): String =
        fragmentLanguage(text, ctx, home) { evidenceWords(text) }

    private fun fragmentLanguage(text: String, ctx: String, home: String, evidence: () -> Words): String {
        val script = detector.script(text) ?: return ctx
        val cjkPrior = if (ctx in CJK) ctx else if (home in CJK) home else null
        if (script == LangDetector.HAN) {
            // A short kana-free Han run reads as whichever of ja/zh is the
            // context or home, else as Chinese: a different script is
            // evidence enough, and Japanese sentences carry kana.
            return cjkPrior ?: "zh"
        }
        // A long kana-free run with no Chinese-only character (国際連合安全保障理事会)
        // stays Japanese in a Japanese context (review C L7; Max 2026-12-02:
        // "Chinese if a unique kanji").
        if (script == "zh" && cjkPrior == "ja" && text.none { it in LangDetector.HAN_ZH }) return "ja"
        if (script != LangDetector.LATIN) return script
        if (text.none(::isLatin)) return ctx // Cyrillic, Greek: no trigram evidence

        val words = evidence()
        if (words.kept.isEmpty()) return ctx // names only: no evidence either way
        val langs = detector.langs
        val ref = if (ctx in langs) ctx else SCORED_STAND_IN[ctx] ?: if (home in langs) home else "en"
        clearlyForeign(words, ref)?.let { return it }
        if (ref != ctx && ref != SCORED_STAND_IN[ctx]) return ref
        val homeRef = if (home in langs) home else SCORED_STAND_IN[home]
        if (ctx != home && homeRef != null && ctx in langs) {
            // A foreign stretch ends once a fragment leans home.
            val c = costsByLang(words.kept.joinToString(" "))
            if ((c.cost(ctx) - c.cost(homeRef)).toDouble() / c.nTri >= WORD_LEAN) return home
        }
        return ctx
    }

    /**
     * How many letters of [text] are evidence that it is in [language]: names
     * and products don't count, and German's capitalised nouns do, as in
     * [fragmentLanguage]'s own test. Who speaks a request asks it (#319); the
     * reader's per-segment choice doesn't.
     */
    fun evidenceLetters(text: String, language: String): Int = evidenceWords(text).lettersFor(language)

    /** [utteranceLanguage] and the [evidenceLetters] for it, from one pass over [text]. */
    fun judge(text: String, prior: String): Judged {
        val words = evidenceWords(text)
        val language = fragmentLanguage(text, prior, prior) { words }
        return Judged(language, words.lettersFor(language))
    }

    data class Judged(val language: String, val evidenceLetters: Int)

    /**
     * Which of [candidates] Latin-letter [text] is most probably in, for text
     * nothing else settles (#319, Max 2026-12-02); null when it's a tie, as a
     * lone name or a word or two usually is (the detector's own margins).
     * A language the table doesn't score (Japanese) is the answer only when
     * it is the only one: ABC text never goes to a Japanese voice when there's
     * an English one. Dutch is weighed as its stand-in German, so those two tie.
     */
    fun mostProbable(text: String, candidates: Set<String>): String? {
        val scored = candidates.filter { it in detector.langs || it in SCORED_STAND_IN }
        if (scored.size < 2) return scored.firstOrNull() ?: candidates.singleOrNull()
        val words = evidenceWords(text).kept
        if (words.isEmpty()) return null
        val costs = costsByLang(words.joinToString(" "))
        if (costs.nTri < LangDetector.MIN_TRIGRAMS) return null
        val ranked = scored.map { it to costs.cost(SCORED_STAND_IN[it] ?: it) }.sortedBy { it.second }
        val margin = (ranked[1].second - ranked[0].second).toDouble() / costs.nTri
        return ranked[0].first.takeIf { margin >= LangDetector.requiredMargin(costs.nTri) }
    }

    /**
     * The running language of one utterance read fragment by fragment: each
     * fragment's language becomes the next one's prior. The CLI's form, used
     * only by the eval (LangRouteEvalTest); the Narrator judges each segment
     * under the whole text's language instead.
     */
    inner class Utterance(private val home: String) {
        private var ctx = home

        /** The language of the next fragment, which becomes the context. */
        fun next(text: String): String = fragmentLanguage(text, ctx, home).also { ctx = it }
    }

    private class Words(val kept: List<String>, val nouns: List<String>) {
        fun lettersFor(language: String): Int = (if (language == "de") nouns else kept).sumOf { it.length }
    }

    /**
     * The letter runs of [text] (the words the trigram stage sees): `kept`
     * minus names and products, i.e. minus words with a capital after their
     * first letter and capitalised words that don't start a sentence;
     * `nouns` adds those capitalised words back (German nouns, or names).
     * Text with no lowercase at all (shouting) has no names to tell apart:
     * every word counts.
     */
    private fun evidenceWords(raw: String): Words {
        val text = if (raw.any { it.isLowerCase() }) raw else raw.lowercase()
        val kept = mutableListOf<String>()
        val nouns = mutableListOf<String>()
        var end = -1 // where the previous word ended; -1 before the first
        for (m in WORD.findAll(text)) {
            val w = m.value
            val initial = end < 0 || SENTENCE_END.containsMatchIn(text.substring(end, m.range.first))
            end = m.range.last + 1
            if (w.substring(1).any { it.isUpperCase() }) continue
            nouns += w
            if (initial || w[0].lowercaseChar() == w[0]) kept += w
        }
        return Words(kept, nouns)
    }

    private class LangCosts(val nTri: Int, private val langs: List<String>, private val totals: LongArray) {
        fun cost(lang: String): Long = totals[langs.indexOf(lang)]
    }

    private fun costsByLang(text: String): LangCosts {
        val c = checkNotNull(detector.costs(text)) { "no letters in an evidence word" }
        return LangCosts(c.nTri, detector.langs, c.totals)
    }

    /**
     * The language other than [ref] (a trigram language) the evidence words
     * are clearly in, or null when none is. German capitalises its nouns, so
     * once the kept words point to German the capitalised ones count too.
     */
    private fun clearlyForeign(words: Words, ref: String): String? {
        var kept = words.kept
        var whole = costsByLang(kept.joinToString(" "))
        val best = detector.langs.filter { it != ref }.minByOrNull { whole.cost(it) } ?: return null
        if (best == "de" && words.nouns.size > kept.size) {
            kept = words.nouns
            whole = costsByLang(kept.joinToString(" "))
        }
        if (whole.cost(ref) - whole.cost(best) < MIN_GAP) return null
        var foreign = 0
        var home = 0
        for (w in kept) {
            val c = costsByLang(w)
            val lean = (c.cost(ref) - c.cost(best)).toDouble() / c.nTri
            if (lean >= WORD_LEAN) foreign++ else if (lean <= -WORD_LEAN) home++
        }
        return if (foreign >= MIN_WORDS && foreign >= MIN_SHARE * (foreign + home)) best else null
    }

    /** The one language [engine]'s voices speak, from the catalogs; null for English-only or unknown. */
    private fun voiceLanguageOf(engine: String): String? = PocketLanguages.byEngine(engine)?.code

    /** [lang] lowercased when a Pocket language or [LangDetector.espeakCodeFor] has it, else null. */
    private fun known(lang: String): String? =
        lang.lowercase().takeIf { l -> PocketLanguages.all.any { it.code == l } || LangDetector.espeakCodeFor(l, null) != null }

    private fun isLatin(ch: Char): Boolean =
        ch.isLetter() && Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.LATIN

    companion object {
        /**
         * A word leans a language when it is this much cheaper per trigram;
         * a fragment that leans home this much ends a foreign stretch.
         */
        const val WORD_LEAN = 4.0

        /** Foreign-leaning words a switch needs. */
        const val MIN_WORDS = 3

        /** Share of the leaning words (either way) that must lean foreign. */
        const val MIN_SHARE = 0.67

        /**
         * Cost gap over the prior (scaled costs, summed over the evidence
         * words) a switch needs: a fixed total, so a short fragment needs
         * much more evidence per trigram than a long one.
         */
        const val MIN_GAP = 300L

        private val CJK = setOf("ja", "zh")

        /**
         * A Latin-script language the trigram table lacks → the scored
         * language Latin text under it is weighed against (#311 M1). Dutch
         * text mostly scores closest to German, so a switch away needs text clearly
         * in a third language: an English article is, and so, wrongly, are 2 to
         * 5% of Dutch sentences (#319; #100 is the fix).
         */
        private val SCORED_STAND_IN = mapOf("nl" to "de")
        private val WORD = Regex("\\p{L}+")

        // Punctuation between two words that makes the second start a
        // sentence (not a decimal point: "v1.2 Tesla").
        private val SENTENCE_END = Regex("[.!?:;…](?!\\p{N})")
    }
}
