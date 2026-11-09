package app.marmalade.tts.audio.watermark

import java.util.concurrent.Executor
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkStageTest {

    /** Runs jobs only when the test says so: a marker that takes its time. */
    private class ManualExecutor : Executor {
        val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            jobs.addLast(command)
        }
        fun runAll() {
            while (jobs.isNotEmpty()) jobs.removeFirst().run()
        }
    }

    private fun drain(stage: WatermarkStage<Int>): List<WatermarkStage.Segment<Int>> =
        generateSequence { stage.poll() }.toList()

    @Test
    fun `marks in order, cut where it went in, at 24 and 22_05 kHz`() {
        for (rate in listOf(24_000, 22_050)) repeat(10) { seed ->
            val rnd = Random(seed + rate)
            val grid = rate / 50
            val mark = PhaseMark(grid)
            val stage = WatermarkStage<Int>(rate, mark, Executor { it.run() }, minWindowFrames = 0, maxWindowFrames = rate)
            val pieces = List(25) { ShortArray(rnd.nextInt(1, rate)) { rnd.nextInt(0, 100).toShort() } }
            val out = ArrayList<WatermarkStage.Segment<Int>>()
            pieces.forEachIndexed { i, pcm ->
                stage.submit(pcm, i)
                stage.flush()
                out += drain(stage)
            }
            assertTrue(stage.idle)
            // Each piece comes back whole and in order (the direct executor marks at once).
            assertEquals(pieces.indices.toList(), out.map { it.tag })
            assertTrue(out.all { it.first })
            val x = pieces.flatMap { it.toList() }.toShortArray()
            assertArrayEquals(PhaseMark.expected(x, grid), out.flatMap { it.pcm.toList() }.toShortArray())
            assertTrue(mark.windows.all { it.frames <= rate })
        }
    }

    @Test
    fun `waits for a full window unless flushed`() {
        val mark = PhaseMark(480)
        val stage = WatermarkStage<Int>(24_000, mark, Executor { it.run() }, minWindowFrames = 6_000, maxWindowFrames = 12_000)
        repeat(10) { stage.submit(ShortArray(480), it) }
        assertNull(stage.poll())
        assertEquals(4_800, stage.queuedFrames)
        repeat(3) { stage.submit(ShortArray(480), 10 + it) }
        assertEquals(1, mark.windows.size) // 6_240 frames went at once
        assertEquals(6_240, mark.windows[0].frames)
        stage.submit(ShortArray(100), 13)
        stage.flush()
        assertEquals(2, mark.windows.size)
        assertEquals(14, drain(stage).size)
        assertTrue(stage.idle)
    }

    @Test
    fun `audio arriving while the marker is busy goes in the next window, up to the cap`() {
        val exec = ManualExecutor()
        val mark = PhaseMark(480)
        val stage = WatermarkStage<Int>(24_000, mark, exec, minWindowFrames = 0, maxWindowFrames = 24_000)
        stage.submit(ShortArray(4_000), 0)
        stage.flush()
        repeat(10) { stage.submit(ShortArray(4_000), it + 1); stage.flush() }
        assertFalse(stage.idle)
        exec.runAll()
        assertEquals(listOf(4_000, 24_000, 16_000), mark.windows.map { it.frames })
        val out = drain(stage)
        assertEquals((0..10).toList(), out.map { it.tag }.distinct())
        assertEquals(44_000, out.sumOf { it.pcm.size })
        assertTrue(stage.idle)
    }

    @Test
    fun `windows grow from the first one to the cap, and start small again after clear`() {
        val mark = PhaseMark(480)
        val stage = WatermarkStage<Int>(
            24_000, mark, Executor { it.run() }, minWindowFrames = 0, maxWindowFrames = 24_000, firstWindowFrames = 6_000,
        )
        stage.submit(ShortArray(80_000) { (it % 50).toShort() }, 0)
        stage.flush()
        // Each window is no longer than what was marked before it.
        assertEquals(listOf(6_000, 6_000, 12_000, 24_000, 24_000, 8_000), mark.windows.map { it.frames })
        assertEquals(80_000, drain(stage).sumOf { it.pcm.size })
        stage.clear()
        stage.submit(ShortArray(10_000), 1)
        stage.flush()
        assertEquals(listOf(6_000, 4_000), mark.windows.drop(6).map { it.frames })
    }

    @Test
    fun `a piece split across windows comes back in parts, the first one flagged`() {
        val exec = ManualExecutor()
        val stage = WatermarkStage<Int>(24_000, PhaseMark(480), exec, minWindowFrames = 0, maxWindowFrames = 1_000)
        stage.submit(ShortArray(2_500), 7)
        stage.flush()
        exec.jobs.removeFirst().run() // only the first 1_000 frames are marked
        val first = stage.poll()!!
        assertEquals(1_000, first.pcm.size)
        assertTrue(first.first)
        assertNull(stage.poll())
        exec.runAll()
        val rest = drain(stage)
        assertEquals(1_500, rest.sumOf { it.pcm.size })
        assertTrue(rest.none { it.first })
        assertTrue(rest.all { it.tag == 7 })
    }

    @Test
    fun `clear drops a window being marked and starts a new stream`() {
        val exec = ManualExecutor()
        val stage = WatermarkStage<Int>(24_000, PhaseMark(480), exec, minWindowFrames = 0, maxWindowFrames = 24_000)
        stage.submit(ShortArray(1_000) { 5 }, 1)
        stage.flush()
        stage.clear()
        assertTrue(stage.idle)
        exec.runAll() // the old window finishes: thrown away
        assertNull(stage.poll())
        stage.submit(ShortArray(700), 2)
        stage.flush()
        exec.runAll()
        val seg = stage.poll()!!
        assertEquals(2, seg.tag)
        // A new stream: its first sample is back at grid phase 0.
        assertArrayEquals(PhaseMark.expected(ShortArray(700), 480), seg.pcm)
    }

    @Test
    fun `skipped silence keeps the grid`() {
        val stage = WatermarkStage<Int>(24_000, PhaseMark(480), Executor { it.run() }, minWindowFrames = 0, maxWindowFrames = 24_000)
        stage.submit(ShortArray(1_000), 1)
        stage.flush()
        drain(stage)
        stage.skip(333)
        stage.submit(ShortArray(2_000), 2)
        stage.flush()
        assertArrayEquals(PhaseMark.expected(ShortArray(2_000), 480, from = 1_333), stage.poll()!!.pcm)
    }

    @Test
    fun `a failing marker lets the audio through unmarked`() {
        val log = ArrayList<String>()
        val stage = WatermarkStage<Int>(
            24_000, { throw IllegalStateException("no model") }, Executor { it.run() },
            minWindowFrames = 0, maxWindowFrames = 24_000, log = { log += it },
        )
        val pcm = ShortArray(900) { it.toShort() }
        stage.submit(pcm, 1)
        stage.flush()
        assertArrayEquals(pcm, stage.poll()!!.pcm)
        assertEquals(1, log.size)
    }

    @Test
    fun `times pieces that found nothing waiting, not ones queued behind others`() {
        val exec = ManualExecutor()
        var now = 0L
        val timed = ArrayList<Pair<Long, Long>>()
        val stage = WatermarkStage<Int>(
            24_000, PhaseMark(480), exec, minWindowFrames = 4_800, maxWindowFrames = 24_000,
            onMarked = { a, b -> timed += a to b }, clock = { now },
        )
        stage.submit(ShortArray(2_400), 0) // nothing waiting: timed
        now = 10
        stage.submit(ShortArray(2_400), 1) // behind piece 0, still unmarked: not timed
        now = 50
        exec.runAll()
        assertEquals(listOf(0L to 50L), timed)
        assertEquals(2, drain(stage).size)
        // A piece arriving while a window is being marked waits for it: timed.
        now = 100
        stage.submit(ShortArray(4_800), 2)
        now = 120
        stage.submit(ShortArray(2_400), 3)
        stage.flush()
        now = 200
        exec.runAll()
        assertEquals(listOf(0L to 50L, 100L to 200L, 120L to 200L), timed)
    }
}
