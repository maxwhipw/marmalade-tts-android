package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

class PocketLimiterTest {

    private val sr = 24_000
    private val ceiling = PocketLimiter.CEILING.toFloat()

    /** Each chunk fed in [SLICES]-sized pieces (cycling), the last call flushing it; one limiter for all. */
    private fun runSliced(chunks: List<FloatArray>, lim: PocketLimiter = PocketLimiter(sr)): List<FloatArray> =
        chunks.map { chunk ->
            val out = ArrayList<Float>()
            var pos = 0
            var k = 0
            while (pos < chunk.size) {
                val n = SLICES[k++ % SLICES.size]
                val end = minOf(pos + n, chunk.size)
                out += lim.next(chunk.copyOfRange(pos, end), last = end == chunk.size).toList()
                pos = end
            }
            out.toFloatArray()
        }

    @Test
    fun `never outputs a sample above the ceiling`() {
        val rnd = Random(1)
        val noise = FloatArray(5000) { rnd.nextFloat() * 8f - 4f }
        val square = FloatArray(3000) { if ((it / 50) % 2 == 0) -3f else 3f }
        val impulse = FloatArray(2001).also { it[1000] = 20f }
        for ((name, x) in listOf("noise" to noise, "square" to square, "impulse" to impulse)) {
            for (y in runSliced(listOf(x, x.copyOfRange(0, 777)))) {
                assertTrue(name, y.all { abs(it) <= ceiling })
            }
        }
    }

    @Test
    fun `holds the true peak, not just the samples, under -1 dBTP`() {
        // Pocket's loud syllables alternate sign sample to sample; their peaks fall between samples.
        val x = FloatArray(2000) {
            (2.0 * sin(2 * PI * 10_500 * it / sr + 0.7) * (if (it in 400 until 1400) 1.0 else 0.1)).toFloat()
        }
        val y = runSliced(listOf(x))[0]
        assertTrue(truePeak(x) > 1.05 * x.maxOf { abs(it) })
        assertTrue("${truePeak(y)}", truePeak(y) <= 10.0.pow(-1.0 / 20))
    }

    /** Peak of [y] reconstructed at 16x the rate (Hann-windowed sinc, half-width 32 samples). */
    private fun truePeak(y: FloatArray, up: Int = 16, half: Int = 32): Double {
        var best = y.maxOf { abs(it) }.toDouble()
        for (i in half until y.size - half) for (p in 1 until up) {
            val f = p.toDouble() / up
            var v = 0.0
            for (k in -half + 1..half) {
                val t = f - k
                v += y[i + k] * sin(PI * t) / (PI * t) * (0.5 + 0.5 * cos(PI * t / (half + 1)))
            }
            best = maxOf(best, abs(v))
        }
        return best
    }

    @Test
    fun `#228's knee is unreachable behind it`() {
        // The tanh knee started at -1 dBFS; the limiter tops out at -1.5 dBFS, so it was dropped.
        assertTrue(PocketLimiter.CEILING < 0.8912509)
    }

    @Test
    fun `bit-exact under the ceiling`() {
        val x = FloatArray(4000) { (0.8 * sin(it / 7.0)).toFloat() }
        val y = runSliced(listOf(x, x))
        assertArrayEquals(x, y[0], 0f)
        assertArrayEquals(x, y[1], 0f)
    }

    @Test
    fun `every sample comes out once, in place, the peak at the ceiling`() {
        val x = FloatArray(601).also { it[300] = 3f }
        val y = runSliced(listOf(x))[0]
        assertEquals(x.size, y.size)
        assertEquals(ceiling, y[300], 1e-6f)
    }

    @Test
    fun `holds back its look-ahead until the chunk ends`() {
        val lim = PocketLimiter(sr)
        assertEquals(120, lim.latencySamples)
        assertEquals(0, lim.next(FloatArray(100) { 0.1f }, last = false).size)
        assertEquals(80, lim.next(FloatArray(100) { 0.1f }, last = false).size)
        assertEquals(120 + 5, lim.next(FloatArray(5) { 0.1f }, last = true).size)
        assertEquals(0, lim.next(FloatArray(0), last = true).size)
    }

    @Test
    fun `a peak falling for longer than the hold window is turned down, not clamped`() {
        // Every new sample needs less cut than the last, so the sliding minimum holds a full window.
        val x = FloatArray(800) { if (it < 500) 3f - 2.1f * it / 500 else 0f }
        val y = runSliced(listOf(x))[0]
        for (i in 130 until 480) assertTrue("$i ${y[i]}", abs(y[i]) < ceiling)
    }

    @Test
    fun `the gain returns to exactly 1 after limiting`() {
        val loud = FloatArray(500) { if (it % 2 == 0) -3f else 3f }
        val quiet = FloatArray(24_000 * 4) { (0.5 * sin(it / 9.0)).toFloat() }  // the release snaps to 1 after ~2 s
        val y = runSliced(listOf(loud + quiet))[0]
        assertArrayEquals(quiet.copyOfRange(quiet.size - 24_000, quiet.size), y.copyOfRange(y.size - 24_000, y.size), 0f)
    }

    @Test
    fun `keeps its state across chunks`() {
        val loud = FloatArray(500) { if (it % 2 == 0) -3f else 3f }
        val quiet = FloatArray(200) { 0.5f }
        val carried = runSliced(listOf(loud, quiet))[1]
        val fresh = runSliced(listOf(quiet))[0]
        assertArrayEquals(quiet, fresh, 0f)
        assertTrue(carried[0] < 0.5f)          // still releasing from the loud chunk
        assertTrue(carried[0] < carried.last())
    }

    @Test
    fun `matches the Python port on the shared vector`() {
        // scripts/voice-roster/pocketpcm.py measures the roster through the same stage (#233).
        val rows = File("src/test/resources/pocket/limiter-vector.txt").readLines()
            .filterNot { it.startsWith("#") }.map { it.split(" ") }
        val chunks = rows.groupBy { it[0] }.values.map { r -> FloatArray(r.size) { r[it][1].toFloat() } }
        val want = rows.map { it[2].toDouble() }
        val got = runSliced(chunks).flatMap { it.toList() }
        assertEquals(want.size, got.size)
        for (i in want.indices) assertEquals("sample $i", want[i], got[i].toDouble(), 1e-6)
        // The vector exercises the limiter, not just the identity.
        assertTrue(rows.count { abs(it[1].toFloat()) > ceiling } > 100)
    }

    @Test
    fun `a speech-like burst keeps its shape, just lower`() {
        val x = FloatArray(4800) { (2.0 * sin(2 * PI * 200 * it / sr)).toFloat() }
        val y = runSliced(listOf(x))[0]
        // Past the first look-ahead the gain settles: the steady sine comes out at the ceiling's amplitude.
        val peak = y.copyOfRange(2400, 4800).maxOf { abs(it) }
        assertEquals(ceiling, peak, 0.01f)
    }

    private companion object {
        /** The slicing test_pocketpcm.py uses for the vector. */
        val SLICES = intArrayOf(37, 500, 1, 263, 120, 79)
    }
}
