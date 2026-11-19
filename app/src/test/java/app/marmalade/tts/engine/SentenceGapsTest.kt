package app.marmalade.tts.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceGapsTest {

    @Test
    fun `a real sentence end takes the pause`() {
        assertTrue(SentenceGaps.isSentenceBreak("It was late.", "The end"))
        assertTrue(SentenceGaps.isSentenceBreak("\"Stop!\"", "He ran"))
        assertTrue(SentenceGaps.isSentenceBreak("Really?)", "Yes."))
        assertTrue(SentenceGaps.isSentenceBreak("And then…", "Nothing."))
        assertTrue(SentenceGaps.isSentenceBreak("終わり。", "次"))
        assertTrue(SentenceGaps.isSentenceBreak("यह है।", "वह"))
        assertTrue(SentenceGaps.isSentenceBreak("Yes.", "“No,” she said."))
    }

    @Test
    fun `clause marks, word cuts and the text's end take none`() {
        assertFalse(SentenceGaps.isSentenceBreak("First, the eggs;", "Then"))
        assertFalse(SentenceGaps.isSentenceBreak("He said:", "Go"))
        assertFalse(SentenceGaps.isSentenceBreak("apples,", "Pears"))
        assertFalse(SentenceGaps.isSentenceBreak("a sentence cut at a word", "Boundary"))
        assertFalse(SentenceGaps.isSentenceBreak("It was late.", "  "))
        assertFalse(SentenceGaps.isSentenceBreak("   ", "A"))
    }

    @Test
    fun `abbreviations, initials and a lower-case or digit start take none`() {
        assertFalse(SentenceGaps.isSentenceBreak("See Fig.", "3 for details."))
        assertFalse(SentenceGaps.isSentenceBreak("as in Fig.", "Three"))
        assertFalse(SentenceGaps.isSentenceBreak("It was No.", "5 on the list."))
        assertFalse(SentenceGaps.isSentenceBreak("on p.", "12."))
        assertFalse(SentenceGaps.isSentenceBreak("It weighs approx.", "5 kg."))
        assertFalse(SentenceGaps.isSentenceBreak("I met Dr.", "Smith."))
        assertFalse(SentenceGaps.isSentenceBreak("(e.g.", "Rome)"))
        assertFalse(SentenceGaps.isSentenceBreak("by J.", "Smith"))
        assertFalse(SentenceGaps.isSentenceBreak("The U.S.", "Army came."))
        assertFalse(SentenceGaps.isSentenceBreak("(i.e.", "Rome)"))
        assertFalse(SentenceGaps.isSentenceBreak("Well…", "maybe not."))
        assertFalse(SentenceGaps.isSentenceBreak("“Wait!”", "she said."))
    }

    @Test
    fun `a German day before its month is no sentence end (#138)`() {
        assertFalse(SentenceGaps.isSentenceBreak("Wir treffen uns am 14.", "März in Berlin."))
        assertFalse(SentenceGaps.isSentenceBreak("Am 3.", "Okt. beginnt es."))
        assertFalse(SentenceGaps.isSentenceBreak("bis zum 30.", "September"))
        assertFalse(SentenceGaps.isSentenceBreak("Am 28.02.", "um 10 Uhr"))
        // A number ending a sentence still ends it, and so does a yearless date.
        assertTrue(SentenceGaps.isSentenceBreak("Es waren 14.", "Morgen mehr."))
        assertTrue(SentenceGaps.isSentenceBreak("Bis zum 28.02.", "Danach nicht."))
        // The chunkers' look-ahead window is long enough for "September".
        assertFalse(SentenceGaps.isSentenceBreak("Bis zum 30.", "September. Dann".take(SentenceGaps.AFTER_WINDOW)))
    }

    @Test
    fun `a one-letter word ends a sentence unless it is an initial or before a digit`() {
        // #124 review: "I" and lower-case one-letter words aren't initials.
        assertTrue(SentenceGaps.isSentenceBreak("Neither did I.", "Then we left."))
        assertTrue(SentenceGaps.isSentenceBreak("Così è.", "Poi andò via."))
        assertTrue(SentenceGaps.isSentenceBreak("Let n > k.", "Then it holds."))
        assertFalse(SentenceGaps.isSentenceBreak("by J.", "Smith"))
        assertFalse(SentenceGaps.isSentenceBreak("on p.", "12."))
    }

    @Test
    fun `at Natural byParagraph is the one plan, every pause 0`() {
        val text = "One. Two.\n\nThree."
        val plan = SentenceGaps.byParagraph(text, 0) { t, first -> listOf("$first:$t") }
        assertEquals(listOf("true:$text" to 0), plan)
    }

    @Test
    fun `byParagraph chunks each paragraph and pauses at real breaks and blank lines`() {
        val text = "One. See Fig.\n3 here. Two!\n\n  \n\nThree."
        val plan = SentenceGaps.byParagraph(text, 500) { t, _ -> t.split(Regex("(?<=[.!])\\s+")) }
        assertEquals(
            listOf("One." to 500, "See Fig." to 0, "3 here." to 500, "Two!" to 750, "Three." to 0),
            plan,
        )
    }

    @Test
    fun `silence is added zeros at the rate and no resume point`() {
        val s = SentenceGaps.silence(250, 24_000)
        assertEquals(6_000, s.pcm.size)
        assertTrue(s.pcm.all { it == 0.toShort() })
        assertFalse(s.resumePoint)
        assertEquals(6_000, s.addedSilence)
        assertEquals(0.0, s.renderedMs, 0.0)
    }
}
