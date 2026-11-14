package app.marmalade.tts.data

import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `the set is the offered voices, minus config_json's withheld Pocket voices and the explicit exclusions`() {
        // Once #205 retires a withheld voice from the catalogs, nothing here changes.
        val offered = EngineCatalog.all.filter { !it.developerOnly && !it.fdroidOnly }.map { it.name }.toSet()
        val pocket = PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }
        val withheld = pocket.filter { it.id.substringAfter(':') in withheldKeys() }.map { it.id }
        assertTrue("config.json withholds voices the catalogs still offer", withheld.isNotEmpty())
        val packs = VitsVoiceCatalog.voices.filter { voice ->
            VitsVoiceCatalog.packIdOf(voice.id).let { it !in VoiceSampleSet.EXCLUDED_PACKS && it?.let(VoicePackCatalog::byId)?.released == true }
        }
        val expected = (
            KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices + KokoroGermanVoiceCatalog.voices + pocket + packs
            ).map { it.id }.filter {
            it.substringBefore(':') in offered && it !in withheld && it !in VoiceSampleSet.EXCLUDED
        }
        val ids = VoiceSampleSet.voices.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(expected.toSet(), ids.toSet())

        val engines = VoiceSampleSet.voices.map { it.engine }.toSet()
        assertTrue(KittenDirectVoiceCatalog.ENGINE in engines)
        assertTrue(PocketLanguages.all.all { it.engine in engines })
        assertTrue("the developer twin previews live", PocketDevVoiceCatalog.ENGINE !in engines)
        // Released packs only, and not Jenny (Dioco): Chaowen.
        assertEquals(setOf("zh-chaowen-medium"), VoiceSampleSet.voices.mapNotNull { VitsVoiceCatalog.packIdOf(it.id) }.toSet())
        assertTrue(VoiceSampleSet.EXCLUDED_PACKS.keys.all { VoicePackCatalog.byId(it)?.released == true })
    }

    @Test
    fun `a file name is the voice key made file-safe`() {
        assertEquals("pocket-tts-es/mary.opus", VoiceSampleSet.fileFor("pocket-tts-es:mary"))
        assertEquals("vits-marmalade-v1/kk-issai-high_1.opus", VoiceSampleSet.fileFor("vits-marmalade-v1:kk-issai-high#1"))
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
