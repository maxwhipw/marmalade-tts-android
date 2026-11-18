package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketPcmTest {

    @Test
    fun `below -1 dBFS a sample converts exactly as before`() {
        val pcm = PocketPcm.toPcm16(floatArrayOf(0f, 0.5f, -0.5f, 0.89f, -0.89f))
        assertArrayEquals(shortArrayOf(0, 16383, -16383, 29162, -29162), pcm)
    }

    @Test
    fun `above -1 dBFS a sample is bent, not flat-topped, and never wraps`() {
        // The old hard clip turned 1.05 and 1.3 both into 32767.
        val pcm = PocketPcm.toPcm16(floatArrayOf(0.95f, 1.0f, 1.05f, 1.3f, 3f, Float.POSITIVE_INFINITY, -1.3f))
        for (i in 1 until 6) assertTrue("$i: ${pcm.toList()}", pcm[i] >= pcm[i - 1])
        assertTrue(pcm[2] < pcm[3])
        assertTrue(pcm.all { it in -32767..32767 })
        assertEquals(-pcm[3].toInt(), pcm[6].toInt())
    }

    @Test
    fun `the knee is smooth`() {
        val k = PocketPcm.KNEE
        val e = 1e-4f
        assertEquals(k, PocketPcm.softLimit(k), 0f)
        assertEquals(1f, (PocketPcm.softLimit(k + e) - PocketPcm.softLimit(k)) / e, 0.01f)
        assertTrue(PocketPcm.softLimit(1.05f) < 1f)
        assertTrue(PocketPcm.softLimit(10f) <= 1f)
    }

    @Test
    fun `the gain scales before the knee`() {
        val gain = PocketPcm.dbToLinear(6.0206f)
        assertArrayEquals(PocketPcm.toPcm16(floatArrayOf(0.5f)), PocketPcm.toPcm16(floatArrayOf(0.25f), gain))
        assertEquals(1f, PocketPcm.gainFor("pocket-tts-de", "no-such-voice"), 0f)
        assertEquals(1f, PocketPcm.gainFor("no-such-engine", "alba"), 0f)
    }
}
