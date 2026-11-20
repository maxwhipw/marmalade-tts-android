package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/** #237: the per-voice EQ, against ffmpeg's own highshelf output (shared with test_pocketpcm.py). */
class PocketVoiceEqTest {

    private val shelf = PocketShelf(freqHz = 3000.0, gainDb = 3.5, slope = 1.0)

    /** The vector's input and ffmpeg's output (`scripts/voice-roster/test_pocketpcm.py --write-eq`). */
    private fun vector(): Pair<FloatArray, DoubleArray> {
        val rows = File("src/test/resources/pocket/eq-highshelf-vector.txt").readLines()
            .filter { !it.startsWith("#") }.map { it.split(" ") }
        return FloatArray(rows.size) { rows[it][0].toFloat() } to DoubleArray(rows.size) { rows[it][1].toDouble() }
    }

    @Test
    fun `matches ffmpeg's highshelf, fed in slices`() {
        val (input, want) = vector()
        val eq = PocketBiquad.highShelf(24_000, shelf)
        var pos = 0
        var k = 0
        val slices = intArrayOf(1, 37, 500, 263, 120)   // test_pocketpcm.py's EQ_SLICES
        while (pos < input.size) {
            val n = minOf(slices[k++ % slices.size], input.size - pos)
            val piece = input.copyOfRange(pos, pos + n)
            eq.process(piece)
            piece.copyInto(input, pos)
            pos += n
        }
        for (i in input.indices) {
            // The app keeps Floats: within a Float's rounding of ffmpeg's double.
            assertTrue("sample $i: ${input[i]} vs ${want[i]}", abs(input[i] - want[i]) <= 1.2e-7 * max(1.0, abs(want[i])))
        }
    }

    @Test
    fun `only thorsten on German Pocket has a shelf`() {
        assertEquals(shelf, PocketVoiceEq.shelfFor("pocket-tts-de", "thorsten"))
        assertEquals(1, PocketVoiceEq.highShelves.values.sumOf { it.size })
        assertNull(PocketVoiceEq.shelfFor("pocket-tts-en-v2026_04", "thorsten"))
        assertNull(PocketVoiceEq.shelfFor("pocket-tts-de", "kerstin"))
    }
}
