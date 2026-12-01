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
 * [Toy] has the shape of `PocketEngine.synthesizeStream`: the lock taken
 * through [LockedRender.lockLoaded], audio put piece by piece under it, and
 * [LockedRender.boundary] between pieces. Each piece holds the lock until the
 * test completes its latch ([Toy.go]), so the lock can change hands only
 * through a hand-over. (Pocket itself can't render on the JVM: no ORT natives.)
 */
class LockedRenderTest {

    private val mutex = CountingMutex()
    private val lock = SynthLock(mutex)

    private inner class Toy(pieces: Int, private val perPiece: Int, buffer: Int = 1) {
        /** Piece i's work: it ends, under the lock, when go[i] completes. */
        val go = List(pieces) { CompletableDeferred<Unit>() }
        val started = AtomicInteger()
        val handOvers = AtomicInteger()
        val retakes = AtomicInteger()

        /** The boundary's wait for "nothing of the render runs" (Pocket: its decoder finished the piece). */
        var idle: suspend () -> Unit = {}

        /** Run once the render has the lock back (Pocket: the release check, noiseStd, its horizon turn). */
        var onRetaken: suspend () -> Unit = {}

        @Volatile
        var render: LockedRender<Int>? = null

        val flow: Flow<Int> = channelFlow {
            val r = LockedRender<Int>(this, channel, lock)
            render = r
            try {
                r.lockLoaded({}, { true })
                for (piece in go.indices) {
                    if (piece > 0 && r.boundary(idle, { retakes.incrementAndGet(); onRetaken() })) handOvers.incrementAndGet()
                    started.incrementAndGet()
                    repeat(perPiece) { i -> r.put(piece * perPiece + i) }
                    go[piece].await()
                }
            } catch (t: Throwable) {
                r.failed(t)
            } finally {
                r.unlock()
            }
            r.finish()
        }.flowOn(Dispatchers.Default).buffer(buffer)

        fun finishAll() = go.forEach { it.complete(Unit) }
    }

    /** Collects [toy] on Default; after [parkAt] it waits for [resume] (a closed permit, a paused article). */
    private fun kotlinx.coroutines.CoroutineScope.read(
        toy: Toy,
        received: MutableList<Int>,
        parkAt: Int? = null,
        resume: CompletableDeferred<Unit> = CompletableDeferred(),
    ) = launch(Dispatchers.Default) {
        toy.flow.collect {
            received.add(it)
            if (it == parkAt) resume.await()
        }
    }

    private fun log() = Collections.synchronizedList(ArrayList<Int>())

    @Test
    fun `with the consumer parked, another caller gets the lock only through a hand-over`() = runBlocking {
        val toy = Toy(pieces = 3, perPiece = 5)
        val received = log()
        val resume = CompletableDeferred<Unit>()
        val reading = read(toy, received, parkAt = 0, resume = resume)
        awaitTrue("the render never reached its consumer") { received.isNotEmpty() }

        // A system TTS request on the same engine: it waits while the piece runs.
        val talkBack = async(Dispatchers.Default) { lock.withLock { "spoke" } }
        delay(200)
        assertFalse("the lock changed hands inside a piece", talkBack.isCompleted)

        toy.go[0].complete(Unit) // the piece ends: the boundary hands the lock over
        assertEquals("spoke", withTimeout(5_000) { talkBack.await() })
        // release(): a blocking take of the lock from another thread, while the consumer is still parked.
        val releasing = thread { runBlocking { lock.withLock { } } }
        releasing.join(5_000)
        assertFalse("release() hung while the consumer was parked", releasing.isAlive)

        resume.complete(Unit)
        toy.finishAll()
        reading.join()
        assertEquals((0 until 15).toList(), received.toList())
        assertTrue(toy.handOvers.get() >= 1)
        assertFalse(mutex.isLocked)
    }

    @Test
    fun `a parked consumer stops the render at the boundary, without the lock`() = runBlocking {
        val toy = Toy(pieces = 4, perPiece = 5)
        val received = log()
        val resume = CompletableDeferred<Unit>()
        val reading = read(toy, received, parkAt = 0, resume = resume)
        awaitTrue("the consumer never backed up") { toy.render?.backedUp == true }
        toy.finishAll() // every piece could run now; only back-pressure stops the render
        awaitTrue("the render never let go of the lock") { !mutex.isLocked }
        delay(200)
        assertEquals("the render went on with its consumer parked", 1, toy.started.get())
        assertFalse(mutex.isLocked)

        resume.complete(Unit)
        reading.join()
        assertEquals(4, toy.started.get())
        assertEquals((0 until 20).toList(), received.toList())
    }

    @Test
    fun `a render nobody waits on keeps the lock from start to end`() = runBlocking {
        val toy = Toy(pieces = 4, perPiece = 3, buffer = 64)
        toy.finishAll()
        val received = log()
        read(toy, received).join()
        assertEquals((0 until 12).toList(), received.toList())
        assertEquals(0, toy.handOvers.get())
        assertEquals(1, mutex.lockCalls.get())
        assertFalse(mutex.isLocked)
    }

    @Test
    fun `a waiter gets the lock at the next boundary with the consumer keeping up, once the render is idle`() = runBlocking {
        val toy = Toy(pieces = 3, perPiece = 3, buffer = 64)
        val idle = CompletableDeferred<Unit>()
        toy.idle = { idle.await() }
        val received = log()
        val reading = read(toy, received)
        awaitTrue("the render never started") { toy.started.get() == 1 }
        val talkBack = async(Dispatchers.Default) { lock.withLock { toy.started.get() } }
        awaitTrue("the waiter never queued") { lock.wanted }

        toy.go[0].complete(Unit)
        delay(200)
        assertFalse("the lock went before the render was idle (a decode in flight)", talkBack.isCompleted)
        assertTrue(mutex.isLocked)

        idle.complete(Unit)
        assertEquals("the waiter ran between the pieces", 1, withTimeout(5_000) { talkBack.await() })
        toy.finishAll()
        reading.join()
        assertEquals((0 until 9).toList(), received.toList())
        assertEquals(1, toy.handOvers.get())
        assertEquals(1, toy.retakes.get())
    }

    @Test
    fun `a render waiting to take the lock back behind another holder can be cancelled`() = runBlocking {
        val toy = Toy(pieces = 3, perPiece = 3)
        val received = log()
        val resume = CompletableDeferred<Unit>()
        val reading = read(toy, received, parkAt = 0, resume = resume)
        awaitTrue("the consumer never backed up") { toy.render?.backedUp == true }
        val holding = CompletableDeferred<Unit>()
        val letGo = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            lock.withLock {
                holding.complete(Unit)
                letGo.await()
            }
        }
        toy.go[0].complete(Unit)
        withTimeout(5_000) { holding.await() }

        resume.complete(Unit) // the consumer drains: the render queues to take the lock back
        awaitTrue("the render never queued to take the lock back") { mutex.lockCalls.get() == 3 }
        reading.cancel()
        reading.join()
        letGo.complete(Unit)
        holder.join()
        assertFalse("the cancelled render left the lock held", mutex.isLocked)
        assertEquals(0, toy.retakes.get())
    }

    @Test
    fun `a release in the gap is seen once the render has the lock back`() = runBlocking {
        val toy = Toy(pieces = 3, perPiece = 3)
        var releases = 0
        toy.onRetaken = { check(releases == 0) { "released mid-synthesis" } }
        val received = log()
        val resume = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Throwable?>()
        launch(Dispatchers.Default) {
            result.complete(
                runCatching {
                    toy.flow.collect {
                        received.add(it)
                        if (it == 0) resume.await()
                    }
                }.exceptionOrNull(),
            )
        }
        awaitTrue("the consumer never backed up") { toy.render?.backedUp == true }
        toy.go[0].complete(Unit)
        awaitTrue("the render never let go of the lock") { !mutex.isLocked && toy.started.get() == 1 }
        val releasing = thread { runBlocking { lock.withLock { releases++ } } }
        releasing.join(5_000)
        assertFalse(releasing.isAlive)

        resume.complete(Unit)
        val error = withTimeout(5_000) { result.await() }
        assertEquals("released mid-synthesis", error?.message)
        // Nothing after the release; piece 0 in order (its last item can be lost to the error's cancel).
        assertEquals((0 until received.size).toList(), received.toList())
        assertTrue(received.size <= 3)
        assertFalse(mutex.isLocked)
    }

    @Test
    fun `audio put during a hand-over goes out in order and is waited for`() = runBlocking {
        val toy = Toy(pieces = 2, perPiece = 3)
        val received = log()
        val resume = CompletableDeferred<Unit>()
        val reading = read(toy, received, parkAt = 0, resume = resume)
        awaitTrue("the consumer never backed up") { toy.render?.backedUp == true }
        toy.go[0].complete(Unit)
        awaitTrue("the render never let go of the lock") { !mutex.isLocked && toy.started.get() == 1 }
        // Pocket's first-sound hold timer puts from its own coroutine, without the lock.
        toy.render!!.put(99)

        resume.complete(Unit)
        toy.finishAll()
        reading.join()
        assertEquals(listOf(0, 1, 2, 99, 3, 4, 5), received.toList())
    }

    @Test
    fun `a render waiting for its consumer can be cancelled, and leaves the lock free`() = runBlocking {
        val toy = Toy(pieces = 3, perPiece = 3)
        val reading = launch(Dispatchers.Default) { toy.flow.collect { if (it == 0) CompletableDeferred<Unit>().await() } }
        awaitTrue("the consumer never backed up") { toy.render?.backedUp == true }
        toy.finishAll()
        awaitTrue("the render never handed the lock over") { !mutex.isLocked }
        assertEquals(1, toy.started.get())
        reading.cancel()
        reading.join()
        assertFalse(mutex.isLocked)
        assertEquals("spoke", withTimeout(5_000) { lock.withLock { "spoke" } })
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
