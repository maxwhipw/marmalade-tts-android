package app.marmalade.tts.preprocessing

import app.marmalade.tts.R
import app.marmalade.tts.preprocessing.RegexClasses.ENDS
import app.marmalade.tts.preprocessing.RegexClasses.JOINED
import app.marmalade.tts.preprocessing.RegexClasses.SPACE
import app.marmalade.tts.preprocessing.RegexClasses.STARTS
import app.marmalade.tts.preprocessing.RegexClasses.UNSPACED
import app.marmalade.tts.preprocessing.RegexClasses.WORD

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   Preprocessor.apply(text, enabledRules)
//     │
//     ▼
//   for rule in PreprocessingRules.ALL:
//      if rule.name in enabledRules: text = rule.transform(text)
//
//   Each rule is a pure (String) -> String function. Composition order
//   matters — see ALL's ordering rationale. Ports the CLI's rule set in
//   `marmalade_tts/preprocessing.py`, with the same stable rule names so
//   users moving between CLI and Android see the same keys.
//
//   Number-to-words uses a small pure-Kotlin spell-out implementation
//   instead of `android.icu.text.RuleBasedNumberFormat`. The latter is
//   *runtime*-available since API 24 but is NOT in the compileSdk
//   android.jar stub, so referencing it directly is a compile error.
//   Reflection would work, but a 50-line en-US cardinal/ordinal table
//   is simpler and keeps the rule deterministic for tests.
// -----------------------------------------------------------------------------

/**
 * Catalog of named text preprocessing rules.
 *
 * Ported from `marmalade_tts/preprocessing.py` in marmalade-tts-cli. Rule
 * names match the CLI exactly so a user toggling, say, `abbreviation` in
 * the Android Settings sees the same behaviour as `abbreviation` in their
 * CLI config.
 *
 * Order in [ALL] = order of application (priority). The CLI's `priority`
 * list dictates this — code first (#143), then emoji-strip, formatting strippers next,
 * structured patterns (email/url) before generic numbers, currency before
 * numbers (so `$100` doesn't become "100"), abbreviations before
 * filenames (both have dots), bare numbers last.
 */
object PreprocessingRules {

    // No `\s`, `\w`, `\d` or `\b` in these patterns: the phone reads them
    // differently from the tests. [RegexClasses] has what to write instead.

