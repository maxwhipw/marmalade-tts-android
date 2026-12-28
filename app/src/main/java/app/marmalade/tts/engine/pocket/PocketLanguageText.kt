package app.marmalade.tts.engine.pocket

import android.icu.text.MessageFormat
import android.icu.util.ULocale
import app.marmalade.tts.phonemizer.GermanTextNormalizer

/**
 * What a Pocket language engine (#68) does to text before the shared Pocket
 * preprocessing: numbers to words, then Kyutai's character rewrites, then a
 * word for each symbol the language's tokenizer has no piece for. English
 * Pocket never comes here, so its text is exactly what it was.
 *
 * Every step is idempotent: Pocket prepares a paragraph, then each chunk of
 * it again ([app.marmalade.tts.engine.PocketEngine]'s chunk counting).
 */
internal object PocketLanguageText {

    /**
     * Before chunking. Hindi and Japanese (#172) keep their own sentence
     * marks here (the danda, 。), which the chunker splits at, and get their
     * rewrites in [forModel] instead: Japanese's `replace_characters` turns 。
     * into a `.` with no space after it, which no splitter would see. Japanese
     * digits stay digits: takuma104's model reads them itself (its own config
     * maps full-width digits to ASCII, and Whisper read "2026年11月10日",
     * "18時30分に3人" and "1,250円" back from its renders, 2026-11-10). Only
     * thousands separators go, in [forModel]: with them it sometimes reads
     * "3,500" as "3, 500" and "12,000" as "1, 2000" (Whisper, 4 of 6 renders
     * wrong with the comma, 1 of 6 without, 2026-11-11). A clock time gets
     * its 時 and 分 ([japaneseClock]).
     */
    fun prepare(text: String, language: String, replaceCharacters: Map<Char, String>): String = when (language) {
        "hi" -> PocketHindiText.prepare(text)
        "ja" -> japaneseClock(text)
        else -> PocketSymbols.words(replaceCharacters(PocketNumbers.expand(text, language), replaceCharacters), language)
    }

    /**
     * After chunking, right before the tokenizer: Hindi drops everything its
     * tokenizer has no piece for ([PocketHindiText.forModel]); Japanese applies
     * its bundle's `replace_characters` (。 to `.`, 「」 dropped, full-width to
     * ASCII) and drops the spaces the chunker and the shared step put between
     * sentences, which its training text never had, and the commas inside
     * numbers ("3,500" → "3500"). Other languages already
     * got all of it in [prepare].
     */
    fun forModel(text: String, language: String, replaceCharacters: Map<Char, String>): String = when (language) {
        "hi" -> PocketHindiText.forModel(text)
        "ja" -> JAPANESE_THOUSANDS.replace(JAPANESE_SPACE.replace(replaceCharacters(text, replaceCharacters), ""), "")
        else -> text
    }

    /**
     * "18:30" → "18時30分", "12:00" → "12時", "7:05" → "7時5分": the model reads
     * the colon form as two numbers with a pause ("18、30", "12、00" from
     * Whisper on 6a renders, #186), and 時/分 as a time. A colon between longer
     * runs ("1:23:45", "1:100") isn't a clock.
     */
    private fun japaneseClock(text: String): String = JAPANESE_CLOCK.replace(text) { m ->
        val h = number(m.groupValues[1])
        val min = number(m.groupValues[2])
        when {
            h > 23 || min > 59 -> m.value
            min == 0 -> "${h}時"
            else -> "${h}時${min}分"
        }
    }

    /** Digits, ASCII or full-width (the bundle maps those after chunking), as a number. */
    private fun number(digits: String): Int = digits.fold(0) { n, c -> n * 10 + Character.digit(c, 10) }

    // Colons escaped: Android's ICU regex reads "[:" … ":]" as a property name (IcuRegexSyntaxTest).
    private val JAPANESE_CLOCK = Regex("""(?<![0-9０-９\:：])([0-9０-９]{1,2})[\:：]([0-9０-９]{2})(?![0-9０-９]|[\:：][0-9０-９])""")

    /** A space with something other than an ASCII letter or digit on either side: "文. 次" but not "PDF file". */
    private val JAPANESE_SPACE = Regex("""(?<![A-Za-z0-9])\s+|\s+(?![A-Za-z0-9])""")

