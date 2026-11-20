package app.marmalade.tts.install

import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsTest
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The installer's Pocket layout check (#203, #241): a v35 download (no
 * voices, no encoder, the speaker projection for the APK's shared latents)
 * verifies; a v34-style one (its own voices and encoder) can't speak.
 * Robolectric for the real org.json that bundle.json is read with.
 */
@RunWith(RobolectricTestRunner::class)
class PocketLayoutTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var fetcher: FakeHttpFetcher
    private lateinit var installer: TestInstaller

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        fetcher = FakeHttpFetcher()
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)
    }

    private fun french(layout: Map<String, ByteArray>): EngineDescriptor {
        val bytes = buildArchive(layout, ROOT)
        val url = "https://test/pocket-tts-fr-${sha256Hex(bytes).take(8)}.tar.bz2"
        fetcher.payloads[url] = bytes
        val base = EngineCatalog.byName("pocket-tts-fr")!!
        return base.copy(
            archive = EngineArchive(url = url, sha256 = sha256Hex(bytes), sizeBytes = bytes.size.toLong(), archiveRoot = ROOT),
            downloadSizeBytes = bytes.size.toLong(),
        )
    }

    private fun common(encoder: Boolean): Map<String, ByteArray> {
        val onnx = buildString {
            append(""""text_conditioner": "text_conditioner.onnx", "mimi_decoder": "mimi_decoder.onnx", """)
            append(""""flow_lm_main": "flow_lm_main.onnx", "flow_lm_flow": "flow_lm_flow.onnx"""")
            if (encoder) append(""", "mimi_encoder": "mimi_encoder.onnx"""")
        }
        return mapOf(
            "tokenizer.model" to "x".toByteArray(),
            "bos_before_voice.npy" to "x".toByteArray(),
            "text_conditioner.onnx" to "x".toByteArray(),
            "mimi_decoder.onnx" to "x".toByteArray(),
            "flow_lm_flow.onnx" to "x".toByteArray(),
            "flow_lm_main.onnx" to ByteArray(2 * 1024 * 1024),
        ) + (if (encoder) mapOf("mimi_encoder.onnx" to "x".toByteArray()) else emptyMap()) + mapOf(
            "bundle.json" to """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                "conditioning_dim": $DIM, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                ${if (encoder) "\"predefined_voices\": [\"alba\", \"mary\"]," else "\"speaker_projection\": \"speaker_proj.npy\","}
                "onnx_files": {$onnx}, "flow_lm_state_manifest": [], "mimi_state_manifest": []}""".toByteArray(),
        )
    }

    private val projection = PocketVoiceLatentsTest.npy(intArrayOf(PocketVoiceLatents.DIM, DIM), FloatArray(PocketVoiceLatents.DIM * DIM))

    @Test
    fun aV35DownloadWithNoVoicesOrEncoderIsInstalled() = runTest {
        val v35 = french(common(encoder = false) + (PocketVoiceLatents.PROJECTION to projection))
        assertEquals(Result.success(Unit), installer.install(v35) {})
        assertEquals(InstallState.Installed, installer.verifyAgainst(v35))
    }

    @Test
    fun aV35DownloadWithADamagedProjectionIsCorrupt() = runTest {
        val v35 = french(common(encoder = false) + (PocketVoiceLatents.PROJECTION to projection))
        installer.install(v35) {}
        val file = File(filesDir, "engines/pocket-tts-fr/${PocketVoiceLatents.PROJECTION}")
        file.writeBytes(file.readBytes().copyOf(file.length().toInt() - 4))
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(v35))
    }

    @Test
    fun aV35DownloadWithoutItsProjectionIsCorrupt() = runTest {
        val v35 = french(common(encoder = false) + (PocketVoiceLatents.PROJECTION to projection))
        installer.install(v35) {}
        File(filesDir, "engines/pocket-tts-fr/${PocketVoiceLatents.PROJECTION}").delete()
        assertEquals("no default voice to speak with", InstallState.Corrupt, installer.verifyAgainst(v35))
    }

    @Test
    fun anOlderDownloadWithItsOwnVoicesAndEncoderCantSpeak() = runTest {
        // #241: the app reads no voice a download carries and loads no
        // download holding an encoder. Such an archive fails its install's
        // layout check; on disk as the current catalog entry it is Corrupt
        // (from an older entry, an update that must be taken: EngineInstallerTest).
        val emb = java.nio.ByteBuffer.allocate(4 + 2 * DIM * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(2).array()
        val layout = common(encoder = true) + mapOf("voices/alba.wav" to "RIFF".toByteArray(), "voice_cache/mary.emb" to emb)
        val v34 = french(layout)
        assertTrue(installer.install(v34) {}.isFailure)
        val dir = File(filesDir, "engines/pocket-tts-fr")
        for ((name, bytes) in layout) File(dir, name).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        assertEquals(InstallState.Corrupt, installer.verifyAgainst(v34))
    }

    private companion object {
        const val ROOT = "pocket-tts-fr/"
        const val DIM = 4
    }
}
