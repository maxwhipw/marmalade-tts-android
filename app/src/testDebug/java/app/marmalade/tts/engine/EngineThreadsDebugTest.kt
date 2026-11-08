package app.marmalade.tts.engine

import app.marmalade.tts.perf.CpuClusterDetector
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #157: debug builds take the bench driver's `threads` knob; without it, auto. */
class EngineThreadsDebugTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `the debug knob file overrides the thread count`() {
        val filesDir = tempFolder.newFolder()
        File(filesDir, "dev").mkdirs()
        File(filesDir, "dev/engine-knobs.properties").writeText("${EngineThreads.KNOB}=3\n")
        assertEquals(3, EngineThreads.forLoad(filesDir, "test"))
    }

    @Test
    fun `without the knob file it is the autodetect`() {
        assertEquals(CpuClusterDetector.detectPerfCoreCount(), EngineThreads.forLoad(tempFolder.newFolder(), "test"))
    }
}
