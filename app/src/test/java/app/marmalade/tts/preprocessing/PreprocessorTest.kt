package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-rule unit tests for the Android port of marmalade-tts's text
 * preprocessing.
 *
 * Tested behavior:
 *  - Each rule transforms its input the way the CLI does (so a user
 *    moving between CLI and Android sees the same output).
 *  - Composition (full enabled-set) handles the canonical "long sentence
 *    with currency + numbers + URL + emoji" case end-to-end.
 *  - Disabled rules are no-ops — toggling a rule off must not affect
 *    text the rule would otherwise have matched.
 *  - Year-protection in the `number` rule: 1900-2099 stay as digits.
 *  - Currency edge cases the CLI README calls out specifically (e.g.
 *    `$3.50` → "3 dollars and 50 cents", not "3.50 dollars").
 *
 * Skipped on purpose:
 *  - Integration with DataStore / SettingsRepository (covered by the
 *    SettingsRepositoryTest round-trip).
 *  - The Settings UI wiring (covered by SettingsViewModelTest).
 *  - The engine call path (covered by ViewModel + service tests).
 *
 * Pure JVM — number spell-out is hand-rolled (not ICU-backed) so no
 * Android runtime needed.
 */
class PreprocessorTest {

    private val preprocessor = Preprocessor(
        rulesByName = PreprocessingRules.ALL.associateBy { it.name },
    )

    /** Convenience: run with every rule enabled (an unknown engine's default, as the CLI's "kitten"). */
    private fun all(text: String): String =
        preprocessor.apply(text, EngineProfiles.defaultsFor("kitten"))

    /** Convenience: run with one rule only. */
    private fun only(rule: String, text: String): String =
        preprocessor.apply(text, setOf(rule))

    /** Convenience: run the full (everything-on) pipeline, VITS Marmalade's default (Kitten's until #235). */
    private fun full(text: String): String =
        preprocessor.apply(text, EngineProfiles.defaultsFor("vits-marmalade-v1"))

    // ── whitespace collapse (newline-preserving) ─────────────────────

    /** #318: a long run of spaces took time with its square; 100,000 of them didn't finish in 100 s. */
    @Test(timeout = 5_000)
    fun whitespace_aLongRunTakesLinearTime() {
        val spaces = " ".repeat(100_000)
        assertEquals("a b", collapseWhitespacePreservingNewlines("a${spaces}b"))
        assertEquals("a\nb", collapseWhitespacePreservingNewlines("a$spaces\n${spaces}b"))
        assertEquals("a\n\nb", collapseWhitespacePreservingNewlines("a" + " \n".repeat(50_000) + "b"))
    }

    /** #318: linebreaks, parens and heteronym took time with the square of a whitespace run: 20,000 newlines took heteronym 10 s. */
    @Test(timeout = 20_000)
    fun whitespace_noRuleIsSlowOnALongRun() {
        for (unit in listOf(" ", "\t", "\n", " \n", "\n\t ")) {
            // 30 of them, longer than the cap, give what 20,000 give.
            assertEquals(all("Close the door.${unit.repeat(30)}He read it."), all("Close the door.${unit.repeat(20_000)}He read it."))
        }
        // A run the html rule leaves behind.
        assertEquals("a b", only("html", "a" + " <b>".repeat(20_000) + " b"))
    }

    /** #318: shortening the long whitespace runs before each rule changes no rule's output. */
    @Test
    fun whitespace_sameOutputAsTheRulesWithoutShortRuns() {
        fun before(text: String, rules: Set<String>): String {
            var out = text
            for (rule in PreprocessingRules.ALL) if (rule.name in rules) out = rule.transform(out)
            return collapseWhitespacePreservingNewlines(out)
        }

        val words = listOf(
            "Close", "the", "door", "read", "yesterday", "He", "lead", "pipe", "minute", "(an aside)", "(s)", "(", ")", "- item", "* star",
            "1.", "2)", "# Head", ">", "```", "```bash", "~~~py", "`ls -la`", "`", "ls", ":", ".", ",", "!", "&", "<b>", "</b>", "&nbsp;", "<3",
            "$5", "million", "10", "pm", "5:30", "1999", "to", "2001", "AD", "~", "=", "***", "_it_", "**b**", "\"q\"", "'90s", "x", "\r", "\u00A0",
            "a@b.co", "https://a.co/x", "50%", "×", "e.g.",
        )
        val space = listOf(" ", " ", "\n", "\t", "\n\n", "  ", " \n")
        val random = kotlin.random.Random(3182)
        val sets = listOf(EngineProfiles.defaultsFor("kitten"), EngineProfiles.defaultsFor("vits-marmalade-v1"), PreprocessingRules.ALL.map { it.name }.toSet()) +
            PreprocessingRules.ALL.map { setOf(it.name) }
        repeat(30_000) { n ->
            val text = buildString {
                repeat(random.nextInt(1, 9)) {
                    append(words[random.nextInt(words.size)])
                    // Most runs short, some longer than the cap, mixed.
                    repeat(if (random.nextInt(4) == 0) random.nextInt(60) else random.nextInt(4)) { append(space[random.nextInt(space.size)]) }
                }
            }
            val rules = sets[n % sets.size]
            assertEquals("rules ${rules.singleOrNull() ?: rules.size} on <${text.replace("\n", "\\n").replace("\t", "\\t")}>", before(text, rules), preprocessor.apply(text, rules))
        }
    }

    /** #318: the one-pass collapse gives what the three passes before it gave. */
    @Test
    fun whitespace_sameOutputAsTheThreePassesBefore() {
        val paragraph = Regex("[^\\S\\n]*\\n(?:[^\\S\\n]*\\n)+[^\\S\\n]*")
        val newline = Regex("[^\\S\\n]*\\n[^\\S\\n]*")
        val horizontal = Regex("[^\\S\\n]+")
        fun before(text: String) =
            text.replace(paragraph, "\n\n").replace(newline, "\n").replace(horizontal, " ").trim()

        // Every whitespace Java, Kotlin's trim or ICU knows, and a few that only look like it.
        val alphabet = "ab.$\\ \n\n\n\t\r\u000B\u000C\u001C\u0085\u00A0\u1680\u2003\u2028\u2029\u202F\u3000\u200B\uFEFF"
        val random = kotlin.random.Random(318)
        repeat(200_000) {
            val text = String(CharArray(random.nextInt(13)) { alphabet[random.nextInt(alphabet.length)] })
            assertEquals(before(text), collapseWhitespacePreservingNewlines(text))
        }
    }

    @Test
    fun whitespace_horizontalRunsCollapseToOneSpace() {
        assertEquals("a b c", preprocessor.apply("a  \t b   c", emptySet()))
    }