    /** A comma between digits with exactly three digits after it: "3,500", "1,000,000", not "1,2". */
    private val JAPANESE_THOUSANDS = Regex("""(?<=[0-9])[,，](?=[0-9]{3}(?![0-9]))""")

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
 * Words for the symbols none of the six language tokenizers has a piece for
 * (`%`, `€`, `$`, `£`, `°`, `+`, `&`, `@`, and `-` in German; checked in their
 * `tokenizer.model` vocabularies, 2026-10-24): the model would read each one as
 * an unknown token, which comes out as noise like an unspelled digit. Numbers
 * with a symbol ("12,50 €", "20 °C", "50 %") are read by [PocketNumbers]
 * first; this catches the rest. `º`/`ª` left after the ordinals are dropped,
 * and so are `#`, `<` and `>` (also missing, 2026-11-03), whose readings
 * depend on use: "#5", "#Urlaub" and "<3" read "fünf", "Urlaub" and "drei".
 */
internal object PocketSymbols {

    private val WORDS: Map<String, Map<Char, String>> = mapOf(
        "de" to mapOf('%' to "Prozent", '€' to "Euro", '$' to "Dollar", '£' to "Pfund", '°' to "Grad",
            '+' to "plus", '&' to "und", '@' to "at", '-' to ""),
        "fr" to mapOf('%' to "pour cent", '€' to "euros", '$' to "dollars", '£' to "livres", '°' to "degrés",
            '+' to "plus", '&' to "et", '@' to "arobase"),
        "es" to mapOf('%' to "por ciento", '€' to "euros", '$' to "dólares", '£' to "libras", '°' to "grados",
            '+' to "más", '&' to "y", '@' to "arroba"),
        "pt" to mapOf('%' to "por cento", '€' to "euros", '$' to "dólares", '£' to "libras", '°' to "graus",
            '+' to "mais", '&' to "e", '@' to "arroba"),
        "it" to mapOf('%' to "per cento", '€' to "euro", '$' to "dollari", '£' to "sterline", '°' to "gradi",
            '+' to "più", '&' to "e", '@' to "chiocciola"),
        "nl" to mapOf('%' to "procent", '€' to "euro", '$' to "dollar", '£' to "pond", '°' to "graden",
            '+' to "plus", '&' to "en", '@' to "apenstaartje"),
    )

    fun words(text: String, language: String): String {
        val map = WORDS[language] ?: return text
        if (text.none { it in map || it in DROPPED || it in INDICATORS }) return text
        // "°C" and "°F" after the numbers: the scale letter goes with the word.
        var s = DEGREE_SCALE.replace(text) { m -> " " + map.getValue('°') + if (m.groupValues[1] == "F") " Fahrenheit " else " " }
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when {
                ch in INDICATORS -> {}
                ch in DROPPED -> sb.append(' ')
                // German's tokenizer has no hyphen: "E-Mail" reads as "E Mail".
                ch == '-' && language == "de" -> sb.append(' ')
                else -> map[ch]?.let { sb.append(' ').append(it).append(' ') } ?: sb.append(ch)
            }
        }
        s = SPACES.replace(sb, " ")
        return SPACE_BEFORE_MARK.replace(s, "$1").trim(' ')
    }

    private val INDICATORS = setOf('º', 'ª')
    private val DROPPED = setOf('#', '<', '>')
    private val DEGREE_SCALE = Regex("""\s?°\s?([CF])(?!\p{L})""")
    private val SPACES = Regex("""[ \t]{2,}""")
    private val SPACE_BEFORE_MARK = Regex(""" ([.,;:!?…])""")
}

/**
 * Digits to words for the Pocket language engines. Kyutai's language models
 * were trained on text with numbers written out, so a numeral comes out as
 * noise ("um 18 Uhr" spoke as "um Grid Ohr" in all six languages, desktop
 * check 2026-10-24); English Pocket has the app's English rules for this.
 *
 * German uses [GermanTextNormalizer], written for Kokoro German (numbers, times,
 * dates, ordinals, currency, abbreviations). The others use ICU's CLDR
 * spell-out ("dix-huit", "achttien") through [MessageFormat]'s `spellout`
 * type, which is public API (RuleBasedNumberFormat itself is hidden from the
 * compile SDK), plus each language's words for dates, clock times, ordinals,
 * prices, temperatures, decimals and percent. All five write decimals with
 * a comma and group thousands with a dot (French: a space). Patterns use
 * `[0-9]`, not `\d`: Android's regex is ICU (#22).
 */
