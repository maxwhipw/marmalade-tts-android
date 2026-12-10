package app.marmalade.tts.engine.pocket

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.install.PocketBundleReleases
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The output gains (#228) were measured on the voices and downloads this
 * build ships. A new latent (a resampler change, a resync), a new download
 * or a new voice fails here until the voice roster is rerun:
 * `scripts/voice-roster/run.sh` measures the changed pairs and regenerates
 * [PocketVoiceGainData].
 */
class PocketVoiceGainTest {

    private val engines: Map<String, String> =
        (listOf(PocketVoiceCatalog.ENGINE to "pocket-tts-en") + PocketLanguages.all.map { it.engine to it.engine }).toMap()

    @Test
    fun `measured on this build's latents`() {
        val bytes = File("src/main/assets/${PocketVoiceLatentsData.ASSET}").readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("rerun scripts/voice-roster/run.sh", sha, PocketVoiceGainData.LATENTS_SHA256)
    }

    @Test
    fun `measured on this build's downloads`() {
        val expected = engines.mapValues { (_, root) -> PocketBundleReleases.byRoot.getValue(root).sha256 } +
            (SmallPocket.ENGINE to SmallPocket.size.sha256)
        assertEquals("rerun scripts/voice-roster/run.sh", expected, PocketVoiceGainData.measuredOn)
    }

    @Test
    fun `every voice with a latent has a gain on every Pocket engine`() {
        val all = engines.keys + SmallPocket.ENGINE
        assertEquals(all, PocketVoiceGainData.gainsDb.keys)
        for ((engine, gains) in PocketVoiceGainData.gainsDb) {
            assertEquals(engine, PocketVoiceLatentsData.voices.keys, gains.keys)
            for ((voice, db) in gains) assertTrue("$engine $voice $db", db in -20f..24f)   // gains.py MAX_BOOST_DB (#233)
        }
    }

    @Test
    fun `Chujus plays at Max's round-2 gentler gain on Spanish (#385)`() {
        // gains.py PICKED_GAINS_DB: 7.3 dB, not the solved 12.2, so the limiter barely works (about -18.3 LUFS).
        assertEquals(7.3f, PocketPcm.gainDbFor(PocketLanguages.SPANISH.engine, "chujus"), 0f)
    }
}