    @Test
    fun whitespace_singleNewlinesSurvive() {
        // TextChunker splits clauses on \n+ and Pocket's P-AM turns line
        // breaks into sentence pauses — the collapse must not eat them.
        assertEquals("Title\nBody text", preprocessor.apply("Title  \n  Body   text", emptySet()))
    }

    @Test
    fun whitespace_paragraphBreaksNormalizeToDoubleNewline() {
        // \n\s*\n is TextChunker's paragraph boundary.
        assertEquals(
            "Para one.\n\nPara two.",
            preprocessor.apply("Para one. \n \n\n  Para two.", emptySet()),
        )
    }

    // ── time ─────────────────────────────────────────────────────────

    @Test
    fun time_keepsTheSpaceAfterABareTime() {
        assertEquals("at nine thirty tomorrow", only("time", "at 9:30 tomorrow"))
        // Review L10: a run with seconds, or no clock's time, stays as written.
        assertEquals("ran 1:05:30 today", only("time", "ran 1:05:30 today"))
        assertEquals("score 25:99", only("time", "score 25:99"))
        assertEquals("ten o'clock sharp", only("time", "10:00 sharp"))
    }

    @Test
    fun time_readsItsSuffix() {
        assertEquals("three PM today", only("time", "3:00 PM today"))
        assertEquals("three fifteen p.m. today", only("time", "3:15 p.m. today"))
        assertEquals("seven oh five AM.", only("time", "7:05am."))
    }

    @Test
    fun time_writesAnUndottedSuffixInCapitals() {
        // espeak and English Pocket read "am" as the word ("I am") but "AM"
        // and "a.m." as letters (#188). Dotted forms stay as written, so a
        // sentence-ending "p.m." keeps its full stop.
        assertEquals("seven oh five AM", only("time", "7:05 am"))
        assertEquals("seven oh five AM", only("time", "7:05 AM"))
        assertEquals("seven oh five AM", only("time", "7:05 Am"))
        assertEquals("seven oh five a.m.", only("time", "7:05 a.m."))
        assertEquals("seven oh five A.M. sharp", only("time", "7:05 A.M. sharp"))
        assertEquals("seven oh five PM", only("time", "7:05pm"))
        assertEquals("twelve AM", only("time", "12:00 am"))
    }

    @Test
    fun time_readsAnHourWithItsSuffix() {
        assertEquals("at seven PM tonight", only("time", "at 7 pm tonight"))
        assertEquals("at seven AM", only("time", "at 7am"))
        assertEquals("at eleven p.m.", only("time", "at 11 p.m."))
        assertEquals("from nine AM to five PM", only("time", "from 9am to 5PM"))
    }

    @Test
    fun time_leavesTheWordAmAlone() {
        assertEquals("I am here. Am I late?", only("time", "I am here. Am I late?"))
        assertEquals("am I", only("time", "am I"))
        // Not an hour: out of range, a decimal, part of a longer number.
        assertEquals("13 pm 3.5 pm 2024 am", only("time", "13 pm 3.5 pm 2024 am"))
        // A suffix only follows on the same line.
        assertEquals("at nine thirty\nAm I late?", only("time", "at 9:30\nAm I late?"))
        assertEquals("at 7\nam", only("time", "at 7\nam"))
    }

    @Test
    fun time_everyEnglishEngineGetsTheLetters() {
        // What each English profile hands its engine (#188: "seven oh five
        // am" reached Pocket, Kitten, VITS and Kokoro; Kokoro and Kitten
        // since removed, #209 and #235).
        val english = listOf(
            "pocket-tts-en-v2026_04", "vits-marmalade-v1",
        )
        for (engine in english) {
            assertEquals(engine, "Wake me at seven oh five AM.", profile(engine, "Wake me at 7:05 am"))
            assertEquals(engine, "Dinner at seven PM.", profile(engine, "Dinner at 7 pm"))
        }
    }

    // ── terminal punctuation (CJK + Spanish aware) ──────────────────────

    @Test
    fun terminal_appendsPeriodWhenMissing() {
        assertEquals("hello.", only("terminal_punctuation", "hello"))
    }

    @Test
    fun terminal_leavesAsciiPunctuationAlone() {
        assertEquals("hello!", only("terminal_punctuation", "hello!"))
        assertEquals("really?", only("terminal_punctuation", "really?"))
    }

    @Test
    fun terminal_recognizesJapaneseEnders_noSpuriousPeriod() {
        // Japanese ？ / 。 / ！ already terminate — must NOT get an ASCII "."
        // appended (which Open JTalk would then mangle to fullwidth ．→ PAD).
        assertEquals("元気ですか？", only("terminal_punctuation", "元気ですか？"))
        assertEquals("こんにちは。", only("terminal_punctuation", "こんにちは。"))
        assertEquals("すごい！", only("terminal_punctuation", "すごい！"))
    }

    @Test
    fun terminal_spanishInvertedMarksSurvive_endStillRecognized() {
        // ¿ is sentence-INITIAL (not terminal); the sentence still ends in
        // ASCII ? so no spurious period, and ¿ is preserved for espeak.
        assertEquals("¿Cómo estás?", only("terminal_punctuation", "¿Cómo estás?"))
        assertEquals("¡Hola!", only("terminal_punctuation", "¡Hola!"))
    }

    // ── currency ────────────────────────────────────────────────────

    @Test
    fun currency_dollars_integer() {
        assertEquals("100 dollars", only("currency", "\$100"))
    }

    @Test
    fun currency_one_dollar_is_singular() {
        // The CLI's _currency pluralisation: "1 dollar", not "1 dollars".
        assertEquals("1 dollar", only("currency", "\$1"))
    }

    @Test
    fun currency_dollars_and_cents() {
        // Canonical CLI example called out in the spec.
        assertEquals("3 dollars and 50 cents", only("currency", "\$3.50"))
    }

    @Test
    fun currency_pounds_and_pennies() {
        // British "penny" pluralises irregularly to "pennies".
        assertEquals("3 pounds and 50 pennies", only("currency", "£3.50"))
    }

    @Test
    fun currency_thousandsSeparatorIsOneAmount() {
        // Regression (CLI df81d25): "$1,500" used to split on the comma into
        // "one dollar,five hundred". INT_GROUPED accepts the separator; the
        // comma is stripped before parsing, so it reads as one amount.
        assertEquals("1500 dollars", only("currency", "\$1,500"))
    }

    @Test
    fun currency_yenIsInvariantInThePlural() {
        // Regression (CLI 2e72c6e): "¥100" became "100 yens" — the major unit
        // always got an "s". Yen has no distinct plural, so it stays "yen".
        assertEquals("100 yen", only("currency", "¥100"))
        assertEquals("1 yen", only("currency", "¥1"))
        assertEquals("1000 yen", only("currency", "¥1000"))
    }