internal object PocketNumbers {

    /** A unit after a number: the singular phrase with its article, the plural noun, the gender its number takes. */
    private class Unit(val one: String, val many: String, val feminine: Boolean = false)

    private class Words(
        val percent: String,
        val comma: String,
        val clock: (String, String?) -> String,
        /** How the language writes a time ([CLOCK] and its kin); group 1 the hour, 2 or 3 the minutes. */
        val clockPattern: Regex,
        val minus: String,
        /** "n°" before a number ([NUMBER_SIGN]). */
        val numero: String,
        val euro: Unit,
        val dollar: Unit,
        val pound: Unit,
        val degree: Unit,
        /** Between the price's whole part and its cents: "doce euros con cincuenta". */
        val cents: String,
        /**
         * Currencies written with letters, which the bare-symbol rule would
         * misread: "R$ 12,50" is reais, not "R" and dollars.
         */
        val lettered: Map<String, Unit>,
        /** Digits + ordinal suffix; group 1 the digits, group 2 the suffix. */
        val ordinal: Regex,
        val feminineOrdinal: (String) -> Boolean,
        /** ICU rule sets: cardinal before a masculine/feminine noun, ordinal masculine/feminine. */
        val cardinalM: String?,
        val cardinalF: String?,
        val ordinalM: String,
        val ordinalF: String,
        /** January to December. */
        val months: List<String>,
        /** Between the day and the month, and between the month and the year: Spanish "de". */
        val dateOf: String,
        /** How the first of a month is said ("premier", "primo"), or null for the plain number. */
        val firstDay: String?,
        /**
         * For a [clockPattern] that also takes a dot (10.30): the words a
         * dotted time follows ("alle", "las", "om") or that follow it ("h",
         * "horas"). Without one, "12.50" or "3.25" is a price or a decimal,
         * not a time (#311 M5: "Cuesta $12.50" read "dólares doce y cincuenta").
         */
        val dotClockBefore: Set<String> = emptySet(),
        val dotClockAfter: Set<String> = emptySet(),
    )

    // Declared before [WORDS], which holds the clock patterns.
    /** 24.10.2026, 24/10/2026, and Dutch's usual 24-10-2026. */
    private val DATE = Regex("""(?<![0-9.,/-])([0-9]{1,2})([./-])([0-9]{1,2})\2([0-9]{4}|[0-9]{2})(?![0-9]|[.,][0-9])""")
    /**
     * A day and month with no year, 28/02: only with a slash and a two-digit
     * month, so "24/7" and "1/2" aren't dates. A rating or score ("8/10",
     * "11/12") isn't either: see [expandWith].
     */
    private val DAY_MONTH = Regex("""(?<![0-9.,/-])([0-9]{1,2})/([0-9]{2})(?![0-9]|[.,/-][0-9])""")
    /** 18:30, 18h30. */
    private val CLOCK = Regex("""(?<![0-9])([0-9]{1,2})(?::([0-9]{2})|h([0-9]{2}))(?![0-9]|\p{L})""")
    /** French also writes 18 h 30 and 18 h. */
    private val CLOCK_FR = Regex("""(?<![0-9])([0-9]{1,2})(?::([0-9]{2})|\s?h(?:\s?([0-9]{2}))?)(?![0-9]|\p{L})""")
    /** 18:30, 18h30 and 18.30 (Italian, Spanish). */
    private val CLOCK_OR_DOT = Regex("""(?<![0-9.,])([0-9]{1,2})(?:[:.]([0-9]{2})|h([0-9]{2}))(?![0-9]|[.,][0-9]|\p{L})""")
    /** Dutch, which says the "uur" itself: "10.30 uur" is "tien uur dertig", once. */
    private val CLOCK_OR_DOT_NL =
        Regex("""(?<![0-9.,])([0-9]{1,2})(?:[:.]([0-9]{2})|h([0-9]{2}))(?![0-9]|[.,][0-9]|\p{L})(?:\s?uur(?!\p{L}))?""")
    private val GROUP_TAIL = Regex("""[0-9][. \u00A0\u202F][0-9]{3}$""")
    private val LETTER_DIGIT = Regex("""(?<=\p{L})(?=[0-9])|(?<=[0-9])(?=\p{L})""")
    /**
     * A minus sign or hyphen before a number, not after a letter or another
     * number: "-5", "(−3,5)", but not "COVID-19" or "10-20". Read as the
     * language's word ([Words.minus]); German's hyphen becomes a space
     * ([PocketSymbols]), so "-5 °C" read "fünf Grad" (#306 M2).
     */
    private val MINUS = Regex("""(?<![\p{L}0-9.,])[-−](?=[0-9])""")
    private val INTEGER = Regex("""[0-9]+""")

