package app.marmalade.tts.engine.pocket

import android.icu.text.MessageFormat
import android.icu.util.ULocale

/**
 * Text for Saryps Labs' Hindi Pocket (#172). Its 4,000-piece tokenizer holds
 * Devanagari only: no digits, no punctuation (the model was trained without
 * any, and its card asks for plain Hindi) and no Latin letters, and it has no
 * byte fallback, so anything else becomes an unknown token, which the model
 * speaks as noise. So:
 *
 *  - [prepare], before chunking: numbers, times, dates, prices and percent
 *    become Hindi words (ICU's CLDR `spellout` in Hindi: "पच्चीस", with lakh
 *    and crore), the symbols the text step knows become words, and Latin
 *    words are spelled out with Hindi letter names ("PDF" → "पीडीएफ़"), since
 *    the model can't read English. Sentence marks stay, so the chunker can
 *    still split at the danda.
 *  - [forModel], after chunking: everything but Devanagari letters and signs
 *    goes, the danda and other punctuation included.
 *
 * Every step is idempotent, like [PocketLanguageText]'s. Patterns use
 * `[0-9]`, not `\d`: Android's regex is ICU (#22).
 */
internal object PocketHindiText {

    fun prepare(text: String): String {
        var s = DEVANAGARI_DIGIT.replace(text) { m -> (m.value[0] - '०').toString() }
        if (s.any { it in '0'..'9' }) s = numbers(s)
        s = symbols(s)
        return LATIN_WORD.replace(s) { m -> m.value.uppercase().map { LETTER_NAMES.getValue(it) }.joinToString("") }
    }

