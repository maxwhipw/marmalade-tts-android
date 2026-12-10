package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceSampleSet
import app.marmalade.tts.data.canSpeakOnDisk
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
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
 * #241: the app distributes no cloning capability, so Pocket speaks only the
 * APK's precomputed voices. A download from before engines release v35 (its
 * own WAVs and `.emb`s, and `mimi_encoder`) speaks nothing until updated, and
 * no download holding an encoder loads.
 *
 * Issue #44: a request for a voice the install can't speak renders with the
 * default voice instead of failing, and only speakable voices are listed.
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineInstallCheckTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}")

    @Before
    fun layOut() {
        layOutV35(dir)
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun engine() = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore))

    @Test
    fun `a v35 download is installed`() {
        assertTrue(engine().isInstalled())
    }

    @Test
    fun `a v34 download, with its encoder, clips and embeddings, speaks nothing`() {
        dir.deleteRecursively()
        layOutV34(dir)
        assertFalse(engine().isInstalled())
        assertEquals(emptySet<String>(), engine().installedVoiceKeys())
    }

    @Test
    fun `an encoder graph in the directory or named by bundle json refuses the download`() {
        File(dir, "mimi_encoder.onnx").writeText("x")
        assertFalse(engine().isInstalled())
        File(dir, "mimi_encoder.onnx").delete()
        assertTrue(engine().isInstalled())
        val bundle = File(dir, "bundle.json")
        bundle.writeText(bundle.readText().replace("\"onnx_files\": {", "\"onnx_files\": {\"mimi_encoder\": \"enc.onnx\", "))
        assertFalse(engine().isInstalled())
    }

    @Test
    fun `a clip or embedding on disk is not a voice`() {
        // Only a voice with a shared latent speaks: nothing turns a WAV into a
        // voice any more, nor reads a download's embedding.
        File(dir, "voices").mkdirs()
        File(dir, "voices/withdrawn.wav").writeText("x")
        File(dir, "voice_cache").mkdirs()
        File(dir, "voice_cache/gone.emb").writeText("x")
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:withdrawn"))
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:gone"))
        assertFalse("withdrawn" in engine().installedVoiceKeys())
    }

    @Test
    fun `a present voice renders with itself, a retired one as its replacement`() {
        val engine = engine()
        assertEquals("ramone", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:ramone"))
        // #276: Javert is withheld, so English Pocket speaks a request for him as its first man, Alba.
        assertEquals("alba", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:javert"))
        // #160: Azelma and Fantine are never spoken; Kathleen takes them (Mary until #269).
        assertEquals("kathleen", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:azelma"))
        assertEquals("kathleen", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:fantine"))
        assertEquals("alba", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:marius"))
        // #269: Mary and Stephen left the library; a raw request for them speaks their replacements.
        assertEquals("kathleen", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:mary"))
        assertEquals("alba", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:stephen"))
    }

    @Test
    fun `a Pocket language maps retired voices too`() {
        val german = "pocket-tts-de"
        val dir = File(ctx.filesDir, "engines/$german")
        try {
            layOutV35(dir)
            val settings = SettingsRepository(NoOpPreferencesDataStore)
            // Kathleen is English Pocket's alone (#259), and German offers no woman in 2.0.0 (#261): its default.
            assertEquals("thorsten", PocketEngine(ctx, settings, german).voiceToRender("$german:eponine"))
            // And a voice of another language, as the retirement that moves its aliases (#259).
            assertEquals("thorsten", PocketEngine(ctx, settings, german).voiceToRender("$german:kathleen"))
            // And a German voice German holds back for now (#261).
            assertEquals("thorsten", PocketEngine(ctx, settings, german).voiceToRender("$german:kerstin"))
            assertEquals("thorsten", PocketEngine(ctx, settings, german).voiceToRender("$german:ramone"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Japanese on the fine-tune speaks its four voices and maps the rest`() {
        val japanese = PocketLanguages.JAPANESE.engine
        val dir = File(ctx.filesDir, "engines/$japanese")
        try {
            layOutV35(dir)
            val engine = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore), japanese)
            // #275: the fine-tune was trained on four; 2.0.0 offers three (#385 held Matsukaze).
            for (key in listOf("mahiro", "kurage", "ei")) {
                assertTrue(key, key in engine.installedVoiceKeys())
                assertEquals(key, engine.voiceToRender("$japanese:$key"))
            }
            // FM44 (#274) and Matsukaze (#385) are withheld: with no man left, a man moves to the default,
            // Mahiro, as Ritsu, withheld, and another language's woman do.
            assertEquals("mahiro", engine.voiceToRender("$japanese:fm44"))
            assertEquals("mahiro", engine.voiceToRender("$japanese:matsukaze"))
            assertEquals("mahiro", engine.voiceToRender("$japanese:ritsu"))
            assertEquals("mahiro", engine.voiceToRender("$japanese:kathleen"))
        } finally {
            dir.deleteRecursively()
        }
    }
}

/**
 * A v34 download in [dir], as 1.3.x installed it: the graphs with
 * `mimi_encoder`, reference WAVs and prepared embeddings, no speaker projection.
 */
private fun layOutV34(dir: File) {
    File(dir, "voices").mkdirs()
    File(dir, "voice_cache").mkdirs()
    for (name in listOf("tokenizer.model", "bos_before_voice.npy")) File(dir, name).writeText("x")
    for (g in listOf("text_conditioner", "mimi_encoder", "mimi_decoder", "flow_lm_main_int8", "flow_lm_flow")) File(dir, "$g.onnx").writeText("x")
    File(dir, "bundle.json").writeText(
        """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
           "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
           "predefined_voices": ["alba", "mary", "javert"],
           "onnx_files": {"text_conditioner": "text_conditioner.onnx", "mimi_encoder": "mimi_encoder.onnx",
           "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
           "flow_lm_flow": "flow_lm_flow.onnx"},
           "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
    )
    File(dir, "voices/alba.wav").writeText("x")
    for (v in listOf("alba", "mary", "javert")) File(dir, "voice_cache/$v.emb").writeText("x")
}

/**
 * #203: a download from engines release v35 carries no voices and no encoder,
 * only the speaker projection that turns the APK's shared latents into its
 * voices. It counts as installed, and every offered voice with a latent is
 * there.
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineSharedLatentsInstallCheckTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val engineName = "pocket-tts-fr"
    private val dir = File(ctx.filesDir, "engines/$engineName")

    @Before
    fun layOutV35Bundle() {
        layOutV35(dir)
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun engine() = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore), engineName)

    @Test
    fun `a download with no voices of its own is installed and speaks the APK's`() {
        val engine = engine()
        assertTrue(engine.isInstalled())
        val offered = PocketVoiceFiles.offeredKeys(engineName)
        assertEquals(offered.filterTo(HashSet()) { it in PocketVoiceLatentsData.voices }, engine.installedVoiceKeys())
        assertEquals("estelle", engine.voiceToRender("$engineName:estelle"))
        // Kathleen is English Pocket's (#259): French speaks a request for her with its first woman.
        assertFalse("kathleen" in engine.installedVoiceKeys())
        assertEquals("estelle", engine.voiceToRender("$engineName:kathleen"))
    }

    @Test
    fun `a preview of any sampled voice plays its sample`() {
        // NarratorResolver plays a voice's audition sample (#204) only when
        // canSpeakOnDisk and its engine's isInstalled() both say so.
        val engine = engine()
        val sampled = VoiceSampleSet.voices.filter { it.engine == engineName }.map { it.id }
        assertTrue(sampled.isNotEmpty())
        for (id in sampled) assertTrue(id, canSpeakOnDisk(ctx.filesDir, id) && engine.isInstalled())
        // A voice French no longer offers has a latent too, but isn't one to move an alias onto (#259).
        assertFalse(canSpeakOnDisk(ctx.filesDir, "$engineName:kathleen"))
    }

    @Test
    fun `without its projection it is not installed`() {
        File(dir, PocketVoiceLatents.PROJECTION).delete()
        assertFalse(engine().isInstalled())
        assertEquals(emptySet<String>(), engine().installedVoiceKeys())
    }
}

/** A v35 download in [dir]: graphs, tokenizer and the speaker projection, no voices, no encoder (#203). */
private fun layOutV35(dir: File) {
    dir.mkdirs()
    for (name in listOf("tokenizer.model", "bos_before_voice.npy")) File(dir, name).writeText("x")
    for (g in listOf("text_conditioner", "mimi_decoder", "flow_lm_main_int8", "flow_lm_flow")) File(dir, "$g.onnx").writeText("x")
    File(dir, "bundle.json").writeText(
        """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
           "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
           "speaker_projection": "speaker_proj.npy",
           "onnx_files": {"text_conditioner": "text_conditioner.onnx",
           "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
           "flow_lm_flow": "flow_lm_flow.onnx"},
           "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
    )
    File(dir, PocketVoiceLatents.PROJECTION).writeBytes(PocketVoiceLatentsTest.npy(intArrayOf(32, 1024), FloatArray(32 * 1024)))
}

/**
 * #253: the six share-alike voices (Camille, Jessica, Pierre, Anil, Simla,
 * ARTUR) left the app before any release, with no replacement named. A
 * saved default voice or alias on one of them (test phones, rc builds) has
 * no row after the reseed, and renders with its engine's default voice
 * ([PocketLanguages.defaultVoiceKeyFor]: Alba for English, a language's
 * featured or first voice).
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineRemovedVoiceTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val engines = listOf(PocketVoiceCatalog.ENGINE, PocketLanguages.FRENCH.engine, PocketLanguages.JAPANESE.engine)
    private val removed = listOf("camille", "jessica", "pierre", "anil", "simla", "artur_g0911")

    @Before
    fun layOut() {
        engines.forEach { layOutV35(File(ctx.filesDir, "engines/$it").apply { mkdirs() }) }
    }

    @After
    fun cleanUp() {
        engines.forEach { File(ctx.filesDir, "engines/$it").deleteRecursively() }
    }

    @Test
    fun `a saved voice that left the app renders as its engine's default`() {
        for (name in engines) {
            val engine = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore), name)
            val default = PocketLanguages.defaultVoiceKeyFor(name)
            assertTrue(name, default in engine.installedVoiceKeys())
            for (key in removed) {
                assertFalse("$name:$key", key in engine.installedVoiceKeys())
                assertEquals("$name:$key", default, engine.voiceToRender("$name:$key"))
            }
        }
    }
}
