package app.marmalade.tts.engine

import app.marmalade.tts.engine.pocket.PocketTemperature
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #232: debug builds read the `temperature` knob that overrides every voice's lock; without it, none. */
class PocketTemperatureKnobDebugTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `the debug knob file sets the override`() {
        val filesDir = tempFolder.newFolder()
        File(filesDir, "dev").mkdirs()
        File(filesDir, "dev/engine-knobs.properties").writeText("${PocketTemperature.KNOB}=0.8\n")
        assertEquals(0.8f, PocketTemperature.override(EngineDevKnobs.get(filesDir, PocketTemperature.KNOB))!!, 0f)
    }

    @Test
    fun `without the knob file there is no override`() {
        assertNull(PocketTemperature.override(EngineDevKnobs.get(tempFolder.newFolder(), PocketTemperature.KNOB)))
    }
}
