package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PocketPcmTest {

    @Test
    fun `samples above full scale are hard clipped, flat at 32767`() {
        val pcm = PocketPcm.toPcm16(floatArrayOf(0.5f, 0.99f, 1.0f, 1.05f, 1.3f, -1.3f))
        // 1.05 and 1.3 come out identical: the top of the wave is cut off.
        assertArrayEquals(shortArrayOf(16383, 32439, 32767, 32767, 32767, -32767), pcm)
    }
}
