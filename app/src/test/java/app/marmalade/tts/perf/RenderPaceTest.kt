package app.marmalade.tts.perf

import app.marmalade.tts.ui.screen.FakeSettings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The pace chunk mode decides on, with [SpeedGuess] off (#145). */
class RenderPaceTest {

    private val kitten = "kitten-direct-v0_8"

    @Test
    fun `without guesses an unused engine has no pace, so chunk mode takes the static rule`() = runTest {
        val settings = FakeSettings(initialId = "$kitten:Bella")

        assertNull(RenderPace.estimate(settings, kitten, guesses = false))
    }

    @Test
    fun `without guesses a measured RTF still sets the pace`() = runTest {
        val settings = FakeSettings(initialId = "$kitten:Bella")
        settings.setEngineRtfForTest(kitten, 0.43)

        assertEquals(RenderPace.Estimate(0.43, "measured"), RenderPace.estimate(settings, kitten, guesses = false))
    }
}
