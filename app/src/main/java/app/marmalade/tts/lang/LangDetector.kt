package app.marmalade.tts.lang

import android.content.Context
import java.util.Base64

/**
 * Per-utterance language detection: which language is this text written
 * in, so the phonemizer can be pointed at the right rules.
 *
 * Two stages, mirroring the CLI's `tools/langdetect-train/detector_ref.py`
 * exactly (same table file, same normalisation, same thresholds — the two
 * implementations must not drift):
 *
 *  1. Script check. Kana → `ja`, Han without kana → `zh`, Devanagari →
 *     `hi`. Only when the non-Latin script is at least as common as Latin
 *     letters, so "Play 東京 for me" stays English.
 *  2. Char-trigram naive Bayes over the six Latin-script languages a
 *     shipped voice speaks (`en es fr it pt de`), from the trained table
 *     in `assets/langdetect.tab`. German joined in #59 so a German article
 *     reaches the German voice instead of reading as English; the table
 *     was retrained from public-domain Project Gutenberg books (NOTICE.md
 *     records the source).
 *
 * Returns null when it doesn't know — too little text, or two languages
 * too close to call. Callers fall back rather than guess.
 *
 * **Language is not region.** `en-US` vs `en-GB` is not inferable from
 * text and is never attempted; [espeakCodeFor] takes the region from the
 * voice's own catalog default instead.
 *
 * Constructed from the table's lines rather than a Context so plain-JVM
 * unit tests can build one straight off the file. Format (line-based;
 * deliberately not JSON — `org.json` is a throwing stub on plain JVM):
 *
 * ```
 * 1: "marmalade-langdetect 1"
 * 2: language codes, space-separated
 * 3: cost scale (provenance only)
 * 4: per-language floor cost for an unseen trigram
 * 5: every trigram key concatenated, 3 chars each, space stored as "_"
 * 6: base64 uint8 costs, trigram-major then language-minor
 * ```
 */
