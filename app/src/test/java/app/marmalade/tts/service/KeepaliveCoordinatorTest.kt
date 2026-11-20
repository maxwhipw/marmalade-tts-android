package app.marmalade.tts.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #240: a process start (every app update starts one since #235's
 * PackageReplacedReceiver) must not start Smart's "recently used" keepalive;
 * only Persistent comes back, and only with an engine to keep loaded. Use
 * still refreshes every mode.
 */
class KeepaliveCoordinatorTest {

    private val refreshed = mutableListOf<KeepaliveMode>()
    private var warmed = 0

    /** Runs each launch inline, so the assertions see its effects at once. */
    private fun coordinator(mode: KeepaliveMode, engineInstalled: Boolean) = KeepaliveCoordinator(
        keepaliveMode = { mode },
        refresh = { refreshed += it },
        warmInstalled = { warmed++ },
        engineInstalled = { engineInstalled },
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    @Test
    fun `a process start in Smart mode starts no keepalive`() {
        coordinator(KeepaliveMode.Smart, engineInstalled = true).onProcessStart()
        assertEquals(emptyList<KeepaliveMode>(), refreshed)
        assertEquals(0, warmed)
    }

    @Test
    fun `a process start with no engine starts no keepalive, Smart or Persistent`() {
        coordinator(KeepaliveMode.Smart, engineInstalled = false).onProcessStart()
        coordinator(KeepaliveMode.Persistent, engineInstalled = false).onProcessStart()
        assertEquals(emptyList<KeepaliveMode>(), refreshed)
        assertEquals(0, warmed)
    }

    @Test
    fun `a process start brings Persistent back and warms the engines`() {
        coordinator(KeepaliveMode.Persistent, engineInstalled = true).onProcessStart()
        assertEquals(listOf(KeepaliveMode.Persistent), refreshed)
        assertEquals(1, warmed)
    }

    @Test
    fun `a process start in Off mode does nothing`() {
        coordinator(KeepaliveMode.Off, engineInstalled = true).onProcessStart()
        assertEquals(emptyList<KeepaliveMode>(), refreshed)
    }

    @Test
    fun `use still starts Smart's countdown, as before`() {
        coordinator(KeepaliveMode.Smart, engineInstalled = true).onSynthCompleted()
        assertEquals(listOf(KeepaliveMode.Smart), refreshed)
        assertEquals(0, warmed)
    }

    @Test
    fun `the Settings toggle applies the mode it reads`() {
        coordinator(KeepaliveMode.Persistent, engineInstalled = true).applyCurrentMode()
        coordinator(KeepaliveMode.Off, engineInstalled = true).applyCurrentMode()
        assertEquals(listOf(KeepaliveMode.Persistent, KeepaliveMode.Off), refreshed)
        assertEquals(1, warmed)
    }
}
