package app.marmalade.tts.data

import app.marmalade.tts.engine.pocket.PocketVoiceGainData
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The audition samples in the APK (#204) cover every voice a user is
 * offered, each saying exactly its preview line. A new voice, a changed line
 * or name, or a stale file fails here: re-run `scripts/voice-samples/`.
 * Robolectric for org.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceSamplesTest {

    private val dir = File("src/main/assets/${VoiceSampleSet.ASSET_DIR}")
    private val manifest by lazy { VoiceSampleManifest.parse(File(dir, "manifest.json").readText()) }

    @Test
    fun `every offered voice has exactly one sample, of its preview line`() {
        val voices = VoiceSampleSet.voices.associateBy { it.id }
        assertEquals(emptySet<String>(), voices.keys - manifest.keys)
        assertEquals(emptySet<String>(), manifest.keys - voices.keys)
        for ((id, sample) in manifest) {
            assertEquals(id, PreviewLines.lineFor(voices.getValue(id)), sample.text)
            assertEquals(id, VoiceSampleSet.fileFor(id), sample.file)
        }
    }

    @Test
    fun `every file is there, unchanged, and short`() {
        for (sample in manifest.values) {
            val bytes = File(dir, sample.file).readBytes()
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(sample.voiceId, sample.sha256, sha)
            assertTrue("${sample.voiceId}: ${sample.durationMs} ms", sample.durationMs in 500..6_000)
        }
        val files = dir.walkTopDown().filter { it.isFile && it.extension == "opus" }.map { it.relativeTo(dir).path }.toSet()
        assertEquals("no stray files", manifest.values.map { it.file }.toSet(), files)
    }

    /**
     * #330: the #204 clips played at the cloned recording's own level, 10–15 LU under live speech. Each now carries
     * the gain that brings it, through the app's playback chain, to the level live Pocket speech is solved at.
     * Fails once `gains.py` moves the target, or a clip arrives without its gain: run `render.py level`.
     */
    @Test
    fun `every sample plays at live speech's level`() {
        val json = JSONObject(File(dir, "manifest.json").readText())
        assertEquals("render.py level", PocketVoiceGainData.TARGET_LUFS.toDouble(), json.getJSONObject("level").getDouble("targetLufs"), 1e-6)
        val samples = json.getJSONObject("samples")
        for (id in samples.keys()) {
            val s = samples.getJSONObject(id)
            assertTrue("$id has no gainDb: render.py level", s.has("gainDb"))
            assertEquals(id, PocketVoiceGainData.TARGET_LUFS.toDouble(), s.getDouble("lufsPlayed"), 0.2)
            assertEquals(id, s.getDouble("gainDb").toFloat(), manifest.getValue(id).gainDb)
        }
    }

    @Test
    fun `a sample's gain is found by its asset path`() {
        val json = """{"version": 1, "samples": {"x:a": {"file": "x/a.opus", "text": "Hi.", "sha256": "00", "durationMs": 900, "gainDb": 4.5},
            |"x:b": {"file": "x/b.opus", "text": "Hi.", "sha256": "00", "durationMs": 900}}}""".trimMargin()
        val samples = VoiceSamples { json }
        assertEquals(4.5f, samples.gainDbOf("voice-samples/x/a.opus"))
        assertEquals("no gain in the manifest: as encoded", 0f, samples.gainDbOf("voice-samples/x/b.opus"))
        assertEquals(0f, samples.gainDbOf("voice-samples/x/c.opus"))
    }

    @Test
    fun `the set is the offered voices, minus config_json's withheld Pocket voices and the explicit exclusions`() {
        // Once #205 retires a withheld voice from the catalogs, nothing here changes.
        val offered = EngineCatalog.all.filter { !it.developerOnly && !it.fdroidOnly }.map { it.name }.toSet()
        val pocket = PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }
        val withheld = pocket.filter { it.id.substringAfter(':') in withheldKeys() }.map { it.id }
        assertTrue("config.json withholds voices the catalogs still offer", withheld.isNotEmpty())
        val packs = VitsVoiceCatalog.voices.filter { voice ->
            VitsVoiceCatalog.packIdOf(voice.id).let { it?.let(VoicePackCatalog::byId)?.released == true }
        }
        val expected = (pocket + packs).map { it.id }.filter {
            it.substringBefore(':') in offered && it !in withheld && it !in VoiceSampleSet.EXCLUDED &&
                !HiddenLanguages.hidesVoice(it)
        }
        val ids = VoiceSampleSet.voices.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(expected.toSet(), ids.toSet())

        val engines = VoiceSampleSet.voices.map { it.engine }.toSet()
        assertTrue(PocketVoiceCatalog.ENGINE in engines)
        // Every language but Hindi, whose only voices are withheld until #200 (#259), and Spanish, whose two voices
        // preview live until #384 renders them (Javier renamed in #381, Chujus's gain changed in #385).
        assertEquals(
            PocketLanguages.all.map { it.engine } - PocketLanguages.HINDI.engine - PocketLanguages.SPANISH.engine,
            PocketLanguages.all.map { it.engine }.filter { it in engines },
        )
        assertTrue("small Pocket previews live", SmallPocket.ENGINE !in engines)
        // Released packs only: Chaowen, hidden with Chinese for now (#264), so none.
        assertEquals(emptySet<String>(), VoiceSampleSet.voices.mapNotNull { VitsVoiceCatalog.packIdOf(it.id) }.toSet())
    }

    @Test
    fun `a file name is the voice key made file-safe`() {
        assertEquals("pocket-tts-es/rita.opus", VoiceSampleSet.fileFor("pocket-tts-es:rita"))
        assertEquals("vits-marmalade-v1/uk-ukrainian_tts-medium_1.opus", VoiceSampleSet.fileFor("vits-marmalade-v1:uk-ukrainian_tts-medium#1"))
    }

    @Test
    fun `a sample counts only for the text it says`() = runTest {
        val json = """{"version": 1, "samples": {"x:a": {"file": "x/a.opus", "text": "Hello, I'm A.", "sha256": "00", "durationMs": 900}}}"""
        val samples = VoiceSamples { json }
        assertEquals("voice-samples/x/a.opus", samples.find("x:a", "Hello, I'm A."))
        assertNull(samples.find("x:a", "Hello, I'm B."))
        assertNull(samples.find("x:b", "Hello, I'm A."))
        assertNull("no manifest: every preview is live", VoiceSamples { null }.find("x:a", "Hello, I'm A."))
    }

    /** `scripts/voice-library/config.json`'s `withheld` keys (#203), read as SharedVoicesTest does. */
    private fun withheldKeys(): Set<String> = Regex(""""([a-z0-9_]+)": "[^"]*"""")
        .findAll(File("../scripts/voice-library/config.json").readText().substringAfter("\"withheld\": {").substringBefore("}"))
        .mapTo(HashSet()) { it.groupValues[1] }
}