    /** "n° 5", "N°5", "n.º 5", "nº 5": the number sign, with the degree key or the ordinal sign (#411). Group 1 the letter. */
    private val NUMBER_SIGN = Regex("""(?<!\p{L})([nN])\.?[\s\u00A0\u202F]?[°º][\s\u00A0\u202F]?(?=[0-9])""")

    private val INDICATOR = Regex("""(?<![0-9])([0-9]+)\.?([ºª])""")
    private val FEMININE_INDICATOR = { suffix: String -> suffix == "ª" }

    private val WORDS: Map<String, Words> = mapOf(
        "fr" to Words(
            "pour cent", "virgule", { h, m -> if (m == null) "$h heures" else "$h heures $m" }, clockPattern = CLOCK_FR, minus = "moins", numero = "numéro",
            euro = Unit("un euro", "euros"), dollar = Unit("un dollar", "dollars"), pound = Unit("une livre", "livres", feminine = true),
            degree = Unit("un degré", "degrés"), cents = " ",
            lettered = mapOf("CHF" to Unit("un franc", "francs"), "R$" to Unit("un réal", "réaux"), "US$" to Unit("un dollar", "dollars")),
            ordinal = Regex("""(?<![0-9])([0-9]+)(er|re|ère|ème|eme|e)(?![\p{L}0-9])"""),
            feminineOrdinal = { it == "re" || it == "ère" },
            cardinalM = "%spellout-cardinal-masculine", cardinalF = "%spellout-cardinal-feminine",
            ordinalM = "%spellout-ordinal-masculine", ordinalF = "%spellout-ordinal-feminine",
            months = listOf("janvier", "février", "mars", "avril", "mai", "juin", "juillet", "août", "septembre", "octobre", "novembre", "décembre"),
            dateOf = " ", firstDay = "premier",
        ),
        "es" to Words(
            "por ciento", "coma", { h, m -> if (m == null) h else "$h y $m" }, clockPattern = CLOCK_OR_DOT, minus = "menos", numero = "número",
            euro = Unit("un euro", "euros"), dollar = Unit("un dólar", "dólares"), pound = Unit("una libra", "libras", feminine = true),
            degree = Unit("un grado", "grados"), cents = " con ",
            lettered = mapOf("R$" to Unit("un real", "reales"), "US$" to Unit("un dólar", "dólares")),
            ordinal = INDICATOR, feminineOrdinal = FEMININE_INDICATOR,
            cardinalM = "%spellout-cardinal-masculine", cardinalF = "%spellout-cardinal-feminine",
            ordinalM = "%spellout-ordinal-masculine", ordinalF = "%spellout-ordinal-feminine",
            months = listOf("enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre"),
            dateOf = " de ", firstDay = null,
            dotClockBefore = setOf("las", "la", "desde", "hasta", "hacia", "sobre"),
            dotClockAfter = setOf("h", "hs", "hrs", "horas"),
        ),
        "pt" to Words(
            "por cento", "vírgula", { h, m -> if (m == null) h else "$h e $m" }, clockPattern = CLOCK, minus = "menos", numero = "número",
            euro = Unit("um euro", "euros"), dollar = Unit("um dólar", "dólares"), pound = Unit("uma libra", "libras", feminine = true),
            degree = Unit("um grau", "graus"), cents = " e ",
            lettered = mapOf("R$" to Unit("um real", "reais"), "US$" to Unit("um dólar", "dólares")),
            ordinal = INDICATOR, feminineOrdinal = FEMININE_INDICATOR,
            cardinalM = "%spellout-cardinal-masculine", cardinalF = "%spellout-cardinal-feminine",
            ordinalM = "%spellout-ordinal-masculine", ordinalF = "%spellout-ordinal-feminine",
            months = listOf("janeiro", "fevereiro", "março", "abril", "maio", "junho", "julho", "agosto", "setembro", "outubro", "novembro", "dezembro"),
            dateOf = " de ", firstDay = "primeiro",
        ),
        "it" to Words(
            "per cento", "virgola", { h, m -> if (m == null) h else "$h e $m" }, clockPattern = CLOCK_OR_DOT, minus = "meno", numero = "numero",
            euro = Unit("un euro", "euro"), dollar = Unit("un dollaro", "dollari"), pound = Unit("una sterlina", "sterline", feminine = true),
            degree = Unit("un grado", "gradi"), cents = " e ",
            lettered = mapOf("CHF" to Unit("un franco", "franchi"), "R$" to Unit("un real", "reais"), "US$" to Unit("un dollaro", "dollari")),
            ordinal = INDICATOR, feminineOrdinal = FEMININE_INDICATOR,
            cardinalM = "%spellout-cardinal-masculine", cardinalF = "%spellout-cardinal-feminine",
            ordinalM = "%spellout-ordinal-masculine", ordinalF = "%spellout-ordinal-feminine",
            months = listOf("gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio", "agosto", "settembre", "ottobre", "novembre", "dicembre"),
            dateOf = " ", firstDay = "primo",
            dotClockBefore = setOf("alle", "dalle", "ore", "le", "verso", "entro", "fino"),
            dotClockAfter = setOf("h", "ore"),
        ),
        "nl" to Words(
            "procent", "komma", { h, m -> if (m == null) "$h uur" else "$h uur $m" }, clockPattern = CLOCK_OR_DOT_NL, minus = "min", numero = "nummer",
            euro = Unit("een euro", "euro"), dollar = Unit("een dollar", "dollar"), pound = Unit("een pond", "pond"),
            degree = Unit("een graad", "graden"), cents = " ",
            lettered = emptyMap(),
            ordinal = Regex("""(?<![0-9])([0-9]+)(ste|de|e)(?![\p{L}0-9])"""), feminineOrdinal = { false },
            cardinalM = null, cardinalF = null, ordinalM = "%spellout-ordinal", ordinalF = "%spellout-ordinal",
            months = listOf("januari", "februari", "maart", "april", "mei", "juni", "juli", "augustus", "september", "oktober", "november", "december"),
            dateOf = " ", firstDay = null,
            // "uur" after it is part of CLOCK_OR_DOT_NL's match.
            dotClockBefore = setOf("om", "tot", "van", "vanaf", "rond", "tussen"),
            dotClockAfter = setOf("uur"),
        ),
    )

