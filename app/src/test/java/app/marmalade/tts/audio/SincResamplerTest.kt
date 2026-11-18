package app.marmalade.tts.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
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

    /**
     * A tone at [freq] through [fromRate] → 24 kHz with [SincResampler.kaiserBest]: (its gain in dB,
     * everything else in dB under the input level). The output is fitted with a sine and cosine at
     * [freq] away from the ends; what the fit leaves is aliasing, imaging and ripple.
     */
    private fun toneThroughKaiserBest(fromRate: Int, freq: Double): Pair<Double, Double> {
        val x = FloatArray(fromRate) { (0.5 * sin(2 * PI * freq * it / fromRate)).toFloat() }
        val y = SincResampler.kaiserBest(fromRate, 24_000).process(x)
        val range = 2_000 until y.size - 2_000
        var ss = 0.0; var cc = 0.0; var sc = 0.0; var ys = 0.0; var yc = 0.0
        for (m in range) {
            val s = sin(2 * PI * freq * m / 24_000); val c = cos(2 * PI * freq * m / 24_000)
            ss += s * s; cc += c * c; sc += s * c; ys += y[m] * s; yc += y[m] * c
        }
        val det = ss * cc - sc * sc
        val a = (ys * cc - yc * sc) / det
        val b = (yc * ss - ys * sc) / det
        var residual = 0.0
        for (m in range) {
            val r = y[m] - a * sin(2 * PI * freq * m / 24_000) - b * cos(2 * PI * freq * m / 24_000)
            residual += r * r
        }
        val gainDb = 20 * log10(sqrt(a * a + b * b) / 0.5)
        val restDb = 20 * log10(sqrt(residual / range.count()) / (0.5 / sqrt(2.0)))
        return gainDb to restDb
    }

    @Test
    fun `kaiser best keeps a voice clip flat to 10 kHz at every library rate`() {
        for (rate in listOf(16_000, 22_050, 32_000, 44_100, 48_000)) {
            for (freq in listOf(100.0, 1_000.0, 3_500.0, 6_000.0, 8_000.0, 9_000.0, 10_000.0)) {
                if (freq >= rate / 2.0 * 0.94) continue // past what the clip itself holds
                val (gain, rest) = toneThroughKaiserBest(rate, freq)
                // 22.05 kHz: -0.09 dB at 10 kHz (the filter starts rolling off at 0.948 of the clip's 11 kHz).
                assertTrue("$rate Hz, $freq Hz tone: gain $gain dB", abs(gain) < 0.1)
                assertTrue("$rate Hz, $freq Hz tone: $rest dB of something else", rest < -120)
            }
        }
    }

    @Test
    fun `kaiser best drops what a 24 kHz clip cannot hold instead of folding it back`() {
        for (rate in listOf(32_000, 44_100, 48_000)) {
            for (freq in listOf(12_600.0, 13_500.0, 15_000.0, rate / 2.0 - 500)) {
                val x = FloatArray(rate) { (0.5 * sin(2 * PI * freq * it / rate)).toFloat() }
                val y = SincResampler.kaiserBest(rate, 24_000).process(x)
                val rms = sqrt((2_000 until y.size - 2_000).sumOf { y[it].toDouble() * y[it] } / (y.size - 4_000))
                val db = 20 * log10(rms / (0.5 / sqrt(2.0)))
                assertTrue("$rate Hz, $freq Hz tone folds back at $db dB", db < -130)
            }
        }
    }

    @Test
    fun `kaiser best output length and timing match torchaudio`() {
        // Output m sits at input time m * from / to: a click at input 3000 of 48 kHz lands at 1500.
        val x = FloatArray(6_000).also { it[3_000] = 1f }
        val y = SincResampler.kaiserBest(48_000, 24_000).process(x)
        assertEquals(3_000, y.size)
        assertEquals(1_500, y.indices.maxBy { abs(y[it]) })
        assertEquals(53, SincResampler.kaiserBest(44_100, 24_000).outputLength(96))
    }

    @Test
    fun `bessel i0 matches known values`() {
        // Abramowitz & Stegun table 9.8 / scipy.special.i0.
        assertEquals(1.0, SincResampler.besselI0(0.0), 0.0)
        assertEquals(1.2660658777520082, SincResampler.besselI0(1.0), 1e-15)
        assertEquals(27.239871823604442, SincResampler.besselI0(5.0), 1e-12)
        assertEquals(271903.6406814566, SincResampler.besselI0(14.769656459379492), 1e-7)
    }
}
