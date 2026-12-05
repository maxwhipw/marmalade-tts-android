package app.marmalade.tts.audio

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The preview chain (#330) is the one `scripts/voice-samples/render.py level` solves each clip's gain through
 * (`pocketpcm.render` at 48 kHz): the expected numbers come from that port, so a change on either side fails here.
 * Where the limiter works, the two agree to 1e-6 in Float (`PocketLimiterTest`), which PCM16's truncation can turn
 * into 1 LSB (−90 dBFS) on a few samples: hence the ±1 per sample.
 */
class VoiceSampleLevelTest {

    /** Integer-made input both sides build alike, peaks at ±16000, so +12 dB drives the limiter hard. */
    private val input = ShortArray(4800) { ((((it * 7919) % 2001) - 1000) * 16).toShort() }

    @Test
    fun `no gain under the ceiling plays the clip as decoded, within 1 LSB`() {
        val out = VoiceSampleLevel.apply(input, 48_000, 0f)
        assertEquals(input.size, out.size)
        for (i in input.indices) assertTrue("sample $i", abs(out[i] - input[i]) <= 1)
    }

    /** Review (#330): `render.py level` measures a 0.0 dB clip through the limiter too, so the app must as well. */
    @Test
    fun `no gain still goes through the limiter`() {
        val loud = ShortArray(4800) { if (it % 2 == 0) 32000 else -32000 }
        val out = VoiceSampleLevel.apply(loud, 48_000, 0f)
        assertTrue(out.maxOf { abs(it.toInt()) } < 28_000)
    }

    @Test
    fun `a boost through the limiter matches the Python port`() {
        val out = VoiceSampleLevel.apply(input, 48_000, 12f)
        assertEquals(4800, out.size)
        assertEquals(37841.0, out.sumOf { it.toLong() }.toDouble(), 48.0)
        assertEquals(54689909.0, out.sumOf { abs(it.toInt()).toLong() }.toDouble(), 48.0)
        assertEquals(22976.0, out.maxOf { abs(it.toInt()) }.toDouble(), 1.0)
        near(intArrayOf(-22976, 21028, 19075), out.copyOfRange(0, 3))
        near(intArrayOf(-20465, -22402, 21262), out.copyOfRange(2400, 2403))
    }

    @Test
    fun `a cut matches the Python port`() {
        val out = VoiceSampleLevel.apply(input, 48_000, -3.5f)
        assertEquals(17675L, out.sumOf { it.toLong() })
        assertEquals(25664973L, out.sumOf { abs(it.toInt()).toLong() })
        assertArrayEquals(shortArrayOf(-10693, 9794, 8886), out.copyOfRange(0, 3))
    }

    private fun near(want: IntArray, got: ShortArray) {
        for (i in want.indices) assertEquals("sample $i", want[i].toDouble(), got[i].toDouble(), 1.0)
    }
}
