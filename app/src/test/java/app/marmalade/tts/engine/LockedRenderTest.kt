package app.marmalade.tts.engine

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #309 H1: a render that holds an engine's synth lock must not keep it while
 * its consumer has stopped taking audio. The reader's renderer stops taking
 * audio whenever its read-ahead permit closes or the article is paused; Pocket
 * used to park in its flow's send under the lock then, so TalkBack on the same
 * engine went silent and `release()` hung until the article resumed.
 *
 * [render] has the shape of `PocketEngine.synthesizeStream`: the lock taken
 * through [LockedRender.lockLoaded], audio put piece by piece under it, a
 * hand-over check at each piece boundary. (Pocket itself can't render on the
 * JVM: no ORT natives.) The last two tests are #142's: a render queued behind a
 * release finds the engine unloaded and loads it again.
 */
class LockedRenderTest {

    private val mutex = CountingMutex()
    private val lock = SynthLock(mutex)
    private val piecesStarted = AtomicInteger()
    private val handOvers = AtomicInteger()

    private fun render(pieces: Int, perPiece: Int, buffer: Int = 1): Flow<Int> = channelFlow {
        val render = LockedRender<Int>(this, channel, lock)
        try {
            render.lockLoaded({}, { true })
            for (piece in 0 until pieces) {
                if (piece > 0 && render.shouldHandOver) {
                    handOvers.incrementAndGet()
                    render.handOver()
                }
                piecesStarted.incrementAndGet()
                repeat(perPiece) { i ->
                    delay(2) // the model's work
                    render.put(piece * perPiece + i)
                }
            }
        } finally {
            render.unlock()
        }
        render.finish()
    }.flowOn(Dispatchers.Default).buffer(buffer)

    @Test
    fun `another caller gets the lock while the consumer is parked, and the render resumes in order`() = runBlocking {
        val received = Collections.synchronizedList(ArrayList<Int>())
        val resume = CompletableDeferred<Unit>()
        val reading = launch(Dispatchers.Default) {
            render(pieces = 4, perPiece = 5).collect {
                received.add(it)
                if (it == 0) resume.await() // the permit closed / the article paused
            }
        }
        awaitTrue("the render never reached its consumer") { received.isNotEmpty() }

        // A system TTS request on the same engine.
        withTimeout(5_000) { lock.withLock { } }
        // release(): a blocking take of the lock from another thread.
        val releasing = thread { runBlocking { lock.withLock { } } }
        releasing.join(5_000)
        assertFalse("release() hung while the reader's consumer was parked", releasing.isAlive)

        resume.complete(Unit)
        reading.join()
        assertEquals((0 until 20).toList(), received.toList())
    }

    @Test
    fun `a parked consumer stops the render at a piece boundary`() = runBlocking {
        val resume = CompletableDeferred<Unit>()
        val reading = launch(Dispatchers.Default) {
            render(pieces = 6, perPiece = 5).collect { if (it == 0) resume.await() }
        }
        awaitTrue("the render never started") { piecesStarted.get() >= 1 }
        delay(300)
        val started = piecesStarted.get()
        delay(300)
        assertEquals("the render kept going with its consumer parked", started, piecesStarted.get())
        assertTrue("the render went $started pieces ahead of a parked consumer", started <= 2)
        assertFalse("the parked render still holds the lock", mutex.isLocked)

        resume.complete(Unit)
        reading.join()
        assertEquals(6, piecesStarted.get())
    }

    @Test
    fun `a render nobody waits on keeps the lock from start to end`() = runBlocking {
        val received = render(pieces = 4, perPiece = 3, buffer = 64).let { flow ->
            val out = ArrayList<Int>()
            flow.collect { out.add(it) }
            out
        }
        assertEquals((0 until 12).toList(), received)
        assertEquals(0, handOvers.get())
        assertEquals(1, mutex.lockCalls.get())
        assertFalse(mutex.isLocked)
    }

    @Test
    fun `a render waiting for its consumer can be cancelled, and leaves the lock free`() = runBlocking {
        val reading = launch(Dispatchers.Default) {
            render(pieces = 4, perPiece = 5).collect { if (it == 0) CompletableDeferred<Unit>().await() }
        }
        awaitTrue("the render never handed the lock over") { handOvers.get() >= 1 && !mutex.isLocked }
        reading.cancel()
        reading.join()
        assertFalse(mutex.isLocked)
        val other = async { withTimeout(5_000) { lock.withLock { "spoke" } } }
        assertEquals("spoke", other.await())
    }

    /**
     * #309 review: a render that fails hands what it already put to the flow before
     * the error. Rendezvous, so "handed over" means "collected": the error then
     * cancels the collector, which loses whatever its flow buffers.
     */
    @Test
    fun `a failed render hands what it put to the flow before failing`() = runBlocking {
        val received = ArrayList<Int>()
        val flow = channelFlow {
            val render = LockedRender<Int>(this, channel, lock)
            try {
                render.lockLoaded({}, { true })
                repeat(5) { render.put(it) }
                error("the model failed")
            } catch (t: Throwable) {
                render.failed(t)
            } finally {
                render.unlock()
            }
        }.flowOn(Dispatchers.Default).buffer(0)
        val error = runCatching { flow.collect { received.add(it); delay(20) } }.exceptionOrNull()
        assertEquals("the model failed", error?.message)
        // All 5 were collected, bar the last when the error's cancel lands before the
        // collector's block runs; without the hand-over the forwarder dies at once.
        assertEquals((0 until received.size).toList(), received)
        assertTrue("the render failed before handing its audio to the flow", received.size >= 4)
        assertFalse(mutex.isLocked)
    }

    /** #309 review: the async warmup tries the lock and never counts as waiting, so it can't make a render hand over. */
    @Test
    fun `tryLock never counts as wanted`() = runBlocking {
        lock.lock()
        assertFalse(lock.tryLock())
        assertFalse(lock.wanted)
        lock.unlock()
        assertTrue(lock.tryLock())
        lock.unlock()
    }

    /** Takes the lock through [LockedRender.lockLoaded] (#142), as a Pocket render does; returns `loaded` under it. */
    private suspend fun takeLoaded(state: LoadState): Boolean = coroutineScope {
        val render = LockedRender(this, Channel<Int>(), lock)
        render.lockLoaded({ if (!state.loaded) { state.loads++; state.loaded = true } }, { state.loaded })
        val loaded = state.loaded
        render.unlock()
        render.finish()
        loaded
    }

    private class LoadState(var loaded: Boolean, var loads: Int = 0)

    @Test
    fun `a loaded engine renders without loading again`() = runBlocking {
        val state = LoadState(loaded = true)
        assertTrue(takeLoaded(state))
        assertEquals(0, state.loads)
    }

    @Test
    fun `a render queued behind a release loads the engine again`() = runBlocking {
        val state = LoadState(loaded = true)
        lock.lock() // the release, holding the lock
        val queued = async(Dispatchers.Default) { takeLoaded(state) }
        awaitTrue("the render never queued on the lock") { mutex.lockCalls.get() == 2 }
        state.loaded = false // released
        lock.unlock()

        assertTrue(queued.await())
        assertEquals(1, state.loads)
    }

    private suspend fun awaitTrue(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            delay(5)
        }
    }
}