class LangDetector(
    lines: List<String>,
    /**
     * The Han-ambiguity tiebreak (Max, 2026-08-08): a short kana-free Han
     * run with no marker characters resolves to the system default
     * language when that default is itself ja or zh — any other default
     * says nothing about Han text. Explicit in tests; the DI default
     * reads the device locale.
     */
    private val systemCjk: String? = systemCjkDefault(),
) {

    /** The trigram stage's languages, in table order (`en es fr it pt de`). */
    val langs: List<String>

    /** Cost charged per language for a trigram that isn't in the table. */
    private val floor: IntArray

    /** Trigram → its offset into [table] (already multiplied by `langs.size`). */
    private val offsets: HashMap<String, Int>

    /** Flat uint8 cost matrix, trigram-major then language-minor. */
    private val table: ByteArray

    init {
        require(lines.size >= 6 && lines[0] == HEADER) {
            "Not a marmalade-langdetect table (header was '${lines.firstOrNull()}')"
        }
        langs = lines[1].trim().split(' ')
        floor = lines[3].trim().split(' ').map { it.toInt() }.toIntArray()
        val keys = lines[4].replace('_', ' ')
        table = Base64.getDecoder().decode(lines[5])
        val n = langs.size
        val count = keys.length / 3
        offsets = HashMap(count * 2)
        for (i in 0 until count) {
            offsets[keys.substring(i * 3, i * 3 + 3)] = i * n
        }
    }

    /**
     * Language of [text], or null when the guess would be noise.
     *
     * One of `en es fr it pt de ja zh hi`, i.e. the languages a Marmalade
     * voice speaks. No route calls it since #134 ([LanguageRoute] decides
     * from [script] and [costs]): it stays as the detector's own test
     * surface (LangDetectorTest, the CLI's mirror) and the eval's "before"
     * (LangRouteEvalTest), as does [trigramDetect].
     */
    fun detect(text: String): String? = when (val s = script(text)) {
        HAN -> systemCjk
        LATIN -> trigramDetect(text)
        else -> s
    }

    /**
     * Stage 1 alone: the language the text's script decides (`ja`, `zh`,
     * `hi`), [HAN] for a short kana-free Han run that could be either ja or
     * zh, [LATIN] for text the trigram stage scores, null for no letters.
     */
    fun script(text: String): String? {
        var kana = 0
        var han = 0
        var deva = 0
        var latin = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                isKanaMark(cp) -> {}
                isKana(cp) -> kana++
                isHan(cp) -> han++
                isDevanagari(cp) -> deva++
                Character.isLetter(cp) -> latin++
            }
        }
        val cjk = kana + han
        if (cjk > 0 && cjk >= latin) return if (kana > 0) "ja" else hanDetect(text, han)
        if (deva > 0 && deva >= latin) return "hi"
        return if (latin == 0) null else LATIN
    }

    /** zh/ja for a kana-free Han run, or [HAN] — see the [HAN_ZH]/[HAN_JA] comment. */
    private fun hanDetect(text: String, han: Int): String {
        if (text.any { it in HAN_ZH }) return "zh"
        if (text.any { it in HAN_JA }) return "ja"
        return if (han >= HAN_ZH_MIN) "zh" else HAN
    }

    /** The trigram stage's raw evidence for one text; see [costs]. */
    class Costs(
        /** Trigrams scored. */
        val nTri: Int,
        /** Summed scaled cost per language, in [langs] order; lower is likelier. */
        val totals: LongArray,
    )

    /**
     * Per-language trigram costs of [text], or null when it has no letters.
     * No length or margin check: [trigramDetect] adds those, and the
     * routing policy ([LanguageRoute]) weighs the raw costs itself.
     */
    fun costs(text: String): Costs? {
        val norm = normalize(text)
        if (norm.isEmpty()) return null
        val padded = IntArray(norm.size + 2) { if (it == 0 || it == norm.size + 1) ' '.code else norm[it - 1] }
        val nTri = padded.size - 2
        val n = langs.size
        val totals = LongArray(n)
        for (t in 0 until nTri) {
            val at = offsets[String(padded, t, 3)]
            if (at == null) {
                for (li in 0 until n) totals[li] += floor[li]
            } else {
                for (li in 0 until n) totals[li] += (table[at + li].toInt() and 0xFF)
            }
        }
        return Costs(nTri, totals)
    }

    private fun trigramDetect(text: String): String? {
        val c = costs(text) ?: return null
        val nTri = c.nTri
        if (nTri < MIN_TRIGRAMS) return null
        val totals = c.totals
        val n = langs.size
        var best = 0
        for (li in 1 until n) if (totals[li] < totals[best]) best = li
        var second = -1
        for (li in 0 until n) {
            if (li != best && (second == -1 || totals[li] < totals[second])) second = li
        }
        if (second == -1) return null
        if ((totals[second] - totals[best]).toDouble() / nTri < requiredMargin(nTri)) return null
        return langs[best]
    }

    /**
     * Lowercase, non-letters to space, space runs collapsed, trimmed; as code
     * points, as the CLI and the training script read it, so a letter outside
     * the BMP (math-styled 𝐍𝐞𝐰) is one letter, not two non-letters.
     */
    private fun normalize(text: String): IntArray {
        val out = ArrayList<Int>(text.length)
        var pendingSpace = false
        text.lowercase().codePoints().forEach { cp ->
            if (Character.isLetter(cp)) {
                if (pendingSpace && out.isNotEmpty()) out.add(' '.code)
                pendingSpace = false
                out.add(cp)
            } else {
                pendingSpace = true
            }
        }
        return out.toIntArray()
    }

    companion object {
        private const val HEADER = "marmalade-langdetect 1"

        /** [script]'s answer for a short kana-free Han run: ja or zh. */
        const val HAN = "han"

        /** [script]'s answer for text the trigram stage scores. */
        const val LATIN = "latin"
        private const val ASSET = "langdetect.tab"

        /**
         * Han-only text (no kana) needs a zh/ja tiebreak. Each set holds
         * characters effectively exclusive to one language's modern
         * writing: [HAN_ZH] — PRC simplifications that differ from
         * shinjitai (这≠這, 时≠時, 读≠読 …), Chinese-only grammar/pronoun
         * characters (们 吗 呢 吧 你 她), and traditional forms Japanese
         * writes differently (們 嗎 讓 麼 沒 氣); [HAN_JA] — kokuji
         * (込 働 峠 …) and shinjitai differing from BOTH Chinese forms
         * (図≠图/圖, 気≠气/氣 …). Shared glyphs (国 学 会 写 没 万 …) are
         * deliberately absent. Mirrored in the CLI's langdetect.py —
         * keep the two in lockstep.
         */
        internal val HAN_ZH = (
            "这说对时东车书长门问间语读关开见觉认识谁让过还进远边达选们么军动头" +
                "买卖妈红电华个为从发汉现乐你她它吗呢吧哪咱啥們嗎讓麼沒氣"
            ).toSet()
        internal val HAN_JA =
            "込働峠畑辻枠匂塀笹図円売読絵駅験単桜気帰歯労楽実徳縄渋択沢変遅剣塩拝恵姫黒悪圧".toSet()

        /**
         * A kana-free Han run this long is Chinese — real Japanese
         * sentences carry kana within a few characters (okurigana,
         * particles). Below it an unmarked run abstains to the fallback.
         */
        private const val HAN_ZH_MIN = 6

        /**
         * Sentinel stored in `VoiceAlias.phonemizationLanguage` meaning
         * "detect the language of each utterance".
         *
         * Auto-detect is the default, so a null column means the same
         * thing on a Kokoro alias, which made the rows written before the
         * sentinel existed behave correctly with no migration (#209 removed
         * Kokoro; a null column now means the voice's own language).
         * The literal is still written by nothing but the legacy rows of
         * the one build that offered it as a separate dropdown entry.
         */
        const val AUTO = "auto"

        /** Below this many trigrams the trigram guess is noise. */
        const val MIN_TRIGRAMS = 8

        /**
         * Minimum per-trigram cost gap between winner and runner-up.
         *
         * 2.0, not the 4.0 the first table shipped with: at 4 the
         * detector abstained on ordinary Portuguese sentences (es/pt is
         * the closest pair it has to separate). Measured against the
         * retrained table, 2.0 is 100% accurate on decided 25–200-char
         * held-out sentences and 99.95% across the full 40–200 band, at
         * a 0.3% abstain rate. Re-measured on the six-language table
         * (#59, German added): still 100% at 2.0, 99.96% / 0.2% abstain
         * across 40–200 chars.
         */
        const val MIN_MARGIN = 2.0

        /**
         * Short text must be decisive (Max's 2026-08-09 device report:
         * "button" detected as Italian and rerouted a Kitten alias to an
         * accented voice). Common English words score junk
         * margins — up to ~15 below 8 trigrams (hence MIN_TRIGRAMS 6→8:
         * nothing separates them there) and up to ~5.7 in the 8–23 band
         * — while genuinely foreign short phrases score 10–45. The
         * required margin ramps linearly from [SHORT_MARGIN] at
         * [MIN_TRIGRAMS] down to [MIN_MARGIN] at [SHORT_TRIGRAMS]; the
         * original 25–200-char tuning above is untouched. An abstention
         * falls back to the alias/request language — the sticky default.
         * Tuned on a battery of 100+ common English words/short phrases
         * vs 20 short foreign phrases (see LangDetectorTest's mirror).
         * LOCKSTEP with the CLI's langdetect.py.
         */
        const val SHORT_TRIGRAMS = 24
        const val SHORT_MARGIN = 8.0

        internal fun requiredMargin(nTri: Int): Double {
            if (nTri >= SHORT_TRIGRAMS) return MIN_MARGIN
            val frac = (SHORT_TRIGRAMS - nTri).toDouble() / (SHORT_TRIGRAMS - MIN_TRIGRAMS)
            return MIN_MARGIN + (SHORT_MARGIN - MIN_MARGIN) * frac
        }

        /** "ja"/"zh" when the device locale is one of them, else null. */
        fun systemCjkDefault(): String? =
            when (java.util.Locale.getDefault().language) {
                "ja" -> "ja"
                "zh" -> "zh"
                else -> null
            }

        @Volatile
        private var cached: LangDetector? = null

        /** The shared detector, parsed from assets on first use. */
        fun load(context: Context): LangDetector = cached ?: synchronized(this) {
            cached ?: context.applicationContext.assets.open(ASSET).use { input ->
                LangDetector(input.bufferedReader().readLines())
            }.also { cached = it }
        }

        /**
         * Detected language → the espeak voice code to phonemize with: the
         * grace period's Kitten (UtteranceLanguage.espeakFor) and Siwis
         * (ScreenReaderGrace.siwisPhonemization) do; [LanguageRoute] also
         * reads it as the list of languages a route knows.
         *
         * [voiceDefault] is the voice's own catalog espeak code (e.g.
         * `en-us`). It answers
         * the one question detection cannot: which English. A British
         * voice reading detected English stays British; every other
         * voice gets American, mirroring the CLI's `to_kokoro_lang`.
         * The region is still never guessed from the text.
         *
         * Detected English and Mandarin must resolve to a real code
         * rather than null, because null means "the voice's own language
         * stands" — and on a Japanese voice that would phonemize English
         * through Japanese G2P, which is the bug this signature exists to
         * fix. Mandarin's code is `en-us` because espeak-cmn produced IPA
         * Kokoro couldn't read (its Han runs went through its own lexicon,
         * only the latin spans reached espeak); no engine reads Mandarin
         * through espeak since.
         *
         * Null in, null out: no detection and no fallback locale is the
         * one true no-information case, and there the voice decides.
         */
        fun espeakCodeFor(lang: String?, voiceDefault: String?): String? = when (lang) {
            "en" -> if (voiceDefault == "en-gb") "en-gb" else "en-us"
            "es" -> "es"
            "fr" -> "fr-fr"
            "hi" -> "hi"
            "it" -> "it"
            "ja" -> "ja"
            "pt" -> "pt-br"
            "zh" -> "en-us"
            // Kokoro's partial-support tier (Max, 2026-09-20); an opted-in
            // Kitten alias read them, accented, until #235. German is detected
            // from text (#59); Bulgarian only fires for an explicitly chosen
            // language.
            "de" -> "de"
            "bg" -> "bg"
            else -> null
        }

        /**
         * "・" and "ー" (and the half-width "ｰ") sit in the katakana block, but
         * Chinese writes foreign names with the middle dot ("迈克尔・乔丹") and
         * "ー" turns up as a dash, so neither says Japanese (#140). Real
         * Japanese has kana besides them. [ChineseNumbers.isChinese] skips
         * them the same way.
         */
        private fun isKanaMark(cp: Int): Boolean = cp == 0x30FB || cp == 0x30FC || cp == 0xFF70

        private fun isKana(cp: Int): Boolean =
            cp in 0x3040..0x30FF || cp in 0x31F0..0x31FF || cp in 0xFF66..0xFF9F

        private fun isHan(cp: Int): Boolean =
            cp in 0x4E00..0x9FFF ||
                cp in 0x3400..0x4DBF ||
                cp in 0xF900..0xFAFF ||
                cp in 0x20000..0x2A6DF

        private fun isDevanagari(cp: Int): Boolean = cp in 0x0900..0x097F
    }
}