    fun expand(text: String, language: String): String = when {
        language == "de" -> german(text)
        !text.any { it in '0'..'9' } -> text
        else -> WORDS[language]?.let { expandWith(text, language, it) } ?: text
    }

    /**
     * German goes through [GermanTextNormalizer], after the steps the other
     * languages' [expandWith] has and it lacks (#306): digits against letters
     * split off ("MP3", "5G", which reached the model as digits), a minus
     * read, and a zero-led run, a run longer than nine digits, or a phone
     * number's groups read digit by digit (it read "007" as "sieben",
     * "030 1234567" as "dreißig eine Million …").
     */
    private fun german(text: String): String {
        // "9.30 Uhr", the usual German way, as "9:30 Uhr", which the
        // normalizer reads as a time ("neun.dreißig Uhr" before, #311 L12).
        var s = GERMAN_DOT_TIME.replace(text, "$1:$2")
        s = LETTER_DIGIT.replace(s, " ")
        s = MINUS.replace(s, "minus ")
        s = GERMAN_DIGIT_RUN.replace(s) { m ->
            m.value.filter { it in '0'..'9' }.map { GermanTextNormalizer.intToDe((it - '0').toLong()) }.joinToString(" ")
        }
        return GermanTextNormalizer.normalize(s)
    }

    /**
     * A zero-led run with any groups after it ("007", "01067", "030 1234567",
     * "0171/123456"), or a run of ten or more digits. Not part of a date,
     * time or decimal ("01.02.", "09:05", "3,05", "2026-01-05"), nor an hour
     * before "Uhr".
     */
    private val GERMAN_DOT_TIME = Regex("""(?<![0-9.,])([0-9]{1,2})\.([0-9]{2})(?=\s*Uhr(?!\p{L}))""")

