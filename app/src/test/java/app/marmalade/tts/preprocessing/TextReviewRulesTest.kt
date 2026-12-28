package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.SkipPieces
import app.marmalade.tts.engine.TextPiece
import app.marmalade.tts.engine.pocket.PocketLineBreaks
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The text-rule fixes of the whole-codebase review (#406): each on sentences
 * that were read wrong and on ones that must stay as they are.
 */
class TextReviewRulesTest {

    private val preprocessor = Preprocessor()

    private fun only(rule: String, text: String): String = preprocessor.apply(text, setOf(rule))

    /** English Pocket's rules. */
    private fun english(text: String): String =
        preprocessor.apply(text, EngineProfiles.defaultsFor("pocket-tts-en-v2026_04"))

    /** A Pocket language engine's rules. */
    private fun structural(text: String): String =
        preprocessor.apply(text, EngineProfiles.defaultsFor(PocketLanguages.engineNames.first()))

    private fun check(rule: String, vararg cases: Pair<String, String>) {
        val wrong = cases.map { (text, expected) -> Triple(text, expected, only(rule, text)) }.filter { it.second != it.third }
        assertEquals(wrong.joinToString("\n") { "${it.first}\n  want ${it.second}\n  got  ${it.third}" }, 0, wrong.size)
    }

    // -- #455: a token against a letter that isn't English --------------------

    @Test
    fun `a token ends where writing without spaces goes on, not inside a word (#455)`() {
        check(
            "time",
            "昼食は12:00、" to "昼食はtwelve o'clock、",
            "18:30です" to "eighteen thirtyです",
            "は7pmに" to "はseven PMに",
            "é12:00" to "é12:00",
            "12:00é" to "12:00é",
        )
        check(
            "email",
            "Übob@example.com" to "Übob at example dot com",
            "Müller@example.com" to "Müller at example dot com",
            "José@example.com" to "José at example dot com",
            "bob@example.münchen.de" to "bob@example.münchen.de",
            "bob@example.comです" to "bob at example dot comです",
        )
        check("abbreviation", "gelöst." to "gelöst.", "東京U.S.A.は" to "東京U S Aは")
        check("filename", "Größe.pdfを" to "Größe dot P D Fを", "a.pdfé" to "a.pdfé")
        check("year", "in 1201 élèves" to "in 1201 élèves", "the 1850sに" to "the eighteen fiftiesに")
        check("ampersand", "a\u00A0&\u00A0b" to "a and b")
        check("markdown", "これは_強調_です" to "これは_強調_です")
    }

    @Test
    fun `a percentage is read from its number's first digit (#456)`() = check(
        "percentage",
        "12.5% and 100%" to "12.5 percent and 100 percent",
        "1.2.50%" to "1.2.50 percent",
        "77777" to "77777",
    )

    /** From each digit the percentage rule read on to the run's end (#456). This many took minutes on the JVM too. */
    @Test(timeout = 20_000)
    fun `a very long run of digits takes no time in the percentage rule (#456)`() {
        val digits = "7".repeat(400_000)
        assertEquals(digits, PreprocessingRules.ALL.first { it.name == "percentage" }.transform(digits))
    }

    @Test
    fun `replaceEach gives what Kotlin's replace gives (#456)`() {
        val random = kotlin.random.Random(456)
        for (pattern in listOf("[ab]+", "b*", "(?<=a)b", "^", "$", "a|", "😀?")) {
            repeat(2_000) {
                val text = List(random.nextInt(12)) { listOf("a", "b", "c", "\n", "😀").random(random) }.joinToString("")
                assertEquals("$pattern on $text", Regex(pattern).replace(text) { "<${it.value}>" }, Regex(pattern).replaceEach(text) { "<${it.group()}>" })
            }
        }
    }

    // -- #396: St. and Dr., Jr. and Sr., ex. ----------------------------------

    @Test
    fun `St and Dr after a street's name are street and drive (#396)`() = check(
        "abbreviation",
        "St. Mary's Church is on Elm St. near St. James Park." to "saint Mary's Church is on Elm street near saint James Park.",
        "42 Elm St." to "42 Elm street.",
        "221 Baker St. is closed" to "221 Baker street is closed",
        "Turn left on Main St. Then stop." to "Turn left on Main street. Then stop.",
        "Elm St., Springfield" to "Elm street, Springfield",
        "Is it on Elm St.?" to "Is it on Elm street?",
        "at 42 Elm St. Springfield, IL" to "at 42 Elm street. Springfield, IL",
        "42 Elm St. Suite 5" to "42 Elm street. Suite 5",
        "He lives on 5th St. now" to "He lives on 5th street now",
        "on forty-second St. in New York" to "on forty-second street in New York",
        "St. John St. is long" to "saint John street is long",
        "Mulholland Dr. is closed" to "Mulholland drive is closed",
        "We live on Sunset Dr. The view is great." to "We live on Sunset drive. The view is great.",
        "at 350 5th St. New York, NY" to "at 350 5th street. New York, NY",
        "123 N. Main St. Springfield, IL" to "123 N. Main street. Springfield, IL",
        "one hundredth St. is closed" to "one hundredth street is closed",
        "Elm St.\nNext line" to "Elm street.\nNext line",
    )

    @Test
    fun `saints and doctors stay (#396)`() = check(
        "abbreviation",
        "St. Louis" to "saint Louis",
        "10 Best St. Louis Bars" to "10 Best saint Louis Bars",
        "Visit St. Petersburg" to "Visit saint Petersburg",
        "The St. Louis Blues won" to "The saint Louis Blues won",
        "Mount St. Helens erupted" to "Mount saint Helens erupted",
        "In 1990 Fort St. John grew" to "In 1990 Fort saint John grew",
        "at St. Mary's" to "at saint Mary's",
        "At st. mary's" to "At saint mary's",
        "Paris St.-Germain won" to "Paris saint-Germain won",
        "the second St. Patrick" to "the second saint Patrick",
        "with St. Paul" to "with saint Paul",
        "Dr. Smith" to "doctor Smith",
        "Ask Dr. Smith. He knows." to "Ask doctor Smith. He knows.",
        "Please ask Dr. He about it" to "Please ask doctor He about it",
        "The Dr. is in" to "The doctor is in",
        "Hi Dr., how are you" to "Hi doctor, how are you",
        "Mom's Dr. called" to "Mom's doctor called",
        "Then Dr. said no" to "Then doctor said no",
        "Okay Dr., I will" to "Okay doctor, I will",
        "Maybe Dr. is in" to "Maybe doctor is in",
        "Every Dr. knows" to "Every doctor knows",
        "My second Dr. said no" to "My second doctor said no",
        "In 2019 East St. Louis, IL" to "In 2019 East saint Louis, IL",
        "Professor Dr. Weber" to "Professor doctor Weber",
        "smoke test. This" to "smoke test. This",
    )

    @Test
    fun `Jr and Sr keep the full stop of a sentence they end (#396)`() = check(
        "abbreviation",
        "I met Robert Downey Jr. He was kind." to "I met Robert Downey junior. He was kind.",
        "That was Hank Williams Sr. The song is old." to "That was Hank Williams senior. The song is old.",
        "Martin Luther King Jr. Day" to "Martin Luther King junior Day",
        "Martin Luther King Jr. was born" to "Martin Luther King junior was born",
    )

    @Test
    fun `ex is a former partner after my, his or the (#396)`() = check(
        "abbreviation",
        "I met my ex. He left." to "I met my ex. He left.",
        "her ex. called" to "her ex. called",
        "fruit, ex. apples" to "fruit, for example apples",
        "a city, ex. Paris" to "a city, for example Paris",
        "Great bands, ex. The Beatles" to "Great bands, for example The Beatles",
        "ex.: apples" to "for example: apples",
    )

    // -- #429: a decimal with no whole part -----------------------------------

    @Test
    fun `a leading point is read (#429)`() {
        check(
            "number",
            "Take .5 mg" to "Take point five mg",
            "a .300 average" to "a point three zero zero average",
            "about (.25) of it" to "about (point two five) of it",
            "Take .5." to "Take point five.",
            "0.5" to "zero point five",
            "Wait...5 minutes" to "Wait...five minutes",
            "He left.5 came" to "He left.five came",
            ".NET 8" to ".NET eight",
        )
        assertEquals("point two five percent.", english(".25%"))
        assertEquals("It costs fifty cents.", english("It costs \$.50."))
        assertEquals("point five million dollars.", english("\$.5 million"))
        assertEquals("fifty percent.", english("50%"))
    }

    // -- #447 -----------------------------------------------------------------

    @Test
    fun `a minus before a number is read (#447 6-11)`() {
        check(
            "number",
            "It is -5 degrees" to "It is minus five degrees",
            "\u22125" to "minus five",
            "(-3)" to "(minus three)",
            "-0.5" to "minus zero point five",
            "-.5" to "minus point five",
            "COVID-19" to "COVID-nineteen",
            "5-10 people" to "five-ten people",
            "5%-10%" to "five%-ten%",
            "(555)-1234" to "(five hundred fifty-five)-one thousand two hundred thirty-four",
            "1914 -1918" to "1914 -1918",
            "- 5 apples" to "- five apples",
            "--5" to "--five",
        )
        assertEquals("minus five dollars.", english("-\$5"))
        assertEquals("five dollars -ten dollars.", english("\$5 -\$10"))
        assertEquals("five percent -ten percent.", english("5% -10%"))
        assertEquals("minus twelve point four percent.", english("\u221212.4%"))
    }

    @Test
    fun `versions and addresses are one number each (#447 6-12)`() {
        check(
            "number",
            "Android 14.0.1" to "Android fourteen point zero point one",
            "192.168.1.1" to "one hundred ninety-two point one hundred sixty-eight point one point one",
            "v1.2.3" to "v one point two point three",
            "iOS14.0.1." to "iOS fourteen point zero point one.",
            "version 3.10" to "version three point one zero",
            "1.02.3" to "one point zero two point three",
        )
        // A dotted date isn't a version.
        assertEquals(false, "point twelve point" in only("number", "24.12.2025"))
        check("currency", "US\$100" to "US 100 dollars", "a \$100 bill" to "a 100 dollars bill")
    }

    @Test
    fun `ordinals with thousands commas (#447 6-8)`() = check(
        "ordinal",
        "our 1,000th customer" to "our one thousandth customer",
        "the 10,500th run" to "the ten thousand five hundredth run",
        "1st,2nd,3rd" to "first,second,third",
        "the 1,2,3rd floors" to "the 1,2,third floors",
        "v12th" to "v12th",
        "the 21st" to "the twenty-first",
    )

    @Test
    fun `an address keeps the sentence's marks (#447 6-10)`() {
        check(
            "url",
            "See https://example.com. Then call us." to "See example dot com. Then call us.",
            "(see https://example.com/a), then" to "(see example dot com), then",
            "https://example.com/a.b?c=d, or" to "example dot com, or",
            "https://www.example.com/foo/ now" to "example dot com now",
            "\"https://example.com\" is" to "\"example dot com\" is",
        )
        check(
            "html",
            "Contact Joe <joe@example.org> or <https://example.com>." to "Contact Joe joe@example.org or https://example.com.",
            "Joe<mailto:joe@example.org>now" to "Joe joe@example.org now",
            "<b>bold</b> <a href=\"https://a.com\">x</a> <o:p>y</o:p>" to "bold x y",
        )
    }

    @Test
    fun `a joiner inside a word goes without a space (#447 6-3)`() = check(
        "emoji",
        "\u0915\u094D\u200D\u092F\u093E" to "\u0915\u094D\u092F\u093E",
        "\u0909\u0928\u094D\u200D\u0939\u094B\u0902\u0928\u0947" to "\u0909\u0928\u094D\u0939\u094B\u0902\u0928\u0947",
        "a\uFE0Fb" to "ab",
        "hi \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 there" to "hi there",
        "1\uFE0F\u20E32\uFE0F\u20E3" to "1 2",
    )

    // -- #430: wrapped lines --------------------------------------------------

    @Test
    fun `a wrapped line before an accented letter is joined (#430)`() = check(
        "linebreaks",
        "il est allé\nà Paris" to "il est allé à Paris",
        "sie wollte\nüber die Brücke" to "sie wollte über die Brücke",
        "Titre\nÀ Paris" to "Titre.\nÀ Paris",
        "Title\nFirst line" to "Title.\nFirst line",
    )

    @Test
    fun `a line ending in a mark of any script gets no second one (#430)`() {
        check(
            "linebreaks",
            "一行目です。\n二行目です。" to "一行目です。\n二行目です。",
            "「はい。」\n次" to "「はい。」\n次",
            "本当？\n次" to "本当？\n次",
            "यह है।\nअब" to "यह है।\nअब",
            "« Bonjour ! »\nIl part" to "« Bonjour ! »\nIl part",
            "„Hallo!“\nEr geht" to "„Hallo!“\nEr geht",
            "見出し\n本文です。" to "見出し.\n本文です。",
        )
        assertEquals("यह है।", structural("यह है।"))
    }

    /**
     * The pieces a cancelled read goes on from (#420) after the changed
     * sentence ends: no piece of only a full stop, and each piece's place is
     * found again when the text is prepared a second time.
     */
    @Test
    fun `pieces hold whole sentences and their places are found again (#430, #420)`() {
        fun pieces(text: String) = PocketEngine.pocketOuterChunks(PocketLineBreaks.apply(text), 500, shortOpeningsApart = false)
        val japanese = "一行目です。\n二行目です。\n三行目です。"
        assertEquals(listOf("一行目です。", "二行目です。", "三行目です。"), pieces(structural(japanese)))
        val french = "Hier, il est allé\nà Paris avec elle. Puis il est rentré\nému."
        assertEquals(listOf("Hier, il est allé à Paris avec elle.", "Puis il est rentré ému."), pieces(structural(french)))
        val street = "Turn left on Main St. Then stop at Elm St. near St. James Park."
        assertEquals(listOf("Turn left on Main street.", "Then stop at Elm street near saint James Park."), pieces(english(street)))
        for ((text, prepare) in listOf(japanese to ::structural, french to ::structural, street to ::english)) {
            val first = pieces(prepare(text))
            val again = pieces(prepare(text))
            for (i in first.indices) assertEquals(text, i, SkipPieces.count(SkipPieces(TextPiece.of(first, i)), again))
        }
    }

    // -- #412: the part with no open question ----------------------------------

    @Test
    fun `a currency sign after the amount is read (#412)`() = check(
        "currency",
        "It costs 50 €." to "It costs 50 euros.",
        "1€ each" to "1 euro each",
        "9.99 €" to "9 euros and 99 cents",
        "20£" to "20 pounds",
        "€50" to "50 euros",
        "12,50 €" to "12,50 €",
        "costs 5 €10" to "costs 5 10 euros",
    )
}