    @Test
    fun currency_penniesBehaviourPreserved() {
        // Android keeps "pennies" (the CLI uses "pennys"); this port has always
        // emitted "pennies" and the plural-table refactor must not change it.
        assertEquals("3 pounds and 50 pennies", only("currency", "£3.50"))
        assertEquals("99 pennies", only("currency", "£0.99"))
    }

    @Test
    fun currency_overLongDecimalIsNotPartiallyMatched() {
        // Regression (CLI 39e802c): "$3.501" used to match only "$3.50" and
        // leave a stray "1" ("3 dollars and 50 cents1"). >2 fraction digits is
        // not a currency minor unit, so the token is left untouched for the
        // number rule to verbalize as a plain decimal.
        assertEquals("\$3.501", only("currency", "\$3.501"))
        // Normal two-place amounts, including at a sentence end, still convert.
        assertEquals("3 dollars and 50 cents", only("currency", "\$3.50"))
        assertEquals("3 dollars and 50 cents.", only("currency", "\$3.50."))
    }

    @Test
    fun currency_overLongDecimalVerbalizedByNumberRuleInPipeline() {
        // The rejected token falls through to the number rule (currency runs
        // first, number last), which reads it as a plain decimal.
        assertEquals(
            "\$three point five zero one",
            preprocessor.apply("\$3.501", setOf("currency", "number")),
        )
    }

    @Test
    fun currency_oneDigitFractionIsTenthsNotCents() {
        // #121 CORRECT-10: "$3.5" is three and a half dollars. Before, the
        // fraction's digits were read as the cent count ("5 cents").
        assertEquals("3 dollars and 50 cents", only("currency", "\$3.5"))
        assertEquals("50 cents", only("currency", "\$0.5"))
        // Review L10: nothing at all is zero dollars, not a bare "0.00".
        assertEquals("0 dollars", only("currency", "\$0.00"))
        assertEquals("2 pounds and 10 pennies", only("currency", "£2.1"))
    }

    @Test
    fun currency_scaleWordKeepsTheAmountWhole() {
        // #121 CORRECT-10: "$1.5 billion" is not "1 dollar and 5 cents
        // billion". The amount and its scale word come first, the currency
        // name after, and the number rule reads the decimal.
        assertEquals("1.5 billion dollars", only("currency", "\$1.5 billion"))
        assertEquals("5 million dollars ago", only("currency", "\$5 million ago"))
        assertEquals("1 million euros", only("currency", "€1 million"))
        assertEquals(
            "one point five billion dollars",
            preprocessor.apply("\$1.5 billion", setOf("currency", "number")),
        )
        // A word that only starts like a scale word is no scale word.
        assertEquals("5 dollars thousandfold", only("currency", "\$5 thousandfold"))
    }

    @Test
    fun currency_abbreviatedScale() {
        // #311 M4: "$1.5B" read "one dollar and fifty cents B".
        assertEquals("Startup raises 1.5 billion dollars", only("currency", "Startup raises \$1.5B"))
        assertEquals("50 million dollars", only("currency", "\$50M"))
        assertEquals("10 thousand dollars a year", only("currency", "\$10k a year"))
        assertEquals("2 billion pounds", only("currency", "£2bn"))
        assertEquals("3 million euros", only("currency", "€3mn"))
        assertEquals("1.2 trillion dollars", only("currency", "\$1.2T"))
        assertEquals(
            "one point five billion dollars",
            preprocessor.apply("\$1.5B", setOf("currency", "number")),
        )
        // Only a whole token: "$5Mbps" is no million (and reads as before).
        assertEquals("5 dollarsMbps", only("currency", "\$5Mbps"))
    }

    @Test
    fun currency_overflowingAmountIsLeftUnchanged() {
        // >19 digits overflows Long. Must pass through untouched instead
        // of throwing NumberFormatException out of the synthesis pipeline
        // (the in-app path has no catch above Preprocessor.apply).
        val whale = "\$99999999999999999999"
        assertEquals(whale, only("currency", whale))
        val whaleCents = "\$99999999999999999999.99"
        assertEquals(whaleCents, only("currency", whaleCents))
    }

    // ── percentage ──────────────────────────────────────────────────

    @Test
    fun percentage_integer() {
        assertEquals("50 percent", only("percentage", "50%"))
    }

    @Test
    fun percentage_decimal() {
        assertEquals("99.9 percent", only("percentage", "99.9%"))
    }

    // ── ordinal ─────────────────────────────────────────────────────

    @Test
    fun ordinal_first() {
        assertEquals("first", only("ordinal", "1st"))
    }

    @Test
    fun ordinal_twentythird() {
        // ICU emits "twenty-third" for en-US.
        assertEquals("twenty-third", only("ordinal", "23rd"))
    }

    @Test
    fun ordinal_trillionScaleSpellsInsteadOfThrowing() {
        // ≥10^12 used to trip spellUnder1000's require through the ordinal
        // rule (no catch there) and fail the whole utterance.
        assertEquals(
            "the one trillionth visitor",
            only("ordinal", "the 1000000000000th visitor"),
        )
        assertEquals(
            "two trillion three billion fourth",
            only("ordinal", "2003000000004th"),
        )
    }

    @Test
    fun ordinal_beyondLongLeftUnchanged() {
        assertEquals("99999999999999999999th", only("ordinal", "99999999999999999999th"))
    }

    // ── number (with year protection) ───────────────────────────────

    @Test
    fun number_small_integer() {
        assertEquals("forty-two", only("number", "42"))
    }

    @Test
    fun number_trillionScaleSpelledOut() {
        // With its thousands commas; an ungrouped 13-digit run is an ID and
        // reads digit by digit since #311 M2.
        assertEquals("five trillion one", only("number", "5,000,000,000,001"))
    }

    @Test
    fun number_year_left_as_digits() {
        // CLI year-protection: 4-digit numbers 1900-2099 stay as digits
        // so the speech engine pronounces them naturally ("nineteen
        // eighty-five") instead of as a cardinal ("one thousand nine
        // hundred eighty-five").
        assertEquals("1985", only("number", "1985"))
    }

    @Test
    fun number_year_band_boundary() {
        // 1899 is outside the protection band → verbalize as cardinal.
        // 2099 is the upper bound → stays as digits.
        assertEquals("2099", only("number", "2099"))
        assertTrue(
            "1899 should be verbalized",
            "1899" != only("number", "1899"),
        )
    }

    @Test
    fun number_decimal_pointwise() {
        // CLI: 99.5 → "ninety-nine point five".
        assertEquals("ninety-nine point five", only("number", "99.5"))
    }

