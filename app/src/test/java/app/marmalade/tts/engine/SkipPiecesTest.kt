package app.marmalade.tts.engine

import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Test

/** #420: a place in a text holds only while the text before it is cut the same way. */
class SkipPiecesTest {

    private val pieces = listOf("One.", "Two.", "Three.", "Four.")
    private val third = SkipPieces(TextPiece.of(pieces, 2))

    @Test
    fun `the same pieces are left out up to the place`() {
        assertEquals(2, SkipPieces.count(third, pieces))
    }

    @Test
    fun `nothing is left out without a place, or at the first piece`() {
        assertEquals(0, SkipPieces.count(EmptyCoroutineContext, pieces))
        assertEquals(0, SkipPieces.count(SkipPieces(TextPiece.of(pieces, 0)), pieces))
    }

    @Test
    fun `nothing is left out when the text before the place is cut or worded differently, or is all there is`() {
        assertEquals(0, SkipPieces.count(third, listOf("One. Two.", "Three.", "Four.")))
        assertEquals(0, SkipPieces.count(third, listOf("One.", "Too.", "Three.", "Four.")))
        assertEquals(0, SkipPieces.count(third, listOf("One.", "Two.")))
    }
}
