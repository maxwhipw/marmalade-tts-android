package app.marmalade.tts.engine

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [withLockLoaded] (#142): a release that runs while a caller waits on the lock makes it load again. */
class LoadedLockTest {

    private val lock = Mutex()
    private var loaded = false
    private var loads = 0

    private suspend fun synth(): String =
        lock.withLockLoaded({ if (!loaded) { loads++; loaded = true } }, { loaded }) { "rendered with loaded=$loaded" }

    @Test
    fun `a loaded engine renders without loading again`() = runTest {
        loaded = true
        assertEquals("rendered with loaded=true", synth())
        assertEquals(0, loads)
    }

    @Test
    fun `a caller queued behind a release loads the engine again`() = runTest {
        loaded = true
        lock.lock() // the release, holding the lock
        val queued = async(start = CoroutineStart.UNDISPATCHED) { synth() }
        assertTrue("the caller should be waiting on the lock", queued.isActive)
        loaded = false // released
        lock.unlock()
        yield()

        assertEquals("rendered with loaded=true", queued.await())
        assertEquals(1, loads)
    }
}
