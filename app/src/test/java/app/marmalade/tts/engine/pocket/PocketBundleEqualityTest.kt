package app.marmalade.tts.engine.pocket

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #309 review: a Pocket render that lost the engine to a release while it
 * waited for its consumer loads it again and goes on only if the reload is the
 * same model, by comparing the two bundles. Robolectric, for org.json.
 */
@RunWith(RobolectricTestRunner::class)
class PocketBundleEqualityTest {

    private fun load(ringRows: Int = 250): PocketBundle {
        val f = File.createTempFile("bundle", ".json")
        try {
            f.writeText(
                """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                "predefined_voices": [], "flow_lm_state_manifest": [],
                "mimi_state_manifest": [{"index": 0, "input_name": "state_0", "output_name": "out_state_0",
                  "dtype": "float32", "fill": "zeros", "shape": [2, 1, 8, $ringRows, 64]}]}""",
            )
            return PocketBundle.load(f)
        } finally {
            f.delete()
        }
    }

    @Test
    fun `two loads of one bundle are equal`() {
        assertEquals(load(), load())
        assertEquals(load().hashCode(), load().hashCode())
    }

    @Test
    fun `a bundle with other state shapes is not equal`() {
        assertNotEquals(load(ringRows = 250), load(ringRows = 125))
    }
}
