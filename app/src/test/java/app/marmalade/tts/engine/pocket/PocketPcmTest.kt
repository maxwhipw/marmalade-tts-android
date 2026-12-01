package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PocketPcmTest {

    @Test
    fun `converts by truncation`() {
        val pcm = PocketPcm.toPcm16(floatArrayOf(0f, 0.5f, -0.5f, 0.89f, -0.89f))
        assertArrayEquals(shortArrayOf(0, 16383, -16383, 29162, -29162), pcm)
    }

    @Test
    fun `never wraps, even if fed unlimited samples`() {
        val pcm = PocketPcm.toPcm16(floatArrayOf(1.3f, -3f, Float.POSITIVE_INFINITY, Float.NaN))
        assertArrayEquals(shortArrayOf(32767, -32767, 32767, 0), pcm)
    }

    @Test
    fun `the gain scales in place`() {
        val x = floatArrayOf(0.25f, -0.1f)
        PocketPcm.scale(x, PocketPcm.dbToLinear(6.0206f))
        assertArrayEquals(floatArrayOf(0.5f, -0.2f), x, 1e-5f)
        assertEquals(0f, PocketPcm.gainDbFor("pocket-tts-de", "no-such-voice"), 0f)
        assertEquals(0f, PocketPcm.gainDbFor("no-such-engine", "alba"), 0f)
    }
}