    private val GERMAN_DIGIT_RUN =
        Regex("""(?<![0-9.,:]|[0-9][-/])(?:0[0-9]+(?:[ /-][0-9]+)*|[0-9]{10,})(?![0-9]|[.,:][0-9])(?!\s*Uhr)""")

    /**
     * Only the dates and prices of [expand], for an espeak voice (#102):
     * espeak reads clock times, percent and plain numbers in its language
     * itself, but a slash date digit by digit ("tres barra once barra…") and
     * a currency symbol before the number ("R$ 12,50" as "ere dólar doce coma
     * cincuenta"). French, Spanish, Portuguese and Italian; other languages
     * come back unchanged. A dotted date with a two-digit year stays as
     * written: "Python 3.12.10" is a version, which espeak reads with its
     * points.
     */
    fun datesAndMoney(text: String, language: String): String {
        if (language !in ESPEAK_LANGUAGES || !text.any { it in '0'..'9' }) return text
        val w = WORDS.getValue(language)
        return prices(dates(text, language, w, dottedShortYear = false), language, w)
    }

    private val ESPEAK_LANGUAGES = setOf("fr", "es", "pt", "it")

    private fun expandWith(text: String, language: String, w: Words): String {
        val spell = speller(language, null)
        val p = patterns(language)
        var s = NUMBER_SIGN.replace(text) { m ->
            (if (m.groupValues[1] == "N") w.numero.replaceFirstChar(Char::uppercaseChar) else w.numero) + " "
        }
        // "1° maggio", typed with the degree key, is "1º maggio" (#411).
        s = p.dayDegree?.replace(s, "$1º") ?: s
        s = dates(s, language, w)
        val beforeClocks = s
        s = w.clockPattern.replace(s) { m ->
            val h = m.groupValues[1].toInt()
            val min = (m.groupValues[2].ifEmpty { m.groupValues[3] }).ifEmpty { "0" }.toInt()
            if (h > 23 || min > 59) return@replace m.value
            if (m.value[m.groupValues[1].length] == '.' && !dotIsClock(beforeClocks, m, w)) return@replace m.value
            w.clock(spell(h.toLong()), if (min == 0) null else spell(min.toLong()))
        }
        s = w.ordinal.replace(s) { m ->
            val digits = m.groupValues[1]
            if (digits.length > MAX_CARDINAL_DIGITS) return@replace m.value
            speller(language, if (w.feminineOrdinal(m.groupValues[2])) w.ordinalF else w.ordinalM)(digits.toLong())
        }
        // "MP3", "A4", "2x": a digit run against letters is its own word.
        s = LETTER_DIGIT.replace(s, " ")
        s = MINUS.replace(s, w.minus + " ")
        s = prices(s, language, w)
        s = p.degree.replace(s) { m ->
            val n = m.groupValues[1]
            val amount = if (n == "1") w.degree.one else number(n, w, spell) + " " + w.degree.many
            amount + if (m.groupValues[2] == "F") " Fahrenheit" else ""
        }
        s = p.percent.replace(s) { m -> number(m.groupValues[1], w, spell) + " " + w.percent }
        s = p.number.replace(s) { m -> number(m.value, w, spell) }
        return INTEGER.replace(s) { m -> spellDigits(m.value, spell) }
    }

    /**
     * A dotted "10.30" is a time only next to a time word ([Words.dotClockBefore],
     * [Words.dotClockAfter]), and never as a price or a percentage: a symbol
     * before it, or %, ° or a currency after it.
     */
    private fun dotIsClock(text: String, m: MatchResult, w: Words): Boolean {
        val before = text.substring(0, m.range.first).trimEnd()
        val after = text.substring(m.range.last + 1)
        if (before.lastOrNull()?.let { it in "€$£" } == true || NOT_A_TIME_AFTER.containsMatchIn(after)) return false
        val wordBefore = before.takeLastWhile { it.isLetter() }.lowercase()
        val wordAfter = WORD_AFTER.find(after)?.groupValues?.get(1)?.lowercase()
        val inMatch = m.value.takeLastWhile { it.isLetter() }.lowercase() // nl's "uur" is in the match
        return wordBefore in w.dotClockBefore || wordAfter in w.dotClockAfter || inMatch in w.dotClockAfter
    }

