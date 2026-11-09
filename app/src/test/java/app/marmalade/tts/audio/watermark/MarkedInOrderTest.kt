package app.marmalade.tts.audio.watermark

import app.marmalade.tts.engine.MarkingDelay
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    fun `a stop mid-utterance stops the producer, clears the stage and returns`() = runBlocking {
        val exec = Executors.newSingleThreadExecutor()
        try {
            var stage: WatermarkStage<Int>? = null
            val emitted = AtomicInteger()
            val stopped = IllegalStateException("audioAvailable refused: client stopped")
            val thrown = runCatching {
                markedInOrder(
                    stage = { ready -> WatermarkStage<Int>(24_000, PhaseMark(480), exec, 0, 24_000, onReady = ready).also { stage = it } },
                    produce = { emit ->
                        while (true) {
                            emit(ShortArray(2_400), emitted.incrementAndGet())
                            delay(5) // the engine renders on
                        }
                    },
                    consume = { _, tag, _ -> if (tag >= 3) throw stopped },
                )
            }.exceptionOrNull()
            // Coroutines may hand back a copy (stack-trace recovery): compare the message.
            assertEquals(stopped.message, thrown?.message)
            val after = emitted.get()
            delay(100)
            assertEquals("the producer stopped", after, emitted.get())
            exec.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(stage!!.idle)
            assertEquals(0, stage!!.queuedFrames)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `cancelled while waiting for a marked window, it returns and clears the stage`() = runBlocking {
        val never = Executor { } // the marker never gets to it
        var stage: WatermarkStage<Int>? = null
        val job = launch(Dispatchers.Default) {
            markedInOrder(
                stage = { ready -> WatermarkStage<Int>(24_000, PhaseMark(480), never, 0, 24_000, onReady = ready).also { stage = it } },
                produce = { emit -> emit(ShortArray(2_400), 0) },
                consume = { _, _, _ -> },
            )
        }
        delay(100)
        assertTrue(job.isActive)
        withTimeout(5_000) { job.cancelAndJoin() }
        assertEquals(0, stage!!.queuedFrames)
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
