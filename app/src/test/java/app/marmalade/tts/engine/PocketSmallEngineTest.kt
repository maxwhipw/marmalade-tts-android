package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsTest
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Small Pocket's install check (#219): any size's download counts as
 * installed with no code change, and one that holds a voice encoder never does
 * (Max on #174: no cloning ability ships with the small models).
 */
@RunWith(RobolectricTestRunner::class)
class PocketSmallEngineTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(ctx.filesDir, "engines/${SmallPocket.ENGINE}")

    /** [size]'s download as build_small_bundles.py lays it out, graphs stubbed. */
    private fun layOut(size: String) {
        dir.deleteRecursively()
        dir.mkdirs()
        val spec = File("src/test/resources/small-pocket/$size-bundle.json")
        spec.copyTo(File(dir, "bundle.json"))
        val width = Regex(""""conditioning_dim": (\d+)""").find(spec.readText())!!.groupValues[1].toInt()
        for (name in listOf("tokenizer.model", "bos_before_voice.npy", "text_conditioner.onnx", "flow_lm_flow.onnx", "mimi_decoder.onnx")) {
            File(dir, name).writeText("x")
        }
        val main = Regex(""""flow_lm_main": "([^"]+)"""").find(spec.readText())!!.groupValues[1]
        File(dir, main).writeText("x")
        File(dir, PocketVoiceLatents.PROJECTION)
            .writeBytes(PocketVoiceLatentsTest.npy(intArrayOf(PocketVoiceLatents.DIM, width), FloatArray(PocketVoiceLatents.DIM * width)))
    }

    @Before
    fun setUp() = layOut("7m")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun engine() = PocketSmallEngine(ctx, SettingsRepository(NoOpPreferencesDataStore))

    @Test
    fun `every size's download is installed and speaks the shared voices`() {
        for (size in SmallPocket.SIZES.keys) {
            layOut(size)
            assertTrue(size, engine().isInstalled())
            assertEquals(size, "mary", engine().voiceToRender(SmallPocket.voiceId("mary")))
            assertTrue(size, "alba" in engine().installedVoiceKeys())
        }
    }

    @Test
    fun `an encoder graph in the download makes it not installed`() {
        File(dir, "mimi_encoder.onnx").writeText("x")
        assertFalse(engine().isInstalled())
    }

    @Test
    fun `a bundle naming an encoder makes it not installed`() {
        val spec = File(dir, "bundle.json")
        spec.writeText(spec.readText().replace(""""onnx_files": {""", """"onnx_files": {"mimi_encoder": "voice.onnx","""))
        File(dir, "voice.onnx").writeText("x")
        assertFalse(engine().isInstalled())
    }

    @Test
    fun `English Pocket may still carry an encoder`() {
        // The guard is small Pocket's alone: a v34 English download still has one.
        val english = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore), SmallPocket.ENGINE)
        File(dir, "mimi_encoder.onnx").writeText("x")
        assertTrue(english.isInstalled())
    }
}
