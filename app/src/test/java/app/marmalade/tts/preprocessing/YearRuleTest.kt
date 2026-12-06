package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `year` rule (#191): English Pocket reads a digit year the way people say
 * it, but the number rule spelled every year outside 1900-2099 as a quantity
 * ("in 1850" → "in one thousand eight hundred fifty"). The rule writes a year
 * out first; quantities, prices and room numbers keep the number rule. VITS
 * runs it too (#192; Kitten did until #235), and an amount of money is a count.
 */
class YearRuleTest {

    private val preprocessor = Preprocessor(PreprocessingRules.ALL.associateBy { it.name })

    private fun year(text: String) = preprocessor.apply(text, setOf("year"))

    private fun pocket(text: String) =
        preprocessor.apply(text, EngineProfiles.defaultsFor(PocketVoiceCatalog.ENGINE))

    @Test
    fun theIssueSetAsEnglishPocketGetsIt() {
        // Before: "year 1066" → "year one thousand sixty-six."; the 1900-2099
        // years reached Pocket as digits.
        val expected = mapOf(
            "in 1984" to "in nineteen eighty-four.",
            "1900" to "nineteen hundred.",
            "1999" to "nineteen ninety-nine.",
            "2000" to "two thousand.",
            "2005" to "two thousand five.",
            "2010" to "twenty ten.",
            "2026" to "twenty twenty-six.",
            "2099" to "twenty ninety-nine.",
            "the 1850s" to "the eighteen fifties.",
            "the '90s" to "the '90s.",
            "year 1066" to "year ten sixty-six.",
            // A 1000-1899 alone is a count (#347 q12).
            "1600" to "one thousand six hundred.",
            // No year context: unchanged (Pocket reads the digits as a year).
            "1984 people" to "1984 people.",
            "room 1201" to "room one thousand two hundred one.",
            // An amount of money is a count (#192; before: "1999 dollars.").
            "\$1999" to "one thousand nine hundred ninety-nine dollars.",
        )
        for ((input, want) in expected) assertEquals(input, want, pocket(input))
    }

    @Test
    fun vitsGetsTheSameYears() {
        // #192. Before: "in one thousand eight hundred fifty.", "year one
        // thousand sixty-six.", and espeak read "in 1984" as "nineteen hundred
        // eighty-four".
        val expected = mapOf(
            "in 1850" to "in eighteen fifty.",
            "year 1066" to "year ten sixty-six.",
            "1600" to "one thousand six hundred.",
            "the 1850s" to "the eighteen fifties.",
            "in 1984" to "in nineteen eighty-four.",
            "a crowd of 1234 people" to "a crowd of one thousand two hundred thirty-four people.",
            "\$1999" to "one thousand nine hundred ninety-nine dollars.",
        )
        // The full set is also any unknown engine's.
        for (engine in listOf(VitsVoiceCatalog.ENGINE, "nonexistent-engine")) {
            val rules = EngineProfiles.defaultsFor(engine)
            for ((input, want) in expected) assertEquals("$engine: $input", want, preprocessor.apply(input, rules))
        }
    }

    @Test
    fun anAmountOfMoneyIsNoYear() {
        // #192: the currency rule writes "1999 dollars", which the number
        // rule kept as digits and Pocket read as "nineteen ninety-nine
        // dollars" (plain Whisper: "$19.99").
        val money = setOf("currency", "number")
        assertEquals("one thousand nine hundred ninety-nine dollars", preprocessor.apply("\$1999", money))
        assertEquals("two thousand twenty pounds", preprocessor.apply("£2,020", money))
        assertEquals("one thousand nine hundred fifty euros", preprocessor.apply("€1950", money))
        assertEquals("two thousand yen", preprocessor.apply("¥2000", money))
        assertEquals(
            "one thousand nine hundred ninety-nine dollars and fifty cents",
            preprocessor.apply("\$1999.50", money),
        )
        assertEquals(
            "one thousand nine hundred ninety-nine point five million dollars",
            preprocessor.apply("\$1999.5 million", money),
        )
        assertEquals("one thousand nine hundred ninety-nine million dollars", preprocessor.apply("\$1999 million", money))
        // Written out by hand, too.
        assertEquals("it cost one thousand nine hundred ninety-nine Dollars", preprocessor.apply("it cost 1999 Dollars", money))
        // Years stay digits for the engine; "dollar" must be the next word.
        assertEquals("in 1999 the dollar fell", preprocessor.apply("in 1999 the dollar fell", money))
        assertEquals("1999 dollarstore", preprocessor.apply("1999 dollarstore", money))
        // A thousands comma is never a year either.
        assertEquals("one thousand nine hundred ninety-nine people", preprocessor.apply("1,999 people", money))
        assertEquals("two thousand", preprocessor.apply("2,000", money))
        // Pocket: in a year context the amount still reads as a count.
        assertEquals("prices in one thousand nine hundred ninety-nine dollars.", pocket("prices in \$1999"))
    }

    @Test
    fun yearsAfterAYearWord() {
        assertEquals("In eighteen fifty, the town was small.", year("In 1850, the town was small."))
        assertEquals("built in ten sixty-six", year("built in 1066"))
        assertEquals("since nineteen oh five", year("since 1905"))
        assertEquals("the year one thousand", year("the year 1000"))
        assertEquals("years eighteen fifty to eighteen sixty", year("years 1850 to 1860"))
        assertEquals("by twenty thirty", year("by 2030"))
        assertEquals("until twenty ten", year("until 2010"))
    }

    @Test
    fun rangesAfterAYearWordAreYearsAtBothEnds() {
        assertEquals("from nineteen fourteen to nineteen eighteen", year("from 1914 to 1918"))
        assertEquals("between nineteen sixty-one and nineteen sixty-five", year("between 1961 and 1965"))
        assertEquals("in eighteen sixty-one–eighteen sixty-five", year("in 1861–1865"))
        // 1000-1899 after another year word: left for the number rule (#347 q12).
        assertEquals("between 1861 and 1865", year("between 1861 and 1865"))
        // No year word: a page or model range stays for the number rule.
        assertEquals("pages 1201-1250", year("pages 1201-1250"))
    }

    @Test
    fun monthsErasAndDecades() {
        assertEquals("March eighteen fifty", year("March 1850"))
        assertEquals("January fifteenth, eighteen fifty", pocket("01/15/1850").removeSuffix("."))
        assertEquals("on March 3, seventeen ninety-one", year("on March 3, 1791"))
        assertEquals("fifteen March eighteen fifty", pocket("15 March 1850").removeSuffix("."))
        assertEquals("ten sixty-six AD", year("1066 AD"))
        assertEquals("AD ten sixty-six", year("AD 1066"))
        assertEquals("the eighteen hundreds, the nineteen hundreds, the two thousands, the twenty tens",
            year("the 1800s, the 1900s, the 2000s, the 2010s"))
        assertEquals("the nineteen sixties", year("the 1960's"))
        // Not a decade: "1855s" is no word anyone writes for a year.
        assertEquals("1855s", year("1855s"))
    }

    @Test
    fun aYearAloneOnItsLine() {
        assertEquals("Chapter one\nnineteen eighty-four\nThe end", year("Chapter one\n1984\nThe end"))
        assertEquals("twenty twenty-six!", year("2026!"))
        // A 1000-1899 alone is a count (#347 q12).
        assertEquals("Chapter one\n1789\nThe end", year("Chapter one\n1789\nThe end"))
    }

    @Test
    fun aLoneThousandToEighteenNinetyNineIsAYearOnlyAfterACue() {
        // #347 q12 (Max, 2026-12-05): a 1000-1899 is a year after "in",
        // "since", "year" or "years", or as a decade; otherwise a count.
        // "1234" used to read "twelve thirty-four", "a total of 1250." "a
        // total of twelve fifty" (#306 L8).
        val expected = mapOf(
            "1234" to "one thousand two hundred thirty-four.",
            "in 1850" to "in eighteen fifty.",
            "since 1066" to "since ten sixty-six.",
            "the 1890s" to "the eighteen nineties.",
            "the year 1500" to "the year fifteen hundred.",
            "The Year 1500" to "The Year fifteen hundred.",
            "1850 people" to "one thousand eight hundred fifty people.",
            "He was born in 1850." to "He was born in eighteen fifty.",
            "open since 1812." to "open since eighteen twelve.",
            "a total of 1250." to "a total of one thousand two hundred fifty.",
            "a total of 1500." to "a total of one thousand five hundred.",
            "It scored 10 out of 1250; then it rose." to "It scored ten out of one thousand two hundred fifty; then it rose.",
            "the summer of 1776." to "the summer of one thousand seven hundred seventy-six.",
            "finished by 1850." to "finished by one thousand eight hundred fifty.",
            "from 1814 to 1818." to "from one thousand eight hundred fourteen to one thousand eight hundred eighteen.",
            "By 1850, the town had grown." to "By one thousand eight hundred fifty, the town had grown.",
            // 1900-2099 keep every year word.
            "done by 2030." to "done by twenty thirty.",
            "the summer of 1984." to "the summer of nineteen eighty-four.",
        )
        for ((input, want) in expected) assertEquals(input, want, pocket(input))
    }

    @Test
    fun quantitiesStayForTheNumberRule() {
        // A noun after the number makes it a count.
        assertEquals("a crowd of one thousand two hundred thirty-four people.", pocket("a crowd of 1234 people"))
        assertEquals("in one thousand two hundred one cases.", pocket("in 1201 cases"))
        // A round hundred reads the same as a count and as a year.
        assertEquals("in fifteen hundred cases", year("in 1500 cases"))
        // A small word after it doesn't count anything.
        assertEquals("in eighteen fifty the town", year("in 1850 the town"))
        assertEquals("in eighteen fifty was", year("in 1850 was"))
        // A currency sign, a percent, a thousands group, a decimal, a longer
        // run, a clock time, a slash or a number sign isn't a year.
        for (kept in listOf("in \$1850", "by 1850%", "in 1,850", "in 1850.5", "in 18500", "in 12:1850",
            "in 1850:30", "in 3/1850", "in #1850", "in 1850th")) {
            assertEquals(kept, kept, year(kept))
        }
        // Outside 1000-2099.
        assertEquals("in 999 and in 2100", year("in 999 and in 2100"))
        // A word without a year word before it: left alone.
        assertEquals("he scored 1850 points", year("he scored 1850 points"))
    }
}
