package app.marmalade.tts.phonemizer

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.regex.Pattern

// -----------------------------------------------------------------------------
// GermanTextNormalizer — faithful port of misaki.de.normalize_text_de.
//
// Expands numbers, dates, times, currency and abbreviations into clean
// spelled-out German for Pocket German (espeak-ng read its output for Kokoro
// German until #209/#235). Ported from semidark's misaki fork
// (misaki/de.py, Apache-2.0); the executable spec this mirrors is
// scratch/kokoro-german-lab/fixtures/gen_fixtures_de.py and the golden
// vectors in that lab's fixtures.json.
//
// Deliberate differences from misaki (#138): a day before its month after
// "am", "vom", "zum" and the like takes the weak ending ("am vierzehnten
// März", misaki: "vierzehnte"), and a date with no year ("28.02.") is read
// as one ("achtundzwanzigste Februar", misaki: "achtundzwanzig.zweite").
// Since #426 and #427 a number that ends its line or sentence stays a number
// with its full stop, prices read a decimal point, and a price keeps the mark
// after it. The fixture vectors carry these readings.
//
// Java-regex parity note: Python's `re` treats `\b`/`\w`/`\s` as
// Unicode-aware, but java.util.regex is ASCII-only for those unless
// UNICODE_CHARACTER_CLASS is set — without it ä/ö/ü/ß count as non-word
// characters and manufacture false word boundaries, and \s would miss the
// non-breaking space this normalizer folds. Every pattern below is
// compiled through [ure], which sets that flag where it exists (plus
// UNICODE_CASE alongside CASE_INSENSITIVE), so the lookarounds and
// boundaries behave exactly as the Python source does.
//
// Android's regex is ICU, which REJECTS UNICODE_CHARACTER_CLASS
// (IllegalArgumentException; issue #22: German could not speak at all in
// v1.1.0) but whose `\b`/`\w`/`\s`/`\d` are Unicode-aware already. So the
// flag is used only where the platform accepts it ([UNICODE_CLASSES]): the
// JVM unit tests get it, the phone gets ICU's built-in behaviour.
// -----------------------------------------------------------------------------

internal object GermanTextNormalizer {

    // ── cardinal numbers ────────────────────────────────────────────────────

    private val ONES = arrayOf(
        "", "ein", "zwei", "drei", "vier", "fünf", "sechs", "sieben", "acht",
        "neun", "zehn", "elf", "zwölf", "dreizehn", "vierzehn", "fünfzehn",
        "sechzehn", "siebzehn", "achtzehn", "neunzehn",
    )
    private val TENS = arrayOf(
        "", "", "zwanzig", "dreißig", "vierzig", "fünfzig", "sechzig",
        "siebzig", "achtzig", "neunzig",
    )

    /**
     * Integer to German words. [standalone] = false returns "ein" for 1
     * (composition: einhundert, eintausend); true returns "eins".
     *
     * Long, not Int: grouped inputs reach ~10^12 (Milliarden), which
     * overflows Int. The upstream uses arbitrary-precision Python ints;
     * beyond Long the callers below fall back to leaving the digits
     * unchanged rather than overflowing.
     */
    fun intToDe(n: Long, standalone: Boolean = true): String {
        if (n < 0) return "minus " + intToDe(-n)
        if (n == 0L) return "null"
        if (n == 1L) return if (standalone) "eins" else "ein"
        if (n < 20) return ONES[n.toInt()]
        if (n < 100) {
            val ones = (n % 10).toInt()
            val tens = (n / 10).toInt()
            return if (ones != 0) ONES[ones] + "und" + TENS[tens] else TENS[tens]
        }
        if (n < 1_000) {
            val h = (n / 100).toInt()
            val r = n % 100
            return ONES[h] + "hundert" + (if (r != 0L) intToDe(r, standalone = false) else "")
        }
        if (n < 1_000_000) {
            val t = n / 1_000
            val r = n % 1_000
            val prefix = if (t != 1L) intToDe(t, standalone = false) else "ein"
            return prefix + "tausend" + (if (r != 0L) intToDe(r, standalone = false) else "")
        }
        if (n < 1_000_000_000) {
            val m = n / 1_000_000
            val r = n % 1_000_000
            val word = if (m == 1L) "eine Million" else intToDe(m, standalone = false) + " Millionen"
            return word + (if (r != 0L) " " + intToDe(r, standalone = false) else "")
        }
        val b = n / 1_000_000_000
        val r = n % 1_000_000_000
        val word = if (b == 1L) "eine Milliarde" else intToDe(b, standalone = false) + " Milliarden"
        return word + (if (r != 0L) " " + intToDe(r, standalone = false) else "")
    }

