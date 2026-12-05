package app.marmalade.tts.audio

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The preview chain (#330) is the one `scripts/voice-samples/render.py level` solves each clip's gain through
 * (`pocketpcm.render` at 48 kHz): the expected numbers come from that port, so a change on either side fails here.
 */
class VoiceSampleLevelTest {

    /** Integer-made input both sides build alike, peaks at ±16000, so +12 dB drives the limiter hard. */
    private val input = ShortArray(4800) { ((((it * 7919) % 2001) - 1000) * 16).toShort() }

    @Test
    fun `no gain plays the clip as decoded`() {
        assertSame(input, VoiceSampleLevel.apply(input, 48_000, 0f))
    }

    @Test
    fun `a boost through the limiter matches the Python port`() {
        val out = VoiceSampleLevel.apply(input, 48_000, 12f)
        assertEquals(4800, out.size)
        assertEquals(37841L, out.sumOf { it.toLong() })
        assertEquals(54689909L, out.sumOf { abs(it.toInt()).toLong() })
        assertEquals(22976, out.maxOf { abs(it.toInt()) })
        assertArrayEquals(shortArrayOf(-22976, 21028, 19075), out.copyOfRange(0, 3))
        assertArrayEquals(shortArrayOf(-20465, -22402, 21262), out.copyOfRange(2400, 2403))
    }

    @Test
    fun `a cut matches the Python port`() {
        val out = VoiceSampleLevel.apply(input, 48_000, -3.5f)
        assertEquals(17675L, out.sumOf { it.toLong() })
        assertEquals(25664973L, out.sumOf { abs(it.toInt()).toLong() })
        assertArrayEquals(shortArrayOf(-10693, 9794, 8886), out.copyOfRange(0, 3))
    }
}
