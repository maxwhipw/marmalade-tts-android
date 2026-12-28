package app.marmalade.tts.phonemizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #464: what reaches espeak-ng can't fill its 800-byte clause buffers. */
class EspeakInputTest {

    private fun bytes(s: String) = s.toByteArray().size

    @Test
    fun controlCharactersGo_whiteSpaceStays() {
        assertEquals("B.,;: a", EspeakInput.withoutControls("\u0001B.,;: \u0000\u0002\u001Fa"))
        val plain = "Two\tlines,\r\nand \u2019quotes\u2019."
        assertTrue(plain === EspeakInput.withoutControls(plain))
    }

    /** Text whose clauses end the usual way is one piece, so espeak gets just what it always got. */
    @Test
    fun ordinaryTextIsOnePiece() {
        val texts = listOf(
            "The old house stood at the end of the lane, and nobody had lived there for years. ",
            "Im Jahr 1920, am 3. Mai, zog die Familie nach Berlin um; das Haus war klein. ",
            "\u0918\u0930 \u092C\u0939\u0941\u0924 \u092A\u0941\u0930\u093E\u0928\u093E \u0925\u093E, \u0914\u0930 \u0935\u0939\u093E\u0901 \u0915\u094B\u0908 \u0928\u0939\u0940\u0902 \u0930\u0939\u0924\u093E \u0925\u093E. ",
            "\u0918\u0930 \u092A\u0941\u0930\u093E\u0928\u093E \u0925\u093E\u0964 ",
            "WARNING. DO NOT OPEN THE BACK COVER. RISK OF SHOCK. ",
            "In 1920 they moved to 14 Elm Road. By 1931 it had 7 rooms, and in 1945 it had 12. ",
        )
        for (text in texts) {
            val long = text.repeat(60)
            assertEquals(text, listOf(long), EspeakInput.pieces(long))
        }
    }

    /** Plain words without a mark for thousands of characters: espeak breaks them itself, as it always did. */
    @Test
    fun aLongClauseOfPlainWordsIsLeftToEspeak() {
        val text = "word ".repeat(400)
        assertEquals(listOf(text), EspeakInput.pieces(text))
    }

    /** Where espeak's own count can't be known, the cut is after the first space past 725 bytes, as espeak's is. */
    @Test
    fun anUnclearLongClauseIsCutWhereEspeakCutsIt() {
        val text = "so\u00AD " + "word ".repeat(400)
        val pieces = EspeakInput.pieces(text)
        assertEquals(text, pieces.joinToString(""))
        assertEquals(729, pieces.first().length) // the soft hyphen has two bytes
    }

    @Test
    fun anEndlessAbbreviationIsCut() {
        assertEquals(1, EspeakInput.pieces("the u.s.a.'s o.k.").size)
        // Hindi with a dot below, and characters only espeak calls letters, among them.
        for (run in listOf("a.", "a . ", "--a.", "\u0915.", "\u0915\u093C.", "\u2170.", "\u24D0.", "\u2801.")) {
            val pieces = EspeakInput.pieces(run.repeat(100))
            assertEquals(run.repeat(100), pieces.joinToString(""))
            assertTrue(run, pieces.all { piece -> bytes(piece.filter { it !in " .-" }) <= 72 })
        }
    }

    /** Armenian marks inside a word hide the mark after them from espeak, so its clause goes on. */
    @Test
    fun aMarkAfterAnArmenianOneEndsNoClause() {
        val text = ("a1".repeat(60) + "\u055Ba, ").repeat(20)
        assertTrue(EspeakInput.pieces(text).all { bytes(it) < 500 })
    }

    /** Two capitals take two bytes and their small letters, which espeak writes, three. */
    @Test
    fun capitalsThatGrowWhenLoweredCountInFull() {
        assertTrue(EspeakInput.pieces("aa -- " + "\u023A".repeat(264) + " ").size > 1)
    }

    @Test
    fun noPieceHoldsAClauseNearTheBuffer() {
        val runs = listOf("a", "a1", "\u4E2D", "\uAC01", "\u2026", "A", "-", "...", "a\u0431", "\uD83D\uDE00", "a.b", "5, ")
        for (run in runs) {
            val text = run.repeat(4_000 / run.length)
            val pieces = EspeakInput.pieces(text)
            assertEquals(run, text, pieces.joinToString(""))
            assertTrue("$run: ${pieces.maxOf(::bytes)}", pieces.all { bytes(it) <= 790 })
        }
    }
}
