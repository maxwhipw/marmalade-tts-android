package app.marmalade.tts.engine.pocket

import android.icu.text.MessageFormat
import android.icu.util.ULocale
import app.marmalade.tts.phonemizer.GermanTextNormalizer

/**
 * What a Pocket language engine (#68) does to text before the shared Pocket
 * preprocessing: numbers to words, then Kyutai's character rewrites. English
 * Pocket never comes here, so its text is exactly what it was.
 *
 * Every step is idempotent: Pocket prepares a paragraph, then each chunk of
 * it again ([app.marmalade.tts.engine.PocketEngine]'s chunk counting).
 */
internal object PocketLanguageText {

    fun prepare(text: String, language: String, replaceCharacters: Map<Char, String>): String =
        replaceCharacters(PocketNumbers.expand(text, language), replaceCharacters)

    /**
     * Upstream `prepare_text_prompt`'s rewrite step: each mapped character
     * becomes its replacement (`""` deletes it), then a sentence mark left
     * next to a comma, colon or semicolon keeps only the mark (deleted quotes
     * turn `"Hi?", she said` into `Hi?, she said`). Whitespace is left for
     * the shared preprocessing, which keeps line breaks as pauses.
     */
    fun replaceCharacters(text: String, map: Map<Char, String>): String {
        if (map.isEmpty()) return text
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(map[ch] ?: ch)
        return MARK_THEN_WEAK.replace(sb, "$1")
    }

    private val MARK_THEN_WEAK = Regex("""([.!?…])\s*[,;:]""")
}

/**
 * Digits to words for the Pocket language engines. Kyutai's language models
 * were trained on text with numbers written out, so a numeral comes out as
 * noise ("um 18 Uhr" spoke as "um Grid Ohr" in all six languages, desktop
 * check 2026-10-24); English Pocket has the app's English rules for this.
 *
 * German reuses Kokoro German's [GermanTextNormalizer] (numbers, times,
 * dates, ordinals, currency, abbreviations). The others use ICU's CLDR
 * spell-out ("dix-huit", "achttien") through [MessageFormat]'s `spellout`
 * type, which is public API (RuleBasedNumberFormat itself is hidden from the
 * compile SDK), plus a few words of their own for clock times, decimals and
 * percent. Patterns use `[0-9]`, not `\d`: Android's regex is ICU (#22).
 */
internal object PocketNumbers {

    private class Words(val percent: String, val comma: String, val clock: (String, String?) -> String)

    private val WORDS: Map<String, Words> = mapOf(
        "fr" to Words("pour cent", "virgule") { h, m -> if (m == null) "$h heures" else "$h heures $m" },
        "es" to Words("por ciento", "coma") { h, m -> if (m == null) h else "$h y $m" },
        "pt" to Words("por cento", "vírgula") { h, m -> if (m == null) h else "$h e $m" },
        "it" to Words("per cento", "virgola") { h, m -> if (m == null) h else "$h e $m" },
        "nl" to Words("procent", "komma") { h, m -> if (m == null) "$h uur" else "$h uur $m" },
    )

    fun expand(text: String, language: String): String = when {
        language == "de" -> GermanTextNormalizer.normalize(text)
        !text.any { it in '0'..'9' } -> text
        else -> WORDS[language]?.let { expandWith(text, language, it) } ?: text
    }

    private fun expandWith(text: String, language: String, words: Words): String {
        val spell = speller(language)
        var s = CLOCK.replace(text) { m ->
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            if (h > 23 || min > 59) m.value else words.clock(spell(h.toLong()), if (min == 0) null else spell(min.toLong()))
        }
        // Thousands grouped with dots or no-break spaces (1.000.000, 12 500), and
        // in French with plain spaces too, its usual way of writing them.
        s = (if (language == "fr") GROUPED_FR else GROUPED).replace(s) { m ->
            spellDigits(m.value.filter { it in '0'..'9' }, spell)
        }
        s = PERCENT.replace(s) { m -> number(m.groupValues[1], words, spell) + " " + words.percent }
        s = DECIMAL.replace(s) { m -> number(m.value, words, spell) }
        return INTEGER.replace(s) { m -> spellDigits(m.value, spell) }
    }

    /** `12` or `3,05` (either decimal mark) as words: "tre virgola zero cinque". */
    private fun number(text: String, words: Words, spell: (Long) -> String): String {
        val mark = text.indexOfFirst { it == ',' || it == '.' }
        if (mark < 0) return spellDigits(text, spell)
        val frac = text.substring(mark + 1)
        val fracWords = if (frac.startsWith('0')) frac.map { spell((it - '0').toLong()) }.joinToString(" ") else spellDigits(frac, spell)
        return spellDigits(text.substring(0, mark), spell) + " " + words.comma + " " + fracWords
    }

    /** A whole number as words; a long or zero-led string (a phone number, "007") digit by digit. */
    private fun spellDigits(digits: String, spell: (Long) -> String): String =
        if (digits.length > MAX_CARDINAL_DIGITS || (digits.length > 1 && digits[0] == '0')) {
            digits.map { spell((it - '0').toLong()) }.joinToString(" ")
        } else {
            spell(digits.toLong())
        }

    private fun speller(language: String): (Long) -> String {
        val format = MessageFormat("{0,spellout}", ULocale.forLanguageTag(language))
        return { n -> format.format(arrayOf<Any>(n)) }
    }

    /** Up to 999 999 999 reads as one number; anything longer is digits. */
    private const val MAX_CARDINAL_DIGITS = 9

    private val CLOCK = Regex("""(?<![0-9])([0-9]{1,2})[:h]([0-9]{2})(?![0-9])""")
    private val GROUPED = Regex("""(?<![0-9.,])[0-9]{1,3}(?:[.\u00A0\u202F][0-9]{3})+(?![0-9]|[.,][0-9])""")
    private val GROUPED_FR = Regex("""(?<![0-9.,])[0-9]{1,3}(?:[. \u00A0\u202F][0-9]{3})+(?![0-9]|[.,][0-9])""")
    private val DECIMAL = Regex("""(?<![0-9])[0-9]+[.,][0-9]+(?![0-9])""")
    private val PERCENT = Regex("""(?<![0-9])([0-9]+(?:[.,][0-9]+)?)\s?%""")
    private val INTEGER = Regex("""[0-9]+""")
}
