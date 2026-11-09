package app.marmalade.tts.audio.watermark

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SincResamplerTest {

    /** torchaudio.functional.resample's output for the same input, made by a short script on the desktop (#163). */
    @Test
    fun `matches torchaudio at every engine rate`() {
        val bytes = javaClass.getResourceAsStream("/watermark/resample-fixture.bin")!!.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var cases = 0
        while (buf.hasRemaining()) {
            val from = buf.int
            val to = buf.int
            val x = FloatArray(buf.int)
            val expected = FloatArray(buf.int)
            for (i in x.indices) x[i] = buf.float
            for (i in expected.indices) expected[i] = buf.float
            val r = SincResampler(from, to)
            assertEquals("$from -> $to length", expected.size, r.outputLength(x.size))
            val y = r.process(x)
            val worst = expected.indices.maxOf { abs(y[it] - expected[it]) }
            assertTrue("$from -> $to differs from torchaudio by $worst", worst < 2e-5f)
            cases++
        }
        assertEquals(4, cases)
    }

    @Test
    fun `round trip through 16 kHz keeps speech-band audio`() {
        for (rate in listOf(24_000, 22_050)) {
            val n = rate // one second
            // Tones well inside 16 kHz's band (below its 8 kHz Nyquist, under the 0.99 rolloff).
            val x = FloatArray(n) { i ->
                val t = i.toDouble() / rate
                (0.3 * sin(2 * PI * 220 * t) + 0.2 * sin(2 * PI * 1_700 * t) + 0.1 * sin(2 * PI * 5_000 * t)).toFloat()
            }
            val down = SincResampler(rate, 16_000).process(x)
            assertEquals(16_000, down.size)
            val back = SincResampler(16_000, rate).process(down, n)
            assertEquals(n, back.size)
            // Away from the ends (the filter sees silence past them).
            val worst = (200 until n - 200).maxOf { abs(back[it] - x[it]) }
            assertTrue("$rate Hz round trip error $worst", worst < 2e-3f)
        }
    }

    @Test
    fun `same rate is a copy`() {
        val x = floatArrayOf(0.1f, -0.2f, 0.3f)
        assertEquals(x.toList(), SincResampler(16_000, 16_000).process(x).toList())
    }
}