    private val NOT_A_TIME_AFTER = Regex("""^\s?[%°€$£]""")
    private val WORD_AFTER = Regex("""^\s?(\p{L}+)""")

    /**
     * Dates (24.10.2026, 24/10/2026, 24-10-2026, 28/02) with the month's name,
     * first, so neither the clock nor the decimal reads them (#138: "05/07/2025"
     * was "cinco siete dos mil veinticinco", "28/02" "veintiocho/cero dos").
     * Day first: all five languages write it so.
     */
    private fun dates(text: String, language: String, w: Words, dottedShortYear: Boolean = true): String {
        val s = DATE.replace(text) { m ->
            if (!dottedShortYear && m.groupValues[2] == "." && m.groupValues[4].length == 2) return@replace m.value
            date(m.groupValues[1], m.groupValues[3], m.groupValues[4], language, w) ?: m.value
        }
        return DAY_MONTH.replace(s) { m ->
            val (day, month) = m.destructured
            // A yearless date has a zero-padded part or a day past 12.
            if (day.toInt() < 13 && !day.startsWith('0') && !month.startsWith('0')) m.value
            else date(day, month, null, language, w) ?: m.value
        }
    }

    /** Prices, the symbol after the number ("12,50 €") or before it ("R$ 12,50", "$3.5"). */
    private fun prices(text: String, language: String, w: Words): String {
        val p = patterns(language)
        val s = p.moneyAfter.replace(text) { m -> money(m.groupValues[1], m.groupValues[2], language, w) }
        // A symbol against a letter ("BR$ 5") keeps a space before its words.
        return p.moneyBefore.replace(s) { m ->
            val glued = m.range.first > 0 && s[m.range.first - 1].isLetter()
            (if (glued) " " else "") + money(m.groupValues[2], m.groupValues[1], language, w)
        }
    }

    /** "5", "07", "2025" → "cinco de julio de dos mil veinticinco"; null when it isn't a day and month. */
    private fun date(day: String, month: String, year: String?, language: String, w: Words): String? {
        val d = day.toInt()
        val mo = month.toInt()
        if (d !in 1..31 || mo !in 1..12) return null
        val dayWords = if (d == 1 && w.firstDay != null) w.firstDay else speller(language, null)(d.toLong())
        val dayMonth = dayWords + w.dateOf + w.months[mo - 1]
        return if (year == null) dayMonth else dayMonth + w.dateOf + speller(language, YEAR)(year.toLong())
    }

    /** "12,50" + € → "doce euros con cincuenta"; "1" + € → "un euro"; "1,00" + R$ → "um real". */
    private fun money(raw: String, symbol: String, language: String, w: Words): String {
        val unit = w.lettered[symbol] ?: when (symbol) { "€" -> w.euro; "$" -> w.dollar; else -> w.pound }
        val spell = speller(language, if (unit.feminine) w.cardinalF else w.cardinalM)
        val (whole, frac) = split(raw)
        val cents = frac?.let { (it + "0").take(2).toInt() }?.takeIf { it > 0 }
        val amount = if (whole == "1") unit.one else spellDigits(whole, spell) + " " + unit.many
        return if (cents == null) amount else amount + w.cents + speller(language, w.cardinalM)(cents.toLong())
    }

    /** `12`, `3,05`, `1.234,56` (either decimal mark, grouping dropped) as words: "tre virgola zero cinque". */
    private fun number(raw: String, w: Words, spell: (Long) -> String): String {
        val (whole, frac) = split(raw)
        val wholeWords = spellDigits(whole, spell)
        if (frac == null) return wholeWords
        val fracWords = if (frac.startsWith('0')) frac.map { spell((it - '0').toLong()) }.joinToString(" ") else spellDigits(frac, spell)
        return wholeWords + " " + w.comma + " " + fracWords
    }