    /** [block] with the default locale set to [locale], restored after. */
    private fun <T> inLocale(locale: java.util.Locale, block: () -> T): T {
        val before = java.util.Locale.getDefault()
        java.util.Locale.setDefault(locale)
        try {
            return block()
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun date_orderFollowsTheDateAndTheRegion() {
        // #311 L13: every date was month first, so a UK "05/12/2025" read "May
        // twelfth" and "25/12/2025" "twenty-five/twelve/2025".
        val rules = setOf("date", "number")
        inLocale(java.util.Locale.UK) {
            assertEquals("the fifth of December 2025", preprocessor.apply("05/12/2025", rules))
        }
        inLocale(java.util.Locale("en", "IN")) {
            assertEquals("the fifth of December 2025", preprocessor.apply("05/12/2025", rules))
        }
        inLocale(java.util.Locale.US) {
            assertEquals("May twelfth, 2025", preprocessor.apply("05/12/2025", rules))
            // A part over 12 decides the order wherever the phone is.
            assertEquals("the twenty-fifth of December 2025", preprocessor.apply("25/12/2025", rules))
            assertEquals("December twenty-fifth, 2025", preprocessor.apply("12/25/2025", rules))
            // Neither order reads it: whole, not "thirteen/thirteen/2025".
            assertEquals("13/13/2025", preprocessor.apply("13/13/2025", rules))
            assertEquals("on 45/12/2025 we", preprocessor.apply("on 45/12/2025 we", rules))
        }
    }

    @Test
    fun number_codesAndLongIdsDigitByDigit() {
        // #311 M2: "048213" read "forty-eight thousand two hundred thirteen",
        // so a TalkBack user heard a different one-time code.
        assertEquals("Your code is zero four eight two one three", only("number", "Your code is 048213"))
        assertEquals("zero zero seven", only("number", "007"))
        assertEquals("Boston zero two one three four", only("number", "Boston 02134"))
        assertEquals("one two three four five six seven eight nine zero", only("number", "1234567890"))
        // Still numbers: zero alone, a decimal, nine digits, a grouped run.
        assertEquals("zero", only("number", "0"))
        assertEquals("zero point five", only("number", "0.5"))
        assertEquals(
            "one hundred twenty-three million four hundred fifty-six thousand seven hundred eighty-nine",
            only("number", "123456789"),
        )
        assertEquals("one billion", only("number", "1,000,000,000"))
    }

    @Test
    fun number_otherScriptDigits() {
        // #306 L9: the decimal part did `digit - '0'`, so a full-width "１.５"
        // (which the phone's ICU \d matches) read "one point <garbage>".
        assertEquals("one point five", only("number", "\uFF11.\uFF15"))
        assertEquals("forty-two", only("number", "\u0664\u0662"))
    }

    @Test
    fun number_thousandsSeparatorIsOneNumber() {
        // Regression (CLI df81d25): "1,234" used to split on the comma into
        // three fragments ("one,two hundred and thirty-four"). INT_GROUPED
        // accepts the strict 3-digit grouping and it reads as one number.
        // (Android's spell-out wording differs from the CLI's num2words — no
        // "and", no comma — but it IS a single number, which is the fix.)
        assertEquals(
            "I bought one thousand two hundred thirty-four apples.",
            only("number", "I bought 1,234 apples."),
        )
    }

    @Test
    fun number_shortGroupsLeftUnchanged() {
        // Boundary: "1,2,3" has short (1-digit) groups, so the grouped branch
        // never matches — each digit is verbalized on its own, exactly as
        // before the separators change.
        assertEquals("one,two,three", only("number", "1,2,3"))
    }

    @Test
    fun number_commaSpaceIsNotAGroup() {
        // Boundary: "in 2019, 300 people" is a year + a separate number with a
        // comma-then-space, not a thousands group. 2019 stays a year, 300
        // verbalizes — unchanged from today's behaviour.
        assertEquals(
            "in 2019, three hundred people",
            only("number", "in 2019, 300 people"),
        )
    }

    // ── abbreviation ────────────────────────────────────────────────

    @Test
    fun abbreviation_doctor() {
        assertEquals("doctor Smith", only("abbreviation", "Dr. Smith"))
    }

    @Test
    fun abbreviation_etcetera() {
        // "etc." → "et cetera" per the CLI common-abbreviations table.
        // Stand-alone tokens — abbreviation regex doesn't eat
        // surrounding whitespace, but we still need it normalised.
        assertEquals("et cetera", only("abbreviation", "etc.").trim())
    }

    @Test
    fun abbreviation_does_not_match_mid_word() {
        // Regression: the port dropped the CLI's \b before the short-
        // abbreviation group, so "test." (and every ...st.-final word at a
        // sentence boundary) matched "st." → "te saint", swallowing the
        // period. "left." hit "ft." the same way.
        val sentence = "Hello from the smoke test. This is a second sentence."
        assertEquals(sentence, only("abbreviation", sentence))
        assertEquals(
            "They left. Then came back.",
            only("abbreviation", "They left. Then came back."),
        )
    }

    @Test
    fun abbreviation_saint_still_expands_at_word_start() {
        assertEquals("saint Louis", only("abbreviation", "St. Louis"))
    }

    @Test
    fun abbreviation_dot_separated_acronym() {
        // U.S.A. → U S A (CLI dot-separated branch). After the
        // unconditional whitespace collapse we expect a single-spaced
        // form.
        assertEquals("U S A", only("abbreviation", "U.S.A."))
    }

    /** Review L10: "etc." ending a sentence keeps its full stop; a title or letters before a capital don't gain one. */
    @Test
    fun abbreviation_endingASentenceKeepsItsStop() {
        assertEquals("apples, pears et cetera. Then we left.", only("abbreviation", "apples, pears etc. Then we left."))
        assertEquals("six feet. The door", only("abbreviation", "six ft. The door"))
        assertEquals("doctor Smith", only("abbreviation", "Dr. Smith"))
        assertEquals("the U S Army", only("abbreviation", "the U.S. Army"))
        assertEquals("Ali versus Frazier", only("abbreviation", "Ali vs. Frazier"))
        assertEquals("et cetera and more", only("abbreviation", "etc. and more"))
    }

    /** Review L10: "Ms." is said "miz"; a lowercase "ms." (milliseconds) is no title. */
    @Test
    fun abbreviation_ms() {
        assertEquals("miz Jones", only("abbreviation", "Ms. Jones"))
        assertEquals("took 50 ms. Then", only("abbreviation", "took 50 ms. Then"))
    }

    /** Review L9: Unicode case folding matches "ſ" and "İ" to a respelled word; it stays as written instead of failing the utterance. */
    @Test
    fun respell_foldedLettersDoNotThrow() {
        assertEquals("aſync", only("respell", "aſync"))
        assertEquals("aysync", only("respell", "async"))
    }

    // ── email ───────────────────────────────────────────────────────

    @Test
    fun email_simple() {
        assertEquals(
            "alice at example dot com",
            only("email", "alice@example.com"),
        )
    }

    @Test
    fun email_multipart_domain() {
        assertEquals(
            "bob at mail dot example dot co dot uk",
            only("email", "bob@mail.example.co.uk"),
        )
    }

    @Test
    fun email_realAddressesStillExpand_afterBounding() {
        // The RFC-limit caps sit far above any real address, so plus-addressed
        // and dotted local parts still match after the quadratic fix.
        assertEquals(
            "u.ser+x at mail dot co dot uk",
            only("email", "u.ser+x@mail.co.uk"),
        )
    }

    @Test
    fun email_longNonEmailRunIsLinearNotQuadratic() {
        // Regression (CLI 8fbbb63): the unbounded local-part `+` made a long
        // run of local-part chars with no `@` (base64 blobs, minified lines)
        // O(n²) — java.util.regex backtracks the same way. Bounding the
        // quantifiers to the RFC limits caps per-start work, so it's linear:
        // a 64 KB token must preprocess in well under 2 s (it took tens of
        // seconds before the bound).
        val blob = "a.b-c+d_".repeat(8192)   // 64 KB, all local-part chars, no '@'
        assertEquals(64 * 1024, blob.length)
        val start = System.nanoTime()
        val out = only("email", blob)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        // No '@' → the rule must not change the text.
        assertEquals(blob, out)
        assertTrue(
            "email rule took ${elapsedMs}ms on a 64 KB non-email token (>2s = quadratic regression)",
            elapsedMs < 2000,
        )
    }

    // ── url ─────────────────────────────────────────────────────────

    @Test
    fun url_https_with_path() {
        assertEquals(
            "example dot com",
            only("url", "https://example.com/foo/bar"),
        )
    }

    @Test
    fun url_strips_www() {
        // The CLI regex captures the www. into a separate group and only
        // verbalizes the post-www domain.
        assertEquals(
            "example dot com",
            only("url", "https://www.example.com"),
        )
    }

    // ── html ────────────────────────────────────────────────────────

    @Test
    fun html_strips_tags_and_decodes_entities() {
        // Tag-strip + entity-decode in one pass. Whitespace collapse
        // (final step in Preprocessor.apply) tidies the result.
        assertEquals(
            "Hello & welcome",
            only("html", "<p>Hello &amp; welcome</p>"),
        )
    }

    @Test
    fun html_leavesAngleBracketsThatAreNoTag() {
        // #121 CORRECT-9: the tag rule ate everything from a "<" to the next
        // ">", whatever lay between.
        assertEquals("I <3 you. Later -> go", only("html", "I <3 you. Later -> go"))
        assertEquals("if x < 5 and y > 3", only("html", "if x < 5 and y > 3"))
        assertEquals("a <\nb> c", only("html", "a <\nb> c"))
    }

    @Test
    fun html_stillStripsTagsWithAttributesAndComments() {
        assertEquals(
            "Read this now",
            only("html", "<a href=\"https://example.com\">Read</a> <b>this</b><br/> <!-- note --> now"),
        )
        // A tag whose attributes wrap onto a second line.
        assertEquals("Hi", only("html", "<div style=\"color: red;\"\n class=\"x\">Hi</div>"))
    }

    @Test
    fun html_decodes_named_entities() {
        assertEquals(
            "1 < 2 & 3 > 0",
            only("html", "1 &lt; 2 &amp; 3 &gt; 0"),
        )
    }

    // ── markdown ────────────────────────────────────────────────────

    @Test
    fun markdown_strips_bold_and_italic() {
        // Bold/italic markers vanish; inner text survives.
        assertEquals(
            "Hello world!",
            only("markdown", "**Hello** *world*!"),
        )
    }

    @Test
    fun markdown_strips_link_keeps_anchor_text() {
        // [anchor](url) → anchor (CLI's _MD_LINK).
        assertEquals(
            "Click here for more",
            only("markdown", "[Click here](https://example.com) for more"),
        )
    }

    // ── emoji ───────────────────────────────────────────────────────

    @Test
    fun emoji_strips_with_whitespace_collapse() {
        // Emoji codepoints get replaced with a space; the final
        // whitespace-collapse pass yields a single inter-word gap.
        assertEquals("Hello world", only("emoji", "Hello 🤣 world"))
    }

    @Test
    fun emoji_strips_notification_symbols() {
        // #311 L15: these reached Pocket as byte-fallback tokens.
        for (sym in listOf("⏰", "⌛", "⏳", "⌚", "⏩", "⬅", "⬆", "⬇", "↩", "↔", "⤴", "‼", "⁉", "™", "©", "®", "ℹ",
            "🅰", "🆕", "🆗", "🈁", "🉑", "🀄", "🃏")) {
            assertEquals(sym, "before after", only("emoji", "before $sym after"))
        }
        // Text symbols next door stay: ⌀, the degree and numero signs.
        assertEquals("⌀ 5 cm", only("emoji", "⌀ 5 cm"))
        assertEquals("№ 5", only("emoji", "№ 5"))
    }

    @Test
    fun emoji_strips_geometric_scene_break_symbols() {
        // Light-novel scene breaks (#9): ■ and friends were below the old
        // U+2600 range start and got read aloud as "black square".
        assertEquals(
            "Hitogami appeared in my dreams.",
            only("emoji", "■ Hitogami appeared in my dreams. ■"),
        )
        for (sym in listOf("□", "▪", "◆", "●", "○", "─", "█", "※", "⬛", "⭐")) {
            assertEquals("before after", only("emoji", "before $sym after"))
        }
    }

    // ── separators ──────────────────────────────────────────────────

    @Test
    fun separators_strip_dinkus_scene_breaks() {
        // "***" and "* * *" between scenes (#9 follow-up) — espeak reads
        // them as "asterisk asterisk asterisk".
        assertEquals("scene one. scene two.", only("separators", "scene one. *** scene two."))
        assertEquals("scene one. scene two.", only("separators", "scene one. * * * scene two."))
        assertEquals("a b", only("separators", "a ===== b"))
        assertEquals("a b", only("separators", "a ~ ~ ~ b"))
    }

    @Test
    fun separators_strip_stray_asterisks() {
        assertEquals("rated 5 hotel", only("separators", "rated 5* hotel"))
        assertEquals("unbalanced", only("separators", "**unbalanced"))
    }

    @Test
    fun separators_leave_glued_tildes_alone() {
        assertEquals("see /~user or ~5 bucks", only("separators", "see /~user or ~5 bucks"))
    }

    @Test
    fun separators_delete_superscript_footnote_digits() {
        assertEquals("cool note", only("separators", "cool¹ note"))
        assertEquals("note here", only("separators", "note² here⁴"))
    }

    // ── math, ampersand, hashtag ────────────────────────────────────

    @Test
    fun math_plus_between_spaces() {
        // Only fires when surrounded by spaces; doesn't eat hyphens in
        // compound words.
        assertEquals("2 plus 2", only("math", "2 + 2"))
    }

    @Test
    fun ampersand_with_spaces() {
        assertEquals("you and me", only("ampersand", "you & me"))
    }

    @Test
    fun numberSign_number() {
        assertEquals("number 100", only("number_sign", "#100"))
        // The hashtag rule leaves a number to number_sign, or to the engine.
        assertEquals("#100", only("hashtag", "#100"))
    }

    @Test
    fun hashtag_numberInTheFullPipeline() {
        // #121 CORRECT-19: the number rule ran first and turned "#1" into
        // "#one", which the hashtag rule then read as a hashtag.
        val rules = setOf("number", "number_sign", "hashtag")
        assertEquals("number one", preprocessor.apply("#1", rules))
        assertEquals("We're number one.", full("We're #1."))
        assertEquals("hashtag hello", preprocessor.apply("#hello", rules))
        // A digit before the "#" keeps its word boundary for the number rule.
        assertEquals("q=one hashtag f", preprocessor.apply("q=1#f", rules))
        assertEquals("q=one number two", preprocessor.apply("q=1#2", rules))
    }

    @Test
    fun hashtag_word() {
        assertEquals("hashtag hello", only("hashtag", "#hello"))
        assertEquals("#hello", only("number_sign", "#hello"))
    }

    @Test
    fun numberSign_noteLetterReadsSharp() {
        // #125: "C#7" read "Cnumber 7". A note letter standing alone before
        // "#" is a chord or the C#/F# languages: both say "sharp".
        val rules = setOf("number", "number_sign", "hashtag")
        assertEquals("C sharp seven", preprocessor.apply("C#7", rules))
        assertEquals("F sharp m", preprocessor.apply("F#m", rules))
        assertEquals("I write C sharp", preprocessor.apply("I write C#", rules))
        assertEquals("F sharp seven", preprocessor.apply("F# 7", rules))
        assertEquals("Play C sharp seven, then G.", full("Play C#7, then G."))
    }

    @Test
    fun hashtag_notAfterALetter() {
        // #125: a "#" glued onto a word is no hashtag or number sign.
        assertEquals("abc#def", only("hashtag", "abc#def"))
        assertEquals("x#1", only("number_sign", "x#1"))
        // H is no note letter, so it stays as written too.
        assertEquals("H#7", only("number_sign", "H#7"))
        // The hashtag rule says nothing about notes.
        assertEquals("C#7", only("hashtag", "C#7"))
    }

    @Test
    fun heart_emoticonReadsHeart() {
        // "<3" left the html rule intact (#121) and the number rule then
        // read "<three". Standing alone it is a heart. The heart rule runs
        // after html, which decodes "&lt;3".
        assertEquals("I heart you.", full("I <3 you."))
        assertEquals("heart heart!", only("heart", "<3 <333!"))
        assertEquals("I heart you", preprocessor.apply("I &lt;3 you", setOf("html", "heart")))
        assertEquals("I <3 you", only("html", "I &lt;3 you"))
        // Comparisons stay comparisons.
        assertEquals("x less than three.", full("x < 3"))
        assertEquals("x<3", only("heart", "x<3"))
        assertEquals("a <3b", only("heart", "a <3b"))
        assertEquals("inflation <3% now", only("heart", "inflation <3% now"))
        assertEquals("files <3.5 GB", only("heart", "files <3.5 GB"))
        assertEquals("<3,000 users", only("heart", "<3,000 users"))
        assertEquals("<3-5 days", only("heart", "<3-5 days"))
        assertEquals("(heart), heart", only("heart", "(<3), <3"))
        // Accepted: shorthand without a space after "<" reads as a heart.
        assertEquals("n heart items", only("heart", "n <3 items"))
    }

    // ── English words stay out of the German and Pocket language profiles ──

    private fun profile(engine: String, text: String): String =
        preprocessor.apply(text, EngineProfiles.defaultsFor(engine))

    @Test
    fun heart_isReadOnlyByTheEnglishProfiles() {
        // "Ich <3 dich" read "Ich heart dich": the heart lived in the html
        // rule, which Pocket's language engines run too.
        for (engine in PocketLanguages.engineNames) {
            assertEquals(engine, "Ich <3 dich.", profile(engine, "Ich <3 dich"))
            assertEquals(engine, "Ich <3 dich.", profile(engine, "Ich &lt;3 dich"))
        }
        for (engine in listOf("vits-marmalade-v1", "pocket-tts-en-v2026_04")) {
            assertEquals(engine, "I heart you.", profile(engine, "I <3 you"))
            assertEquals(engine, "I heart you.", profile(engine, "I &lt;3 you"))
        }
    }

    @Test
    fun numberSign_isReadOnlyByTheEnglishProfiles() {
        // The rule's words are English ("#5" as "number 5", "C#7" as "C
        // sharp 7"). Pocket's language engines never ran it, nor the hashtag
        // rule; the engine drops the "#" their tokenizers lack (PocketSymbols).
        for (engine in PocketLanguages.engineNames) {
            assertEquals(engine, "#5 C#7 #Urlaub.", profile(engine, "#5 C#7 #Urlaub"))
        }
    }

    // ── composition ─────────────────────────────────────────────────

    @Test
    fun composition_realistic_paragraph() {
        // The CLI's regression-style smoke test — currency + number +
        // url + emoji all in one go. We don't assert character-for-
        // character (locale-specific quirks can shift the exact words),
        // we assert each phrase is present and the noise is gone.
        val input = "Send me \$100 by Friday — see https://example.com 🤣"
        val out = all(input)
        assertTrue("dollars should be expanded: $out", "dollars" in out)
        assertTrue("URL should be expanded: $out", "example dot com" in out)
        // Emoji codepoint must be absent after stripping + final collapse.
        assertTrue("emoji should be stripped: $out", "🤣" !in out)
        // No multi-space runs survive the final collapse.
        assertTrue("no double spaces: $out", "  " !in out)
    }

    @Test
    fun composition_empty_set_is_identity_modulo_whitespace() {
        // With nothing enabled, the only transform is the unconditional
        // whitespace collapse at the end. Input that's already
        // whitespace-clean must round-trip exactly.
        val s = "Plain text, nothing to see here."
        assertEquals(s, preprocessor.apply(s, emptySet()))
    }

    @Test
    fun composition_collapses_internal_whitespace() {
        // The final pass collapses runs of whitespace.
        assertEquals("a b c", preprocessor.apply("a   b\tc", emptySet()))
    }

    @Test
    fun composition_unknown_rule_names_ignored() {
        // Forward-compat: a stored set predating a rule rename must not
        // crash — unknown names are skipped silently.
        val s = "no change"
        assertEquals(s, preprocessor.apply(s, setOf("nope_not_a_rule")))
    }

    // ── repeated_punctuation (alpha.10.L) ───────────────────────────

    @Test
    fun repeatedPunct_threeDots_collapseToEllipsis() {
        assertEquals("wait…", only("repeated_punctuation", "wait..."))
    }

    @Test
    fun repeatedPunct_moreThanThreeDots_alsoCollapse() {
        // The regex matches `\\.{3,}` — 4+ dots also collapse to a single
        // ellipsis (not multiple), so the model sees one prosodic cue.
        assertEquals("wait…", only("repeated_punctuation", "wait...."))
        assertEquals("wait…", only("repeated_punctuation", "wait......"))
    }

    @Test
    fun repeatedPunct_twoDots_isNotEnoughToCollapse() {
        // Two dots is a typo, not an ellipsis pattern — leave it alone.
        assertEquals("wait..", only("repeated_punctuation", "wait.."))
    }

    @Test
    fun repeatedPunct_bangsCollapseToOne() {
        assertEquals("wow!", only("repeated_punctuation", "wow!!"))
        assertEquals("wow!", only("repeated_punctuation", "wow!!!!!!"))
    }

    @Test
    fun repeatedPunct_questionsCollapseToOne() {
        assertEquals("really?", only("repeated_punctuation", "really??"))
        assertEquals("really?", only("repeated_punctuation", "really??????"))
    }

    @Test
    fun repeatedPunct_mixedRhetorical_isPreserved() {
        // `?!` and `!?` carry rhetorical intent — preserve them as-is
        // rather than picking one over the other.
        assertEquals("really?!", only("repeated_punctuation", "really?!"))
        assertEquals("wait!?", only("repeated_punctuation", "wait!?"))
    }

    @Test
    fun repeatedPunct_runsAcrossSentence_eachHandled() {
        assertEquals(
            "First… second! third?",
            only("repeated_punctuation", "First... second!!! third??"),
        )
    }

    @Test
    fun repeatedPunct_singleCharacters_unchanged() {
        // Sanity check: a normal sentence with single `.!?` characters
        // must pass through untouched.
        val s = "This is a sentence. Another! And one more?"
        assertEquals(s, only("repeated_punctuation", s))
    }

    // ── disabled rules are no-ops ───────────────────────────────────

    @Test
    fun disabled_currency_leaves_dollar_amount_intact() {
        // Sanity-check: turning a rule off must not implicitly let
        // another rule (e.g. `number`) eat the digits. With only
        // `number` enabled, "$100" should drop to "$" + verbalized
        // "100" because $ isn't in a number-aware position. The
        // currency rule was off, so the $ doesn't get expanded.
        val out = only("number", "\$100")
        // "100" alone would be one hundred; the $ should still be present
        // (we never turned on currency).
        assertTrue("$ should survive when currency rule is off: $out", "$" in out)
        assertTrue(
            "digits should be verbalized when number rule is on: $out",
            "one hundred" in out,
        )
    }

    // ── linebreaks ───────────────────────────────────────────────────
    // Ported from the CLI's `linebreaks` describe block.

    @Test
    fun linebreaks_titleIntoParagraphGetsPeriod() {
        assertEquals(
            "Title.\nFirst line of para.",
            only("linebreaks", "Title\nFirst line of para."),
        )
    }

    // These three isolate linebreaks (+markdown, needed to strip the bullet /
    // heading markers linebreaks relies on). They deliberately avoid the full
    // profile because Android runs `terminal_punctuation` IN-pipeline
    // (the CLI does not — it appends the terminal period only at the
    // whole-utterance entries), which would otherwise add a trailing "." to
    // the last, unpunctuated line and diverge from the CLI fixtures.
    private fun lineMd(text: String): String =
        preprocessor.apply(text, setOf("linebreaks", "markdown"))

    @Test
    fun linebreaks_unpunctuatedBulletsBecomeSentences() {
        assertEquals("item one.\nitem two.\nNext", lineMd("- item one\n- item two\nNext"))
    }

    @Test
    fun linebreaks_headingMarkerLineGetsPeriod() {
        assertEquals("Heading.\nsome text", lineMd("# Heading\nsome text"))
    }

    @Test
    fun linebreaks_paragraphBreakCollapses() {
        // Documented divergence from the CLI: the CLI collapses any newline run
        // to a single "\n" at the end of preprocess() (CLI expects
        // "first block.\nsecond block"), but Android's Preprocessor preserves
        // paragraph structure (2+ newlines → "\n\n"; see the Preprocessor.kt
        // module comment), so a paragraph break survives as "\n\n".
        assertEquals("first block.\n\nsecond block", lineMd("first block\n\n\nsecond block"))
    }

    @Test
    fun linebreaks_softWrapJoinsWithSpace() {
        assertEquals(
            "this is hard wrapped prose that continues here.",
            only("linebreaks", "this is hard\nwrapped prose that\ncontinues here."),
        )
    }

    @Test
    fun linebreaks_keepsNewlinesAfterPunctuatedEnds() {
        val text = "Ingredients:\nflour,\nsugar,\nand eggs.\nMix well."
        assertEquals(text, full(text))
    }

    @Test
    fun linebreaks_closingQuoteAfterTerminalIsPunctuated() {
        assertEquals("\"Go.\"\nHe went", only("linebreaks", "\"Go.\"\nHe went"))
    }

    @Test
    fun linebreaks_keepsFencedCodeThroughFullPipeline() {
        // Regression: linebreaks used to glue the opening ``` fence to the first
        // code line, so the markdown fence rule captured an empty body and
        // dropped the code. Exercise the FULL pipeline, with `code` (#143)
        // switched off: it would remove the block before linebreaks sees it.
        val out = preprocessor.apply(
            "Here is code:\n```\nx = 1\n```\nDone.",
            EngineProfiles.defaultsFor("vits-marmalade-v1") - "code",
        )
        assertFalse("no fence markers: $out", "```" in out)
        assertTrue("Here is code survives: $out", "Here is code" in out)
        assertTrue("Done survives: $out", "Done" in out)
        // The code line survives (x = 1 → "x equals one" via math/number rules).
        assertTrue("code line survives: $out", "x equals one" in out)
    }

    @Test
    fun linebreaks_doesNotInjectPeriodInsideCodeFence() {
        val out = preprocessor.apply(
            "```python\nprint('hi')\nprint('bye')\n```",
            setOf("linebreaks", "markdown"),
        )
        assertFalse("no fence markers: $out", "```" in out)
        assertTrue("first code line survives: $out", "print('hi')" in out)
        assertTrue("second code line survives: $out", "print('bye')" in out)
        assertFalse("no spurious period injected: $out", "print('hi')." in out)
    }

    // ── parens ───────────────────────────────────────────────────────
    // Ported from the CLI's `parens` describe block.

    @Test
    fun parens_setsOffMidSentenceAside() {
        assertEquals(
            "He left; quietly; and then returned.",
            only("parens", "He left (quietly) and then returned."),
        )
    }

    @Test
    fun parens_asideBeforeTerminalPunctuation() {
        assertEquals("He returned; late.", only("parens", "He returned (late)."))
    }

    @Test
    fun parens_keepsPrecedingComma() {
        assertEquals("Yes, mostly; done.", only("parens", "Yes, (mostly) done."))
    }

    @Test
    fun parens_wholeSentenceInParens() {
        assertEquals("Done. Also this.", only("parens", "Done. (Also this.)"))
    }

    @Test
    fun parens_gluesTinyGroups() {
        assertEquals("Check the items and fx.", only("parens", "Check the item(s) and f(x)."))
    }

    @Test
    fun parens_keepsSpaceBeforeSpacedTinyGroup() {
        // Regression: a tiny group used to swallow the space that preceded it,
        // so a list marker like "(a)" fused onto the previous word ("Seea").
        assertEquals("See a first and b second.", only("parens", "See (a) first and (b) second."))
    }

    @Test
    fun parens_lineStartAside() {
        assertEquals("note; read me", only("parens", "(note) read me"))
    }

    @Test
    fun parens_leavesUnbalancedParensAlone() {
        assertEquals("a (b c", only("parens", "a (b c"))
    }

    @Test
    fun parens_doesNotMangleMarkdownLinkTarget() {
        assertEquals("See the docs now.", full("See [the docs](https://example.com) now."))
    }

    // ── respell ──────────────────────────────────────────────────────
    // Ported from the CLI's `respell` describe block (the pronounce
    // user-dict layering test is skipped — Android has no pronounce rule).

    @Test
    fun respell_splitsBiPrefixWords() {
        assertEquals(
            "bi-weekly bi-monthly bi-yearly",
            only("respell", "biweekly bimonthly biyearly"),
        )
    }

    @Test
    fun respell_preservesLeadingCapital() {
        assertEquals("Bi-weekly", only("respell", "Biweekly"))
    }

    @Test
    fun respell_matchesWholeWordsOnly() {
        assertEquals("biweeklyish", only("respell", "biweeklyish"))
    }

    // ── heteronym ────────────────────────────────────────────────────
    // Ported from the CLI's `heteronym` describe block. Each pair is one
    // context the probe showed espeak reading wrongly, plus a natural
    // sentence where the word must be left alone (Max approved by ear, H1–H6).

    private fun het(text: String): String = only("heteronym", text)

    @Test
    fun heteronym_read_pastTenseCueFires() {
        assertEquals("He red the report yesterday.", het("He read the report yesterday."))
    }

    @Test
    fun heteronym_read_presentTenseLeftAlone() {
        assertEquals("I read the book every night.", het("I read the book every night."))
    }

    @Test
    fun heteronym_wind_imperativeFires() {
        assertEquals("Wined the clock before bed.", het("Wind the clock before bed."))
    }

    @Test
    fun heteronym_wind_nounLeftAlone() {
        assertEquals("The wind blew hard all night.", het("The wind blew hard all night."))
    }

    @Test
    fun heteronym_wound_verbFires() {
        assertEquals(
            "She wowned the bandage around his arm.",
            het("She wound the bandage around his arm."),
        )
    }

    @Test
    fun heteronym_wound_nounLeftAlone() {
        assertEquals("The wound had not healed.", het("The wound had not healed."))
    }

    @Test
    fun heteronym_wound_injureSenseLeftAlone() {
        assertEquals("You wound me deeply.", het("You wound me deeply."))
    }

    @Test
    fun heteronym_record_imperativeFires() {
        assertEquals("Please re-cord the meeting.", het("Please record the meeting."))
    }

    @Test
    fun heteronym_record_nounLeftAlone() {
        assertEquals("The record was broken.", het("The record was broken."))
    }

    @Test
    fun heteronym_record_afterModalLeftAlone() {
        assertEquals("We will record a new album.", het("We will record a new album."))
    }

    @Test
    fun heteronym_close_imperativeFires() {
        assertEquals("Cloze the door.", het("Close the door."))
    }

    @Test
    fun heteronym_close_adjectiveLeftAlone() {
        assertEquals("That was a close call.", het("That was a close call."))
        assertEquals("We are close to the end.", het("We are close to the end."))
    }

    @Test
    fun heteronym_tear_imperativeFires() {
        assertEquals("Tair the page out.", het("Tear the page out."))
    }

    @Test
    fun heteronym_tear_nounLeftAlone() {
        assertEquals("There is a tear in the fabric.", het("There is a tear in the fabric."))
    }

    @Test
    fun heteronym_minute_adjectiveFires() {
        assertEquals(
            "A my-newt amount of dust remained.",
            het("A minute amount of dust remained."),
        )
        assertEquals("The differences are my-newt.", het("The differences are minute."))
    }

    @Test
    fun heteronym_minute_nounLeftAlone() {
        assertEquals("Wait a minute please.", het("Wait a minute please."))
    }

    @Test
    fun heteronym_resume_nounFires() {
        assertEquals("Send me your rez-oo-may.", het("Send me your resume."))
    }

    @Test
    fun heteronym_resume_verbLeftAlone() {
        assertEquals("We will resume the meeting.", het("We will resume the meeting."))
    }

    @Test
    fun heteronym_lead_metalFires() {
        assertEquals("The led pipe was corroded.", het("The lead pipe was corroded."))
    }

    @Test
    fun heteronym_lead_verbLeftAlone() {
        assertEquals("He took the lead in the race.", het("He took the lead in the race."))
    }

    @Test
    fun heteronym_dove_verbFires() {
        assertEquals("He dohv into the pool.", het("He dove into the pool."))
    }

    @Test
    fun heteronym_dove_birdLeftAlone() {
        assertEquals("The dove landed on the roof.", het("The dove landed on the roof."))
        // The bird as a direct object of an imperative must also stay put.
        assertEquals("Put the dove into the cage.", het("Put the dove into the cage."))
    }

    @Test
    fun heteronym_sow_nounFires() {
        assertEquals("The sau had six piglets.", het("The sow had six piglets."))
    }

    @Test
    fun heteronym_sow_verbLeftAlone() {
        assertEquals("Farmers sow seeds in spring.", het("Farmers sow seeds in spring."))
    }

    @Test
    fun heteronym_excuse_verbFires() {
        assertEquals("Excuze me for a moment.", het("Excuse me for a moment."))
        assertEquals("Please excuze the delay.", het("Please excuse the delay."))
    }

    @Test
    fun heteronym_excuse_nounLeftAlone() {
        assertEquals("That is a poor excuse.", het("That is a poor excuse."))
    }

    @Test
    fun heteronym_preservesCapitalAndFiresAtMidTextSentenceStart() {
        assertEquals(
            "Let's cloze the shop. Re-cord the notes too.",
            het("Let's close the shop. Record the notes too."),
        )
    }

    @Test
    fun heteronym_comesRightBeforeRespellInPriority() {
        // "come close to me" is the adjective — no flip.
        assertEquals("Come close to me.", het("Come close to me."))
    }
}
