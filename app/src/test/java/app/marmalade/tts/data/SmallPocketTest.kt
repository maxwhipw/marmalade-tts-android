package app.marmalade.tts.data

import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.pocket.PocketBundle
import app.marmalade.tts.engine.pocket.PocketCacheShapes
import app.marmalade.tts.engine.pocket.PocketMimiBatch
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.install.EngineCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Small Pocket (#219): the size is one value, the engine reads every size's
 * differences from its download's bundle.json, and the engine stays a
 * developer-mode, F-Droid-only extra.
 */
@RunWith(RobolectricTestRunner::class)
class SmallPocketTest {

    /** The bundle.json build_small_bundles.py wrote for each size (test resources). */
    private fun bundle(size: String) = PocketBundle.load(File("src/test/resources/small-pocket/$size-bundle.json"))

    @Test
    fun `each size's bundle carries its own width, state layout and pocket-tts 4x stop rule`() {
        val expected = mapOf("18m" to Triple(512, 8, 33), "7m" to Triple(224, 2, 33), "2m" to Triple(112, 1, 17))
        for ((size, want) in expected) {
            val (width, kvHeads, mimiSlots) = want
            val b = bundle(size)
            assertEquals(size, width, b.conditioningDim)
            assertEquals(size, 64, b.flowConditioningDim)
            assertEquals(size, -1f, b.eosThreshold)
            assertEquals(size, 6, b.minFramesBeforeEos)
            assertFalse(size, b.padWithSpacesForShortInputs)
            assertNull("$size: no voice encoder", b.onnxFiles.mimiEncoder)
            assertEquals(size, 16, b.flowLmStateManifest.size)
            assertEquals(size, kvHeads.toLong(), b.flowLmStateManifest.first { it.shape.size == 5 }.shape[3])
            assertEquals(size, 1000, PocketCacheShapes.flowRows(b.flowLmStateManifest))
            assertEquals(size, mimiSlots, b.mimiStateManifest.size)
            assertEquals(size, 2, b.mimiRingAxis)
            assertEquals("$size: full-size exact decode batches", 46, PocketMimiBatch.maxExactBatch(PocketMimiBatch.ringCapacity(b.mimiStateManifest, b.mimiRingAxis)))
        }
    }

    @Test
    fun `a 100M bundle without the new keys keeps today's values`() {
        val json = File("src/test/resources/small-pocket/7m-bundle.json").readText()
            .replace(Regex(""""(flow_conditioning_dim|eos_threshold|min_frames_before_eos|mimi_ring_axis)": [^,]+,"""), "")
        val file = File.createTempFile("bundle", ".json").apply { writeText(json); deleteOnExit() }
        val b = PocketBundle.load(file)
        assertEquals(b.conditioningDim, b.flowConditioningDim)
        assertEquals(-4f, b.eosThreshold)
        assertEquals(0, b.minFramesBeforeEos)
        assertEquals(PocketBundle.MIMI_RING_AXIS, b.mimiRingAxis)
    }

    @Test
    fun `the catalog downloads the size SIZE names, 7M until Max picks`() {
        assertEquals("7m", SmallPocket.SIZE)
        val d = EngineCatalog.byName(SmallPocket.ENGINE)!!
        val size = SmallPocket.size
        assertTrue(d.archive.url.endsWith("/${size.file}"))
        assertEquals(size.sha256, d.archive.sha256)
        assertEquals(size.sizeBytes, d.archive.sizeBytes)
        assertEquals(size.sizeBytes, d.downloadSizeBytes)
        assertEquals(size.installedSizeBytes, d.installedSizeBytes)
        assertEquals("pocket-tts-en-small-${size.key}/", d.archive.archiveRoot)
        assertEquals(size.speedTier, d.speedTier)
    }

    @Test
    fun `every size is a complete download entry named by its key`() {
        assertEquals(setOf("18m", "7m", "2m"), SmallPocket.SIZES.keys)
        for ((key, size) in SmallPocket.SIZES) {
            assertEquals(key, size.key)
            assertEquals("pocket-tts-en-small-$key-v2026_11.tar.gz", size.file)
            assertTrue(key, size.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(key, size.sizeBytes in 1 until size.installedSizeBytes)
        }
        assertEquals("every archive differs", 3, SmallPocket.SIZES.values.map { it.sha256 }.toSet().size)
    }

    @Test
    fun `it stays out of the Play build, system TTS and the ordinary lists`() {
        val d = EngineCatalog.byName(SmallPocket.ENGINE)!!
        assertTrue(d.developerOnly)
        assertTrue(d.fdroidOnly)
        assertFalse(d.isRecommended)
        assertFalse(EngineCatalog.visibleTo(showDeveloper = true, flavor = "play").any { it.name == SmallPocket.ENGINE })
        assertFalse(EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").any { it.name == SmallPocket.ENGINE })
        assertTrue(EngineCatalog.visibleTo(showDeveloper = true, flavor = "fdroid").any { it.name == SmallPocket.ENGINE })
        assertTrue(SmallPocket.ENGINE in EngineRegistry.ENGINE_NAMES)
        assertFalse(EngineRegistry.isSystemTtsEngine(SmallPocket.ENGINE))
        assertFalse("not a Pocket engine routing ranks", PocketLanguages.isPocket(SmallPocket.ENGINE))
    }

    @Test
    fun `its voices are English Pocket's that have a shared latent, under its own ids`() {
        val english = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') }
        val keys = SmallPocket.voices.map { it.id.substringAfter(':') }
        assertEquals(english.filter { it in PocketVoiceLatentsData.voices }, keys)
        assertTrue("alba" in keys && "mary" in keys)
        assertTrue(SmallPocket.voices.all { it.engine == SmallPocket.ENGINE && it.id.startsWith("${SmallPocket.ENGINE}:") })
        assertEquals(PocketVoiceCatalog.voices.first { it.id.endsWith(":mary") }.displayName,
            SmallPocket.voices.first { it.id.endsWith(":mary") }.displayName)
    }

    @Test
    fun `English Pocket's retired voices retire here too`() {
        assertEquals(SmallPocket.voiceId("alba"), SmallPocket.retiredVoices[SmallPocket.voiceId("marius")])
        assertEquals(SmallPocket.voiceId("mary"), SmallPocket.retiredVoices[SmallPocket.voiceId("azelma")])
        assertTrue(SmallPocket.voiceId("marius") in allRetirements)
        assertEquals(SmallPocket.voiceId("alba"), allRetiredVoices[SmallPocket.voiceId("marius")])
    }

    @Test
    fun `its sampler reads the expressiveness setting, as every Pocket does`() {
        assertTrue(Expressiveness.appliesTo(SmallPocket.ENGINE))
    }
}