    /** Whole digits and decimal digits of a number as written: thousands grouped, or a lone decimal mark. */
    private fun split(raw: String): Pair<String, String?> {
        val grouped = GROUP_TAIL.containsMatchIn(raw.substringBefore(','))
        val mark = if (grouped) raw.indexOf(',') else raw.indexOfFirst { it == ',' || it == '.' }
        val whole = (if (mark < 0) raw else raw.substring(0, mark)).filter { it in '0'..'9' }
        return whole to (if (mark < 0) null else raw.substring(mark + 1).filter { it in '0'..'9' })
    }

    /** A whole number as words; a long or zero-led string (a phone number, "007") digit by digit. */
    private fun spellDigits(digits: String, spell: (Long) -> String): String =
        if (digits.length > MAX_CARDINAL_DIGITS || (digits.length > 1 && digits[0] == '0')) {
            digits.map { spell((it - '0').toLong()) }.joinToString(" ")
        } else {
            spell(digits.toLong())
        }

    private val spellers = java.util.concurrent.ConcurrentHashMap<String, (Long) -> String>()

    /**
     * ICU spell-out in [language], with [ruleSet] (e.g. `%spellout-ordinal-feminine`)
     * or the default cardinal. A rule set this ICU lacks falls back to the
     * default rather than failing the utterance.
     */
    private fun speller(language: String, ruleSet: String?): (Long) -> String = spellers.getOrPut("$language/$ruleSet") {
        val locale = ULocale.forLanguageTag(language)
        val format = ruleSet?.let { rs -> runCatching { MessageFormat("{0,spellout,$rs}", locale).also { it.format(arrayOf<Any>(1L)) } }.getOrNull() }
            ?: MessageFormat("{0,spellout}", locale)
        // CLDR's Italian rules hyphenate compounds with soft hyphens
        // ("venti\u00ADquattro"), which no tokenizer has a piece for.
        val f: (Long) -> String = { n -> synchronized(format) { format.format(arrayOf<Any>(n)) }.replace("\u00AD", "") }
        f
    }

    /** ICU's rule set for years: Dutch "negentienvijfentachtig" for 1985; the others read a year as a number. */
    private const val YEAR = "%spellout-numbering-year"

    /** Up to 999 999 999 reads as one number; anything longer is digits. */
    private const val MAX_CARDINAL_DIGITS = 9

    private class Patterns(val number: Regex, val percent: Regex, val moneyAfter: Regex, val moneyBefore: Regex, val degree: Regex, val dayDegree: Regex?)

    private fun patterns(language: String): Patterns = PATTERNS.getValue(language)

    private fun patternsFor(groupSeparators: String, w: Words): Patterns {
        val num = """(?:[0-9]{1,3}(?:[$groupSeparators][0-9]{3})+(?:,[0-9]+)?|[0-9]+(?:[.,][0-9]+)?)"""
        val start = """(?<![0-9.,])"""
        val end = """(?![0-9]|[.,][0-9])"""
        // Lettered currencies first, so "R$" is not read as a lone "$"; never
        // inside a longer word ("BR$").
        val currency = (w.lettered.keys.sortedByDescending { it.length }.map { """(?<!\p{L})${Regex.escape(it)}(?!\p{L})""" } + "[€$£]")
            .joinToString("|", "(", ")")
        return Patterns(
            number = Regex("$start$num$end"),
            percent = Regex("$start($num)$end\\s?%"),
            moneyAfter = Regex("$start($num)$end\\s?$currency"),
            moneyBefore = Regex("$currency\\s?($num)$end"),
            // Its minus is read by [MINUS] first.
            degree = Regex("""(?<![0-9.,\p{L}-])""" + "($num)$end" + """(?:\s?°\s?([CF])(?!\p{L})|\s?°)"""),
            // Only a day (1-31) before a month, in the languages whose ordinals end in º: "20° all'ombra" stays degrees.
            dayDegree = if (w.ordinal !== INDICATOR) null else Regex(
                """(?<![0-9.,−-])([1-9]|[12][0-9]|3[01])\s?°(?=\s+(?:de\s+)?(?:${w.months.joinToString("|")})(?!\p{L}))""",
                RegexOption.IGNORE_CASE,
            ),
        )
    }

    /** French groups thousands with plain spaces too, its usual way of writing them; the others only with dots or no-break spaces. */
    private val PATTERNS: Map<String, Patterns> = WORDS.mapValues { (language, w) ->
        patternsFor(if (language == "fr") ". \u00A0\u202F" else ".\u00A0\u202F", w)
    }
}