    // -- Number spell-out -----------------------------------------------------
    //
    // Pure-Kotlin en-US cardinal/ordinal spell-out for integers up to one
    // less than a trillion. Output style matches num2words(): hyphenated
    // tens-units ("forty-two"), space-separated scale groups ("one
    // thousand two hundred"), no commas, no "and" before tens.
    //
    // Why hand-rolled instead of android.icu.text.RuleBasedNumberFormat:
    // the ICU class is *runtime*-available since API 24 but is not in the
    // compileSdk android.jar stub, so a direct reference fails to compile.
    // num2words on Python supports arbitrary locales; we only ship English
    // engines for now, so the small table below is good enough — and it
    // keeps tests independent of any Android SDK quirks.

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight",
        "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
        "sixteen", "seventeen", "eighteen", "nineteen",
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty",
        "sixty", "seventy", "eighty", "ninety",
    )
    // Cardinal → ordinal substitution for the simple word forms. Anything
    // else gets "th" appended (matches num2words' en behaviour: "forty-two"
    // → "forty-second" handled by suffixing the units word's ordinal form).
    private val CARDINAL_TO_ORDINAL: Map<String, String> = mapOf(
        "zero" to "zeroth",
        "one" to "first",
        "two" to "second",
        "three" to "third",
        "four" to "fourth",
        "five" to "fifth",
        "six" to "sixth",
        "seven" to "seventh",
        "eight" to "eighth",
        "nine" to "ninth",
        "ten" to "tenth",
        "eleven" to "eleventh",
        "twelve" to "twelfth",
        "thirteen" to "thirteenth",
        "fourteen" to "fourteenth",
        "fifteen" to "fifteenth",
        "sixteen" to "sixteenth",
        "seventeen" to "seventeenth",
        "eighteen" to "eighteenth",
        "nineteen" to "nineteenth",
        "twenty" to "twentieth",
        "thirty" to "thirtieth",
        "forty" to "fortieth",
        "fifty" to "fiftieth",
        "sixty" to "sixtieth",
        "seventy" to "seventieth",
        "eighty" to "eightieth",
        "ninety" to "ninetieth",
        "hundred" to "hundredth",
        "thousand" to "thousandth",
        "million" to "millionth",
        "billion" to "billionth",
    )

    /** Spell out a non-negative integer 0..999 as English words. */
    private fun spellUnder1000(n: Long): String {
        require(n in 0L..999L)
        if (n < 20L) return ONES[n.toInt()]
        if (n < 100L) {
            val t = (n / 10).toInt()
            val u = (n % 10).toInt()
            return if (u == 0) TENS[t] else "${TENS[t]}-${ONES[u]}"
        }
        val h = (n / 100).toInt()
        val rest = n % 100
        return if (rest == 0L) "${ONES[h]} hundred"
        else "${ONES[h]} hundred ${spellUnder1000(rest)}"
    }

    // Short-scale names, largest first. Quintillion covers all of Long
    // (max ≈ 9.2 quintillion), so every value the digit regexes can parse
    // spells out — a bigger number used to trip spellUnder1000's require and
    // fail the whole utterance through the ordinal rule, which has no catch.
    private val SCALES = listOf(
        1_000_000_000_000_000_000L to "quintillion",
        1_000_000_000_000_000L to "quadrillion",
        1_000_000_000_000L to "trillion",
        1_000_000_000L to "billion",
        1_000_000L to "million",
        1_000L to "thousand",
    )

    /** Spell out an integer as English words. */
    private fun spellCardinal(n: Long): String {
        if (n < 0L) return "minus ${spellCardinal(-n)}"
        if (n < 1000L) return spellUnder1000(n)
        val (size, name) = SCALES.first { n >= it.first }
        val rest = n % size
        val prefix = "${spellUnder1000(n / size)} $name"
        return if (rest == 0L) prefix else "$prefix ${spellCardinal(rest)}"
    }

    /**
     * Spell out a non-negative integer as an English ordinal.
     *
     * Logic mirrors num2words' en behaviour: spell the cardinal, then
     * replace the last word with its ordinal form. For "forty-two" the
     * last *segment* (after the hyphen) is the units word.
     */
    private fun spellOrdinal(n: Long): String {
        if (n < 0L) return "minus ${spellOrdinal(-n)}"
        val cardinal = spellCardinal(n)
        // Split on the last space — the trailing token is what gets the
        // ordinal suffix. Handle the hyphenated tens-units form ("forty-
        // two" → "forty-second") by descending into the last hyphenated
        // segment.
        val lastSpace = cardinal.lastIndexOf(' ')
        val head = if (lastSpace == -1) "" else cardinal.substring(0, lastSpace + 1)
        val tail = if (lastSpace == -1) cardinal else cardinal.substring(lastSpace + 1)
        val ordinalTail = if (tail.contains('-')) {
            val hyphenIdx = tail.lastIndexOf('-')
            val tHead = tail.substring(0, hyphenIdx + 1)
            val tTail = tail.substring(hyphenIdx + 1)
            tHead + (CARDINAL_TO_ORDINAL[tTail] ?: "${tTail}th")
        } else {
            CARDINAL_TO_ORDINAL[tail] ?: "${tail}th"
        }
        return head + ordinalTail
    }

    // -- Currency rule --------------------------------------------------------
    //
    // $100 → 100 dollars; $3.50 → 3 dollars and 50 cents; £42 → 42 pounds.
    // Matches the CLI's `currency` rule in ts/src/preprocessing.ts — keep the
    // two in sync.
    //
    // The integer part is INT_GROUPED (a strict 3-digit-grouped run or a plain
    // digit run), so "$1,500" is read as one amount ("1500 dollars") instead of
    // "one dollar,five hundred". The commas are stripped before parsing.

    // An integer, optionally with thousands separators. The grouped branch
    // demands strict 1-3 digits then one or more `,DDD` groups, so "1,234" and
    // "12,345,678" match but "1,2,3" (short groups) and "2019, 300" (comma+
    // space, no group) do not. The plain branch handles ungrouped runs. Grouped
    // branch first so the longer match wins. Mirrors the CLI's INT_GROUPED.
    private const val INT_GROUPED = "(?:\\p{Nd}{1,3}(?:,\\p{Nd}{3})+|\\p{Nd}+)"

    // The fraction capture spans the full run (`\d+`, not `\d{1,2}`) so
    // over-long decimals ($3.501) can be rejected in the callback rather than
    // partially matched ($3.50 + a stray "1"). Mirrors ts/src/preprocessing.ts.
    // A scale word after the amount ("$1.5 billion") is captured too: the
    // amount and the scale come first and the currency name after ("1.5
    // billion dollars"), leaving the decimal to the number rule (#121), and
    // so is its abbreviation glued to the amount ("$1.5B", "$50M", "£2bn",
    // "$10k": #311 M4, which read "one dollar and fifty cents B").
    private val currencyRegex = Regex(
        "([\$£€¥])($INT_GROUPED(?:\\.\\p{Nd}+)?|\\.\\p{Nd}+)" +
            "(?:[$SPACE]+((?i:thousand|million|billion|trillion))$ENDS|((?i:[kmbt]|bn|mn|tn))$ENDS)?",
    )
    private val SCALE_ABBREVIATIONS = mapOf(
        "k" to "thousand", "m" to "million", "mn" to "million", "b" to "billion", "bn" to "billion",
        "t" to "trillion", "tn" to "trillion",
    )

    // Singular/plural names per unit. Plurals are explicit per currency:
    // yen is invariant (no "s"), so "¥100" reads "100 yen", not "100 yens".
    // An empty minor means the currency has no spoken subunit; "units" is the
    // unknown-symbol fallback. Mirrors the CLI's per-currency plural table in
    // ts/src/preprocessing.ts (CLI 2e72c6e) — keep the two in sync, with ONE
    // deliberate divergence: the CLI's minor plural for £ is "pennys" (the form
    // its espeak pipeline was tuned against); Android keeps "pennies", the form
    // this port has always emitted.
    private data class CurrencyNames(
        val majorSingular: String,
        val majorPlural: String,
        val minorSingular: String,
        val minorPlural: String,
    )

    private val currencySymbols: Map<String, CurrencyNames> = mapOf(
        "$" to CurrencyNames("dollar", "dollars", "cent", "cents"),
        "£" to CurrencyNames("pound", "pounds", "penny", "pennies"),
        "€" to CurrencyNames("euro", "euros", "cent", "cents"),
        "¥" to CurrencyNames("yen", "yen", "", ""),
    )

    /** The sign after the amount, as much of Europe writes it ("50 €", #412). Not "$", nor a sign that belongs to the next amount. */
    private val currencyAfterRegex =
        Regex("(?<![$JOINED.,\$£€¥])($INT_GROUPED(?:\\.\\p{Nd}+)?)[ \u00A0\u202F]?([€£¥])(?![$JOINED]| ?\\p{Nd})")

    private fun expandCurrency(text: String): String {
        val signFirst = currencyRegex.replace(text) { m ->
            val scale = m.groupValues[3].ifEmpty { SCALE_ABBREVIATIONS[m.groupValues[4].lowercase()].orEmpty() }
            // "US$100": the letters keep a space before the amount (#447).
            val gap = if (m.range.first > 0 && text[m.range.first - 1].isLetter()) " " else ""
            money(m.groupValues[1], m.groupValues[2], scale)?.let { gap + it } ?: m.value
        }
        return currencyAfterRegex.replace(signFirst) { m -> money(m.groupValues[2], m.groupValues[1]) ?: m.value }
    }

    /** [amount] of [sym]'s currency in words, or null to leave it as written. */
    private fun money(sym: String, amount: String, scale: String = ""): String? {
        val names = currencySymbols[sym] ?: CurrencyNames("units", "units", "", "")
        if (scale.isNotEmpty()) return "$amount $scale ${names.majorPlural}"
        if ("." in amount) {
            val parts = amount.split(".", limit = 2)
            // Over-long decimal (>2 fraction digits) is not a currency minor
            // unit — "$3.501" is not "3 dollars 50 cents 1". Leave the token
            // for the number rule to verbalize as a plain decimal instead of
            // partially matching.
            if (parts[1].length > 2) return null
            // toLongOrNull: a >19-digit amount overflows Long; leave the
            // match unchanged rather than throwing out of the pipeline
            // (same policy as expandOrdinal / expandNumber).
            val majorN = parts[0].replace(",", "").ifEmpty { "0" }.toLongOrNull() ?: return null
            // One fraction digit is tenths: "$3.5" is 50 cents, not 5 (#121).
            val minorN = parts[1].padEnd(2, '0').toLongOrNull() ?: return null
            val pieces = mutableListOf<String>()
            if (majorN > 0L) {
                pieces += "$majorN ${if (majorN == 1L) names.majorSingular else names.majorPlural}"
            }
            if (minorN > 0L && names.minorSingular.isNotEmpty()) {
                pieces += "$minorN ${if (minorN == 1L) names.minorSingular else names.minorPlural}"
            }
            // "$0.00": zero of the major unit, not a bare "0.00" (review L10).
            return if (pieces.isEmpty()) "0 ${names.majorPlural}" else pieces.joinToString(" and ")
        }
        val n = amount.replace(",", "").toLongOrNull() ?: return null
        return "$n ${if (n == 1L) names.majorSingular else names.majorPlural}"
    }

    // -- Percentage rule ------------------------------------------------------
    //
    // 50% → 50 percent. CLI: _percentage. Only from a number's first digit: tried
    // from each, a long run of digits took seconds (#456).

    private val percentageRegex = Regex("(?<!\\p{Nd})(\\p{Nd}+(?:\\.\\p{Nd}+)?)%")
    private fun expandPercentage(text: String): String =
        percentageRegex.replace(text) { m -> "${m.groupValues[1]} percent" }

    // -- Ordinal rule ---------------------------------------------------------
    //
    // 1st → first, 23rd → twenty-third. CLI: _ordinal.

    // With its thousands commas ("1,000th", #447), never the tail of a number.
    private val ordinalRegex = Regex("(?<![$JOINED])(?<!\\p{Nd}\\.)((?<!\\p{Nd},)$INT_GROUPED|\\p{Nd}{1,2})(?:st|nd|rd|th)$ENDS")
    private fun expandOrdinal(text: String): String =
        ordinalRegex.replace(text) { m ->
            val n = m.groupValues[1].replace(",", "").toLongOrNull() ?: return@replace m.value
            spellOrdinal(n)
        }

    // -- Time rule ------------------------------------------------------------
    //
    // 10:30 → ten thirty, 3:00 PM → three PM, 14:00 → fourteen hundred,
    // 7 pm → seven PM. CLI: _time.

    // The space before AM/PM sits inside the optional group, and the end is
    // a lookahead, so the space after a bare time survives ("at 9:30
    // tomorrow" was "nine thirtytomorrow") and "p.m." matches before a
    // space. Only spaces or tabs may come before the suffix, so "Am I late?"
    // on the next line stays a question. CLI: ts/src/preprocessing.ts.
    private const val MERIDIEM = "(?i:am|pm|a\\.m\\.|p\\.m\\.)"
    // Not a part of a longer colon run: "1:05:30" (a duration or timestamp)
    // was "one oh five:thirty" (review L10).
    private val timeRegex = Regex(
        "(?<![$JOINED:])(\\p{Nd}{1,2}):(\\p{Nd}{2})(?:[ \\t]*($MERIDIEM))?(?![$JOINED]|:\\p{Nd})",
    )

    // An hour with no minutes is a time only with its suffix: "7 pm", "7am".
    // Not the tail of a decimal or a longer number ("3.5 pm" stays).
    private val hourRegex = Regex("(?<![$JOINED.,\\:])(\\p{Nd}{1,2})[ \\t]?($MERIDIEM)(?![$JOINED])")

    // English Pocket (and espeak) read a lowercase "am" as the word ("seven oh
    // five am" came out "I am"), but "AM" and "a.m." as letters (#188). The
    // dotted forms stay as written, so a sentence-ending "p.m." keeps its
    // full stop.
    private fun meridiem(suffix: String): String =
        if ('.' in suffix) suffix else suffix.uppercase()

    private fun expandTime(text: String): String =
        timeRegex.replace(text) { m ->
            val hour = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            val minute = m.groupValues[2].toLongOrNull() ?: return@replace m.value
            // No clock reads "25:99" (review L10).
            if (hour > 24L || minute > 59L) return@replace m.value
            val suffix = meridiem(m.groupValues[3])
            val h = spellCardinal(hour)
            when {
                minute == 0L && suffix.isNotEmpty() -> "$h $suffix"
                minute == 0L && hour >= 13L -> "$h hundred"
                minute == 0L -> "$h o'clock"
                else -> {
                    val mi = if (minute < 10L) "oh ${spellCardinal(minute)}"
                    else spellCardinal(minute)
                    if (suffix.isNotEmpty()) "$h $mi $suffix" else "$h $mi"
                }
            }
        }.let { withMinutes ->
            hourRegex.replace(withMinutes) { m ->
                val hour = m.groupValues[1].toLong()
                if (hour !in 1L..12L) return@replace m.value
                "${spellCardinal(hour)} ${meridiem(m.groupValues[2])}"
            }
        }

    // -- Date rule ------------------------------------------------------------
    //
    // 01/15/2025 → January fifteenth, 2025; 25/12/2025 → the twenty-fifth of
    // December 2025. CLI: _date_slash, which reads every date month first.
    //
    // The order (#311 L13): a first part over 12 is a day, a second over 12 a
    // day; when both could be months, the phone's region decides: month first
    // only where people write it so (the US and a few others, or a locale
    // with no region), day first everywhere else (en-GB, en-IN, en-AU …).
    // A date neither order can read ("13/13/2025") stays whole: the number
    // rule leaves its parts alone rather than reading "thirteen/thirteen".

    private val dateRegex = Regex("$STARTS(\\p{Nd}{1,2})/(\\p{Nd}{1,2})/(\\p{Nd}{4})$ENDS")
    private val MONTHS = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    /** Regions that write the month first; "" is a locale with no region (the status quo). */
    private val MONTH_FIRST_REGIONS = setOf("", "US", "PH", "CA", "PR", "GU", "AS", "MP", "VI", "UM", "FM", "MH", "PW")

    private fun expandDate(text: String): String =
        dateRegex.replace(text) { m ->
            val a = m.groupValues[1].toLong()
            val b = m.groupValues[2].toLong()
            // Keep the year literal so the number rule doesn't verbalize it
            // (we explicitly preserve years 1900-2099).
            val year = m.groupValues[3]
            val monthFirst = when {
                a !in 1L..31L || b !in 1L..31L -> return@replace m.value
                a > 12L && b > 12L -> return@replace m.value
                a > 12L -> false
                b > 12L -> true
                else -> java.util.Locale.getDefault().country.uppercase() in MONTH_FIRST_REGIONS
            }
            if (monthFirst) "${MONTHS[(a - 1L).toInt()]} ${spellOrdinal(b)}, $year"
            else "the ${spellOrdinal(a)} of ${MONTHS[(b - 1L).toInt()]} $year"
        }

    // -- Email rule -----------------------------------------------------------
    //
    // user@example.com → user at example dot com. Mirrors the `email` rule in
    // ts/src/preprocessing.ts (CLI 8fbbb63) — keep the two in sync.
    //
    // Bounded quantifiers (RFC limits: local ≤64, labels ≤63, domain ≤255) keep
    // this linear. An unbounded `+` was quadratic — a long unbroken run of
    // local-part characters with no `@` (base64 blobs, minified lines) made the
    // engine rescan the whole run at every start position (java.util.regex
    // backtracks the same way): a 64 KB token took tens of seconds. The caps are
    // far above any real address, so matching of genuine emails is unchanged.
    // The name may have accents ("José@example.com"); the CLI's is ASCII only.
    private val emailRegex = Regex(
        "$STARTS(?=[$JOINED])([$JOINED.+-]{1,64})@([a-zA-Z0-9-]{1,63}\\.[a-zA-Z0-9-.]{1,255})(?<=[a-zA-Z0-9])$ENDS",
    )
    private fun expandEmail(text: String): String =
        emailRegex.replace(text) { m ->
            val user = m.groupValues[1]
            val domainParts = m.groupValues[2].split(".")
            "$user at ${domainParts.joinToString(" dot ")}"
        }

    // -- URL rule -------------------------------------------------------------
    //
    // https://example.com/foo → example dot com. CLI: _url. Marks at the
    // address's end are the sentence's ("See https://example.com. Then", #447),
    // and so is Japanese, Chinese or other text written on without a space
    // ("https://example.com。次は", #457).

    private val urlRegex = Regex(
        "https?://(www\\.)?([a-zA-Z0-9.-]+\\.[a-zA-Z]{2,})(?:[^$SPACE$UNSPACED]*[^$SPACE$UNSPACED.,;:!?…)\\]}>\"'”’»])?",
    )
    private fun expandUrl(text: String): String =
        urlRegex.replace(text) { m ->
            val domain = m.groupValues[2]
            domain.split(".").joinToString(" dot ")
        }

    // -- Filename rule --------------------------------------------------------
    //
    // example.txt → example dot T X T. Only fires for known extensions to
    // avoid mangling decimals / version strings. CLI: _filename.

    private val filenameRegex = Regex("(?<![$WORD])([$WORD]+)\\.([a-zA-Z]{1,5})$ENDS")
    private val KNOWN_EXTS = setOf(
        "txt", "pdf", "doc", "docx", "xls", "xlsx", "csv", "json", "yaml", "yml",
        "xml", "html", "htm", "css", "js", "ts", "py", "rb", "go", "rs", "java",
        "cpp", "hpp", "c", "h", "sh", "bash", "zsh", "fish", "bat", "ps1",
        "md", "rst", "tex", "log", "conf", "cfg", "ini", "toml",
        "png", "jpg", "jpeg", "gif", "svg", "webp", "bmp", "ico",
        "mp3", "wav", "ogg", "flac", "aac", "m4a",
        "mp4", "mkv", "avi", "mov", "webm",
        "zip", "tar", "gz", "bz2", "xz", "rar", "7z",
        "exe", "msi", "deb", "rpm", "apk", "dmg",
        "sql", "db", "sqlite",
        "onnx", "pt", "bin", "safetensors",
    )

    private fun expandFilename(text: String): String =
        filenameRegex.replace(text) { m ->
            val name = m.groupValues[1]
            val ext = m.groupValues[2]
            if (name.all { it.isDigit() }) return@replace m.value
            if (ext.lowercase() !in KNOWN_EXTS) return@replace m.value
            val spelled = ext.uppercase().toCharArray().joinToString(" ")
            "$name dot $spelled"
        }

    // -- Abbreviation rule ----------------------------------------------------
    //
    // U.S.A. → U S A, e.g. → for example, Dr. → doctor. CLI: _abbreviation,
    // which reads every "St." as "saint" and has no [contextReading] yet.

    // The STARTS before the second group is load-bearing (the CLI has \b):
    // without it the short abbreviations matched mid-word, so any word ending in "st." at a sentence boundary — "smoke test. This" —
    // became "te saint This", swallowing the period ("left." hit ft. the
    // same way).
    private val abbreviationRegex = Regex(
        "$STARTS(?:[A-Z]\\.){2,}|$STARTS(?:e\\.g\\.|i\\.e\\.|etc\\.|vs\\.|" +
            "[Mm]r\\.|[Mm]rs\\.|Ms\\.|[Dd]r\\.|[Ss]r\\.|[Jj]r\\.|" +
            "[Ss]t\\.|ft\\.|lb\\.|oz\\.|[Ee]x\\.)",
    )
    private val COMMON_ABBREVIATIONS: Map<String, String> = mapOf(
        "e.g." to "for example", "i.e." to "that is", "etc." to "et cetera",
        "vs." to "versus", "mr." to "mister", "mrs." to "missus", "ms." to "miz",
        "dr." to "doctor", "sr." to "senior", "jr." to "junior",
        "st." to "saint", "ft." to "feet", "lb." to "pounds", "oz." to "ounces",
        "ex." to "for example",
    )
    private fun expandAbbreviation(text: String): String =
        abbreviationRegex.replace(text) { m ->
            val matched = m.value
            val lower = matched.lowercase()
            contextReading(text, m)?.let { return@replace it }
            // One that ends a sentence keeps the sentence's full stop (review
            // L10: "etc. The" ran on).
            val stop = if (lower in MAY_END_SENTENCE && SENTENCE_START.containsMatchIn(text.substring(m.range.last + 1))) "." else ""
            COMMON_ABBREVIATIONS[lower]?.let { return@replace it + stop }
            // Spell out dot-separated abbreviations: U.S.A. → U S A.
            val letters = matched.replace(".", "")
            if (letters.all { it.isUpperCase() } && letters.length <= 6) {
                letters.toCharArray().joinToString(" ")
            } else {
                matched
            }
        }

    /**
     * The readings that hang on the words around them (#396), null for every
     * other abbreviation: "St." and "Dr." after a street's name are "street"
     * and "drive", "ex." after "my" or at a sentence's end is the former
     * partner, and these and "Jr." and "Sr." keep the full stop of a sentence
     * they end. Text on both sides is looked at through a short window, so a
     * long text stays linear.
     */
    private fun contextReading(text: String, m: MatchResult): String? {
        val lower = m.value.lowercase()
        if (lower !in CONTEXT_ABBREVIATIONS) return null
        val before = text.substring(maxOf(0, m.range.first - 60), m.range.first)
        val after = text.substring(m.range.last + 1, minOf(text.length, m.range.last + 61))
        val previous = WORD_BEFORE.find(before)?.groupValues?.get(1).orEmpty()
        val lineEnds = LINE_ENDS_HERE.containsMatchIn(after)
        val opens = SENTENCE_OPENER.containsMatchIn(after)
        val expanded = COMMON_ABBREVIATIONS.getValue(lower)
        return when (lower) {
            // "bands, ex. The Beatles" gives an example, whatever follows.
            "ex." -> if (lineEnds || previous.lowercase() in BEFORE_AN_EX || (opens && before.trimEnd().takeLast(1) !in setOf(",", ";", "("))) {
                m.value
            } else {
                expanded
            }
            "jr.", "sr." -> expanded + if (lineEnds || opens) "." else ""
            else -> {
                val way = streetWord(lower, before, after, previous, lineEnds, opens)
                // "Ask Dr. He": a title before a capital never ends the sentence.
                when {
                    way != null -> way + if (lineEnds || NEXT_CAPITAL.containsMatchIn(after)) "." else ""
                    else -> expanded + if (lineEnds) "." else ""
                }
            }
        }
    }

    /**
     * "street" or "drive" for a "St." or "Dr." right after a street's name
     * ("Elm St. is", "5th St.,"), else null: a saint or a doctor ("Mom's Dr.
     * called", "my second Dr."). A capital
     * after it is a name ("Visit St. Louis") unless the name before it stands
     * inside a sentence and the capital is a word that opens one ("on Main
     * St. Then"), or the whole is an address ("42 Elm St. Springfield, IL").
     */
    private fun streetWord(
        lower: String, before: String, after: String, previous: String, lineEnds: Boolean, opens: Boolean,
    ): String? {
        val named = previous.isNotEmpty() && previous !in NOT_A_STREET_NAME &&
            if (previous[0].isUpperCase()) !(lower == "dr." && POSSESSIVE.containsMatchIn(previous))
            else lower == "st." && ORDINAL_NAME.matches(previous)
        if (!named) return null
        val street = lineEnds || !NEXT_CAPITAL.containsMatchIn(after) ||
            (opens && WORD_BEFORE.containsMatchIn(before.trimEnd().dropLast(previous.length))) ||
            (HOUSE_NUMBER.containsMatchIn(before) && ADDRESS_GOES_ON.containsMatchIn(after))
        return if (!street) null else if (lower == "st.") "street" else "drive"
    }

    private val CONTEXT_ABBREVIATIONS = setOf("st.", "dr.", "jr.", "sr.", "ex.")
    private val WORD_BEFORE = Regex("(?:^|[^\\p{L}\\p{N}'’-])([\\p{L}\\p{N}'’-]+)[ \\t]+$")
    /** The text or its line ends here, a closing quote or bracket first. */
    private val LINE_ENDS_HERE = Regex("^[\"'”’)\\]]*[ \\t]*(?:\\n|$)")
    /** "St. Louis", "St.-Germain", and a quotation that opens a sentence. */
    private val NEXT_CAPITAL = Regex("^[$SPACE-]*[\"“‘]?\\p{Lu}")
    /** A word that opens a sentence and is hardly ever a name after "St." or "Dr." (so not "Who", "No", "An"). */
    private val SENTENCE_OPENER = Regex(
        "^[ \\t]+[\"“‘]?(?:The|This|That|These|Those|He|She|It|We|They|I|You|There|Here|Then|When|While|If|But|And|" +
            "His|Her|Its|Our|Their|My|Your|In|On|At|After|Before|From|For|As|Next|Turn|Take|Go|Walk|What|Where|Why|How|" +
            "Meanwhile|However|Later|Today|Tomorrow|Yesterday)(?!\\p{L})",
    )
    /** A capital word before "St." or "Dr." that names no street: it opens the sentence, or is a title or place. */
    private val NOT_A_STREET_NAME = setOf(
        "The", "A", "This", "That", "In", "At", "On", "Near", "From", "To", "Of", "By", "For", "With", "And", "Or", "But",
        "Is", "Was", "Visit", "See", "Ask", "Call", "Hi", "Hello", "Hey", "Dear", "Thanks", "Yes", "No", "Ok", "OK", "Sorry",
        "My", "Your", "His", "Her", "Our", "Their", "Professor", "Prof", "Mount", "Fort", "Port", "Sault", "Saint",
        "Every", "Each", "Any", "Some", "One", "Another", "Which", "What", "Whose", "Its", "New", "These", "Those",
        "Okay", "Welcome", "Then", "Maybe", "Perhaps", "Yesterday", "Today", "Tomorrow", "Tonight", "Now", "Later", "Finally",
        "When", "While", "If", "As", "After", "Before", "Since", "Because", "Although", "Until", "So", "Also", "Only", "Even",
        "Did", "Does", "Has", "Had", "Can", "Could", "Would", "Should", "Are", "Were", "Where", "Why", "How", "Who",
        "Tell", "Meet", "Thank", "However", "Meanwhile",
    )
    private val POSSESSIVE = Regex("['’]s?$")
    private const val ORDINALS = "\\p{Nd}+(?:st|nd|rd|th)|(?:[a-z]+-)?(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth)|" +
        "tenth|eleventh|twelfth|[a-z]+teenth|[a-z]+tieth|hundredth"
    private val ORDINAL_NAME = Regex(ORDINALS)
    /** "42 Elm ", "123 N. Main ", "350 fifth "; not a year ("In 2019 East St. Louis"). */
    private val HOUSE_NUMBER = Regex(
        "(?:^|[^\\p{L}\\p{N}.,])(?!(?:19|20)\\p{Nd}\\p{Nd} )\\p{Nd}{1,5}[A-Za-z]? (?:(?:\\p{Lu}[\\p{L}'’-]*\\.?|$ORDINALS) ){1,3}$",
    )
    /** " Springfield, IL", " Suite 5". */
    private val ADDRESS_GOES_ON = Regex("^ (?:(?:Suite|Ste|Apt|Unit|Floor|Room)$ENDS|(?:\\p{Lu}[\\p{L}'’-]* ?){1,3}, ?[A-Z]{2}$ENDS)")
    private val BEFORE_AN_EX = setOf("my", "your", "his", "her", "our", "their", "its", "an", "the", "whose", "this", "that")

    /**
     * Abbreviations a capital after which starts a sentence. Not a title
     * ("Dr. Smith"), "vs." ("Ali vs. Frazier") or letters ("U.S. Army"),
     * which a capitalised word follows mid-sentence.
     */
    private val MAY_END_SENTENCE = setOf("etc.", "ft.", "lb.", "oz.")

    /** A space and a capital: the next sentence's start. */
    private val SENTENCE_START = Regex("^[$SPACE]+\\p{Lu}")

    // -- Number rule ----------------------------------------------------------
    //
    // 42 → forty-two; 1,234 → one thousand two hundred thirty-four; 99.5 →
    // ninety-nine point five; .5 → point five. 4-digit years 1900-2099 are left as digits (the
    // CLI special-cases this to avoid "nineteen eighty-five" mid-sentence —
    // speech engines say "1985" more naturally). CLI: `number` rule in
    // ts/src/preprocessing.ts — keep the two in sync. INT_GROUPED accepts
    // thousands separators so "1,234" is one number, not three.
    //
    // (Wording note: Android's hand-rolled spell-out emits "one thousand two
    // hundred thirty-four" where the CLI's num2words emits "one thousand, two
    // hundred and thirty-four". The wording differs, but both render "1,234" as
    // a SINGLE number — which is the behaviour this rule guarantees.)
    //
    // An amount of money is no year, though (#192): the currency rule turns
    // "$1999" into "1999 dollars", which Pocket read as "nineteen ninety-nine
    // dollars" (plain Whisper heard "$19.99") and espeak as "nineteen hundred
    // ninety-nine dollars". So a 1900-2099 number followed by a currency name
    // (after a scale word too: "1999 million dollars") is spelled as a count.
    // The cost: "in 2020 dollars" (prices of that year) reads as a count too.
    // Nor is a number with a thousands comma ("1,999 people", "2,000").

    // Group 1 is a minus (#447): a hyphen or U+2212 at the start of a word,
    // so not "COVID-19", "5-10", "(555)-1234", "1914 -1918" or "$5 -$10".
    // A decimal with no whole part ("Take .5 mg", #429) needs a space, an
    // opening mark or a sign before its point, so an ellipsis ("Wait...5")
    // and a sentence end with no space after it ("left.5") stay marks.
    private val numberRegex = Regex(
        "(?:(?<=^|[$SPACE(\\[“‘=<>~]|(?:^|[$SPACE])[\"'])(?<!\\p{Nd}[$SPACE])" +
            "(?<!(?:percent|dollars?|pounds?|euros?|cents?|yen)[$SPACE])([-\u2212]))?" +
            "(?:(?<=^|[$SPACE(\\[\"'“‘=<>~\$£€/\u2212\u2013-])\\.\\p{Nd}+(?!\\.\\p{Nd})|" +
            "(?<![\\p{L}\\p{N}_])(?:\\p{Nd}{1,3}(?:,\\p{Nd}{3})+|\\p{Nd}+)(?:\\.\\p{Nd}+)?)(?![\\p{L}\\p{N}_])",
    )
    private val currencyNameAfter = Regex(
        "[$SPACE]+(?:(?:thousand|million|billion|trillion)[$SPACE]+)?" +
            "(?:dollars?|pounds?|euros?|yen|cents?|penny|pennies|units)$ENDS",
        RegexOption.IGNORE_CASE,
    ).toPattern()
    /** Up to 999 999 999 reads as one number; a longer run without thousands commas is digits. */
    private const val MAX_CARDINAL_DIGITS = 9

    /** Three or more numbers joined by points: a version or an address ("14.0.1", "192.168.1.1", "v1.2.3"; #447). */
    private val dottedNumberRegex =
        Regex("(?<![\\p{N}_.,])\\p{Nd}+(?:\\.\\p{Nd}+){2,15}(?![\\p{L}\\p{N}_]|[.,]\\p{Nd})")
    /** A dotted date or a dotted US phone number, which is neither. */
    private val dottedDateOrPhoneRegex = Regex("\\p{Nd}{1,2}\\.\\p{Nd}{1,2}\\.\\p{Nd}{4}|\\p{Nd}{3}\\.\\p{Nd}{3}\\.\\p{Nd}{4}")

    /** "14.0.1" → "fourteen point zero point one", its own word after a letter ("v1.2.3", "iOS14.0.1"). */
    private fun expandDottedNumbers(text: String): String = dottedNumberRegex.replace(text) { m ->
        if (dottedDateOrPhoneRegex.matches(m.value)) return@replace m.value
        val words = m.value.split('.').joinToString(" point ") { part ->
            if (part.length > MAX_CARDINAL_DIGITS || (part.length > 1 && part[0].digitToInt() == 0)) {
                part.map { spellCardinal(it.digitToInt().toLong()) }.joinToString(" ")
            } else {
                part.toLong().let { if (it in 1900L..2099L) part else spellCardinal(it) }
            }
        }
        if (m.range.first > 0 && text[m.range.first - 1].isLetter()) " $words" else words
    }

    private fun expandNumber(raw: String): String {
        val text = expandDottedNumbers(raw)
        // A slash date the date rule couldn't read stays whole (#311 L13).
        val dates = if ('/' in text) dateRegex.findAll(text).map { it.range }.toList() else emptyList()
        return numberRegex.replace(text) { m ->
            if (dates.any { m.range.first >= it.first && m.range.last <= it.last }) return@replace m.value
            val minus = if (m.groupValues[1].isEmpty()) "" else "minus "
            val raw = m.value.removePrefix(m.groupValues[1])
            // The pattern only lets a comma appear as a strict 3-digit group
            // separator, so dropping them recovers the plain integer value.
            val bare = raw.replace(",", "")
            try {
                if ("." in bare) {
                    val parts = bare.split(".", limit = 2)
                    val frac = parts[1]
                    val wholeWords = if (parts[0].isEmpty()) "" else spellCardinal(parts[0].toLong()) + " "
                    val fracWords = frac.map { digit ->
                        spellCardinal(digit.digitToInt().toLong())
                    }.joinToString(" ")
                    "$minus${wholeWords}point $fracWords"
                } else if ("," !in raw && (bare.length > MAX_CARDINAL_DIGITS || (bare.length > 1 && bare[0] == '0'))) {
                    // A code, ZIP or ID ("048213", "02134", "1234567890"):
                    // digit by digit, as the Pocket languages read them (#311 M2).
                    minus + bare.map { spellCardinal(it.digitToInt().toLong()) }.joinToString(" ")
                } else {
                    val n = bare.toLong()
                    // CLI year-protection band: 1900-2099 stays as digits,
                    // unless it has a thousands comma or is an amount of money.
                    val year = n in 1900L..2099L && "," !in raw && minus.isEmpty() &&
                        !currencyNameAfter.matcher(text).region(m.range.last + 1, text.length).lookingAt()
                    if (year) raw else minus + spellCardinal(n)
                }
            } catch (_: Exception) {
                m.value
            }
        }
    }

    // -- Year rule ------------------------------------------------------------
    //
    // in 1850 → in eighteen fifty; the 1850s → the eighteen fifties; year 1066
    // → year ten sixty-six (#191). English Pocket only: Pocket reads a digit
    // year the way people say it ("1600" → "sixteen hundred"), but the number
    // rule spells everything outside 1900-2099 as a quantity ("one thousand six
    // hundred"). So a 4-digit 1000-2099 that reads as a year is written out
    // first: a decade ("1850s", "1850's"), after a year word, after a
    // capitalised month ("March 1850", "January fifteenth, 1850") or an era
    // ("AD 1066"), before an era ("1066 AD"), or alone on its line. A range
    // continues a year ("from 1914 to 1918", "in 1861-1865").
    //
    // A 1000-1899 with no month or era is a year only after "in", "since",
    // "year" or "years" ("the year 1500"), or as a decade (#347 q12, Max
    // 2026-12-05): "1234", "1850 people", "a total of 1250.", "by 1850" and a
    // 1000-1899 alone on its line read as counts. 1900-2099 keep every year
    // word ("by 2030", "of 1984") and the line of its own. A noun after the
    // number makes it a count ("in 1201 cases"), left to the number rule, as
    // is a number glued to a currency sign, a thousands group or a decimal.
    // VITS runs it too (#192; Kitten did until #235): espeak reads the digits
    // as a quantity ("1850" → "one thousand eight hundred fifty", "1999" →
    // "nineteen hundred ninety-nine") and these words as written
    // (tools/espeak-shim-check). Not in the CLI, whose number rule spells every
    // 1000-1899 as a count.

    private const val YEAR = "(?<![\\p{Nd}\$£€¥#.,:/'])(1\\p{Nd}{3}|20\\p{Nd}{2})(?![\\p{Nd}%]|[.,:]\\p{Nd})"
    private val YEAR_RANGE_TAIL = "(?:([$SPACE]*[-–—][$SPACE]*|[$SPACE]+(?:to|and|or|through|until)[$SPACE]+)$YEAR)?"
    private val YEAR_WORDS =
        "in|since|by|from|of|years|year|until|till|before|after|during|circa|between"
    private val YEAR_WORD_SET = YEAR_WORDS.split('|').toSet()

    /** The year words after which a 1000-1899 reads as a year (#347 q12). */
    private val CUES_FOR_1000_TO_1899 = setOf("in", "since", "year", "years")
    private val MONTH_NAMES =
        "January|February|March|April|May|June|July|August|September|October|November|December" +
            "|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec"
    private val decadeRegex = Regex("$YEAR'?s$ENDS")
    private val yearAfterWordRegex = Regex(
        "$STARTS((?i:$YEAR_WORDS)[$SPACE]+|(?:$MONTH_NAMES)(?:[$SPACE]+[$WORD-]+)?,?[$SPACE]+|$STARTS(?:AD|CE)[$SPACE]+)$YEAR$YEAR_RANGE_TAIL(?!['$JOINED])",
    )
    private val yearBeforeEraRegex = Regex("$YEAR(?=[$SPACE]*(?:AD|BC|BCE|CE|A D|B C|B C E|C E)$ENDS)")
    private val yearAloneRegex = Regex("(?m)^([ \\t]*)$YEAR(?=[ \\t]*[.!?]?[ \\t]*$)")

    // A year after a year word is followed by punctuation, a capital or a
    // small word ("In 1850 the town …"); a count by what it counts ("in 1201
    // cases"). A round hundred reads the same either way ("fifteen hundred
    // people"), so only the others are checked.
    private val wordAfterRegex = Regex("^[$SPACE]+([a-z\\u00DF-\\u00F6\\u00F8-\\u00FF]+)$ENDS")
    private val WORDS_AFTER_A_YEAR = setOf(
        "a", "an", "the", "and", "or", "but", "so", "to", "at", "on", "in", "of", "for", "from", "by", "with",
        "as", "when", "while", "where", "after", "before", "until", "till", "since", "during", "through",
        "he", "she", "it", "they", "we", "you", "his", "her", "its", "their", "our", "my",
        "was", "were", "is", "are", "had", "has", "have", "did", "would", "could", "will",
        "there", "this", "that", "which", "who", "then", "onward", "onwards",
    )

    /** [year] (1000-2099) as people say it: eighteen fifty, nineteen oh five, two thousand five, twenty ten. */
    private fun spellYear(year: Long): String {
        if (year in 2000L..2009L) return spellCardinal(year)
        if (year == 1000L) return "one thousand"
        val hi = spellCardinal(year / 100)
        val lo = year % 100
        return when {
            lo == 0L -> "$hi hundred"
            lo < 10L -> "$hi oh ${spellCardinal(lo)}"
            else -> "$hi ${spellCardinal(lo)}"
        }
    }

    /** [spellYear]'s words for the decade [year] begins: eighteen fifties, nineteen hundreds, twenty tens. */
    private fun spellDecade(year: Long): String {
        val words = spellYear(year)
        return if (words.endsWith("y")) words.dropLast(1) + "ies" else words + "s"
    }

    private fun expandYear(text: String): String {
        var out = decadeRegex.replace(text) { m ->
            val year = m.groupValues[1].toLong()
            if (year % 10L == 0L) spellDecade(year) else m.value
        }
        val decades = out
        out = yearAfterWordRegex.replace(decades) { m ->
            val word = m.groupValues[1].trim().lowercase()
            if (m.groupValues[2].toLong() < 1900L && word in YEAR_WORD_SET && word !in CUES_FOR_1000_TO_1899) {
                return@replace m.value
            }
            val last = (m.groupValues[4].ifEmpty { m.groupValues[2] }).toLong()
            val next = wordAfterRegex.find(decades.substring(m.range.last + 1))?.groupValues?.get(1)
            if (last % 100L != 0L && next != null && next !in WORDS_AFTER_A_YEAR) return@replace m.value
            val first = m.groupValues[1] + spellYear(m.groupValues[2].toLong())
            if (m.groupValues[4].isEmpty()) first
            else first + m.groupValues[3] + spellYear(m.groupValues[4].toLong())
        }
        out = yearBeforeEraRegex.replace(out) { m -> spellYear(m.groupValues[1].toLong()) }
        return yearAloneRegex.replace(out) { m ->
            val year = m.groupValues[2].toLong()
            if (year < 1900L) m.value else m.groupValues[1] + spellYear(year)
        }
    }

    // -- Math rule ------------------------------------------------------------
    //
    // " + " → " plus " etc. Only between spaces, so "ninety-nine" doesn't
    // lose its hyphen. CLI: _math_symbols.

    private val mathRegex = Regex("(?<=[$SPACE])([+×÷=≠<>≤≥±])(?=[$SPACE])")
    private val MATH_SYMBOLS: Map<String, String> = mapOf(
        "+" to "plus", "×" to "times", "÷" to "divided by",
        "=" to "equals", "≠" to "not equal to",
        "<" to "less than", ">" to "greater than",
        "≤" to "less than or equal to", "≥" to "greater than or equal to",
        "±" to "plus or minus",
    )
    private fun expandMath(text: String): String =
        mathRegex.replace(text) { m ->
            MATH_SYMBOLS[m.groupValues[1]] ?: m.value
        }

    // -- Ampersand rule -------------------------------------------------------
    //
    // " & " → " and ". CLI: _ampersand.

    private val ampersandRegex = Regex("[$SPACE]&[$SPACE]")
    private fun expandAmpersand(text: String): String =
        ampersandRegex.replace(text, " and ")

    // -- Number sign and hashtag rules ----------------------------------------
    //
    // number_sign: #100 → number 100, and a note letter standing alone before
    // "#" reads "sharp": "C#7" → "C sharp 7", "F#m" → "F sharp m", "I write
    // C#" → "C sharp" (#125). hashtag: #hello → hashtag hello. CLI:
    // hashtagSub, one rule there. Split here because "number" and "sharp"
    // are English, so only English profiles run number_sign, while "Hashtag"
    // is German too (espeak-de reads it hˈaʃtɑːk); left alone, espeak-de
    // reads "#5" as "Nummer fünf".
    //
    // Both run just before the number rule, so "#1" is "number one", not
    // "hashtag one" (#121). A digit right before the "#" ("q=1#f") gets a
    // space: the "#" gave it the word boundary the number rule needs, and a
    // letter glued onto it would leave the digit unspoken. A "#" glued onto
    // a letter is neither (#125): "abc#def" stays as written.

    private val sharpRegex = Regex("(?<![$JOINED])([A-G])#")
    private val hashtagRegex = Regex("(?<!\\p{L})#([$WORD]+)")

    private fun expandNumberSign(text: String): String {
        val sharp = sharpRegex.replace(text) { m ->
            val glued = text.getOrNull(m.range.last + 1)?.isLetterOrDigit() == true
            "${m.groupValues[1]} sharp" + if (glued) " " else ""
        }
        return readHash(sharp, numbers = true)
    }

    private fun expandHashtag(text: String): String = readHash(text, numbers = false)

    /** "#" + digits → "number …" when [numbers], "#" + a word → "hashtag …" otherwise. */
    private fun readHash(text: String, numbers: Boolean): String = hashtagRegex.replace(text) { m ->
        val body = m.groupValues[1]
        if (body.all { it.isDigit() } != numbers) return@replace m.value
        val word = (if (numbers) "number " else "hashtag ") + body
        val start = m.range.first
        if (start > 0 && text[start - 1].isDigit()) " $word" else word
    }

    // -- HTML rule ------------------------------------------------------------
    //
    // Strip tags, decode entities. CLI: _html_strip + _html.
    //
    // A tag is "<", an optional "/", "!" or "?", a letter, then anything but
    // angle brackets up to ">" (attributes may wrap lines); a comment is
    // <!-- … -->.
    // "<[^>]+>" ate the prose between any "<" and the next ">" ("I <3 you
    // -> me", "x < 5 and y > 3"; #121). The CLI's HTML_TAG is the same
    // pattern (marmalade-tts-cli #46).

    private val htmlTagRegex = Regex("<!--[\\s\\S]*?-->|<[/!?]?[A-Za-z][^<>]*>")
    /** An address in angle brackets, as mail and Markdown write it (<joe@example.org>, <https://example.com>): no tag, so it keeps its text (#447). */
    private val autolinkRegex = Regex("<(?:mailto:)?((?:https?|ftp|tel):[^$SPACE<>]+|[$WORD.+-]+@[$WORD-]+(?:\\.[$WORD-]+){1,9})>")
    private val HTML_ENTITIES: Map<String, String> = mapOf(
        "&amp;" to "&",
        "&lt;" to "<",
        "&gt;" to ">",
        "&quot;" to "\"",
        "&apos;" to "'",
        "&nbsp;" to " ",
    )
    private val numericEntityRegex = Regex("&#(\\p{Nd}+);")
    private val hexEntityRegex = Regex("&#x([0-9a-fA-F]+);")

    private fun stripHtml(text: String): String {
        // Tag-strip first (kills real tags), THEN entity-decode so literal
        // &lt; in remaining text isn't re-eaten by a second strip.
        var out = autolinkRegex.replace(text) { m ->
            val glued = m.range.first > 0 && text[m.range.first - 1].isLetterOrDigit()
            val glues = text.getOrNull(m.range.last + 1)?.isLetterOrDigit() == true
            (if (glued) " " else "") + m.groupValues[1] + if (glues) " " else ""
        }
        out = htmlTagRegex.replace(out, " ")
        // Named entities (small fixed set covers the high-value cases).
        for ((entity, replacement) in HTML_ENTITIES) {
            out = out.replace(entity, replacement)
        }
        // Numeric and hex character references.
        out = numericEntityRegex.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 0..0x10FFFF) {
                String(Character.toChars(cp))
            } else m.value
        }
        out = hexEntityRegex.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 0..0x10FFFF) {
                String(Character.toChars(cp))
            } else m.value
        }
        return out
    }

    // -- Heart rule -----------------------------------------------------------
    //
    // "<3" (or "<33") standing alone is a heart, read "heart". Runs right
    // after html, which stopped eating it as a tag (#121) and turns "&lt;3"
    // into "<3". Left alone, the number rule made it "<three". Its own rule,
    // not part of html, because the word is English: Pocket's language
    // engines (and Kokoro German, until #209) run html but not this ("Ich <3 dich" read
    // "Ich heart dich"). Spaced ("x < 3") and glued ("x<3") comparisons don't
    // match, nor does "<" before a number ("<3%", "<3.5", "<3,000"). The CLI
    // still reads "<three".

    private val heartRegex = Regex("(?<![^$SPACE(\\[\"'‘“])<3+(?=$|[$SPACE]|[.,!?;:)\\]\"'’”](?![$JOINED]))")

    private fun readHeart(text: String): String = heartRegex.replace(text, "heart")

    // -- Code rule (#143) -----------------------------------------------------
    //
    // Skip code instead of reading it: a voice assistant once read a whole
    // shell command aloud, because `markdown` unwraps fences and inline code
    // and keeps the content. Runs first, so no later rule ever sees code.
    // The CLI (marmalade-tts-cli #52) ports this rule; keep them in sync.
    // CodeRuleParityTest runs the CLI's fixture table against it (#147).
    //
    // Fenced blocks go whole, content and all:
    // - A ``` fence opens at the start of a line, with any info string, or
    //   after text and a space or colon on its line with at most a one-word
    //   info string ("Run: ```bash"). It closes at the first line holding a
    //   run of backticks at least as long, else at the first such run
    //   anywhere ("echo hi```").
    // - A ~~~ fence needs a language glued on (~~~python) and a closing line:
    //   a bare "~~~" is far more often a scene break, and a pair of them
    //   would otherwise swallow the scene between (review of #143).
    // - Unclosed: a fence with an info string runs to the end of the text
    //   (a cut-off reply); a bare ``` goes by itself (a stray closer, or prose
    //   about fences) and the text after it stays; a ~~~ stays.
    //
    // Inline `spans` go only when they look like a shell command, a path or a
    // URL ([looksLikeCode]). Plain words and identifiers (`config`, `true`,
    // `foo()`), bare filenames (`config.json`) and old-style `quotes' stay
    // for `markdown` to unwrap as before.
    //
    // Removal is silent (Max, 2026-11-04) and leaves clean text: each piece of
    // code first becomes a marker, then [tidyCodeGaps] closes the gap without
    // doubled spaces, empty brackets, stray punctuation or a colon that now
    // introduces nothing ("Run this: `ls`." → "Run this.").

    /** The rule's name. */
    const val CODE = "code"

    /** Words that only ever start a shell command. One list per kind: the inline test reads only these. */
    private val SHELL_COMMANDS = setOf(
        "sudo", "su", "doas", "apt", "apt-get", "dpkg", "brew", "dnf", "yum", "pacman", "flatpak",
        "git", "gh", "npm", "pnpm", "npx", "bun", "bunx", "yarn", "deno", "tsc",
        "pip", "pip3", "pipx", "uv", "python", "python3", "conda",
        "cargo", "rustup", "rustc", "cmake", "gcc", "clang",
        "javac", "mvn", "gradle", "gradlew", "kotlinc",
        "cd", "ls", "ll", "pwd", "rm", "rmdir", "cp", "mv", "mkdir", "ln", "chmod", "chown",
        "grep", "rg", "sed", "awk", "uniq", "wc", "xargs", "printf",
        "tar", "unzip", "gzip", "curl", "wget", "ssh", "scp", "rsync",
        "systemctl", "journalctl", "pkill", "killall", "ps", "htop",
        "df", "du", "umount", "nano", "vim", "vi", "nvim", "tmux",
        "docker", "podman", "kubectl", "terraform", "adb", "fastboot",
    )

    /**
     * Command words that are also English words ("make all", "find all
     * references"): a command only with a second sign, an argument that is
     * a path or a filename.
     */
    private val SHELL_COMMANDS_ENGLISH = setOf(
        "make", "go", "find", "head", "tail", "more", "less", "sort", "top", "touch", "cat", "kill",
        "source", "service", "which", "export", "mount", "env", "echo", "diff", "ping", "node", "java",
        "kotlin", "snap", "zip", "helm", "tee", "emacs", "poetry",
    )

    private val CODE_URL = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*://|www\\.)[^$SPACE]")
    private val CODE_PATH_START = Regex("^(?:/|~/|\\./|\\.\\./|[A-Za-z]:\\\\)")
    // A slash-separated name ending in a file extension: src/main.kt.
    private val CODE_PATH_WITH_EXT = Regex("^[^$SPACE/\\\\]*(?:[/\\\\][^$SPACE/\\\\]+)+\\.[A-Za-z0-9]{1,10}$")
    private val CODE_FILENAME = Regex("^[$WORD.-]*[$WORD]\\.[A-Za-z0-9]{1,10}$")
    private val CODE_FLAG = Regex("(?:^|[$SPACE])--?[A-Za-z]")
    private val CODE_OPERATOR = Regex("\\||&&|>|\\$\\(|\\$\\{?[A-Za-z_]")
    private val CODE_PROMPT = Regex("^\\$[$SPACE]+[^$SPACE]")
    // An old-style quotation (`go away!' he cried, `or ...'): an unpaired
    // closing quote. A command's 'quoted args' come in pairs.
    private val OLD_STYLE_QUOTE = Regex("'(?:[$SPACE]|$)")
    private val WHITESPACE_RUN = Regex("[$SPACE]+")

    /** Whether the content of an inline code span is a command, a path or a URL. */
    private fun looksLikeCode(span: String): Boolean {
        val s = span.trim()
        if (s.count { it == '\'' } % 2 == 1 && OLD_STYLE_QUOTE.containsMatchIn(s)) return false
        if (CODE_URL.containsMatchIn(s)) return true
        if (CODE_PATH_START.containsMatchIn(s) || CODE_PATH_WITH_EXT.matches(s)) return true
        if (CODE_FLAG.containsMatchIn(s) || CODE_OPERATOR.containsMatchIn(s) || CODE_PROMPT.containsMatchIn(s)) return true
        // A command word alone (`git`) is just a word; with arguments it's a command.
        val words = s.split(WHITESPACE_RUN)
        if (words.size < 2) return false
        if (words[0] in SHELL_COMMANDS) return true
        return words[0] in SHELL_COMMANDS_ENGLISH && words.drop(1).any {
            CODE_PATH_START.containsMatchIn(it) || CODE_PATH_WITH_EXT.matches(it) || CODE_FILENAME.matches(it)
        }
    }

    // Openers. Group 1 is the fence run, group 2 the info string.
    private val FENCE_OPEN_LINE = Regex("(?m)^[ \\t]*(`{3,})([^`\\n]*)$")
    private val FENCE_OPEN_TILDE = Regex("(?m)^[ \\t]*(~{3,})([$WORD+#.-]+)[ \\t]*$")
    private val FENCE_OPEN_MIDLINE = Regex("(?m)(?<=[ \\t:])(`{3,})([$WORD+#.-]*)[ \\t]*$")
    private val FENCE_OPENERS = listOf(FENCE_OPEN_LINE, FENCE_OPEN_TILDE, FENCE_OPEN_MIDLINE)

    // Closers: a line of the fence character alone, or (backticks only) a
    // run glued to the last code line.
    private val FENCE_CLOSE_LINE = mapOf('`' to Regex("(?m)^[ \\t]*(`{3,})[ \\t]*$"), '~' to Regex("(?m)^[ \\t]*(~{3,})[ \\t]*$"))
    private val FENCE_CLOSE_GLUED = Regex("(?<!`)(`{3,})(?!`)")

    private val INLINE_CODE = Regex("(?<!`)(`+)(?!`)([^\\n]+?)(?<!`)\\1(?!`)")
    private val CRLF = Regex("\\r\\n?")

    /** Stands where code was until [tidyCodeGaps] closes the gap. */
    private const val GAP = '\u0001'

    private fun stripCode(text: String): String {
        val clean = CRLF.replace(text.replace(GAP.toString(), ""), "\n")
        val marked = INLINE_CODE.replace(markFencedCode(clean, FenceClosers(clean))) { m ->
            if (looksLikeCode(m.groupValues[2])) GAP.toString() else m.value
        }
        // Text with no code comes back as it went in, CRs and all: the
        // cleaned copy had turned a lone CR into a line break (#147).
        return if (GAP in marked) tidyCodeGaps(marked) else text
    }

    /**
     * A text's fence closers, each kind listed once on first use (#147):
     * searching the rest of the text again from every unclosed opener made
     * 5,000 "x ```bash" or "~~~py" lines quadratic.
     */
    private class FenceClosers(private val text: String) {
        private class Found(val start: IntArray, val end: IntArray, val run: IntArray)

        private val found = HashMap<Regex, Found>()

        /** The end of the first closer of [re] at or after [from] whose run is at least [run] long; null = none. */
        fun first(re: Regex, from: Int, run: Int): Int? {
            val f = found.getOrPut(re) {
                val all = re.findAll(text).toList()
                Found(
                    IntArray(all.size) { all[it].range.first },
                    IntArray(all.size) { all[it].range.last + 1 },
                    IntArray(all.size) { all[it].groupValues[1].length },
                )
            }
            var lo = 0
            var hi = f.start.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (f.start[mid] < from) lo = mid + 1 else hi = mid
            }
            for (i in lo until f.start.size) if (f.run[i] >= run) return f.end[i]
            return null
        }
    }

    /** [text] with each fenced block replaced by [GAP]. */
    private fun markFencedCode(text: String, closers: FenceClosers): String {
        val sb = StringBuilder()
        // Each opener pattern's next match, kept until the scan passes it, so
        // a text full of fences isn't rescanned from every block. A pattern
        // with no match left is never searched again.
        val next = arrayOfNulls<MatchResult>(FENCE_OPENERS.size)
        val done = BooleanArray(FENCE_OPENERS.size)
        var pos = 0
        while (pos < text.length) {
            for (i in next.indices) {
                if (!done[i] && next[i].let { it == null || it.range.first < pos }) {
                    next[i] = FENCE_OPENERS[i].find(text, pos)
                    done[i] = next[i] == null
                }
            }
            val open = next.filterNotNull().minByOrNull { it.range.first } ?: break
            val fence = open.groupValues[1]
            val hasInfo = open.groupValues[2].isNotBlank()
            // The body starts after the opener's newline (or at the end of the text).
            val bodyStart = (open.range.last + 2).coerceAtMost(text.length)
            val end = fenceEnd(closers, fence, bodyStart)
                ?: when {
                    fence[0] == '~' -> -1           // unclosed ~~~: no fence
                    hasInfo -> text.length          // cut off mid-block
                    else -> -2                      // a bare ```: it goes alone
                }
            when (end) {
                -1 -> {
                    sb.append(text, pos, bodyStart)
                    pos = bodyStart
                }
                -2 -> {
                    val runStart = open.range.first + open.value.indexOf(fence)
                    sb.append(text, pos, runStart).append(GAP)
                    pos = runStart + fence.length
                }
                else -> {
                    sb.append(text, pos, open.range.first).append(GAP)
                    pos = end
                }
            }
        }
        sb.append(text, pos, text.length)
        return sb.toString()
    }

    /**
     * End (exclusive) of the fence opened by [fence] whose body starts at
     * [bodyStart]; null = unclosed. A closing line wins over an earlier glued run.
     */
    private fun fenceEnd(closers: FenceClosers, fence: String, bodyStart: Int): Int? =
        closers.first(FENCE_CLOSE_LINE.getValue(fence[0]), bodyStart, fence.length)
            ?: if (fence[0] == '`') closers.first(FENCE_CLOSE_GLUED, bodyStart, fence.length) else null

    // What may follow punctuation that ends the code's sentence or clause:
    // space, the end, more punctuation or a closing bracket or quote. Not a
    // word or an opening bracket, so the "!" of "![img](a.png)" isn't the
    // code's (#147, found by the CLI).
    private const val PUNCT_END = "(?=[$SPACE.,;:!?…)\\]}\"'’”]|$)"

    // Gap tidying, in order ("G" below is the gap). Long runs of spaces must
    // stay linear: a rule that starts with optional spaces first checks it's
    // at the start of the run ((?<![ \t])), and space runs are possessive
    // (*+), so a failed match never retries every split of a run. Repeats are
    // bounded: java.util.regex recurses once per repetition.
    // Punctuation counts as the code's only before [PUNCT_END].
    private val GAP_TIDY: List<Pair<Regex, String>> = listOf(
        // A colon that introduced only code, on its line or on the lines
        // below (a list of commands): it ends the sentence instead. French
        // sets a space before it ("ceci :"); that goes too.
        Regex("(?<![ \\t])[ \\t]*:(?=(?:[ \\t]*+(?:(?:\\n[ \\t]*+)++(?:(?:[-*+]|\\p{Nd}+[.)])[ \\t]++)?)?$GAP[ \\t]*+[.,;:!?]*+){1,64}[ \\t]*+(?:\\n|$))") to ".",
        // Punctuation that closed a sentence of code goes with it:
        // "Run this, G." → "Run this.", "Done. G. Next" → "Done. Next".
        Regex("[,;:][ \\t]*+$GAP[ \\t]*+([.!?…])$PUNCT_END") to "$1",
        Regex("([.!?…])[ \\t]*+$GAP[ \\t]*+[.,;:!?…]+$PUNCT_END") to "$1",
        // A line (or list item) that was only code goes, newline and all.
        Regex("(?m)^[ \\t]*+(?:(?:[-*+>]|\\p{Nd}+[.)])[ \\t]++)?$GAP[ \\t]*+[.,;:!?…]*+[ \\t]*+(?:\\n|$)") to "",
        // A line or list item that opened with code loses it and the
        // punctuation or dash after it ("- `--verbose`: prints more").
        Regex("(?m)^([ \\t]*+(?:(?:[-*+]|\\p{Nd}+[.)])[ \\t]++)?)$GAP[ \\t]*+(?:[.,;:!?…–—-]++$PUNCT_END)?[ \\t]*+") to "$1",
        // No space before the punctuation that followed the code.
        Regex("(?<![ \\t])[ \\t]*+$GAP[ \\t]*+(?=[.,;:!?…]$PUNCT_END|[)\\]}\"'’”])") to "",
        // Between words, one space; at a line edge, none.
        Regex("(?<=[^$SPACE])[ \\t]*+$GAP[ \\t]*+(?=[^$SPACE])") to " ",
        Regex("(?<![ \\t])[ \\t]*$GAP[ \\t]*") to "",
    )

    // Run first, each until nothing changes: brackets or quotes that held
    // only code, nested or not ("(\"`make -j`\")"), and neighbouring gaps,
    // which are one gap ("`a` `b`", "`a`, `b`, and `c`", "`a` or `b`").
    private val EMPTY_WRAPPER = Regex("[(\\[{][ \\t]*$GAP[ \\t]*[)\\]}]|[\"'“‘][ \\t]*$GAP[ \\t]*[\"'”’]")
    private val NEIGHBOUR_GAPS = Regex("$GAP[ \\t]*+(?:,[ \\t]*+)?(?:(?:and|or)[ \\t]++)?$GAP")

    private fun tidyCodeGaps(text: String): String {
        var out = text
        while (true) {
            val merged = NEIGHBOUR_GAPS.replace(EMPTY_WRAPPER.replace(out, "$GAP"), "$GAP")
            if (merged == out) break
            out = merged
        }
        // The last replace is a safety net: no marker ever reaches an engine.
        return GAP_TIDY.fold(out) { acc, (re, to) -> re.replace(acc, to) }.replace(GAP.toString(), "").trimEnd()
    }

    // -- Markdown rule --------------------------------------------------------
    //
    // Strip the high-value markdown syntax. Not a full parser. CLI: _markdown.

    private val mdImageRegex = Regex("!\\[([^\\]]*)\\]\\([^)]*\\)")
    private val mdLinkRegex = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
    private val mdFenceRegex = Regex("```[^\\n`]*\\n?(.*?)```", RegexOption.DOT_MATCHES_ALL)
    private val mdCodeRegex = Regex("`([^`\\n]+?)`")
    private val mdBoldStarRegex = Regex("\\*\\*([^*\\n]+?)\\*\\*")
    private val mdStrikeRegex = Regex("~~([^~\\n]+?)~~")
    private val mdItalStarRegex = Regex("(?<!\\*)\\*([^*\\n]+?)\\*(?!\\*)")
    private val mdItalUnderRegex = Regex("(?<![$WORD])_([^_\\n]+?)_(?![$WORD])")
    private val mdBoldUnderRegex = Regex("(?<![$WORD])__([^_\\n]+?)__(?![$WORD])")
    private val mdHeadingRegex = Regex("(?m)^[ \\t]*#{1,6}[ \\t]+")
    private val mdBlockquoteRegex = Regex("(?m)^[ \\t]*>[ \\t]?")
    private val mdBulletRegex = Regex("(?m)^[ \\t]*[-*+][ \\t]+")

    // Python dunder denylist isn't relevant on Android (Kotlin doesn't have
    // `__init__` style names) — drop it, the `__name__` shape just gets
    // unwrapped to `name` like any other bold-underscore. If the markdown
    // rule starts being applied to mixed-language source listings later, we
    // can port the denylist.

    private fun stripMarkdown(text: String): String {
        var out = text
        // Images before links so ![alt](url) doesn't keep the leading "!".
        out = mdImageRegex.replace(out, "$1")
        out = mdLinkRegex.replace(out, "$1")
        // Fenced code before inline code.
        out = mdFenceRegex.replace(out, "$1")
        out = mdCodeRegex.replace(out, "$1")
        out = mdBoldStarRegex.replace(out, "$1")
        out = mdBoldUnderRegex.replace(out, "$1")
        out = mdStrikeRegex.replace(out, "$1")
        out = mdItalStarRegex.replace(out, "$1")
        out = mdItalUnderRegex.replace(out, "$1")
        out = mdHeadingRegex.replace(out, "")
        out = mdBlockquoteRegex.replace(out, "")
        out = mdBulletRegex.replace(out, "")
        return out
    }

    // -- Emoji rule -----------------------------------------------------------
    //
    // Strip emoji characters. Without this, an engine may verbalize them as
    // their Unicode names ("loudly crying face", as espeak did). Replaced with a
    // single space; final whitespace-collapse pass tidies up. CLI: _emoji.
    //
    // EmojiVoice intentionally omits this rule (it consumes the emoji to
    // select the speaker id and strips it inside the engine).
    //
    // Codepoint ranges mirroring the CLI's emoji rule:
    // U+1F300–U+1FAFF (symbols, pictographs, transport),
    // U+2500–U+27BF (box drawing, block elements, geometric shapes,
    // misc symbols + dingbats — geometric shapes like ■ are the scene-break
    // markers light novels use; engines read them as "black square", #9),
    // U+1F1E6–U+1F1FF (regional indicators / flag halves), the four emoji
    // outside those ranges (⬛ ⬜ ⭐ ⭕), ※ (reference mark, another common
    // scene break), ZWJ, VS16, combining enclosing keycap. Beyond the CLI's
    // (#311 L15; they reached Pocket as byte-fallback tokens): the emoji of
    // U+23xx (⌚ ⌛ ⌨ ⏏ ⏩–⏳ ⏸–⏺), the emoji arrows (↔–↙ ↩ ↪ ⤴ ⤵ ⬅–⬇),
    // ‼ ⁉ ™ © ® ℹ, 🀄 🃏 and the enclosed letters and ideographs
    // U+1F170–U+1F251 (🅰 🆕 🆗 🈁 🉑).

    // Java/Kotlin Pattern syntax: `\x{...}` is the Unicode-aware
    // code-point escape (supports astral plane). `\uXXXX` is BMP-only.
    private val emojiRegex = Regex(
        "[" +
            "\\x{1F300}-\\x{1FAFF}" +
            "\\u2500-\\u27BF" +
            "\\x{1F1E6}-\\x{1F1FF}" +
            "\\u2B1B\\u2B1C\\u2B50\\u2B55" +
            "\\u231A\\u231B\\u2328\\u23CF\\u23E9-\\u23F3\\u23F8-\\u23FA" +
            "\\u2194-\\u2199\\u21A9\\u21AA\\u2934\\u2935\\u2B05-\\u2B07" +
            "\\u203C\\u2049\\u2122\\u00A9\\u00AE\\u2139" +
            "\\x{1F004}\\x{1F0CF}\\x{1F170}-\\x{1F251}" +
            "\\u203B" +
            "\\u200D" +
            "\\uFE0F" +
            "\\u20E3" +
            "]+",
    )

    /** A joiner or variation selector with no emoji beside it goes without a space: Hindi writes one inside words ("क्‍या", #447). */
    private fun stripEmojis(text: String): String =
        emojiRegex.replace(text) { m -> if (m.value.all { it == '\u200D' || it == '\uFE0F' }) "" else " " }

    /**
     * Ensure the input ends with prosodic punctuation (`.!?,;:`).
     * Without it, TTS models don't know it's an end-of-utterance and
     * tend to cut the final word short or skip the trained sentence-end
     * pause prosody. Append `.` if missing. Empty / whitespace-only
     * inputs pass through unchanged.
     */
    private fun ensureTerminalPunctuation(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return text
        return if (trimmed.last() in LineEnds.MARKS) text else "$trimmed."
    }

    /**
     * Collapse runs of terminal punctuation to their canonical form:
     *   3+ dots  → "…" (single Unicode ellipsis; espeak phonemizes this
     *              as a deliberate pause, where "..." gets read as
     *              three separate dots in some configs)
     *   2+ bangs → "!"
     *   2+ ?s    → "?"
     *
     * Mixed runs like `?!` / `!?` / `!?!` are left alone — these are
     * intentional rhetorical patterns and the model handles them
     * reasonably. Splitting hairs on emphasis ordering isn't worth the
     * complexity.
     *
     * Runs of `.` inside URLs / emails / IPv4 / version strings are
     * never `...` (those are dotted-segment patterns, not ellipses),
     * and URL/email rules already ran upstream and expanded them — so
     * the regex can't false-positive on real-world inputs.
     */
    private fun collapseRepeatedPunctuation(text: String): String {
        var out = text
        out = REPEATED_DOTS.replace(out, "…")
        out = REPEATED_BANGS.replace(out, "!")
        out = REPEATED_QUESTIONS.replace(out, "?")
        return out
    }

    private val REPEATED_DOTS = Regex("\\.{3,}")
    private val REPEATED_BANGS = Regex("!{2,}")
    private val REPEATED_QUESTIONS = Regex("\\?{2,}")

    // -- Separators rule ------------------------------------------------------
    //
    // Scene-break dinkuses ("***", "* * *", "====="), stray asterisks
    // (rating stars, censored words, unbalanced emphasis), and superscript
    // footnote digits. espeak verbalizes all of these ("asterisk asterisk
    // asterisk", "equals equals equals", "cool¹ note" → "cool one note").
    // Runs AFTER markdown/html so paired emphasis (**bold**) is consumed as
    // formatting first. Follow-up to the ■ scene-break fix (#9). CLI:
    // `separators` in ts/src/preprocessing.ts — keep the two in sync.

    private val ASTERISK_RUN = Regex("\\*+")
    private val EQUALS_TILDE_RUN = Regex("[=~]{2,}")
    // A lone ~ between whitespace/line edges ("~ ~ ~" scene breaks). Tildes
    // glued to text (/~user, "~5") are left alone.
    private val LONE_TILDE = Regex("(?<=^|[$SPACE])~(?=[$SPACE]|$)")
    // Superscript footnote digits, deleted outright (no space) so
    // "note¹ here" becomes "note here".
    private val SUPERSCRIPT_DIGITS = Regex("[¹²³⁰-⁹]+")
    // A period left alone on its own line (what a spaced dinkus can reduce
    // to) is meaningless to TTS — drop it.
    private val LONE_PERIOD_LINE = Regex("(?<=^|\\n)[ \\t]*\\.[ \\t]*(?=\\n|$)")

    private fun stripSeparators(text: String): String {
        var out = text
        out = ASTERISK_RUN.replace(out, " ")
        out = EQUALS_TILDE_RUN.replace(out, " ")
        out = LONE_TILDE.replace(out, " ")
        out = SUPERSCRIPT_DIGITS.replace(out, "")
        out = LONE_PERIOD_LINE.replace(out, "")
        return out
    }

    // -- Line breaks ----------------------------------------------------------
    //
    // Ported from `linebreaks` in ts/src/preprocessing.ts — keep the two in
    // sync. espeak does NOT treat a newline as a sentence end ("Title\nFirst
    // line" reads as one run-on clause), and the chunkers only cut at a newline
    // that survives to them. So line breaks are resolved here, in text: a line
    // that ends without punctuation gets a period when the next line plainly
    // starts something new (blank line, list/heading marker, capital, digit,
    // opening quote); otherwise the break is a soft wrap (hard-wrapped prose)
    // and becomes a space. Lines already ending in punctuation keep their
    // newline. Runs BEFORE markdown stripping so bullet/heading markers can
    // still be seen.
    //
    // The end marks of every script count, and a soft wrap goes on with a
    // lower-case letter of any alphabet ("allé\nà Paris"; #430). A German noun
    // after a wrap still reads as a new line: nothing tells it from one. (The
    // CLI knows ASCII marks and a-z only until it follows.)
    //
    // The CLI uses Python-exact strip/space semantics (pyRstrip/pyStrip); Kotlin's
    // trimEnd()/trimStart()/isBlank() are close enough. The `\u0000` soft-wrap sentinel +
    // join("\n").replace(" \u0000\n", " ") mechanism and the fence-tracking
    // passthrough mirror the TS exactly.

    private val LINE_MARKER = Regex("^[ \\t]*(?:[-*+]|#{1,6}|>|\\p{Nd}+[.)])[ \\t]")
    private val LINE_ENDS_PUNCT = Regex("[${LineEnds.MARKS}\u2014]${LineEnds.CLOSED}$")
    private val SOFT_WRAP_NEXT = Regex("^\\p{Ll}")
    // A triple-backtick fence delimiter line (with or without a language tag).
    private val FENCE_LINE = Regex("^[ \\t]*```")

    private fun linebreaks(text: String): String {
        val lines = text.split("\n")
        val out = ArrayList<String>(lines.size)
        var inFence = false
        for (i in lines.indices) {
            val cur = lines[i].trimEnd()
            // Fence delimiters and everything between them pass through
            // verbatim: no period injection, no soft-wrap gluing.
            if (FENCE_LINE.containsMatchIn(cur)) {
                inFence = !inFence
                out.add(cur)
                continue
            }
            if (inFence) {
                out.add(cur)
                continue
            }
            var nxt: String? = null
            for (j in i + 1 until lines.size) {
                if (lines[j].isNotBlank()) { nxt = lines[j]; break }
            }
            if (cur.isBlank() || nxt == null || LINE_ENDS_PUNCT.containsMatchIn(cur)) {
                out.add(cur)
                continue
            }
            val paragraph = lines[i + 1].isBlank()   // blank line follows
            val newItem = LINE_MARKER.containsMatchIn(nxt) || LINE_MARKER.containsMatchIn(cur)
            if (paragraph || newItem || !SOFT_WRAP_NEXT.containsMatchIn(nxt.trimStart())) {
                out.add("$cur.")
            } else {
                out.add("$cur \u0000")   // soft wrap: joined below
            }
        }
        return out.joinToString("\n").replace(" \u0000\n", " ")
    }

    // -- Parentheses ----------------------------------------------------------
    //
    // Ported from `parens` in ts/src/preprocessing.ts — keep the two in sync. A
    // parenthetical is an aside the speaker sets off with a pause on each side,
    // but espeak-backed vocab has no brackets (they vanish, no pause) and the
    // chunkers never cut at them. Rewrite "(aside)" as a semicolon-delimited
    // clause: `;` is a real render boundary with a clause gap and a natural
    // pause. Tiny groups — "item(s)", "f(x)", "(a)" markers — just lose their
    // brackets.

    private val PAREN_GROUP = Regex("[ \\t]*\\(([^()\\n]*)\\)")
    private const val PAREN_MAX_GLUE = 2   // inner text this short is glued, not set off
    private val TRAILING_HTAB = Regex("[ \\t]+\$")
    private val LEADING_HTAB = Regex("^[ \\t]+")

    private fun parens(text: String): String =
        PAREN_GROUP.replace(text) { m ->
            val whole = m.value
            val inner = m.groupValues[1].trim()
            if (inner.length <= PAREN_MAX_GLUE) {
                // Tiny group: drop the brackets. "item(s)"/"f(x)" glue with no
                // space (there was none before the paren); "See (a) first" keeps
                // the space the source had, so words don't collide ("Seea"). The
                // regex's leading [ \t]* is part of `whole`, so a leading space
                // there means the source separated the paren from the prev word.
                val spaced = whole.isNotEmpty() && (whole[0] == ' ' || whole[0] == '\t')
                (if (spaced) " " else "") + inner
            } else {
                val before = TRAILING_HTAB.replace(text.substring(0, m.range.first), "")
                val after = LEADING_HTAB.replace(text.substring(m.range.last + 1), "")
                val lead = when {
                    before.isEmpty() || before.endsWith("\n") -> ""
                    ".!?;:,\u2014-".contains(before.last()) -> " "
                    else -> "; "
                }
                val tail = if (after.isNotEmpty() && !".!?;:,)\n".contains(after[0])) ";" else ""
                lead + inner + tail
            }
        }

    // -- Built-in respellings -------------------------------------------------
    //
    // Ported from `respell` (RESPELL table) in ts/src/preprocessing.ts — keep
    // the two in sync. Words espeak's letter-to-sound fallback gets wrong,
    // respelled so every espeak-backed engine reads them right. Keys lowercase;
    // a capitalized match keeps its capital. Verified with tools/ph_probe.py in
    // the CLI — do not add, drop, or "improve" any entry here without the
    // probe's before/after in hand.

    private val RESPELL: Map<String, String> = mapOf(
        // The bi- prefix before a w/m/y stem: /bɪ/ instead of /baɪ/.
        "biweekly" to "bi-weekly",
        "bimonthly" to "bi-monthly",
        "biyearly" to "bi-yearly",
        "bilayer" to "bi-layer",
        "bimorph" to "bi-morph",
        // Other prefix/compound boundaries the fallback mis-syllabifies.
        "triennial" to "tri-ennial",
        "coworking" to "co-working",
        "cosign" to "co-sign",
        "deescalate" to "de-escalate",
        "reupload" to "re-upload",
        "smarthome" to "smart-home",
        "macrophage" to "macro-phage",
        "triglyceride" to "try-glyceride",
        // Tech vocabulary
        "regex" to "reg-ex",
        "cli" to "C-L-I",
        "mkdir" to "makedir",
        "async" to "aysync",
        "numpy" to "numpie",
        "scipy" to "sci-pie",
        "jupyter" to "jupiter",
        // Names, food, medicine
        "huawei" to "wahway",
        "renault" to "renoh",
        "quinoa" to "keen-wah",
        "penne" to "pennay",
        "linguine" to "lin-gweenee",
        "feta" to "fetta",
        "miso" to "meeso",
        "kimchi" to "kimchee",
        "mochi" to "mohchee",
        "edema" to "ee-deema",
    )

    // Escape the regex metacharacters that are special outside a character
    // class. `-` is intentionally NOT escaped (mirrors the CLI's reEscape).
    private val RE_SPECIAL = Regex("[.*+?^\$(){}|\\[\\]\\\\/]")
    private fun reEscape(s: String): String = RE_SPECIAL.replace(s) { "\\" + it.value }

    // Alternation sorted longest-key-first, whole-word boundaries via Unicode
    // letter/number lookarounds, case-insensitive.
    private val RESPELL_RE = Regex(
        "(?<![\\p{L}\\p{N}_])(?:" +
            RESPELL.keys.sortedByDescending { it.length }.joinToString("|") { reEscape(it) } +
            ")(?![\\p{L}\\p{N}_])",
        RegexOption.IGNORE_CASE,
    )

    private fun respell(text: String): String =
        RESPELL_RE.replace(text) { m ->
            val word = m.value
            // IGNORE_CASE is Unicode-aware: "ſ" matches "s" and "İ" matches
            // "i", but lowercase() keeps "ſ" and makes "İ" two characters, so
            // such a match has no entry (review L9).
            val rep = RESPELL[word.lowercase()] ?: return@replace word
            if (word[0].isUpperCase() || word[0].isTitleCase()) {
                rep[0].uppercaseChar() + rep.substring(1)
            } else {
                rep
            }
        }

    // -- Context-gated heteronym respellings ----------------------------------
    //
    // Ported from `heteronym` (HETERONYMS table) in ts/src/preprocessing.ts —
    // keep the two in sync. Heteronyms (same spelling, two pronunciations)
    // can't go in RESPELL: the right reading depends on the sentence. espeak
    // has a weak POS heuristic and gets many right on its own — it reads "have
    // read", "will record", "can wind", "to tear" correctly. What it reliably
    // fails on is the IMPERATIVE ("Close the door"), where it picks the
    // noun/adjective reading. Each entry fires only in a context the probe
    // showed espeak getting wrong, and leaves the word alone otherwise: a wrong
    // flip is worse than no flip.
    //
    // Word list inspired by the public heteronym inventories in Google's
    // WikipediaHomographData (Apache-2.0) and the AmEPD pronunciation
    // dictionary (BSD-2-Clause). No data was copied from either — every entry
    // here is an original context rule with its own probe-verified respelling.

    private val NOUN_CUE = listOf(
        "the", "a", "an", "this", "that", "these", "those", "my",
        "your", "his", "her", "its", "our", "their", "some", "any", "no",
        "each", "every", "another",
    )
    private val OBJ_PRON = listOf("me", "us", "him", "her", "them", "it")
    private val SUBJ_PRON = listOf("i", "he", "she", "we", "they", "you")
    private val PAST_TIME_CUE = listOf(
        "yesterday", "last night", "last week", "last month",
        "last year", "ago", "earlier", "this morning", "this afternoon",
    )

    private fun alt(words: List<String>): String = words.joinToString("|")

    // Start of an imperative clause: string start, after sentence-final
    // punctuation, or after "please"/"let's".
    private const val IMPERATIVE_PRE =
        "(?:^[$SPACE]*|(?<=[.!?;:\\n])[$SPACE]*|${STARTS}let['\u2019]?s[$SPACE]+|${STARTS}please[$SPACE]+)"
    // A direct object right after the verb — determiner/possessive or object
    // pronoun. This separates "Close the door" (verb) from "Close to the
    // station" or "a close call" (adjective), so those need no extra guard.
    private val OBJECT_AFTER = "[$SPACE]+(?:${alt(NOUN_CUE)}|${alt(OBJ_PRON)})$ENDS"

    // [compiled context pattern with the word in group "w", respelling]. IPA in
    // the comments is the espeak output, before → after.
    private val HETERONYM_RULES: List<Pair<Regex, String>> = listOf(
        // "He read the report yesterday."  ɹˈiːd → ɹˈɛd
        // ("have/was read" is already ɹˈɛd in espeak, so no aux rule is needed.)
        Regex(
            "$STARTS(?:${alt(SUBJ_PRON)})[$SPACE]+(?<w>read)$ENDS" +
                "(?=[^.!?\\n]*$STARTS(?:${alt(PAST_TIME_CUE)})$ENDS)",
            RegexOption.IGNORE_CASE,
        ) to "red",
        // "Wind the clock before bed."  wˈɪnd → wˈaɪnd
        Regex("$IMPERATIVE_PRE(?<w>wind)$OBJECT_AFTER", RegexOption.IGNORE_CASE) to "wined",
        // "She wound the bandage around his arm."  wˈuːnd → wˈaʊnd
        // Object pronouns are excluded after the verb so "you wound me" (injure,
        // wˈuːnd) can't match; "you" is excluded as a subject for the same reason.
        Regex(
            "$STARTS(?:i|he|she|we|they|it)[$SPACE]+(?<w>wound)" +
                "[$SPACE]+(?:the|a|an|its|their|my|your|our|up|around|down|through)$ENDS",
            RegexOption.IGNORE_CASE,
        ) to "wowned",
        // "Record the meeting please."  ɹˈɛkɚd → ɹˌiːkˈɔːɹd
        Regex("$IMPERATIVE_PRE(?<w>record)$OBJECT_AFTER", RegexOption.IGNORE_CASE) to "re-cord",
        // "Close the door."  klˈoʊs → klˈoʊz
        Regex("$IMPERATIVE_PRE(?<w>close)$OBJECT_AFTER", RegexOption.IGNORE_CASE) to "cloze",
        // "Tear the page out."  tˈɪɹ → tˈɛɹ
        Regex("$IMPERATIVE_PRE(?<w>tear)$OBJECT_AFTER", RegexOption.IGNORE_CASE) to "tair",
        // "A minute amount of dust remained."  mˈɪnɪt → maɪnˈuːt
        Regex(
            "(?<![$JOINED-])(?<w>minute)[$SPACE]+(?:amounts?|quantit(?:y|ies)|details?|" +
                "particles?|traces?|differences?|changes?|fractions?)$ENDS",
            RegexOption.IGNORE_CASE,
        ) to "my-newt",
        // "The differences are minute."  mˈɪnɪt → maɪnˈuːt
        Regex(
            "$STARTS(?:are|is|were|was|seems?|seemed|appears?|appeared|remains?|" +
                "remained|so|very|extremely|quite)[$SPACE]+(?<w>minute)(?=[$SPACE]*[.,;:!?]|[$SPACE]*\$)",
            RegexOption.IGNORE_CASE,
        ) to "my-newt",
        // "Send me your resume."  ɹᵻzˈuːm → ɹˈɛzˈuːmˈeɪ
        Regex("$STARTS(?:${alt(NOUN_CUE)})[$SPACE]+(?<w>resume)$ENDS", RegexOption.IGNORE_CASE) to "rez-oo-may",
        // "The lead pipe was corroded."  lˈiːd → lˈɛd
        Regex(
            "(?<![$JOINED-])(?<w>lead)[$SPACE]+(?:pipes?|paint|poisoning|pencils?|acid|" +
                "shot|bullets?|weights?|solder)$ENDS",
            RegexOption.IGNORE_CASE,
        ) to "led",
        // "He dove into the pool."  dˈʌv → dˈoʊv
        // Needs a pronoun subject: "put the dove into the cage" is the bird.
        Regex(
            "$STARTS(?:${alt(SUBJ_PRON)})[$SPACE]+(?<w>dove)" +
                "[$SPACE]+(?:into|in|under|down|off|headfirst|straight|through|beneath)$ENDS",
            RegexOption.IGNORE_CASE,
        ) to "dohv",
        // "The sow had six piglets."  sˈoʊ → sˈaʊ
        Regex("$STARTS(?:${alt(NOUN_CUE)})[$SPACE]+(?<w>sow)$ENDS", RegexOption.IGNORE_CASE) to "sau",
        // "Excuse me for a moment."  ɛkskjˈuːs → ɛkskjˈuːz
        Regex("(?<![$JOINED-])(?<w>excuse)[$SPACE]+(?:me|us)$ENDS", RegexOption.IGNORE_CASE) to "excuze",
        // "Please excuse the delay."  ɛkskjˈuːs → ɛkskjˈuːz
        Regex("$IMPERATIVE_PRE(?<w>excuse)$OBJECT_AFTER", RegexOption.IGNORE_CASE) to "excuze",
    )

    /**
     * Respell heteronyms whose context identifies the reading espeak gets
     * wrong. Only the matched word is rewritten — the surrounding context the
     * pattern consumed is put back verbatim. Mirrors the CLI: for each pattern,
     * replace only the `w` group within each non-overlapping match, preserving
     * a leading capital.
     */
    private fun heteronym(text: String): String {
        var current = text
        for ((pattern, respelling) in HETERONYM_RULES) {
            val sb = StringBuilder()
            var last = 0
            for (m in pattern.findAll(current)) {
                val whole = m.value
                val base = m.range.first
                val wGroup = m.groups["w"]!!
                val word = wGroup.value
                val ws = wGroup.range.first
                val we = wGroup.range.last + 1
                val rep = if (word[0].isUpperCase() || word[0].isTitleCase()) {
                    respelling[0].uppercaseChar() + respelling.substring(1)
                } else {
                    respelling
                }
                val rebuilt = whole.substring(0, ws - base) + rep + whole.substring(we - base)
                sb.append(current, last, base)
                sb.append(rebuilt)
                last = base + whole.length
            }
            sb.append(current, last, current.length)
            current = sb.toString()
        }
        return current
    }

    // -- Whole catalog --------------------------------------------------------
    //
    // ORDER MATTERS. This is the CLI's `priority` list in
    // `preprocess()`. Don't reshuffle without re-reading the comment block
    // in `marmalade_tts/preprocessing.py` above it.

    val ALL: List<PreprocessingRule> = listOf(
        // 0. Code before everything (#143), so no later rule reads it:
        //    linebreaks would punctuate its lines, markdown unwrap it.
        PreprocessingRule(
            name = CODE,
            descriptionRes = R.string.preprocessing_rule_code_desc,
            transform = ::stripCode,
        ),
        // 1. Strip emojis first (disjoint codepoint range, but stripping
        //    early keeps later debug output readable).
        PreprocessingRule(
            name = "emoji",
            descriptionRes = R.string.preprocessing_rule_emoji_desc,
            transform = ::stripEmojis,
        ),
        // 1b. Resolve line breaks BEFORE markdown so bullet/heading markers
        //     are still visible (mirrors the CLI's priority order).
        PreprocessingRule(
            name = "linebreaks",
            descriptionRes = R.string.preprocessing_rule_linebreaks_desc,
            transform = ::linebreaks,
        ),
        // 2. Strip markdown + HTML before URL/number rules see syntax noise.
        PreprocessingRule(
            name = "markdown",
            descriptionRes = R.string.preprocessing_rule_markdown_desc,
            transform = ::stripMarkdown,
        ),
        PreprocessingRule(
            name = "html",
            descriptionRes = R.string.preprocessing_rule_html_desc,
            transform = ::stripHtml,
        ),
        // 2a. After html, which decodes "&lt;3" to "<3". English profiles only.
        PreprocessingRule(
            name = "heart",
            descriptionRes = R.string.preprocessing_rule_heart_desc,
            transform = ::readHeart,
        ),
        PreprocessingRule(
            name = "separators",
            descriptionRes = R.string.preprocessing_rule_separators_desc,
            transform = ::stripSeparators,
        ),
        // 2b. Rewrite parentheticals AFTER markdown (link syntax uses parens)
        //     and separators, BEFORE the structured/number rules.
        PreprocessingRule(
            name = "parens",
            descriptionRes = R.string.preprocessing_rule_parens_desc,
            transform = ::parens,
        ),
        // 3. Capture structured patterns (email, url) before the number /
        //    filename rules eat their dots.
        PreprocessingRule(
            name = "email",
            descriptionRes = R.string.preprocessing_rule_email_desc,
            transform = ::expandEmail,
        ),
        PreprocessingRule(
            name = "url",
            descriptionRes = R.string.preprocessing_rule_url_desc,
            transform = ::expandUrl,
        ),
        // 4. Money / percent before generic numbers.
        PreprocessingRule(
            name = "currency",
            descriptionRes = R.string.preprocessing_rule_currency_desc,
            transform = ::expandCurrency,
        ),
        PreprocessingRule(
            name = "percentage",
            descriptionRes = R.string.preprocessing_rule_percentage_desc,
            transform = ::expandPercentage,
        ),
        // 5. Time / date / ordinal before generic numbers.
        PreprocessingRule(
            name = "time",
            descriptionRes = R.string.preprocessing_rule_time_desc,
            transform = ::expandTime,
        ),
        PreprocessingRule(
            name = "date",
            descriptionRes = R.string.preprocessing_rule_date_desc,
            transform = ::expandDate,
        ),
        PreprocessingRule(
            name = "ordinal",
            descriptionRes = R.string.preprocessing_rule_ordinal_desc,
            transform = ::expandOrdinal,
        ),
        // 6. Abbreviations before filename (both have dots).
        PreprocessingRule(
            name = "abbreviation",
            descriptionRes = R.string.preprocessing_rule_abbreviation_desc,
            transform = ::expandAbbreviation,
        ),
        PreprocessingRule(
            name = "filename",
            descriptionRes = R.string.preprocessing_rule_filename_desc,
            transform = ::expandFilename,
        ),
        // 6a. Years before numbers, which would spell "1850" as a quantity
        //     (#191, #192; English Pocket and VITS). After date, so "January
        //     fifteenth, 1850" is a year.
        PreprocessingRule(
            name = "year",
            descriptionRes = R.string.preprocessing_rule_year_desc,
            transform = ::expandYear,
        ),
        // 6b. Number sign and hashtags right before numbers: "#1" → "number
        //     1" → "number one". After number, "#one" read as a hashtag
        //     (#121; the CLI's order since 9467e67). number_sign is English
        //     only, so it goes first and hashtag skips digits.
        PreprocessingRule(
            name = "number_sign",
            descriptionRes = R.string.preprocessing_rule_number_sign_desc,
            transform = ::expandNumberSign,
        ),
        PreprocessingRule(
            name = "hashtag",
            descriptionRes = R.string.preprocessing_rule_hashtag_desc,
            transform = ::expandHashtag,
        ),
        // 7. Bare numbers last so currency / dates / ordinals get first crack.
        //    Years 1900-2099 stay as digits.
        PreprocessingRule(
            name = "number",
            descriptionRes = R.string.preprocessing_rule_number_desc,
            transform = ::expandNumber,
        ),
        // 7b. Heteronyms (context-gated) then flat respellings, AFTER number
        //     and BEFORE math (mirrors the CLI's priority order). Both are
        //     espeak-specific fixups; Pocket's profiles leave them out
        //     ([EngineProfiles]). No pronounce rule on Android (no YAML dict).
        PreprocessingRule(
            name = "heteronym",
            descriptionRes = R.string.preprocessing_rule_heteronym_desc,
            transform = ::heteronym,
        ),
        PreprocessingRule(
            name = "respell",
            descriptionRes = R.string.preprocessing_rule_respell_desc,
            transform = ::respell,
        ),
        // 8. Tail end — math / ampersand operate on the already-normalized
        //    text.
        PreprocessingRule(
            name = "math",
            descriptionRes = R.string.preprocessing_rule_math_desc,
            transform = ::expandMath,
        ),
        PreprocessingRule(
            name = "ampersand",
            descriptionRes = R.string.preprocessing_rule_ampersand_desc,
            transform = ::expandAmpersand,
        ),
        // 9. Collapse repeated terminal punctuation BEFORE the final
        //    terminal-punctuation backstop runs, so the backstop sees
        //    canonical single-glyph endings and doesn't double-stamp.
        PreprocessingRule(
            name = "repeated_punctuation",
            descriptionRes = R.string.preprocessing_rule_repeated_punctuation_desc,
            transform = ::collapseRepeatedPunctuation,
        ),
        // 10. Final touch-up: ensure the input ends with prosodic
        //    punctuation. Without it, TTS models cut the final word
        //    short or skip the sentence-end pause prosody. Must run
        //    LAST so any earlier rule's punctuation expansion isn't
        //    masked by our appended period.
        PreprocessingRule(
            name = "terminal_punctuation",
            descriptionRes = R.string.preprocessing_rule_terminal_punctuation_desc,
            transform = ::ensureTerminalPunctuation,
        ),
    )
}
