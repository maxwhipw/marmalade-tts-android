package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.VitsVoiceCatalog
import java.lang.Character.UnicodeScript

/**
 * Text as one voice gets it ([Preprocessor.prepare]): rules applied, emotion
 * emoji stripped, and what the voice can't read skipped ([ReadableText], #295).
 *
 * @property text    What the engine is given; empty when there is nothing to say.
 * @property skipped Letters skipped per script; empty when the voice reads all of it.
 * @property unread  The text before skipping, when it had letters and the voice
 *   could read none of it; else null. Only for finding its language
 *   ([app.marmalade.tts.lang.UnreadLanguage]): never logged or shown.
 */
data class PreparedText(
    val text: String,
    val skipped: Map<UnicodeScript, Int> = emptyMap(),
    val unread: String? = null,
)

/**
 * The scripts a voice reads, and skipping the rest of a text (#295, Max
 * 2026-12-02: "If a voice can't read some text, it skips it, and if it can't
 * read any of it, it stays quiet and reports no error"). Before, an English
 * voice spoke Devanagari as noise (its tokenizer falls back to raw bytes).
 * The text decides, never the request's language, and voice choice is
 * unchanged.
 */
object ReadableText {

    private val LATIN = setOf(UnicodeScript.LATIN)

    /** Japanese text uses it as a word ("プラスα"), and its tokenizer has a piece for it, its only Greek one. */
    private const val JAPANESE_ALPHA = 'α'.code

