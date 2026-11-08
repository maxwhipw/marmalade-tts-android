package app.marmalade.tts.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #157: threads are auto unless a usable debug knob says otherwise. */
class EngineThreadsTest {

    @Test
    fun `no knob means auto`() {
        // The release twin of EngineDevKnobs always answers null, so this is
        // what every release build (play, fdroid, the smoke rc) gets.
        assertNull(EngineThreads.override(null))
    }

    @Test
    fun `a positive whole number overrides`() {
        assertEquals(3, EngineThreads.override("3"))
    }

    @Test
    fun `junk, zero and negatives fall back to auto`() {
        for (junk in listOf("", "four", "2.5", "0", "-1")) assertNull(junk, EngineThreads.override(junk))
    }
}
