package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** bundle.json's upstream text keys (#172); Robolectric, for org.json. */
@RunWith(RobolectricTestRunner::class)
class PocketBundleTextKeysTest {

    private fun load(extra: String): PocketBundle {
        val f = File.createTempFile("bundle", ".json")
        try {
            f.writeText(
                """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                "predefined_voices": [], "flow_lm_state_manifest": [], "mimi_state_manifest": [] $extra}""",
            )
            return PocketBundle.load(f)
        } finally {
            f.delete()
        }
    }

    @Test
    fun `a bundle without the keys keeps the old behaviour`() {
        val b = load("")
        assertTrue(b.appendTerminalPunctuation)
        assertTrue(b.capitalizeFirstLetter)
    }

    @Test
    fun `Hindi appends no period and Japanese capitalizes nothing`() {
        assertFalse(load(""", "append_terminal_punctuation": false""").appendTerminalPunctuation)
        val ja = load(""", "capitalize_first_letter": false, "replace_characters": {"。": "."}""")
        assertFalse(ja.capitalizeFirstLetter)
        assertEquals(mapOf('。' to "."), ja.replaceCharacters)
    }
}
