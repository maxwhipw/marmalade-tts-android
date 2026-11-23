package app.marmalade.tts.engine.pocket

import app.marmalade.tts.engine.pocket.PocketTemperature.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** #232: each Pocket voice's locked temperature, the default without one, and the debug knob. */
class PocketTemperatureTest {

    private val locks = mapOf("alba" to 0.5f, "siwis" to 1.0f)

    @Test
    fun `a locked voice samples at its lock`() {
        assertEquals(PocketTemperature.Choice(0.5f, Source.LOCKED), PocketTemperature.forVoice("alba", locks = locks))
    }

    @Test
    fun `a voice without a lock samples at the default, 0_3`() {
        assertEquals(0.3f, PocketTemperature.DEFAULT, 0f)
        assertEquals(PocketTemperature.Choice(0.3f, Source.DEFAULT), PocketTemperature.forVoice("mary", locks = locks))
    }

    @Test
    fun `a 1_0 lock passes through unclipped`() {
        // The old slider held values to 0.2-0.7; Max allows 1.0 per voice (2026-11-21).
        val choice = PocketTemperature.forVoice("siwis", locks = locks)
        assertEquals(1.0f, choice.temperature, 0f)
        assertEquals(1.0f, choice.noiseStd, 0f)
    }

    @Test
    fun `the noise std is the square root of the temperature`() {
        assertEquals(sqrt(0.3f), PocketTemperature.forVoice("mary", locks = emptyMap()).noiseStd, 1e-6f)
        assertEquals(sqrt(0.5f), PocketTemperature.forVoice("alba", locks = locks).noiseStd, 1e-6f)
    }

    @Test
    fun `the debug knob overrides a lock and the default`() {
        assertEquals(PocketTemperature.Choice(0.9f, Source.DEBUG_KNOB), PocketTemperature.forVoice("alba", 0.9f, locks))
        assertEquals(PocketTemperature.Choice(0.9f, Source.DEBUG_KNOB), PocketTemperature.forVoice("mary", 0.9f, locks))
    }

    @Test
    fun `a usable knob is a positive number, anything else is none`() {
        assertEquals(0.45f, PocketTemperature.override("0.45")!!, 0f)
        assertEquals(1.0f, PocketTemperature.override("1.0")!!, 0f)
        for (junk in listOf(null, "", "warm", "0", "-0.3", "NaN", "Infinity")) assertNull(junk, PocketTemperature.override(junk))
    }

    @Test
    fun `the generated table holds only the four levels`() {
        // temperatures.py enforces it; this catches a hand edit.
        for ((key, level) in PocketVoiceTemperatureData.byVoice) {
            assertTrue("$key=$level", level in setOf(0.3f, 0.5f, 0.7f, 1.0f))
        }
    }
}