    /**
     * The scripts [voiceId] of [engineName] reads, or null for a voice nothing
     * is skipped for. From each engine's text front end (2026-12-02):
     *  - English Pocket, small Pocket and Kyutai's languages: Latin. (English's
     *    tokenizer has pieces for some letters of other scripts, but the model
     *    speaks only English.)
     *  - Japanese Pocket: kana, Han and A-Z.
     *  - Hindi Pocket: Devanagari; Latin words are spelled out in Hindi letter
     *    names ([app.marmalade.tts.engine.pocket.PocketHindiText]).
     *  - VITS: the Chinese pack Han, and Latin letters by their Mandarin names
     *    ([app.marmalade.tts.engine.vits.MandarinPinyin]); the Ukrainian pack
     *    Cyrillic only (its character table has no Latin).
     *  - Cloud voices: null. The provider's model is usually multilingual.
     *  - The screen-reader grace period's Kitten and Kokoro: null. They read
     *    through espeak-ng, which handles many scripts, and a grace user must
     *    not lose speech (Max: their accents are acceptable).
     */
    fun scriptsOf(engineName: String, voiceId: String): Set<UnicodeScript>? = when (engineName) {
        CloudApiVoiceCatalog.ENGINE -> null
        in ScreenReaderGrace.ENGINES -> null
        VitsVoiceCatalog.ENGINE -> when (VitsVoiceCatalog.packVoiceOf(voiceId)?.languageCode?.substringBefore('-')) {
            "zh" -> setOf(UnicodeScript.HAN, UnicodeScript.LATIN)
            "uk" -> setOf(UnicodeScript.CYRILLIC)
            else -> LATIN
        }
        else -> when (PocketLanguages.byEngine(engineName)?.code) {
            "ja" -> setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN, UnicodeScript.LATIN)
            "hi" -> setOf(UnicodeScript.DEVANAGARI, UnicodeScript.LATIN)
            else -> LATIN
        }
    }

    /**
     * Every decimal digit (Devanagari, Arabic-Indic, full-width …) as its
     * ASCII one, before the rules run: no tokenizer has a piece for the
     * others, so they came out as noise, while a number is a number in any
     * digits and every voice reads ASCII ones.
     */
    fun asciiDigits(text: String): String {
        if (text.all { it.code < 0x80 }) return text
        val sb = StringBuilder(text.length)
        forEachCodePoint(text) { cp ->
            if (isDigit(cp)) sb.append('0' + Character.digit(cp, 10)) else sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    /**
     * [prepared] (rules applied, emoji stripped) without what a voice reading
     * [scripts] can't: each run of letters in another script, with the marks
     * on it, becomes a space, and [tidy] closes the gap. Text with nothing to
     * skip comes back untouched. Nothing left to say gives an empty text: no
     * letter or number ([SPOKEN_SYMBOLS] too, when nothing was skipped), or
     * none of [raw]'s own, so "राम & श्याम" isn't read as the "and" a rule wrote.
     */
    fun of(raw: String, prepared: String, scripts: Set<UnicodeScript>): PreparedText {
        val skipped = LinkedHashMap<UnicodeScript, Int>()
        val kept = skip(prepared, scripts, skipped)
        if (skipped.isEmpty()) {
            val speaks = prepared.any { it in SPOKEN_SYMBOLS } || hasReadable(prepared, scripts)
            return PreparedText(if (speaks) prepared else "")
        }
        return if (hasReadable(kept, scripts) && hasReadable(raw, scripts)) {
            PreparedText(tidy(kept), skipped)
        } else {
            PreparedText("", skipped, unread = prepared)
        }
    }

    /** Whether [text] has a letter of [scripts] (or of no one script, like the ªº and 𝐍𝐞𝐰 kinds) or a number. */
    private fun hasReadable(text: String, scripts: Set<UnicodeScript>): Boolean {
        forEachCodePoint(text) { cp ->
            // A modifier letter (ー, a tatweel) says nothing on its own.
            val says = when (Character.getType(cp).toByte()) {
                Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
                Character.MODIFIER_LETTER -> false
                else -> Character.isLetter(cp)
            }
            if (says && !isForeign(cp, scripts)) return true
        }
        return false
    }

    /** [text] with each skipped run as one [GAP], counting its letters into [skipped]; foreign punctuation becomes ours. */
    private fun skip(text: String, scripts: Set<UnicodeScript>, skipped: MutableMap<UnicodeScript, Int>): String {
        val sb = StringBuilder(text.length)
        var inRun = false
        forEachCodePoint(text) { cp ->
            val mark = foreignMark(cp, scripts)
            when {
                mark != null -> {
                    inRun = false
                    sb.append(mark)
                }
                isForeign(cp, scripts) || (inRun && joinsRun(cp)) -> {
                    if (!inRun) sb.append(GAP)
                    inRun = true
                    if (Character.isLetter(cp)) skipped.merge(scriptOf(cp).takeUnless(::isNeutral) ?: return@forEachCodePoint, 1, Int::plus)
                }
                else -> {
                    inRun = false
                    sb.appendCodePoint(cp)
                }
            }
        }
        return sb.toString()
    }

    /** A character of a script outside [scripts]. Decimal digits stay: they are no script's letters ([asciiDigits]). */
    private fun isForeign(cp: Int, scripts: Set<UnicodeScript>): Boolean {
        val script = scriptOf(cp)
        if (isNeutral(script) || script in scripts || isDigit(cp)) return false
        return !(cp == JAPANESE_ALPHA && UnicodeScript.HIRAGANA in scripts)
    }

    private fun isNeutral(script: UnicodeScript) =
        script == UnicodeScript.COMMON || script == UnicodeScript.INHERITED || script == UnicodeScript.UNKNOWN

    private fun isDigit(cp: Int) = Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()

    /** Marks, joiners and modifier letters of no one script belong to the letter before them. */
    private fun joinsRun(cp: Int): Boolean = cp == 0x200C || cp == 0x200D || when (Character.getType(cp).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK, Character.MODIFIER_LETTER -> true
        else -> false
    }

    /** The kana length marks and repeat signs, which Unicode shares between hiragana and katakana (COMMON), count as kana. */
    private fun scriptOf(cp: Int): UnicodeScript =
        if (cp == 0x30FC || cp == 0xFF70 || cp in 0x3031..0x3035) UnicodeScript.KATAKANA else UnicodeScript.of(cp)

    /**
     * A sentence or clause mark of a writing the voice doesn't read, as the
     * ASCII mark it means: the text around a gap keeps its pauses, and the
     * mark itself would be noise. Only used when something is skipped.
     */
    private fun foreignMark(cp: Int, scripts: Set<UnicodeScript>): Char? = when (cp) {
        '।'.code, '॥'.code -> '.'.takeIf { UnicodeScript.DEVANAGARI !in scripts }
        '。'.code, '．'.code, '｡'.code -> '.'.takeIf { UnicodeScript.HAN !in scripts }
        '、'.code, '，'.code, '､'.code -> ','.takeIf { UnicodeScript.HAN !in scripts }
        '！'.code -> '!'.takeIf { UnicodeScript.HAN !in scripts }
        '？'.code -> '?'.takeIf { UnicodeScript.HAN !in scripts }
        '：'.code -> ':'.takeIf { UnicodeScript.HAN !in scripts }
        '；'.code -> ';'.takeIf { UnicodeScript.HAN !in scripts }
        0x06D4, 0x0589, 0x1362, 0x17D4 -> '.' // Urdu, Armenian, Ethiopic, Khmer
        0x060C -> ','
        0x061B -> ';'
        0x061F -> '?'
        else -> null
    }

    /**
     * Close the [GAP]s: brackets and quotes left empty go, punctuation that
     * only joined skipped words goes, and a mark on each side of a gap leaves
     * one ("Play, 東京, now" → "Play, now"). The rest of a gap is a space.
     */
    private fun tidy(text: String): String {
        var s = JOINED_GAPS.replace(text, "")
        // Innermost first, for nested brackets.
        repeat(MAX_NESTING) { s = EMPTY_BRACKETS.replace(s, GAP.toString()) }
        s = JOINED_GAPS.replace(s, "")
        s = AFTER_OPENING.replace(s, "$1")
        s = WEAK_MARKS.replace(s, "$1")
        s = DASHES.replace(s, "$1")
        s = AT_START.replace(s, "$1")
        s = AFTER_SENTENCE.replace(s, "")
        s = AT_END.replace(s, "")
        s = BEFORE_MARK.replace(s, "$1")
        return collapseWhitespacePreservingNewlines(s.replace(GAP, ' '))
    }

    /** Symbols with no letter or digit that an engine or its rules may read as a word ("%" → "Prozent"): alone they go to it as ever. */
    private const val SPOKEN_SYMBOLS = "%&+@°$€£₹="

    /** Stands for a skipped run until [tidy] has closed it: a control character no text to speak has. */
    private const val GAP = '\u0001'

    private const val MAX_NESTING = 3

    // Only single characters and classes repeat, never a group: Java's regex recurses once per
    // repeat of a group, and a long text overflowed the stack. Runs of spaces are single by now
    // (Preprocessor.apply). No "[:" in a class: Android's ICU regex reads it as a property.
    /** A gap and the punctuation that only joins it to the next gap. */
    private val JOINED_GAPS = Regex("""\u0001[ ,;/·|'’\-–—\:]*(?=\u0001)""")
    /** Brackets or quotes with nothing else in them. A straight quote opens only before, and closes only after, a non-space. */
    private val EMPTY_BRACKETS =
        Regex("""(?:[\(\[\{<«“‘„「『《〈【（]|"(?! ))[ ,;.!?…·/\-–—\:]*\u0001[ ,;.!?…·/\-–—\:\u0001]*(?:[\)\]\}>»”’」』》〉】）]|(?<! )")""")
    private val AFTER_OPENING = Regex("""([\(\[\{«“„「『《〈【（]) ?\u0001 ?[,;\:]{0,2} ?""")
    private val WEAK_MARKS = Regex("""[,;\:] ?\u0001 ?([,;\:.!?…\)\]\}»”])""")
    /** "he - … - left": one dash is left. */
    private val DASHES = Regex("""([\-–—]) ?\u0001 ?[\-–—](?![0-9])""")
    /** A line's start up to its first word. Not the sign or point of a number ("-5"). */
    private val AT_START = Regex("""(^|\n)[ ,;\:.!?…\-–—]*\u0001[ ,;\:.!?…\-–—\u0001]*(?![0-9])""")
    /** A whole skipped sentence, after one that was kept or skipped. */
    private val AFTER_SENTENCE = Regex("""(?<=[.!?…][,;\:]?) ?\u0001 ?[,;\:.!?…]+""")
    private val AT_END = Regex("""[ ,;\-–—\:]{0,4}\u0001 ?(?=\n|$)""")
    private val BEFORE_MARK = Regex(""" ?\u0001 ?([,;\:.!?…\)\]\}»”])""")

    private inline fun forEachCodePoint(text: String, block: (Int) -> Unit) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            block(cp)
        }
    }
}