    // ── ordinals ────────────────────────────────────────────────────────────

    private val ORD_IRREG = mapOf(1L to "erst", 2L to "zweit", 3L to "dritt", 7L to "siebt", 8L to "acht")

    /** Ordinal stem without inflection suffix. */
    fun ordinalStem(n: Long): String =
        ORD_IRREG[n] ?: (intToDe(n, standalone = false) + if (n < 20) "t" else "st")

    /**
     * Words after which an ordinal takes the weak "-en" ending: dative and
     * accusative articles and their contractions ("am vierzehnten",
     * "den dritten", "seit dem ersten"). Anywhere else "-e" ("der dritte").
     */
    private val WEAK_ENDING_AFTER = setOf("am", "vom", "zum", "beim", "im", "dem", "den", "des", "ab", "seit", "bis")

    /** The ordinal for [n] as written at [start] of [text], ending as the word before it asks. */
    private fun ordinalAt(text: String, start: Int, n: Long): String {
        val before = text.substring(0, start).trimEnd().takeLastWhile { it.isLetter() }.lowercase()
        return ordinalStem(n) + if (before in WEAK_ENDING_AFTER) "en" else "e"
    }

    /**
     * Whether the number and full stop at [at] in [text] are an ordinal
     * (#426): the stop to keep after it ("" or "."), or null for a plain
     * number that ends its sentence ("Er ist 45. Sie ist 43."). Before a
     * lower-case word, another number with a stop ("3. 4. 2026"), a month, a
     * weekday or a noun that ordinals usually count ("Beethovens 9. Sinfonie",
     * [ORDINAL_NOUN]) it is an ordinal. Before another capital it needs a sign right before it: an article or the like
     * ("der 3. Platz", "im 2. Stock"), "in", "ab" or "seit", another ordinal
     * ("der 1. und 2. Weltkrieg"), or a line, sentence or comma that it opens
     * ("1. Punkt"). A word that opens a sentence ("Danach", "Er") leaves only
     * the article as a sign, and the stop stays: "am 14. Danach".
     */
    private fun ordinalStop(text: String, at: IntRange): String? {
        val before = text.substring(maxOf(0, at.first - 40), at.first)
        val after = text.substring(at.last + 1, minOf(text.length, at.last + 21)).trimStart(' ', '\t', '"', '\'', '(')
        val next = after.firstOrNull() ?: '\n'
        return when {
            next == '\n' || SENTENCE_OPENER.containsMatchIn(after) -> ".".takeIf { ARTICLE_BEFORE.containsMatchIn(before) }
            next.isDigit() && !DAY_OR_ORDINAL.containsMatchIn(after) && !AFTER_ORDINAL.containsMatchIn(before) ->
                "".takeIf { ARTICLE_BEFORE.containsMatchIn(before) }
            !next.isUpperCase() -> ""
            // "Schritt 1. Schritt 2." counts its label, not the noun after it.
            ORDINAL_NOUN.find(after)?.let { !before.trimEnd().endsWith(it.value) } == true -> ""
            else -> "".takeIf {
                before.isBlank() || ARTICLE_BEFORE.containsMatchIn(before) || ORDINAL_SIGN_BEFORE.containsMatchIn(before)
            }
        }
    }

    // ── years ─────────────────────────────────────────────────────────────

    /** German year pronunciation: 1985 -> neunzehnhundertfünfundachtzig. */
    fun yearDe(n: Long): String {
        if (n in 1100..1999) {
            val c = n / 100
            val r = n % 100
            return intToDe(c, standalone = false) + "hundert" + (if (r != 0L) intToDe(r, standalone = false) else "")
        }
        return intToDe(n)
    }

    // ── month names & currency ──────────────────────────────────────────────

    private val MONTHS = arrayOf(
        "", "Januar", "Februar", "März", "April", "Mai", "Juni", "Juli",
        "August", "September", "Oktober", "November", "Dezember",
    )

    private val CURRENCY = mapOf("€" to "Euro", "$" to "Dollar", "£" to "Pfund", "¥" to "Yen")

    private val DOT_GROUPS = Regex("[1-9][0-9]{0,2}(?:\\.[0-9]{3})+(?:,[0-9]+)?")
    private val COMMA_GROUPS = Regex("[1-9][0-9]{0,2}(?:(?:,[0-9]{3})+\\.[0-9]+|(?:,[0-9]{3}){2,})")
    private val COMMA_GROUP = Regex("[1-9][0-9]{0,2},[0-9]{3}")

