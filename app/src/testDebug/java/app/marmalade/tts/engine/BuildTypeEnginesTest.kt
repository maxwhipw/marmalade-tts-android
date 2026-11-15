package app.marmalade.tts.engine

import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.allRetirements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #9's debug-only engine seam. Both streaming prototypes are retired
 * (Kitten in #10, Kokoro in #13 "E": the shipped engines stream themselves),
 * so the debug build lists none and moves what pointed at them. Kokoro
 * itself is retired since #209, so the Kokoro prototype's voices land on
 * Kokoro ids that its voice retirements then move on.
 */
class BuildTypeEnginesTest {

    private val retiredKokoro = "kokoro-stream-dev"

    @Test
    fun `the debug build lists no extra engines`() {
        assertEquals(emptyList<String>(), BuildTypeEngines.names)
        assertEquals(emptyList<Any>(), BuildTypeEngines.voices)
        assertEquals(emptySet<TtsEngine>(), BuildTypeEngineModule.engines())
    }

    @Test
    fun `the retired stream engines no longer route or list`() {
        for (name in listOf(retiredKokoro, "kitten-stream-dev")) {
            assertFalse(name in EngineRegistry.ENGINE_NAMES)
            assertNull(BuildTypeEngines.displayName(name))
            assertNull(BuildTypeEngines.voiceLabel(name, "af_heart"))
        }
    }

    @Test
    fun `the Kokoro stream engine retires onto Kokoro's ids, which retire onward`() {
        assertEquals(mapOf(retiredKokoro to RetiredKokoro.ENGINE), BuildTypeEngines.retiredEngines)
        for ((retired, target) in BuildTypeEngines.retiredEngines) {
            assertFalse("$target no longer routes (#209)", target in EngineRegistry.ENGINE_NAMES)
            assertTrue("$target's voices retire onward", "$target:af_heart" in allRetirements)
            assertFalse("$retired is not listed any more", retired in BuildTypeEngines.names)
        }
    }
}
