package app.marmalade.tts.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudnessTest {

    /** A [hz] sine at [ampDbfs] peak for [seconds], phase [phase]. */
    private fun sine(hz: Double, ampDbfs: Double, seconds: Double, fs: Int, phase: Double = 0.0): FloatArray {
        val amp = 10.0.pow(ampDbfs / 20)
        return FloatArray((seconds * fs).toInt()) { (amp * sin(2 * PI * hz * it / fs + phase)).toFloat() }
    }

    /** A 997 Hz tone that reads [lufs] on one channel: BS.1770 puts a full-scale 1 kHz sine at -3.01 LUFS. */
    private fun toneAt(lufs: Double, seconds: Double, fs: Int) = sine(997.0, lufs + 3.0103, seconds, fs)

    private fun concat(vararg parts: FloatArray): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    @Test
    fun aFullScale1kHzSineReadsMinus3Point01Lufs() {
        // BS.1770-4: a 0 dBFS 1 kHz sine on one channel reads -3.01 LKFS. The
        // derivation gives the standard's 48 kHz table; other rates stay close.
        for (fs in listOf(48_000, 44_100, 32_000, 24_000)) {
            assertEquals("fs=$fs", -3.01, Loudness.integratedLufs(sine(997.0, 0.0, 5.0, fs), fs)!!, 0.05)
            assertEquals("fs=$fs", -23.01, Loudness.integratedLufs(sine(997.0, -20.0, 5.0, fs), fs)!!, 0.05)
        }
        assertEquals(-3.01, Loudness.integratedLufs(sine(997.0, 0.0, 5.0, 48_000), 48_000)!!, 0.01)
    }

    @Test
    fun theRelativeGateDropsQuietPassages() {
        // EBU Tech 3341 cases 3 and 4, mono: the -36 LUFS stretches sit under
        // the relative gate (-33) and the -72 ones under the absolute gate.
        // Ungated, case 3 would read about -24.2.
        val fs = 24_000
        val case3 = concat(toneAt(-36.0, 10.0, fs), toneAt(-23.0, 60.0, fs), toneAt(-36.0, 10.0, fs))
        assertEquals(-23.0, Loudness.integratedLufs(case3, fs)!!, 0.1)
        val case4 = concat(
            toneAt(-72.0, 10.0, fs), toneAt(-36.0, 10.0, fs), toneAt(-23.0, 60.0, fs),
            toneAt(-36.0, 10.0, fs), toneAt(-72.0, 10.0, fs),
        )
        assertEquals(-23.0, Loudness.integratedLufs(case4, fs)!!, 0.1)
    }

    @Test
    fun silenceAndClipsUnderTheAbsoluteGateHaveNoLoudness() {
        val fs = 24_000
        assertNull(Loudness.integratedLufs(FloatArray(fs * 5), fs))
        assertNull(Loudness.integratedLufs(toneAt(-75.0, 5.0, fs), fs))
        assertEquals(Double.NEGATIVE_INFINITY, Loudness.truePeakDbtp(FloatArray(100)), 0.0)
        assertNotNull(Loudness.integratedLufs(toneAt(-65.0, 5.0, fs), fs))
    }

    @Test
    fun aClipShorterThanOneGatingBlockHasNoLoudness() {
        val fs = 24_000
        assertNull(Loudness.integratedLufs(sine(997.0, 0.0, 0.399, fs), fs))
        assertEquals(-3.01, Loudness.integratedLufs(sine(997.0, 0.0, 0.4, fs), fs)!!, 0.05)
        assertNull(Loudness.integratedLufs(FloatArray(0), fs))
    }

    @Test
    fun truePeakFindsThePeakBetweenSamples() {
        // fs/4 at 45 degrees: every sample is +-0.707 (-3.01 dBFS) but the
        // waveform peaks at 1.0 halfway between them. Faded in and out so the
        // onset's own ringing doesn't count.
        val fs = 48_000
        val fade = fs / 100
        val x = FloatArray(fs) { i ->
            val env = minOf(1.0, i / fade.toDouble(), (fs - 1 - i) / fade.toDouble())
            (env * sin(2 * PI * i / 4 + PI / 4)).toFloat()
        }
        val samplePeak = 20 * log10(x.maxOf { abs(it) }.toDouble())
        assertEquals(-3.01, samplePeak, 0.01)
        assertEquals(0.0, Loudness.truePeakDbtp(x), 0.05)
        // A low tone's true peak is its sample peak.
        assertEquals(-6.0, Loudness.truePeakDbtp(sine(997.0, -6.0, 1.0, fs)), 0.01)
    }

    @Test
    fun aQuietClipIsBroughtToTheTargetByAFlatGain() {
        val fs = 24_000
        val quiet = toneAt(-40.0, 5.0, fs)
        val n = Loudness.normalize(quiet, fs, targetLufs = -19.0, ceilingDbtp = -1.0)
        assertEquals(-40.0, n.input.integratedLufs!!, 0.05) // the 24 kHz K-weighting reads a 1 kHz tone 0.03 LU high
        assertEquals(-19.0, n.output.integratedLufs!!, 0.001)
        val mean = quiet.sumOf { it.toDouble() } / quiet.size
        val g = n.pcm[1000] / (quiet[1000] - mean)
        for (i in quiet.indices step 997) assertEquals((quiet[i] - mean) * g, n.pcm[i].toDouble(), 1e-6)
    }

    @Test
    fun aLoudClipIsTurnedDownToTheTarget() {
        val fs = 24_000
        val n = Loudness.normalize(toneAt(-6.0, 5.0, fs), fs, -19.0, -1.0)
        assertEquals(-19.0, n.output.integratedLufs!!, 0.001)
    }

    @Test
    fun theLimiterOnlyTouchesThePeaksItHasTo() {
        // A -30 LUFS tone with a click near full scale: the gain to -19 puts
        // the click far over the ceiling, so the limiter takes it down while
        // the tone, more than 7.5 ms away, only gets the flat gain.
        val fs = 24_000
        val x = toneAt(-30.0, 5.0, fs)
        x[2 * fs] = 0.9f
        val n = Loudness.normalize(x, fs, -19.0, -1.0)
        assertEquals(-19.0, n.output.integratedLufs!!, 0.01)
        assertTrue(n.output.truePeakDbtp <= -1.0 + 1e-6)
        val mean = x.sumOf { it.toDouble() } / x.size // the click moves the DC that goes first
        val near = 2 * fs - fs / 100 until 2 * fs + fs / 100 // +-10 ms
        val far = x.indices.filter { it !in near && abs(x[it]) > 1e-3f }
        val g = n.pcm[far.first()] / (x[far.first()] - mean)
        for (i in far) assertEquals("sample $i", g, n.pcm[i] / (x[i] - mean), 1e-4)
        assertTrue(n.pcm[2 * fs] < 0.9 * g)
    }

    @Test
    fun dcAndNonFiniteSamplesAreRemovedFirst() {
        val fs = 24_000
        val x = toneAt(-25.0, 3.0, fs)
        for (i in x.indices) x[i] += 0.2f
        x[100] = Float.NaN
        x[200] = Float.POSITIVE_INFINITY
        val n = Loudness.normalize(x, fs, -19.0, -1.0)
        assertTrue(n.pcm.all { it.isFinite() })
        assertEquals(0.0, n.pcm.sumOf { it.toDouble() } / n.pcm.size, 1e-4)
        assertEquals(-19.0, n.output.integratedLufs!!, 0.01)
    }

    @Test
    fun aClipWithNoLoudnessComesBackAsItsDcFreeCopy() {
        val fs = 24_000
        for (x in listOf(FloatArray(fs * 2), FloatArray(fs * 2) { 1e-5f * (it % 7 - 3) + 0.01f }, sine(997.0, -20.0, 0.3, fs))) {
            val n = Loudness.normalize(x, fs, -19.0, -1.0)
            assertNull(n.input.integratedLufs)
            val mean = x.sumOf { it.toDouble() } / x.size
            for (i in x.indices step 101) assertEquals((x[i] - mean).toFloat(), n.pcm[i], 1e-6f)
        }
    }

    @Test
    fun normalizeNeverModifiesItsInput() {
        val fs = 24_000
        for (x in listOf(toneAt(-40.0, 2.0, fs), toneAt(-6.0, 2.0, fs), FloatArray(fs), FloatArray(100) { 0.5f })) {
            val before = x.copyOf()
            val n = Loudness.normalize(x, fs, -19.0, -1.0)
            assertArrayEquals(before, x, 0f)
            assertNotSame(x, n.pcm)
        }
    }
}
