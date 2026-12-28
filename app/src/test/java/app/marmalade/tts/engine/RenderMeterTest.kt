package app.marmalade.tts.engine

import app.marmalade.tts.perf.RenderPace
import app.marmalade.tts.perf.RollingRtf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What system TTS measures, and the mode the next requests take from it (#404). */
class RenderMeterTest {

    @Test
    fun `the wait for a piece's first slice doesn't count`() {
        val meter = RenderMeter()
        // Two sentences: 480 ms first slices, then 1.6 s more in 800 ms, and 400 ms more in 200 ms.
        meter.firstSlice(5_000.0, 480.0)
        meter.pieceDone(5_800.0, 2_080.0)
        meter.firstSlice(9_000.0, 480.0)
        meter.pieceDone(9_200.0, 880.0)
        assertEquals(0.5, meter.rtf()!!, 1e-9)
    }

    @Test
    fun `a piece of one slice adds nothing, and too little audio tells nothing`() {
        val meter = RenderMeter()
        assertNull(meter.rtf())
        meter.firstSlice(0.0, 480.0)
        meter.pieceDone(300.0, 480.0)
        assertNull(meter.rtf())
        meter.firstSlice(1_000.0, 480.0)
        meter.pieceDone(1_900.0, 1_440.0)
        assertNull(meter.rtf())
        meter.firstSlice(2_000.0, 480.0)
        meter.pieceDone(2_100.0, 520.0)
        assertEquals(1.0, meter.rtf()!!, 1e-9)
    }

    @Test
    fun `Pocket's decode jobs are measured per mini-chunk`() {
        val frameMs = 80.0
        fun RenderMeter.job(slice: Int, frames: Int, nowMs: Double, chunkFrames: Int = 0) = decoded(
            PocketEngine.DecodeJob(0, slice, 0, FloatArray(0), frames, last = chunkFrames > 0, chunkStartNs = 0L, chunkFrames), nowMs, frameMs,
        )
        val meter = RenderMeter()
        // 6 frames, then 20 more in 1.2 s; the last job may bring frames or none.
        meter.job(slice = 0, frames = 6, nowMs = 900.0)
        meter.job(slice = 1, frames = 10, nowMs = 1_500.0)
        meter.job(slice = 2, frames = 10, nowMs = 2_100.0, chunkFrames = 26)
        assertEquals(1_200.0 / 1_600.0, meter.rtf()!!, 1e-9)
        meter.job(slice = 0, frames = 6, nowMs = 5_000.0)
        meter.job(slice = 1, frames = 10, nowMs = 5_600.0)
        meter.job(slice = 2, frames = 0, nowMs = 5_600.0, chunkFrames = 16)
        assertEquals(1_800.0 / 2_400.0, meter.rtf()!!, 1e-9)
        // Chunks of one slice, and one that rendered nothing, change nothing.
        meter.job(slice = 0, frames = 5, nowMs = 9_000.0, chunkFrames = 5)
        meter.decoded(PocketEngine.DecodeJob(0, 0, -1, FloatArray(0), 0, last = true, chunkStartNs = 0L, chunkFrames = 0), 20_000.0, frameMs)
        assertEquals(1_800.0 / 2_400.0, meter.rtf()!!, 1e-9)
    }

    // -- the mode over a run of requests: what was measured against the prediction --

    private val predicted = 0.40 // the 6a's, whatever its ABI or load (#403)

    /**
     * Whole pieces or not, per request of one piece, as each one's measure
     * ([samples]) feeds the next one's decision. Longer requests decide the
     * same from their second piece on, and stream their first on a measure.
     */
    private fun modes(samples: List<Double>, rate: Float = 1f): List<Boolean> {
        var average = predicted
        var stored: Double? = null
        return samples.map { sample ->
            val estimate = stored?.let { RenderPace.ofSystem(it) } ?: RenderPace.of(null, predicted)
            fun pieces(n: Int) = RequestPace("x", estimate, rate, force = null, pieces = n, log = {}).let { pace -> List(n) { pace.pieceMode().chunk } }
            val chunk = pieces(1).single()
            assertEquals(listOf(chunk && stored == null, chunk, chunk), pieces(3))
            average = RollingRtf.update(average, sample).also { stored = RollingRtf.settle(stored, it) }
            chunk
        }
    }

    private fun held(modes: List<Boolean>) = modes.indices.filter { modes[it] }

    @Test
    fun `a phone too slow to stream plays whole pieces from its second request`() {
        // A 32-bit 6a under heavy load.
        assertEquals(listOf(1, 2, 3, 4), held(modes(listOf(1.95, 1.67, 2.12, 1.74, 2.20))))
    }

    @Test
    fun `a 32-bit phone that keeps up streams on`() {
        // Idle, watermark on: no stall in any streamed take, and 0.3 s waits between sentences on the 0.6 line.
        assertEquals(emptyList<Int>(), held(modes(listOf(0.61, 0.68, 0.64, 0.61, 0.67, 0.66))))
    }

    @Test
    fun `an average resting on the line doesn't flip the mode`() {
        // Three past the line, then readings that hover: on the average alone, three switches back.
        val samples = List(3) { 1.2 } + listOf(0.78, 0.74, 0.83, 0.77, 0.85, 0.74, 0.80, 0.76, 0.82, 0.77, 0.86, 0.74, 0.90)
        assertEquals((2..15).toList(), held(modes(samples)))
    }

    @Test
    fun `one slow request on a fast phone doesn't change the mode for long, the first reading included`() {
        assertEquals("only the request after it", listOf(4), held(modes(List(10) { if (it == 3) 2.5 else 0.33 })))
        assertEquals("only the request after it", listOf(1), held(modes(listOf(2.0) + List(5) { 0.33 })))
    }

    @Test
    fun `the mode follows a load that comes and goes`() {
        // Two loaded requests late, three idle ones late, one switch each way.
        assertEquals((10..18).toList(), held(modes(List(8) { 0.33 } + List(8) { 1.7 } + List(12) { 0.33 })))
    }

    @Test
    fun `speed counts - what streams at 1x can need whole pieces at 2x or 3x`() {
        assertEquals(emptyList<Int>(), held(modes(listOf(0.5, 0.5, 0.5))))
        assertEquals(listOf(0, 1, 2), held(modes(listOf(0.5, 0.5, 0.5), rate = 2f)))
        // An idle 64-bit 6a: at 2x its 0.30 streams without a stall (its first request goes by the prediction).
        assertEquals(listOf(0), held(modes(listOf(0.30, 0.29, 0.31), rate = 2f)))
        assertEquals(listOf(0, 1, 2), held(modes(listOf(0.30, 0.29, 0.31), rate = 3f)))
    }

    // -- one request ----------------------------------------------------------

    /** Each piece's mode of a request at 1.90 on [estimate], and the lines it logs. */
    private fun request(pieces: Int?, estimate: RenderPace.Estimate = RenderPace.ofSystem(1.9), force: Boolean? = null): Pair<List<Boolean>, List<String>> {
        val lines = ArrayList<String>()
        val pace = RequestPace("x", estimate, 1f, force, pieces = pieces, log = { lines += it.line("x") })
        return List(pieces ?: 3) { pace.pieceMode().chunk } to lines
    }

    @Test
    fun `past the limit a long request streams its first piece and holds the rest`() {
        assertEquals(
            listOf(false, true, true) to listOf(
                "x mode=stream rtf=1.90 (system) speed=1.00 played=1.90 path=sliced limit=0.80 piece=0 why=first-piece",
                "x mode=chunk rtf=1.90 (system) speed=1.00 played=1.90 path=sliced limit=0.80 piece=1 why=past-limit",
            ),
            request(pieces = 3),
        )
    }

    @Test
    fun `past the limit a request of one piece is held whole`() {
        assertEquals(
            listOf(true) to listOf("x mode=chunk rtf=1.90 (system) speed=1.00 played=1.90 path=sliced limit=0.80 piece=0 why=one-piece"),
            request(pieces = 1),
        )
    }

    @Test
    fun `an unknown number of pieces, the app's own figures and the debug knob hold every piece`() {
        assertEquals(listOf(true, true, true), request(pieces = null).first)
        assertEquals(listOf(true, true, true), request(pieces = 3, estimate = RenderPace.Estimate(1.9, "measured")).first)
        assertEquals(listOf(true, true, true), request(pieces = 3, force = true).first)
    }
}