    /**
     * An amount as German or English writes it (#427): a dot groups thousands
     * only before three digits ("1.250"), else it is the decimal mark
     * ("$9.99", "12.50 €"); commas group in "$1,250.00", and in "$1,250" but
     * not in "1,459 €", the price of a litre. Null when it is neither.
     */
    private fun amount(sym: String, num: String, symbolFirst: Boolean): BigDecimal? = when {
        DOT_GROUPS.matches(num) -> num.replace(".", "").replace(",", ".")
        COMMA_GROUPS.matches(num) || (symbolFirst && sym != "€" && COMMA_GROUP.matches(num)) -> num.replace(",", "")
        num.count { it == '.' || it == ',' } <= 1 -> num.replace(",", ".")
        else -> null
    }?.toBigDecimalOrNull()

    /** The price in words, or null to leave it as written. */
    private fun currencyRepl(sym: String, num: String, symbolFirst: Boolean): String? {
        val word = CURRENCY[sym] ?: sym
        val value = amount(sym, num, symbolFirst) ?: return null
        // Exact: toLong() wrapped an amount past Long's range into another number (review L31).
        val centsTotal = try {
            value.multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
        } catch (e: ArithmeticException) {
            return null
        }
        val euros = centsTotal / 100
        val cents = centsTotal % 100
        return if (cents == 0L) {
            intToDe(euros, standalone = false) + " " + word
        } else {
            intToDe(euros, standalone = false) + " " + word + " und " + intToDe(cents, standalone = false) + " Cent"
        }
    }

    // ── regex helper ──────────────────────────────────────────────────────

    /**
     * [Pattern.UNICODE_CHARACTER_CLASS] on the JVM, 0 on Android (ICU throws
     * on the flag and is Unicode-aware without it; see the header).
     */
    private val UNICODE_CLASSES: Int =
        runCatching { Pattern.compile("", Pattern.UNICODE_CHARACTER_CLASS) }
            .fold(onSuccess = { Pattern.UNICODE_CHARACTER_CLASS }, onFailure = { 0 })

    private fun ure(pattern: String, ignoreCase: Boolean = false): Regex {
        var flags = UNICODE_CLASSES
        if (ignoreCase) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        return Pattern.compile(pattern, flags).toRegex()
    }

    // Abbreviation table, applied in order. Each triple is
    // (pattern, replacement, ignoreCase). Order matches misaki/de.py.
    private data class Abbr(val re: Regex, val to: String)

    private val ABBREVIATIONS: List<Abbr> = buildList {
        fun add(pattern: String, to: String, ignoreCase: Boolean = false) =
            add(Abbr(ure(pattern, ignoreCase), to))

        add("""\bDr\.(?=\s)""", "Doktor")
        add("""\bProf\.(?=\s)""", "Professor")
        add("""\bHr\.(?=\s)""", "Herr ")
        add("""\bFr\.(?=\s[A-ZÄÖÜ])""", "Frau")
        add("""\bDipl\.\s*-?\s*Ing\.""", "Diplom-Ingenieur")
        add("""\bStr\.(?=\s)""", "Straße")
        add("""\bNr\.(?=\s*\d)""", "Nummer")
        add("""\bTel\.(?=\s)""", "Telefon")
        add("""\bAbt\.(?=\s)""", "Abteilung")
        add("""\bGmbH\b""", "Gesellschaft mit beschränkter Haftung")
        add("""\bAG\b(?=[\s,.]|$)""", "Aktiengesellschaft")
        add("""\bz\.\s*B\.""", "zum Beispiel", ignoreCase = true)
        add("""\bd\.\s*h\.""", "das heißt", ignoreCase = true)
        add("""\bu\.\s*a\.""", "unter anderem", ignoreCase = true)
        add("""\bbzw\.""", "beziehungsweise", ignoreCase = true)
        add("""\busw\.""", "und so weiter", ignoreCase = true)
        add("""\betc\.""", "et cetera", ignoreCase = true)
        add("""\bca\.""", "circa", ignoreCase = true)
        add("""\bvgl\.""", "vergleiche", ignoreCase = true)
        add("""\binkl\.""", "inklusive", ignoreCase = true)
        add("""\bexkl\.""", "exklusive", ignoreCase = true)
        add("""\bggf\.""", "gegebenenfalls", ignoreCase = true)
        add("""\bi\.\s*d\.\s*R\.""", "in der Regel", ignoreCase = true)
        add("""\bo\.\s*ä\.""", "oder ähnliches", ignoreCase = true)
        add("""\bu\.\s*U\.""", "unter Umständen", ignoreCase = true)
        // Month abbreviations.
        val months = listOf(
            "Jan" to "Januar", "Feb" to "Februar", "Mär" to "März", "Apr" to "April",
            "Jun" to "Juni", "Jul" to "Juli", "Aug" to "August", "Sep" to "September",
            "Okt" to "Oktober", "Nov" to "November", "Dez" to "Dezember",
        )
        for ((abbr, full) in months) add("""\b$abbr\.(?=\s)""", full)
    }