    /**
     * Only what the tokenizer has pieces for: Devanagari letters, vowel signs
     * and other marks, and the abbreviation sign. The danda (।, ॥), Devanagari
     * digits and every other character become spaces; zero-width joiners go.
     */
    fun forModel(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch == '\u200C' || ch == '\u200D' -> {}
                ch in '\u0900'..'\u097F' && ch !in '\u0964'..'\u096F' -> sb.append(ch)
                else -> sb.append(' ')
            }
        }
        return WHITESPACE.replace(sb, " ").trim()
    }

    private fun numbers(text: String): String {
        var s = DATE.replace(text) { m ->
            val (d, mo, y) = m.destructured
            val day = d.toInt()
            val month = mo.toInt()
            if (day !in 1..31 || month !in 1..12) m.value else "${spell(day.toLong())} ${MONTHS[month - 1]} ${spell(y.toLong())}"
        }
        s = CLOCK.replace(s) { m ->
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            when {
                h > 23 || min > 59 -> m.value
                min == 0 -> "${spell(h.toLong())} बजे"
                else -> "${spell(h.toLong())} बजकर ${spell(min.toLong())} मिनट"
            }
        }
        s = MONEY_BEFORE.replace(s) { m -> money(m.groupValues[2], m.groupValues[1]) }
        s = MONEY_AFTER.replace(s) { m -> money(m.groupValues[1], m.groupValues[2]) }
        // A minus before a number; the hyphen itself goes in [forModel] (#306 M2).
        s = MINUS.replace(s, "माइनस ")
        s = PERCENT.replace(s) { m -> number(m.groupValues[1]) + " प्रतिशत" }
        s = NUMBER.replace(s) { m -> number(m.value) }
        return s
    }

    /** "12.50" + ₹ → "बारह रुपये पचास पैसे"; cents only for rupees, other currencies read the decimal. */
    private fun money(raw: String, symbol: String): String {
        val unit = CURRENCY.getValue(symbol.trimEnd('.').lowercase())
        val plain = raw.replace(",", "")
        val whole = plain.substringBefore('.')
        val frac = plain.substringAfter('.', "")
        if (unit == "रुपये" && frac.isNotEmpty()) {
            val paise = (frac + "0").take(2).toInt()
            val rupees = digitsOrNumber(whole) + " रुपये"
            return if (paise == 0) rupees else "$rupees ${spell(paise.toLong())} पैसे"
        }
        return number(raw) + " " + unit
    }

    /** `12`, `1,00,000`, `3.05` as words; the decimal part digit by digit ("तीन दशमलव शून्य पाँच"). */
    private fun number(raw: String): String {
        val plain = raw.replace(",", "")
        val whole = plain.substringBefore('.')
        val frac = plain.substringAfter('.', "")
        val words = digitsOrNumber(whole)
        return if (frac.isEmpty()) words else words + " दशमलव " + frac.map { spell((it - '0').toLong()) }.joinToString(" ")
    }

    /** A whole number as words; a long or zero-led string (a phone number, "007") digit by digit. */
    private fun digitsOrNumber(digits: String): String =
        if (digits.length > MAX_CARDINAL_DIGITS || (digits.length > 1 && digits[0] == '0')) {
            digits.map { spell((it - '0').toLong()) }.joinToString(" ")
        } else {
            spell(digits.toLong())
        }

    private fun symbols(text: String): String {
        if (text.none { it in SYMBOL_WORDS }) return text
        val sb = StringBuilder(text.length + 16)
        for (ch in text) SYMBOL_WORDS[ch]?.let { sb.append(' ').append(it).append(' ') } ?: sb.append(ch)
        return SPACES.replace(sb, " ").trim()
    }

    private val format by lazy { MessageFormat("{0,spellout}", ULocale.forLanguageTag("hi")) }

    private fun spell(n: Long): String = synchronized(format) { format.format(arrayOf<Any>(n)) }

    /** Up to 999 999 999 reads as one number; anything longer is digits. */
    private const val MAX_CARDINAL_DIGITS = 9

    private val DEVANAGARI_DIGIT = Regex("[०-९]")
    private val LATIN_WORD = Regex("[A-Za-z]+")
    /** Runs of spaces; line breaks stay for the shared step, which reads them as pauses. */
    private val SPACES = Regex("""[ \t]{2,}""")
    private val WHITESPACE = Regex("""\s+""")

    /** 10/11/2026, 10-11-2026, 10.11.2026: day first, as India writes it. */
    private val DATE = Regex("""(?<![0-9.,/-])([0-9]{1,2})[./-]([0-9]{1,2})[./-]([0-9]{4})(?![0-9])""")
    /**
     * 10:30, with the "बजे" Hindi writes after it ("शाम 6:30 बजे"), which the
     * spoken form already says: "दस बजे बजे" otherwise (#186). Not "बजेगा".
     */
    private val CLOCK = Regex("""(?<![0-9.,:])([0-9]{1,2}):([0-9]{2})(?![0-9])(?:\s*बजे(?![\p{L}\p{M}]))?""")

    /** Indian grouping (1,00,000), Western (100,000) or none, with an optional decimal part. */
    private const val NUM = """(?:[0-9]{1,3}(?:,[0-9]{2,3})+|[0-9]+)(?:\.[0-9]+)?"""
    /** A minus sign or hyphen before a number, not after a letter or another number ("10-11-2026" is a date). */
    private val MINUS = Regex("""(?<![\p{L}\p{M}0-9.,])[-−](?=[0-9])""")
    private val NUMBER = Regex("""(?<![0-9.,])$NUM(?![0-9])""")
    private val PERCENT = Regex("""(?<![0-9.,])($NUM)\s?%""")
    private val MONEY_BEFORE = Regex("""(₹|Rs\.?|रु\.?|\$|€|£)\s?($NUM)(?![0-9])""")
    private val MONEY_AFTER = Regex("""(?<![0-9.,])($NUM)\s?(₹|रुपये|रुपए|\$|€|£)""")

    private val CURRENCY = mapOf(
        "₹" to "रुपये", "rs" to "रुपये", "रु" to "रुपये", "रुपये" to "रुपये", "रुपए" to "रुपये",
        "$" to "डॉलर", "€" to "यूरो", "£" to "पाउंड",
    )

    private val MONTHS = listOf(
        "जनवरी", "फ़रवरी", "मार्च", "अप्रैल", "मई", "जून", "जुलाई", "अगस्त", "सितंबर", "अक्टूबर", "नवंबर", "दिसंबर",
    )

    private val SYMBOL_WORDS = mapOf(
        '%' to "प्रतिशत", '&' to "और", '+' to "प्लस", '=' to "बराबर", '@' to "एट", '°' to "डिग्री",
        '₹' to "रुपये", '$' to "डॉलर", '€' to "यूरो", '£' to "पाउंड",
    )

    /** English letter names as Hindi writes them. */
    private val LETTER_NAMES: Map<Char, String> = mapOf(
        'A' to "ए", 'B' to "बी", 'C' to "सी", 'D' to "डी", 'E' to "ई", 'F' to "एफ़", 'G' to "जी", 'H' to "एच",
        'I' to "आई", 'J' to "जे", 'K' to "के", 'L' to "एल", 'M' to "एम", 'N' to "एन", 'O' to "ओ", 'P' to "पी",
        'Q' to "क्यू", 'R' to "आर", 'S' to "एस", 'T' to "टी", 'U' to "यू", 'V' to "वी", 'W' to "डब्ल्यू", 'X' to "एक्स",
        'Y' to "वाई", 'Z' to "ज़ेड",
    )
}
