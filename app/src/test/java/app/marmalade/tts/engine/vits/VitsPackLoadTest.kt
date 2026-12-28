package app.marmalade.tts.engine.vits

import ai.onnxruntime.OrtEnvironment
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.engine.ShadowOrtEnvironment
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #443 2-7: with two packs on disk, the voice about to speak decides which
 * one is loaded and whether the engine is warm for it. The engine can't load
 * on the JVM (no ORT natives), so the packs are junk files: which one it
 * tries is what its failure names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, instrumentedPackages = ["ai.onnxruntime"], shadows = [ShadowOrtEnvironment::class])
class VitsPackLoadTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val engine = VitsDirectEngine(ctx)
    private val packs = listOf("uk-ukrainian_tts-medium", "zh-chaowen-medium").onEach { pack ->
        File(ctx.filesDir, "engines/${VitsDirectEngine.ENGINE_NAME}/packs/$pack").apply { mkdirs() }.let {
            File(it, "model.onnx").writeText("x")
            File(it, "model.onnx.json").writeText("x")
        }
    }

    @After
    fun cleanUp() {
        File(ctx.filesDir, "engines").deleteRecursively()
    }

    private fun voiceIn(pack: String) =
        "${VitsDirectEngine.ENGINE_NAME}:" + app.marmalade.tts.install.VoicePackCatalog.voicesForEngine(VitsDirectEngine.ENGINE_NAME).first { it.packId == pack }.voiceKey

    @Test
    fun `loading for a voice loads its own pack, not the first installed one`() {
        assertTrue(engine.installedPackIds().containsAll(packs))
        for (pack in packs) {
            val failed = runCatching { engine.ensureModelLoaded(voiceIn(pack)) }.exceptionOrNull()
            assertTrue("loaded for a voice in $pack: ${failed?.message}", failed?.message.orEmpty().contains("'$pack'"))
        }
    }

    @Test
    fun `another pack in memory doesn't count as this voice's`() {
        // Loaded marker and one resident pack, without a session.
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        fun blank(type: Class<*>) = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type)
        fun field(name: String) = VitsDirectEngine::class.java.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val loaded = field("loaded").get(engine) as MutableMap<String, Any>
        loaded[packs[0]] = blank(Class.forName("${VitsDirectEngine::class.java.name}\$LoadedPack"))
        field("env").set(engine, blank(OrtEnvironment::class.java))

        assertTrue(engine.isLoaded(voiceIn(packs[0])))
        assertFalse(engine.isLoaded(voiceIn(packs[1])))
        assertTrue("the engine itself is loaded", engine.isLoaded())
    }
}
