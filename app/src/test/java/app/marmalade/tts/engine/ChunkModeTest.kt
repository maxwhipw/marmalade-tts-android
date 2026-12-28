package app.marmalade.tts.engine

import app.marmalade.tts.perf.RenderPace
import app.marmalade.tts.perf.SpeedPerfWarning
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChunkModeTest {

    // -- the per-request decision ---------------------------------------------

    @Test
    fun `streams while the render keeps up comfortably and chunks past it`() {
        // Kokoro v26 on the Pixel 6a (removed in #209): RTF ~0.43 (#51).
        assertFalse(RenderMode.decide(0.43, "predicted", 1.0f).chunk)
        assertFalse(RenderMode.decide(0.43, "predicted", 1.25f).chunk) // 0.54: streamed without a stall
        assertTrue(RenderMode.decide(0.43, "predicted", 1.5f).chunk) // 0.65: stalled 60–120 ms
        assertTrue(RenderMode.decide(0.43, "predicted", 2.0f).chunk)
        // Kitten (~0.13) streams at any speed the app offers.
        assertFalse(RenderMode.decide(0.13, "measured", 3.0f).chunk)
    }

    @Test
    fun `nothing known follows the static speed rule, as the warning does`() {
        val mode = RenderMode.decide(null, "predicted", 2.0f)
        assertTrue(mode.chunk)
        assertEquals("none", mode.source)
        assertNull(mode.rtf)
        assertFalse(RenderMode.decide(null, "predicted", 1.3f).chunk)
    }

    @Test
    fun `chunk mode is chosen exactly where the speed warning shows`() {
        val rtfs = listOf(null, 0.0, 0.1, 0.13, 0.3, 0.35, 0.43, 0.48, 0.5, 0.6, 0.8, 0.9, 1.2)
        var speed = 0.5f
        while (speed <= 3.0f) {
            for (measured in rtfs) for (predicted in rtfs) {
                // With SpeedGuess on; off (#145), an unmeasured engine never
                // warns but still chunks on its prediction (RenderPace).
                val warns = SpeedPerfWarning.shouldWarn(measured, predicted, speed, guesses = true)
                val estimate = RenderPace.of(measured, predicted)
                val mode = RenderMode.decide(estimate?.rtf, estimate?.source ?: "none", speed)
                assertEquals("measured=$measured predicted=$predicted speed=$speed", warns, mode.chunk)
            }
            speed += 0.05f
        }
    }

    @Test
    fun `the debug knob forces either mode`() {
        assertTrue(RenderMode.decide(0.1, "measured", 1.0f, force = RenderMode.forced("on")).chunk)
        assertFalse(RenderMode.decide(0.9, "measured", 2.0f, force = RenderMode.forced("off")).chunk)
        assertEquals("forced", RenderMode.decide(0.9, "measured", 2.0f, force = true).source)
        assertNull(RenderMode.forced(null))
        assertNull(RenderMode.forced("maybe"))
    }

    @Test
    fun `the log line names the mode, the rtf and where it came from`() {
        assertEquals(
            "pocket-tts-en-v2026_04 mode=chunk rtf=0.43 (predicted) speed=2.00 played=0.86 path=sliced limit=0.60 piece=0 why=past-limit",
            RenderMode.decide(0.43, "predicted", 2.0f).line("pocket-tts-en-v2026_04"),
        )
        assertEquals(
            "pocket-tts-de mode=stream rtf=- (none) speed=1.00 played=- path=whole limit=- piece=0 why=keeps-up",
            RenderMode.decide(null, "measured", 1.0f).line("pocket-tts-de", path = "whole"),
        )
    }

    // -- the release rule -----------------------------------------------------

    @Test
    fun `a slice must arrive before playback reaches it`() {
        // 500 ms banked; the next slice (1000 ms played) renders in 400 ms.
        assertTrue(keepsUp(0.0, 500.0, listOf(SliceEstimate(400.0, 1000.0)), margin = 1.0))
        assertFalse(keepsUp(0.0, 500.0, listOf(SliceEstimate(600.0, 1000.0)), margin = 1.0))
        // The margin charges each render more.
        assertFalse(keepsUp(0.0, 500.0, listOf(SliceEstimate(400.0, 1000.0)), margin = 1.3))
        // Audio still playing ahead of the piece buys time.
        assertTrue(keepsUp(200.0, 500.0, listOf(SliceEstimate(600.0, 1000.0)), margin = 1.0))
    }

    @Test
    fun `every later slice is checked, not just the next`() {
        // The next slice arrives in time (500 ≤ 600) but the one after it doesn't (1700 > 1100).
        assertFalse(keepsUp(0.0, 600.0, listOf(SliceEstimate(500.0, 500.0), SliceEstimate(1200.0, 2000.0)), margin = 1.0))
        assertTrue(keepsUp(0.0, 600.0, listOf(SliceEstimate(500.0, 500.0), SliceEstimate(500.0, 2000.0)), margin = 1.0))
    }

    @Test
    fun `slices doubling as Kokoro's did need most of the piece banked when rendering is behind`() {
        // Kokoro's old 0.5, 1, 2, 4 s slices at 2x (250, 500, 1000, 2000 ms played), each rendered in
        // about its played length plus a fixed cost.
        val rest = listOf(SliceEstimate(570.0, 500.0), SliceEstimate(1020.0, 1000.0), SliceEstimate(1700.0, 2000.0))
        assertFalse(keepsUp(0.0, 250.0, rest, margin = 1.0))
        assertFalse(keepsUp(0.0, 750.0, rest.drop(1), margin = 1.0))
        assertTrue(keepsUp(0.0, 1750.0, rest.drop(2), margin = 1.0))
    }

    @Test
    fun `the hold is exactly as long as the latest slice needs`() {
        // Kokoro's old 150-token sentence at 2x, 2 s slices: after its first slice (250 ms played
        // banked) the second must wait 450 - 250 = 200 ms, the third 1230 - 750 = 480 ms.
        val rest = listOf(SliceEstimate(450.0, 500.0), SliceEstimate(780.0, 1000.0), SliceEstimate(780.0, 1000.0))
        assertEquals(480.0, holdMs(0.0, 250.0, rest, margin = 1.0), 1e-9)
        // Audio still playing covers a hold shorter than itself...
        assertEquals(0.0, holdMs(480.0, 250.0, rest, margin = 1.0), 1e-9)
        // ...but not a longer one: the piece then starts when the hold ends, not before.
        assertEquals(480.0, holdMs(300.0, 250.0, rest, margin = 1.0), 1e-9)
        // With 4 s slices the last one needs far more banked first.
        val big = listOf(SliceEstimate(450.0, 500.0), SliceEstimate(780.0, 1000.0), SliceEstimate(1440.0, 2000.0))
        assertEquals(920.0, holdMs(0.0, 250.0, big, margin = 1.0), 1e-9)
    }

    /**
     * Plays a piece that starts [startMs] from now, its first [bankedAudioMs] already
     * rendered, while the rest render back to back in [rendersMs]: the longest the
     * listener waits inside it (0: none).
     */
    private fun stallMs(startMs: Double, bankedAudioMs: Double, rendersMs: List<Double>, audioMs: List<Double>, rate: Double): Double {
        var clock = startMs + bankedAudioMs / rate
        var arrives = 0.0
        var worst = 0.0
        for ((render, audio) in rendersMs.zip(audioMs)) {
            arrives += render
            worst = maxOf(worst, arrives - clock)
            clock = maxOf(clock, arrives) + audio / rate
        }
        return worst
    }

    @Test
    fun `a piece released with the slow-slice allowance survives one slice at 1_8x its estimate`() {
        // #57, 6a, Kokoro at 1.5x: the second sentence after its 0.5 s and 1 s slices,
        // three 2 s slices and a short last one still to render (estimates in ms).
        val est = listOf(770.0, 804.0, 835.0, 212.0)
        val audio = listOf(2000.0, 2000.0, 2000.0, 90.0)
        val rest = est.zip(audio) { r, a -> SliceEstimate(r, a) }
        // The first 2 s slice took 1.8x its estimate, the others their estimate.
        val actual = listOf(1.8 * est[0]) + est.drop(1)
        // Without the allowance it goes at once, and stalls 1.8 x 770 - 1000 = 386 ms inside.
        val plain = holdMs(0.0, 1500.0, rest, rate = 1.5f)
        assertEquals(0.0, plain, 1e-9)
        assertEquals(386.0, stallMs(plain, 1500.0, actual, audio, 1.5), 1e-9)
        val held = holdMs(0.0, 1500.0, rest, rate = 1.5f, slowSlice = PieceGate.SLOW_SLICE)
        assertTrue(held > plain)
        assertEquals(0.0, stallMs(held, 1500.0, actual, audio, 1.5), 1e-9)
        // Wherever the slow slice falls.
        for (i in est.indices) {
            val slowAt = est.mapIndexed { j, r -> if (j == i) 1.8 * r else r }
            assertEquals("slow slice $i", 0.0, stallMs(held, 1500.0, slowAt, audio, 1.5), 1e-9)
        }
    }

    @Test
    fun `the slow-slice allowance is one slice's worth, not a margin on every slice`() {
        // 2 s slices at 2x, each estimated at 900 ms: the allowance adds (2.0 - 1.1) x 900 once.
        val rest = List(4) { SliceEstimate(900.0, 2000.0) }
        val plain = holdMs(0.0, 1000.0, rest, rate = 2f)
        assertEquals(810.0, holdMs(0.0, 1000.0, rest, rate = 2f, slowSlice = 2.0) - plain, 1e-9)
        // None (null, or not above the margin) leaves the hold as it was.
        assertEquals(plain, holdMs(0.0, 1000.0, rest, rate = 2f, slowSlice = 1.0), 1e-9)
        // A length the engine can't bound still holds, with or without it (never NaN).
        val unbounded = listOf(SliceEstimate(Double.POSITIVE_INFINITY, 0.0))
        assertEquals(Double.POSITIVE_INFINITY, holdMs(0.0, 0.0, unbounded), 0.0)
        assertEquals(Double.POSITIVE_INFINITY, holdMs(0.0, 0.0, unbounded, slowSlice = 2.0), 0.0)
    }

    @Test
    fun `the gate holds for one slow slice by default`() {
        // Released at once without the allowance; held with it.
        val rest = { listOf(SliceEstimate(400.0, 1000.0), SliceEstimate(400.0, 1000.0)) }
        val without = PieceGate<String>(slowSlice = null)
        without.startPiece(chunk = true)
        assertEquals(listOf("s0"), without.offer("s0", 500.0, 0, 0.0, rest))
        val gate = PieceGate<String>()
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("s0", 500.0, 0, 0.0, rest))
        // 1.1 x 400 + 0.9 x 400 - 500 = 300 ms.
        assertEquals(300L, gate.dueAtMs)
    }

    @Test
    fun `a marking delay holds a piece until its later slices arrive marked in time (#163)`() {
        // Slices rendered exactly as estimated, but everything reaches the
        // listener 300 ms after it renders or is released, the held audio too.
        val est = listOf(700.0, 700.0, 700.0)
        val audio = listOf(1000.0, 1000.0, 1000.0)
        val rest = est.zip(audio) { r, a -> SliceEstimate(r, a) }
        val marked = listOf(est[0] + 300.0) + est.drop(1)
        // Nothing ahead: released now, it starts 300 ms late and keeps up.
        val now = holdMs(0.0, 700.0, rest, rate = 1f, margin = 1.0, pipelineMs = 300.0)
        assertEquals(0.0, now, 1e-9)
        assertEquals(0.0, stallMs(now + 300.0, 700.0, marked, audio, 1.0), 1e-9)
        // Slower slices with 400 ms still playing ahead: the held audio is
        // marked meanwhile, the slices are not. Without the delay it goes at
        // once and stalls.
        val est2 = listOf(1_000.0, 1_000.0, 1_000.0)
        val rest2 = est2.zip(audio) { r, a -> SliceEstimate(r, a) }
        val marked2 = listOf(est2[0] + 300.0) + est2.drop(1)
        val plain = holdMs(400.0, 700.0, rest2, rate = 1f, margin = 1.0)
        assertEquals(0.0, plain, 1e-9)
        assertEquals(200.0, stallMs(400.0, 700.0, marked2, audio, 1.0), 1e-9)
        // With it, held so the piece starts 600 ms from now: 300 + 300.
        val held = holdMs(400.0, 700.0, rest2, rate = 1f, margin = 1.0, pipelineMs = 300.0)
        assertEquals(300.0, held, 1e-9)
        assertEquals(0.0, stallMs(maxOf(held + 300.0, 400.0), 700.0, marked2, audio, 1.0), 1e-9)
        // A slow render with nothing ahead: the hold without marking, as the delay cancels.
        val slow = listOf(SliceEstimate(1_000.0, 1_000.0), SliceEstimate(1_000.0, 1_000.0))
        assertEquals(500.0, holdMs(0.0, 500.0, slow, margin = 1.0, pipelineMs = 300.0), 1e-9)
        assertEquals(500.0, holdMs(0.0, 500.0, slow, margin = 1.0), 1e-9)
        // No delay: exactly the hold from before.
        assertEquals(plain, holdMs(0.0, 700.0, rest, rate = 1f, margin = 1.0, pipelineMs = 0.0), 0.0)
        // Nothing left to render: nothing to make up.
        assertEquals(0.0, holdMs(0.0, 700.0, emptyList(), pipelineMs = 300.0), 0.0)
    }

    @Test
    fun `the gate reads the marking delay at every check (#163)`() {
        var delay = 0L
        val gate = PieceGate<String>(margin = 1.0, slowSlice = null, delayMs = { delay })
        gate.startPiece(chunk = true)
        // 300 ms still playing ahead.
        assertEquals(listOf("s0"), gate.offer("s0", 500.0, 0, 300.0, { listOf(SliceEstimate(700.0, 1000.0)) }))
        delay = 250
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("s1", 500.0, 1_000, 300.0, { listOf(SliceEstimate(700.0, 1000.0)) }))
        // Starts 700 + 250 - 500 = 450 ms from now, its release 250 ms before.
        assertEquals(1_200L, gate.dueAtMs)
    }

    @Test
    fun `nothing left to render keeps up`() {
        assertTrue(keepsUp(0.0, 0.0, emptyList()))
    }

    // -- the gate ---------------------------------------------------------------

    @Test
    fun `out of chunk mode every slice goes straight out`() {
        val gate = PieceGate<String>()
        gate.startPiece(chunk = false)
        assertEquals(listOf("a"), gate.offer("a", 250.0, 0, 0.0) { listOf(SliceEstimate(10_000.0, 1.0)) })
        assertEquals(listOf("b"), gate.offer("b", 500.0, 100, 0.0) { emptyList() })
        assertEquals(emptyList<String>(), gate.endPiece(200))
    }

    @Test
    fun `chunk mode holds a piece until the rest can't run dry, then streams the rest`() {
        val released = ArrayList<Triple<Long, Int, Int>>()
        val gate = PieceGate<String>(margin = 1.0, slowSlice = null) { ms, n, rest -> released += Triple(ms, n, rest) }
        gate.startPiece(chunk = true)
        val rest = listOf(SliceEstimate(570.0, 500.0), SliceEstimate(1020.0, 1000.0), SliceEstimate(1700.0, 2000.0))
        assertEquals(emptyList<String>(), gate.offer("s0", 250.0, 1_000, 0.0) { rest })
        assertEquals(emptyList<String>(), gate.offer("s1", 500.0, 1_570, 0.0) { rest.drop(1) })
        assertEquals(listOf("s0", "s1", "s2"), gate.offer("s2", 1000.0, 2_590, 0.0) { rest.drop(2) })
        assertEquals(listOf(Triple(1_590L, 3, 1)), released)
        // Released: the last slice goes straight out, and the piece's end has nothing left.
        assertEquals(listOf("s3"), gate.offer("s3", 2000.0, 4_510, 0.0) { emptyList() })
        assertEquals(emptyList<String>(), gate.endPiece(4_510))
        // The next piece is held again.
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("t0", 250.0, 5_000, 0.0) { rest })
    }

    @Test
    fun `chunk mode lets a piece that keeps up go after its first slice`() {
        val released = ArrayList<Int>()
        val gate = PieceGate<String>() { _, n, _ -> released += n }
        gate.startPiece(chunk = true)
        val fast = listOf(SliceEstimate(100.0, 500.0), SliceEstimate(200.0, 1000.0))
        assertEquals(listOf("s0"), gate.offer("s0", 250.0, 0, 0.0) { fast })
        // One slice let go at once was never held: no release line.
        assertEquals(emptyList<Int>(), released)
    }

    @Test
    fun `a piece that never gets there goes out whole at its end`() {
        val released = ArrayList<Int>()
        val gate = PieceGate<String>() { _, n, rest -> released += n * 10 + rest }
        gate.startPiece(chunk = true)
        val slow = { listOf(SliceEstimate(5_000.0, 500.0)) }
        assertEquals(emptyList<String>(), gate.offer("s0", 250.0, 0, 0.0, slow))
        assertEquals(emptyList<String>(), gate.offer("s1", 250.0, 10, 0.0, slow))
        assertEquals(listOf("s0", "s1"), gate.endPiece(20))
        assertEquals(listOf(20), released)
        // A one-slice piece held to its end counts as held too.
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("t0", 250.0, 30, 0.0, slow))
        assertEquals(listOf("t0"), gate.endPiece(40))
        assertEquals(listOf(20, 10), released)
    }

    @Test
    fun `the timed gate lets a held piece go when its hold is over, not at the next slice`() = runTest {
        val sent = ArrayList<Pair<Long, String>>()
        val gate = TimedPieceGate<String>(
            scope = this,
            send = { out -> out.forEach { sent += testScheduler.currentTime to it } },
            nowMs = { testScheduler.currentTime },
            slowSlice = null,
        )
        val job = launch {
            gate.startPiece(chunk = true)
            // At t=0: 250 ms banked, the next slice due in 450 ms and the one after 780 ms later:
            // hold ≈ 1.1 × 1230 - 750 = 603 ms.
            gate.offer("s0", 250.0, aheadMs = { 0.0 }) {
                listOf(SliceEstimate(450.0, 500.0), SliceEstimate(780.0, 1000.0))
            }
        }
        runCurrent()
        job.join()
        assertEquals(emptyList<Pair<Long, String>>(), sent)
        // The next slice lands on time (≤ 1.1 × 450 ms): with 750 ms banked the
        // last one still needs 1.1 × 780 - 750 = 108 ms, the same moment as before.
        advanceTimeBy(495)
        runCurrent()
        gate.offer("s1", 500.0, aheadMs = { 0.0 }) { listOf(SliceEstimate(780.0, 1000.0)) }
        advanceTimeBy(105)
        runCurrent()
        assertEquals(emptyList<Pair<Long, String>>(), sent)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf("s0", "s1"), sent.map { it.second })
        assertTrue("released at ${sent[0].first}", sent[0].first in 603L..604L)
        // Released: later slices go straight out, and the piece's end has nothing left.
        gate.offer("s2", 1000.0, aheadMs = { 0.0 }) { emptyList() }
        gate.endPiece()
        assertEquals(listOf("s0", "s1", "s2"), sent.map { it.second })
    }

    @Test
    fun `the timed gate's end of piece wins over a pending timer`() = runTest {
        val sent = ArrayList<String>()
        val gate = TimedPieceGate<String>(this, send = { sent += it }, nowMs = { testScheduler.currentTime }, slowSlice = null)
        gate.startPiece(chunk = true)
        gate.offer("s0", 250.0, aheadMs = { 0.0 }) { listOf(SliceEstimate(5_000.0, 500.0)) }
        gate.endPiece()
        assertEquals(listOf("s0"), sent)
        // The cancelled timer never sends again.
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("s0"), sent)
    }

    @Test
    fun `at its due time the timed gate holds on while the slice in flight is late`() = runTest {
        val sent = ArrayList<String>()
        val gate = TimedPieceGate<String>(this, send = { sent += it }, nowMs = { testScheduler.currentTime }, slowSlice = null)
        gate.startPiece(chunk = true)
        // Due at ≈ 603 ms (as above), but the next slice (≤ 495 ms) never lands.
        gate.offer("s0", 250.0, aheadMs = { 0.0 }) {
            listOf(SliceEstimate(450.0, 500.0), SliceEstimate(780.0, 1000.0))
        }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(emptyList<String>(), sent)
        // It lands at last, late: the gate decides again from there.
        gate.offer("s1", 500.0, aheadMs = { 0.0 }) { listOf(SliceEstimate(780.0, 1000.0)) }
        advanceTimeBy(120)
        runCurrent()
        assertEquals(listOf("s0", "s1"), sent)
        gate.endPiece()
    }

    @Test
    fun `a faster speed holds longer`() {
        var rate = 1f
        val gate = PieceGate<String>(margin = 1.0, slowSlice = null, rate = { rate })
        gate.startPiece(chunk = true)
        val rest = listOf(SliceEstimate(400.0, 1000.0))
        // 500 ms of audio banked at 1x covers the 400 ms render.
        assertEquals(listOf("s0"), gate.offer("s0", 500.0, 0, 0.0) { rest })
        gate.startPiece(chunk = true)
        rate = 2f
        // At 2x it plays in 250 ms: hold 150 ms.
        assertEquals(emptyList<String>(), gate.offer("t0", 500.0, 1_000, 0.0) { rest })
        assertEquals(1_150L, gate.dueAtMs)
    }

    @Test
    fun `a length the engine can't bound holds the piece until the next slice`() {
        val gate = PieceGate<String>()
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("s0", 500.0, 0, 0.0) { listOf(SliceEstimate(Double.POSITIVE_INFINITY, 0.0)) })
        assertNull(gate.dueAtMs)
        assertEquals(listOf("s0", "s1"), gate.offer("s1", 500.0, 100, 0.0) { emptyList() })
    }

    // -- the request's pace ---------------------------------------------------

    @Test
    fun `a speed change reaches the next piece's mode and is logged once`() {
        val live = MutableStateFlow(1f)
        val logged = ArrayList<String>()
        val pace = RequestPace(
            "pocket-tts-en-v2026_04", RenderPace.Estimate(0.43, "measured"), 1f, force = null, live = live,
            log = { logged += it.line("pocket-tts-en-v2026_04") },
        )
        assertFalse(pace.pieceMode().chunk)
        assertFalse(pace.pieceMode().chunk)
        live.value = 2f
        assertTrue(pace.pieceMode().chunk)
        assertEquals(2f, pace.rate())
        assertEquals(
            listOf(
                "pocket-tts-en-v2026_04 mode=stream rtf=0.43 (measured) speed=1.00 played=0.43 path=sliced limit=0.60 piece=0 why=keeps-up",
                "pocket-tts-en-v2026_04 mode=chunk rtf=0.43 (measured) speed=2.00 played=0.86 path=sliced limit=0.60 piece=2 why=past-limit",
            ),
            logged,
        )
    }

    @Test
    fun `without a live rate the request's holds`() {
        val pace = RequestPace("x", RenderPace.Estimate(0.43, "predicted"), 1.5f, force = null, log = {})
        assertEquals(1.5f, pace.rate())
        assertTrue(pace.pieceMode().chunk)
    }

    // -- the request's own horizon (a Stop the engine never hears about) ------

    @Test
    fun `a new request's first piece doesn't count the last request's audio as cover`() {
        var now = 0L
        val horizon = PlaybackHorizon { now * 1_000_000 }
        // The last request sent 5 s, then its client flushed it without telling the engine.
        horizon.startRequest(1f)
        horizon.onEmitted(5_000)
        now = 100
        horizon.startRequest(1f)
        assertEquals(4_900L, horizon.remainingMs())
        assertEquals(0L, horizon.requestRemainingMs())
        // So a slow first piece is held, where the stale 4.9 s would have let it go.
        val slow = listOf(SliceEstimate(2_000.0, 1_000.0))
        val gate = PieceGate<String>()
        gate.startPiece(chunk = true)
        assertEquals(emptyList<String>(), gate.offer("s0", 500.0, now, horizon.requestRemainingMs().toDouble()) { slow })
        val stale = PieceGate<String>()
        stale.startPiece(chunk = true)
        assertEquals(listOf("s0"), stale.offer("s0", 500.0, now, horizon.remainingMs().toDouble()) { slow })
    }

    @Test
    fun `this request's own audio still ahead counts, and drains faster after a speed-up`() {
        var now = 0L
        val horizon = PlaybackHorizon { now * 1_000_000 }
        horizon.startRequest(1f)
        horizon.onEmitted(2_000)
        now = 500
        assertEquals(1_500L, horizon.requestRemainingMs())
        horizon.follow(2f)
        assertEquals(750L, horizon.requestRemainingMs())
        horizon.clear()
        assertEquals(0L, horizon.requestRemainingMs())
    }
}
