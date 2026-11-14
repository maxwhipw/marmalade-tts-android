package app.marmalade.tts.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketDevVoiceCatalog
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
 * Issue #38: Pocket's runtime install check asks for the default voice's WAV
 * only. v27 adds five voices; when the check asked for every catalog voice, a
 * v21 install (which lacks their WAVs) reported "not installed" on the phone
 * and every Pocket alias broke until the user updated.
 *
 * Issue #44: on such an install a request for one of the missing voices
 * speaks with the default voice instead of failing, and only the voices on
 * disk are listed.
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineInstallCheckTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}")

    @Before
    fun layOutV21Bundle() {
        File(dir, "voices").mkdirs()
        for (name in listOf("tokenizer.model", "bos_before_voice.npy")) File(dir, name).writeText("x")
        val graphs = listOf("text_conditioner", "mimi_encoder", "mimi_decoder", "flow_lm_main_int8", "flow_lm_flow")
        for (g in graphs) File(dir, "$g.onnx").writeText("x")
        File(dir, "bundle.json").writeText(
            """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
               "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
               "predefined_voices": ["alba", "azelma", "eponine", "fantine", "javert", "marius"],
               "onnx_files": {"text_conditioner": "text_conditioner.onnx", "mimi_encoder": "mimi_encoder.onnx",
               "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
               "flow_lm_flow": "flow_lm_flow.onnx"},
               "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
        )
        // v21's voices: none of v27's mary, rita, stephen, ramone, jenny.
        for (v in listOf("alba", "azelma", "eponine", "fantine", "javert", "marius")) {
            File(dir, "voices/$v.wav").writeText("x")
        }
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun engine() = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore))

    @Test
    fun `a v21 install without the v27 voices still counts as installed`() {
        assertTrue(engine().isInstalled())
    }

    @Test
    fun `without the default voice's WAV it does not`() {
        File(dir, "voices/alba.wav").delete()
        assertFalse(engine().isInstalled())
    }

    @Test
    fun `the installed voices are the offered ones on disk`() {
        // marius and the VCTK three (#160) are on disk but no longer offered;
        // v27's five are offered but absent.
        assertEquals(setOf("alba", "javert"), engine().installedVoiceKeys())
    }

    @Test
    fun `a voice with only its prepared embedding counts as installed`() {
        File(dir, "voice_cache").mkdirs()
        File(dir, "voice_cache/mary.emb").writeText("x")
        assertTrue("mary" in engine().installedVoiceKeys())
    }

    @Test
    fun `a missing voice renders with the default voice, a present one with itself`() {
        val engine = engine()
        assertEquals("alba", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:mary"))
        assertEquals("alba", engine.voiceToRender("jenny"))
        assertEquals("javert", engine.voiceToRender("${PocketVoiceCatalog.ENGINE}:javert"))
    }

    @Test
    fun `a voice the catalog no longer offers renders with the default even with its files on disk`() {
        // #175: a voice that left the library stays in an older download;
        // the engine must stop speaking it.
        File(dir, "voices/withdrawn.wav").writeText("x")
        File(dir, "voice_cache").mkdirs()
        File(dir, "voice_cache/gone.emb").writeText("x")
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:withdrawn"))
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:gone"))
        assertFalse("withdrawn" in engine().installedVoiceKeys())
    }

    @Test
    fun `a retired voice renders as its replacement, or the default when the install lacks it`() {
        // v21 carries azelma's WAV but no mary: the engine never speaks Azelma
        // (#160), and with no Mary on disk it speaks the default, Alba.
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:azelma"))
        assertEquals("alba", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:marius"))
        File(dir, "voices/mary.wav").writeText("x")
        assertEquals("mary", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:azelma"))
        assertEquals("mary", engine().voiceToRender("${PocketVoiceCatalog.ENGINE}:fantine"))
    }

    @Test
    fun `a Pocket language and the developer twin map retired voices too`() {
        val german = "pocket-tts-de"
        val twin = PocketDevVoiceCatalog.ENGINE
        val dirs = listOf(german, twin).map { File(ctx.filesDir, "engines/$it/voices").apply { mkdirs() } }
        try {
            for (v in listOf("alba", "mary", "eponine")) File(dirs[0], "$v.wav").writeText("x")
            // The twin's v10 archive: alba, the VCTK three and javert, no Mary.
            for (v in listOf("alba", "eponine", "javert")) File(dirs[1], "$v.wav").writeText("x")
            val settings = SettingsRepository(NoOpPreferencesDataStore)
            assertEquals("mary", PocketEngine(ctx, settings, german).voiceToRender("$german:eponine"))
            assertEquals("alba", PocketEngine(ctx, settings, twin).voiceToRender("$twin:eponine"))
        } finally {
            dirs.forEach { it.parentFile!!.deleteRecursively() }
        }
    }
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
        assertEquals("mary", engine.voiceToRender("$engineName:mary"))
        assertEquals("estelle", engine.voiceToRender("$engineName:estelle"))
    }

    @Test
    fun `a preview of any sampled voice plays its sample`() {
        // NarratorResolver plays a voice's audition sample (#204) only when
        // canSpeakOnDisk and its engine's isInstalled() both say so.
        val engine = engine()
        val sampled = VoiceSampleSet.voices.filter { it.engine == engineName }.map { it.id }
        assertTrue(sampled.isNotEmpty())
        for (id in sampled) assertTrue(id, canSpeakOnDisk(ctx.filesDir, id) && engine.isInstalled())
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
 * #206: Pocket Hindi can't speak Jessica or Pierre, so a request naming either
 * on Hindi renders as its replacement there, not as the language's default;
 * every other language still speaks both.
 */
@RunWith(RobolectricTestRunner::class)
class PocketEngineLanguageExclusionTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val engines = listOf(PocketLanguages.HINDI.engine, PocketLanguages.FRENCH.engine)

    @Before
    fun layOut() {
        engines.forEach { layOutV35(File(ctx.filesDir, "engines/$it").apply { mkdirs() }) }
    }

    @After
    fun cleanUp() {
        engines.forEach { File(ctx.filesDir, "engines/$it").deleteRecursively() }
    }

    private fun engine(name: String) = PocketEngine(ctx, SettingsRepository(NoOpPreferencesDataStore), name)

    @Test
    fun `Hindi renders Jessica and Pierre as their replacements, French as themselves`() {
        val hi = engine(PocketLanguages.HINDI.engine)
        assertEquals("camille", hi.voiceToRender("pocket-tts-hi:jessica"))
        assertEquals("erick", hi.voiceToRender("pocket-tts-hi:pierre"))
        assertFalse("jessica" in hi.installedVoiceKeys())
        assertFalse("pierre" in hi.installedVoiceKeys())
        val fr = engine(PocketLanguages.FRENCH.engine)
        assertEquals("jessica", fr.voiceToRender("pocket-tts-fr:jessica"))
        assertEquals("pierre", fr.voiceToRender("pocket-tts-fr:pierre"))
        assertTrue("jessica" in fr.installedVoiceKeys())
    }
}