    // Both end on a digit: a mark after the amount is the sentence's ("Es kostet €5. Dann").
    private val CURRENCY_BEFORE = ure("""([€$£¥])\s*(\d+(?:[.,]\d+){0,9})""")
    private val CURRENCY_AFTER = ure("""(\d+(?:[.,]\d+){0,9})\s*([€$£¥])""")
    private val TIME_RE = ure("""\b(\d{1,2}):(\d{2})\b(?:\s*Uhr\b)?""")
    private val DATE_RE = ure("""\b(\d{1,2})\.(\d{1,2})\.(\d{4})\b""")
    /** Names a version follows: "Node 18.12.11" is no date. */
    private val SOFTWARE = setOf(
        "version", "release", "build", "kernel", "node", "windows", "android", "ios", "macos", "linux", "ubuntu", "chrome",
        "firefox", "safari", "python", "java",
    )
    private val SHORT_DATE_RE = ure("""(?<![\d.,])(\d{1,2})\.(\d{1,2})\.(\d{2})\b(?![.,]?\d)""")
    private val DAY_MONTH_RE = ure("""(?<![\d.])(\d{1,2})\.(\d{1,2})\.(?!\d)""")
    /** After a date with no year: the text ends, the line ends, or a sentence starts. */
    private val ENDS_SENTENCE = ure("""^(?:\s*$|[ \t]*\n|[ \t]+["„(A-ZÄÖÜ])""")
    /** On one line only (a line break after the stop ends the sentence, but for a date's wrap before its month), and no decimal's or version's last part (#426). */
    private val ORDINAL_RE = ure(
        """(?<!\d)(?<!\d[.,:])(\d{1,2})\.(?:[ \t]|\n(?=(?:${MONTHS.drop(1).joinToString("|")})\b))""",
    )
    private val ARTICLE_BEFORE = ure(
        """(?<!\p{L})(?:der|die|das|dem|den|des|am|im|zum|zur|vom|beim|dessen|deren|[mdsk]?ein(?:e[mnrs]?)?|ihr(?:e[mnrs]?)?|""" +
            """unser(?:e[mnrs]?)?|euer|eure[mnrs]?|jede[mnrs]?|diese[mnrs]?|welche[mnrs]?)[ \t]+$""",
        ignoreCase = true,
    )
    private val ORDINAL_SIGN_BEFORE = ure(
        """(?<!\p{L})(?:in|ab|seit)[ \t]+$""" +
            """|\d\.[ \t]*(?:und|oder|bis|sowie|[-–/])[ \t]*$""" +
            """|\n[ \t]*$|\p{L}["')]?[.!?…,]["')]?[ \t]+$""",
        ignoreCase = true,
    )
    private val AFTER_ORDINAL = ure("""\d\.[ \t]*$""")
    private val DAY_OR_ORDINAL = ure("""^\d{1,2}\.(?!\d)""")
    /** In the singular: a plural opens a sentence ("Punkt 12. Minuten später"). */
    private val ORDINAL_NOUN = ure(
        """^(?:Januar|Jänner|Februar|März|April|Mai|Juni|Juli|August|September|Oktober|November|Dezember|""" +
            """Montag|Dienstag|Mittwoch|Donnerstag|Freitag|Samstag|Sonnabend|Sonntag|Advent|""" +
            """Platz|Plätze|Rang|Stelle|Preis|Sieger|Auflage|Ausgabe|Band|Teil|Kapitel|Absatz|Satz|Akt|Szene|Strophe|Staffel|""" +
            """Folge|Episode|Sinfonie|Symphonie|Geburtstag|Jahrestag|Todestag|Hochzeitstag|Jubiläum|Bundesliga|Liga|Klasse|""" +
            """Runde|Etappe|Spieltag|Halbzeit|Stock|Stockwerk|Etage|Obergeschoss|Untergeschoss|Reihe|Weltkrieg|Jahrhundert|""" +
            """Jahrtausend|Jahr|Lebensjahr|Halbjahr|Quartal|Semester|Monat|Woche|Tag|Stunde|Minute|Generation|Hand|Mal|Kind|""" +
            """Ehe|Versuch|Schritt|Punkt|Grad|Mose|Vorsitzender?|Bürgermeister(?:in)?|Bezirk|Armee|Division)(?:e?s)?\b""",
    )
    /** Words that open a sentence, none of them a noun an ordinal counts ("am 3. Morgen"). */
    private val SENTENCE_OPENER = ure(
        """^(?:Er|Sie|Es|Wir|Ich|Ihr|Du|Man|Der|Die|Das|Dem|Den|Ein|Eine|Einen|Einem|Einer|Danach|Dann|Dort|Da|Dabei|""" +
            """Damit|Dafür|Dazu|Darum|Deshalb|Dies|Diese|Dieser|Dieses|Und|Oder|Aber|Doch|Denn|Nun|Jetzt|Hier|Heute|Gestern|""" +
            """Später|Vorher|Zuvor|Seitdem|Im|Am|In|An|Auf|Aus|Bei|Mit|Nach|Von|Vor|Für|Zu|Zum|Zur|Um|Wenn|Als|Weil|Ob|Wie|""" +
            """Was|Wer|Wo|Warum|Alle|Alles|Auch|Noch|Nur|So|Sein|Seine|Ihre|Mein|Meine|Unser|Unsere|Kein|Keine|Nicht|Nein|Ja)\b""",
    )
    /** Not a part of a decimal ("1234,56"), but of a list of years ("2006,2010"). */
    private val YEAR_RE = ure(
        """(?:(?<!\d,)|(?<=\b(?:19|20)\d{2},)(?=(?:19|20)\d{2}\b))\b(\d{4})\b(?!,(?!(?:19|20)\d{2}\b)\d)""",
    )
    private val GROUPED_NUM_RE = ure("""\b\d{1,3}(?:\.\d{3})+(?:,\d+)?\b""")
    private val DECIMAL_RE = ure("""\b(\d+),(\d+)\b""")
    private val REMAINING_TIME_RE = ure("""\b\d{1,2}:\d{2}\b(?:\s*Uhr\b)?""")
    private val PLAIN_INT_RE = ure("""\b(\d+)\b""")
    private val MULTISPACE_RE = ure("""[ \t]{2,}""")
    private val MULTINEWLINE_RE = ure("""\n{3,}""")
    private val NON_BREAKING_WS = ure("""[^\S \n]""")

