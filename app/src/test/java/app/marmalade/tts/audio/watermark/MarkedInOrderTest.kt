package app.marmalade.tts.audio.watermark

import app.marmalade.tts.engine.MarkingDelay
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MarkedInOrderTest {

    @Test
    fun `everything produced arrives marked and in order, with marking on its own thread`() = runBlocking {
        val exec = Executors.newSingleThreadExecutor()
        try {
            val mark = PhaseMark(480)
            val pieces = List(12) { i -> ShortArray(1_000 + 997 * i) { (i % 50).toShort() } }
            val got = ArrayList<Triple<ShortArray, Int, Boolean>>()
            markedInOrder(
                stage = { ready -> WatermarkStage(24_000, mark, exec, minWindowFrames = 0, maxWindowFrames = 4_000, onReady = ready) },
                produce = { emit ->
                    pieces.forEachIndexed { i, pcm ->
                        emit(pcm, i)
                        delay(1) // the engine renders the next piece meanwhile
                    }
                },
                consume = { pcm, tag, first -> got += Triple(pcm, tag, first) },
            )
            val x = pieces.flatMap { it.toList() }.toShortArray()
            assertArrayEquals(PhaseMark.expected(x, 480), got.flatMap { it.first.toList() }.toShortArray())
            assertEquals(pieces.indices.toList(), got.map { it.second }.distinct())
            // Exactly one first part per piece, at its start.
            assertEquals(pieces.size, got.count { it.third })
            assertTrue(mark.windows.all { it.frames <= 4_000 })
        } finally {
            exec.shutdown()
        }
    }

    @Test
    fun `the producer keeps feeding the marker while the consumer is blocked`() = runBlocking {
        // System TTS's audioAvailable blocks while ~0.5 s waits to play; the
        // next pieces must reach the marker meanwhile, not after it returns.
        val exec = Executors.newSingleThreadExecutor()
        try {
            val allMarked = CountDownLatch(1)
            val mark = PhaseMark(480)
            var blockedOnce = false
            markedInOrder(
                stage = { ready ->
                    WatermarkStage(24_000, { w: WatermarkWindows.Window -> mark(w).also { if (w.start + w.frames == 3_000L) allMarked.countDown() } },
                        exec, minWindowFrames = 0, maxWindowFrames = 24_000, onReady = ready)
                },
                produce = { emit ->
                    repeat(3) {
                        emit(ShortArray(1_000), it)
                        delay(50) // the engine renders the next piece
                    }
                },
                consume = { _, _, _ ->
                    if (!blockedOnce) {
                        blockedOnce = true
                        // Blocking, like audioAvailable: nothing else runs on this thread.
                        assertTrue("later pieces were marked while the consumer blocked", allMarked.await(5, TimeUnit.SECONDS))
                    }
                },
            )
        } finally {
            exec.shutdown()
        }
    }

    @Test
    fun `the producer runs with the marking delay while marking, and without one when not`() = runBlocking {
        val exec = Executors.newSingleThreadExecutor()
        try {
            val seen = ArrayList<Long?>()
            markedInOrder(
                stage = { ready -> WatermarkStage<Int>(24_000, PhaseMark(480), exec, 0, 24_000, onReady = ready) },
                produce = { emit ->
                    seen += currentCoroutineContext()[MarkingDelay]?.ms?.invoke()
                    emit(ShortArray(100), 0)
                },
                consume = { _, _, _ -> },
                delayMs = { 230L },
            )
            markedInOrder<Int>(
                stage = { null },
                produce = { emit ->
                    seen += currentCoroutineContext()[MarkingDelay]?.ms?.invoke()
                    emit(ShortArray(100), 0)
                },
                consume = { _, _, _ -> },
                delayMs = { 230L },
            )
            assertEquals(listOf<Long?>(230L, null), seen)
        } finally {
            exec.shutdown()
        }
    }

    @Test
    fun `no stage passes audio straight through`() = runBlocking {
        val got = ArrayList<ShortArray>()
        val pcm = ShortArray(10) { it.toShort() }
        markedInOrder<Unit>(stage = { null }, produce = { emit -> emit(pcm, Unit) }, consume = { p, _, first ->
            assertTrue(first)
            got += p
        })
        assertArrayEquals(pcm, got.single())
    }

    @Test
    fun `a producer failure reaches the caller`() = runBlocking {
        val exec = Executors.newSingleThreadExecutor()
        try {
            markedInOrder(
                stage = { ready -> WatermarkStage<Int>(24_000, PhaseMark(480), exec, 0, 24_000, onReady = ready) },
                produce = { emit ->
                    emit(ShortArray(100), 0)
                    throw IllegalStateException("engine died")
                },
                consume = { _, _, _ -> },
            )
            fail("no exception")
        } catch (e: IllegalStateException) {
            assertEquals("engine died", e.message)
        } finally {
            exec.shutdown()
        }
    }
}
