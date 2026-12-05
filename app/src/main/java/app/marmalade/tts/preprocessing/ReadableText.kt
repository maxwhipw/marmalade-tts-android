package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.VitsVoiceCatalog
import java.lang.Character.UnicodeScript
import java.util.BitSet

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
        VitsVoiceCatalog.ENGINE -> scriptsOfLanguage(VitsVoiceCatalog.packVoiceOf(voiceId)?.languageCode?.substringBefore('-'))
        else -> scriptsOfLanguage(PocketLanguages.byEngine(engineName)?.code)
    }

    /**
     * The scripts [language] (ISO-639-1) is written in: the one table who
     * speaks asks (row 3's letters check, #335's script veto, Max
     * 2026-12-05), whether the language's voice is on the phone or in the
     * cloud. Latin is left out for Japanese, Chinese and Hindi, whose text
     * only mixes it in.
     */
    fun lettersOfLanguage(language: String?): Set<UnicodeScript> = when (language) {
        "ja" -> setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN)
        "zh" -> setOf(UnicodeScript.HAN)
        "hi" -> setOf(UnicodeScript.DEVANAGARI)
        "uk", "bg" -> setOf(UnicodeScript.CYRILLIC)
        else -> LATIN
    }

    /**
     * The scripts an on-device voice of [language] reads, as [scriptsOf]
     * lists them per engine: [lettersOfLanguage], and Latin where its voices
     * read that too. Text the script veto hands on (no Latin, none of
     * [lettersOfLanguage]) is so text that language's voice would have
     * skipped all of.
     */
    fun scriptsOfLanguage(language: String?): Set<UnicodeScript> =
        lettersOfLanguage(language) + if (language in READS_LATIN_TOO) LATIN else emptySet()

    /** Languages whose voices read Latin letters besides their own: Japanese's A-Z, Hindi's and Chinese's letter names. */
    private val READS_LATIN_TOO = setOf("ja", "zh", "hi")

    /** Every script [text] has letters of, as [mainScripts] counts them; empty with no letters. */
    fun letterScripts(text: String): Set<UnicodeScript> {
        val scripts = HashSet<UnicodeScript>()
        forEachCodePoint(text) { cp -> if (Character.isLetter(cp)) scriptOf(cp).takeUnless(::isNeutral)?.let(scripts::add) }
        return scripts
    }

    /**
     * Whether [voiceId] reads a text whose letters are mostly [main]
     * ([mainScripts]; kana and Han count together), or that has letters of no
     * script to ask about: who speaks (#319) is decided before anything is skipped.
     */
    fun readsLetters(main: Set<UnicodeScript>, engineName: String, voiceId: String): Boolean {
        val scripts = scriptsOf(engineName, voiceId) ?: return true
        return main.isEmpty() || main.any { it in scripts }
    }

    /** The script most of [text]'s letters are in (kana with Han, as they occur); empty with no letters. */
    fun mainScripts(text: String): Set<UnicodeScript> {
        val counts = HashMap<UnicodeScript, Int>()
        forEachCodePoint(text) { cp -> if (Character.isLetter(cp)) scriptOf(cp).takeUnless(::isNeutral)?.let { counts.merge(it, 1, Int::plus) } }
        val japanese = counts.keys.filter { it in JAPANESE }
        val other = counts.filterKeys { it !in JAPANESE }.maxByOrNull { it.value }
        return when {
            japanese.isNotEmpty() && japanese.sumOf { counts.getValue(it) } >= (other?.value ?: 0) -> japanese.toSet()
            other != null -> setOf(other.key)
            else -> emptySet()
        }
    }

    private val JAPANESE = setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN)

    /**
     * Every decimal digit (Devanagari, Arabic-Indic, full-width …) as its
     * ASCII one, before the rules run: no tokenizer has a piece for the
     * others, so they came out as noise, while a number is a number in any
     * digits and every voice reads ASCII ones. Arabic's own number signs go
     * with them (٣٫٥ → 3.5, ١٬٠٠٠ → 1000, ٥٠٪ → 50%): dropped as Arabic, they
     * would leave another number. [decimal] is the voice's ([decimalMark]).
     */
    fun asciiDigits(text: String, decimal: Char = '.'): String {
        if (text.all { it.code < 0x80 }) return text
        val sb = StringBuilder(text.length)
        forEachCodePoint(text) { cp -> if (isDigit(cp)) sb.append('0' + Character.digit(cp, 10)) else sb.appendCodePoint(cp) }
        return sb.replace(ARABIC_THOUSANDS, "").replace(ARABIC_DECIMAL, decimal.toString()).replace('٪', '%')
    }

    /** The decimal mark of [engineName]'s language: a comma in Kyutai's languages and on VITS's Ukrainian, else a point. */
    fun decimalMark(engineName: String, voiceId: String): Char {
        val language = PocketLanguages.byEngine(engineName)?.code
            ?: VitsVoiceCatalog.packVoiceOf(voiceId)?.languageCode?.substringBefore('-')
        return if (language in setOf("de", "fr", "es", "pt", "it", "nl", "uk")) ',' else '.'
    }

    private val ARABIC_THOUSANDS = Regex("""(?<=[0-9])٬(?=[0-9])""")
    private val ARABIC_DECIMAL = Regex("""(?<=[0-9])٫(?=[0-9])""")

    /**
     * [prepared] (rules applied, emoji stripped) without what a voice reading
     * [scripts] can't: each run of letters in another script, with the marks
     * on it, becomes a space, and [tidy] closes the gap. Greek symbols in
     * text the voice otherwise reads stay ([greekSymbols]). Text with nothing
     * to skip comes back untouched, unless it is only punctuation
     * ([isSilent]). Nothing left to say gives an empty text: no letter or
     * number, or none of [raw]'s own, so "राम & श्याम" isn't read as the
     * "and" a rule wrote.
     */
    fun of(raw: String, prepared: String, scripts: Set<UnicodeScript>): PreparedText {
        val ownReadable = hasReadable(raw, scripts)
        val skipped = LinkedHashMap<UnicodeScript, Int>()
        val text = if (UnicodeScript.HAN in scripts) prepared else MINUS_AFTER_UNSPACED.replace(prepared, " ")
        val kept = skip(text, scripts, if (ownReadable) greekSymbols(text, scripts) else BitSet(), skipped)
        return when {
            skipped.isEmpty() -> PreparedText(if (isSilent(prepared)) "" else prepared)
            ownReadable && hasReadable(kept, scripts) -> PreparedText(tidy(kept), skipped)
            // The text's language shows best in its own words, without what the rules wrote.
            else -> PreparedText("", skipped, unread = if (ownReadable) prepared else raw)
        }
    }

    /** Only punctuation with no spoken value ([SILENT]), spaces and stray marks. Any other symbol goes to the engine, as before #295. */
    private fun isSilent(text: String): Boolean {
        forEachCodePoint(text) { cp ->
            val silent = Character.isWhitespace(cp) || Character.isSpaceChar(cp) || when (Character.getType(cp).toByte()) {
                Character.CONTROL, Character.FORMAT,
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK,
                -> true
                else -> cp < 0x10000 && cp.toChar() in SILENT
            }
            if (!silent) return false
        }
        return true
    }

    /**
     * Where in [text] Greek letters are symbols: they stay, as before #295,
     * because without them the text says something else ("20 μg" → "20 g",
     * "10 kΩ", "2πr"). Every run of up to [GREEK_SYMBOL_LETTERS] letters,
     * except the short words of a Greek phrase with a longer one in it ("Το
     * σπίτι means house"). A run touching a letter or number the voice
     * reads, or one letter after a number ("10 Ω"), belongs to that, never to
     * a phrase.
     */
    private fun greekSymbols(text: String, scripts: Set<UnicodeScript>): BitSet {
        val symbols = BitSet()
        val phrase = ArrayList<IntRange>()
        var hasWord = false
        // A letter the voice reads, or any kind of number (₂, ², ½ too).
        fun readable(c: Char?) =
            c != null && (c.isLetterOrDigit() || c.category == CharCategory.OTHER_NUMBER) && !isForeign(c.code, scripts)
        fun close() {
            if (!hasWord) phrase.forEach { symbols.set(it.first, it.last + 1) }
            phrase.clear()
            hasWord = false
        }
        for (run in GREEK_RUN.findAll(text)) {
            val range = run.range
            val letters = run.value.count(Char::isLetter)
            val before = text.getOrNull(range.first - 1)
            val after = text.getOrNull(range.last + 1)
            val ofNumber = letters == 1 && before == ' ' && text.getOrNull(range.first - 2)?.isDigit() == true
            if (letters <= GREEK_SYMBOL_LETTERS && (readable(before) || readable(after) || ofNumber)) {
                symbols.set(range.first, range.last + 1)
                continue
            }
            val previous = phrase.lastOrNull()
            if (previous != null && text.substring(previous.last + 1, range.first).any { it !in GREEK_PHRASE_JOINERS }) close()
            phrase += range
            hasWord = hasWord || letters > GREEK_SYMBOL_LETTERS
        }
        close()
        return symbols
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

    /** [text] with each skipped run (but the offsets in [keep]) as one [GAP], counting its letters into [skipped]; foreign punctuation becomes ours. */
    private fun skip(text: String, scripts: Set<UnicodeScript>, keep: BitSet, skipped: MutableMap<UnicodeScript, Int>): String {
        val sb = StringBuilder(text.length)
        var inRun = false
        var next = 0
        forEachCodePoint(text) { cp ->
            val at = next
            next += Character.charCount(cp)
            val mark = foreignMark(cp, scripts)
            when {
                keep[at] -> {
                    inRun = false
                    sb.appendCodePoint(cp)
                }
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

    /**
     * A character of a script outside [scripts]. Decimal digits stay: they are
     * no script's letters ([asciiDigits]). So do currency signs, some of which
     * Unicode gives a script (৳, ؋): a price keeps its currency.
     */
    private fun isForeign(cp: Int, scripts: Set<UnicodeScript>): Boolean {
        val script = scriptOf(cp)
        if (isNeutral(script) || script in scripts || isDigit(cp)) return false
        if (Character.getType(cp) == Character.CURRENCY_SYMBOL.toInt()) return false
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
     * A number never changes: its sign and point stay, a hyphen from a skipped
     * word isn't a minus, and two numbers don't become one.
     */
    private fun tidy(text: String): String {
        var s = JOINED_GAPS.replace(text, "")
        // Innermost first, for nested brackets.
        repeat(MAX_NESTING) { s = EMPTY_GERMAN_QUOTES.replace(EMPTY_BRACKETS.replace(s, GAP.toString()), GAP.toString()) }
        s = JOINED_GAPS.replace(s, "")
        s = HYPHEN_TO_NUMBER.replace(s, GAP.toString())
        s = BETWEEN_NUMBERS.replace(s, ", ")
        s = AFTER_OPENING.replace(s, "$1")
        s = WEAK_MARKS.replace(s, "$1")
        s = DASHES.replace(s, "$1")
        s = AT_START.replace(s, "$1")
        s = AFTER_SENTENCE.replace(s, "")
        s = AT_END.replace(s, "")
        s = BEFORE_MARK.replace(s, "$1")
        return collapseWhitespacePreservingNewlines(s.replace(GAP, ' '))
    }

    /** Punctuation that says nothing on its own: alone it never reaches a model, which makes noise of it. Not "/ # * & @ % §" or any symbol. */
    private const val SILENT =
        ".,;:!?…‥·•・-‐‑‒–—―'\"‘’‚‛“”„‟«»‹›()[]{}〈〉《》「」『』【】〔〕（）［］｛｝。、，．：；！？｡､।॥¿¡؟،؛۔"

    /** Greek letters in a row a symbol can have ("ΔE"); [app.marmalade.tts.lang.UnreadLanguage] takes more for a word too. */
    private const val GREEK_SYMBOL_LETTERS = 3
    private const val GREEK_PHRASE_JOINERS = " ,'’"
    /** Greek letters (Ω U+2126 and the small raised and lowered ones too) and the marks on them. */
    private val GREEK_RUN = Regex("""[\u0370-\u037D\u037F-\u0386\u0388-\u03FF\u1D26-\u1D2A\u1D5D-\u1D61\u1D66-\u1D6A\u1F00-\u1FFF\u2126][\u0370-\u037D\u037F-\u0386\u0388-\u03FF\u1D26-\u1D2A\u1D5D-\u1D61\u1D66-\u1D6A\u1F00-\u1FFF\u2126\p{M}]*""")

    /** Stands for a skipped run until [tidy] has closed it: a control character no text to speak has. */
    private const val GAP = '\u0001'

    private const val MAX_NESTING = 3

    // Only single characters and classes repeat, never a group: Java's regex recurses once per
    // repeat of a group, and a long text overflowed the stack. Runs of spaces are single by now
    // (Preprocessor.apply). No "[:" in a class: Android's ICU regex reads it as a property.
    /** A gap and the punctuation that only joins it to the next gap. */
    private val JOINED_GAPS = Regex("""\u0001[ ,;/·|'’\-–—\:]*(?=\u0001)""")
    /** Brackets or quotes with nothing else in them. A straight quote or < > opens only before, and closes only after, a non-space. */
    private val EMPTY_BRACKETS =
        Regex("""(?:[\(\[\{«“‘„「『《〈【（]|["<](?! ))[ ,;.!?…·/\-–—\:]*\u0001[ ,;.!?…·/\-–—\:\u0001]*(?:[\)\]\}»”’」』》〉】）]|(?<! )[">])""")
    /** „…“, ‚…‘ and »…«, whose closing mark opens elsewhere: "«Oui» … «non»" keeps its quotes. */
    private val EMPTY_GERMAN_QUOTES = Regex(
        """„[ ,;.!?…·/\-–—\:]*\u0001[ ,;.!?…·/\-–—\:\u0001]*“|‚[ ,;.!?…·/\-–—\:]*\u0001[ ,;.!?…·/\-–—\:\u0001]*‘|""" +
            """»(?! )[ ,;.!?…·/\-–—\:]*\u0001[ ,;.!?…·/\-–—\:\u0001]*(?<! )«""",
    )
    /**
     * Between Thai, Lao, Tibetan, Burmese, Khmer, kana or Han, written without
     * spaces, and a hyphen before a number: that is a minus ("気温は-5度"), and a
     * space here keeps it from [HYPHEN_TO_NUMBER]. Not after a one-letter
     * counter, where it is a range ("9時-17時").
     */
    private val MINUS_AFTER_UNSPACED =
        Regex("""(?<=(?<![0-9])[\u0E00-\u109F\u1780-\u17FF\u3005-\u3007\u3041-\u312F\u3400-\u9FFF\uFF66-\uFF9D])(?=[\-–][0-9])""")
    /** "Союз-10": the hyphen joined a word that is gone, and "-10" would be minus ten. */
    private val HYPHEN_TO_NUMBER = Regex("""\u0001[\-‐‑–—](?=[0-9])""")
    /** "10 東京 500": "10 500" would be one number in some languages. */
    private val BETWEEN_NUMBERS = Regex("""(?<=[0-9]) ?\u0001 ?(?=[0-9])""")
    private val AFTER_OPENING = Regex("""([\(\[\{«“„「『《〈【（]) ?\u0001 ?[,;\:]{0,2} ?""")
    private val WEAK_MARKS = Regex("""[,;\:] ?\u0001 ?([,;\:.!?…\)\]\}»”])(?![0-9])""")
    /** "he - … - left": one dash is left. */
    private val DASHES = Regex("""([\-–—]) ?\u0001 ?[\-–—](?![0-9])""")
    /** A line's start up to its first word. Not the sign or point of a number ("-5"). */
    private val AT_START = Regex("""(^|\n)[ ,;\:.!?…\-–—]*\u0001[ ,;\:.!?…\-–—\u0001]*(?![0-9])""")
    /** A whole skipped sentence, after one that was kept or skipped. */
    private val AFTER_SENTENCE = Regex("""(?<=[.!?…][,;\:]?) ?\u0001 ?[,;\:.!?…]+(?![0-9])""")
    private val AT_END = Regex("""[ ,;\-–—\:]{0,4}\u0001 ?(?=\n|$)""")
    private val BEFORE_MARK = Regex(""" ?\u0001 ?([,;\:.!?…\)\]\}»”])(?![0-9])""")

    private inline fun forEachCodePoint(text: String, block: (Int) -> Unit) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            block(cp)
        }
    }
}