    /** Normalize German text for TTS. */
    fun normalize(input: String): String {
        if (input.isEmpty()) return input
        var text = input

        // 1. Quotes -> ASCII
        text = text.replace('„', '"').replace('“', '"') // „ "
        text = text.replace('‘', '\'').replace('’', '\'') // ' '
        text = text.replace('«', '"').replace('»', '"') // « »
        text = text.replace('‹', '"').replace('›', '"') // ‹ ›

        // 2. Non-breaking whitespace -> space
        text = NON_BREAKING_WS.replace(text, " ")

        // 3. Abbreviations
        for (abbr in ABBREVIATIONS) text = abbr.re.replace(text, abbr.to)

        // 4. Currency (symbol before or after amount)
        text = CURRENCY_BEFORE.replace(text) { m ->
            currencyRepl(m.groupValues[1], m.groupValues[2], symbolFirst = true) ?: m.value
        }
        text = CURRENCY_AFTER.replace(text) { m ->
            currencyRepl(m.groupValues[2], m.groupValues[1], symbolFirst = false) ?: m.value
        }

        // 5. Times (HH:MM), optional trailing "Uhr" consumed
        text = TIME_RE.replace(text) { m ->
            val h = m.groupValues[1].toInt()
            val mi = m.groupValues[2].toInt()
            if (h > 23 || mi > 59) m.value
            else intToDe(h.toLong()) + " Uhr" + (if (mi != 0) " " + intToDe(mi.toLong()) else "")
        }

        // 6. Full dates (DD.MM.YYYY)
        val beforeDates = text
        text = DATE_RE.replace(text) { m ->
            val d = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val y = m.groupValues[3].toLong()
            if (d < 1 || d > 31 || mo < 1 || mo > 12) m.value
            else ordinalAt(beforeDates, m.range.first, d.toLong()) + " " + MONTHS[mo] + " " + yearDe(y)
        }

        // With a two-digit year ("24.12.25", #447): a zero-padded part, a day
        // past 12 or a word like "am" before it, so "Python 3.12.10" isn't one.
        val beforeShortDates = text
        text = SHORT_DATE_RE.replace(text) { m ->
            val (day, month, year) = m.destructured
            val d = day.toInt()
            val mo = month.toInt()
            val word = beforeShortDates.substring(0, m.range.first).trimEnd().takeLastWhile { it.isLetter() }.lowercase()
            val dated = day.startsWith('0') || month.startsWith('0') || d > 12 || word in WEAK_ENDING_AFTER
            if (d !in 1..31 || mo !in 1..12 || !dated || word in SOFTWARE) return@replace m.value
            val yearWords = (if (year.startsWith('0')) "null " else "") + intToDe(year.toLong())
            ordinalAt(beforeShortDates, m.range.first, d.toLong()) + " " + MONTHS[mo] + " " + yearWords
        }

        // 6b. Dates without a year (DD.MM.): with a zero-padded part
        // ("28.02.") or after "am", "bis zum" and the like, so a version or
        // section number ("Python 3.12.", "Abschnitt 2.3.") stays a number.
        // Not a time after "um" ("um 9.10."). The closing period stays where
        // a sentence ends there.
        val beforeDayMonth = text
        text = DAY_MONTH_RE.replace(text) { m ->
            val d = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val word = beforeDayMonth.substring(0, m.range.first).trimEnd().takeLastWhile { it.isLetter() }
            val padded = m.groupValues[1].startsWith('0') || m.groupValues[2].startsWith('0')
            val dateWord = word.lowercase() in WEAK_ENDING_AFTER
            if (d < 1 || d > 31 || mo < 1 || mo > 12 || word.equals("um", ignoreCase = true) || !(padded || dateWord)) {
                return@replace m.value
            }
            val rest = beforeDayMonth.substring(m.range.last + 1)
            val period = if (ENDS_SENTENCE.containsMatchIn(rest)) "." else ""
            ordinalAt(beforeDayMonth, m.range.first, d.toLong()) + " " + MONTHS[mo] + period
        }

        // 7. Ordinals mid-sentence (e.g. "am 3. Mai") — 1-2 digit only
        val beforeOrdinals = text
        text = ORDINAL_RE.replace(text) { m ->
            val stop = ordinalStop(beforeOrdinals, m.range) ?: return@replace m.value
            ordinalAt(beforeOrdinals, m.range.first, m.groupValues[1].toLong()) + stop + " "
        }

        // 8. Standalone years (1100-2099)
        text = YEAR_RE.replace(text) { m ->
            val n = m.groupValues[1].toLong()
            if (n in 1100..2099) yearDe(n) else intToDe(n)
        }

        // 9. German-format numbers: 1.234.567 or 1.234,56
        text = GROUPED_NUM_RE.replace(text) { m ->
            val cleaned = m.value.replace(".", "").replace(",", ".")
            val d = cleaned.toDoubleOrNull() ?: return@replace m.value
            if (d == Math.floor(d) && !d.isInfinite()) {
                val ip = cleaned.substringBefore(".").toLongOrNull() ?: return@replace m.value
                intToDe(ip)
            } else {
                val parts = cleaned.split(".")
                val ip = parts[0].toLongOrNull() ?: return@replace m.value
                intToDe(ip) + " Komma " + parts[1].map { intToDe(it.digitToInt().toLong()) }.joinToString(" ")
            }
        }

        // Decimal comma (3,14)
        text = DECIMAL_RE.replace(text) { m ->
            val ip = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            val fp = m.groupValues[2]
            intToDe(ip) + " Komma " + fp.map { intToDe(it.digitToInt().toLong()) }.joinToString(" ")
        }

        // Plain integers, keeping any invalid HH:MM text that survived the
        // time pass unchanged.
        val timeSpans = REMAINING_TIME_RE.findAll(text).map { it.range }.toList()
        text = PLAIN_INT_RE.replace(text) { m ->
            val covered = timeSpans.any { it.first <= m.range.first && m.range.last <= it.last }
            if (covered) m.value
            else m.groupValues[1].toLongOrNull()?.let { intToDe(it) } ?: m.value
        }

        // 10. Whitespace cleanup
        text = MULTISPACE_RE.replace(text, " ")
        text = MULTINEWLINE_RE.replace(text, "\n\n")
        return text.trim()
    }
}
