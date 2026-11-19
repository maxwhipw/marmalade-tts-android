package app.marmalade.tts.engine.vits

import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the `model.onnx.json` parse against the REAL configs of the catalog's
 * packs (checked in under `app/src/test/resources/vits/`): the grapheme
 * `uk-ukrainian_tts-medium` and the pinyin `zh-chaowen-medium`.
 *
 * Worth testing: every number here is fed straight into the model's `scales`
 * tensor or decides the output sample rate, and a silently wrong field yields
 * audio that plays at the wrong speed or pitch rather than an error.
 *
 * Robolectric because [VitsPackConfig] parses with `org.json`, which throws
 * "stub!" on a plain JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VitsPackConfigTest {

    @Test
    fun aSingleSpeakerConfigHasNoSpeakerIdMap() {
        val config = VitsTestFixtures.config("zh-chaowen-medium")
        assertFalse("single-speaker pack must not request a sid input", config.isMultiSpeaker)
        assertEquals(emptyMap<String, Int>(), config.speakerIdMap)
    }

    @Test
    fun theCatalogsSpeakerSidsMatchTheRealCheckpoints() {
        // The catalog's curated speaker list and the downloaded checkpoint are
        // separate artefacts. A wrong sid here renders a different speaker than
        // the label promises, with no error anywhere — this is the only check
        // that can catch it without a device.
        for (packId in listOf("uk-ukrainian_tts-medium")) {
            val config = VitsTestFixtures.config(packId)
            val pack = checkNotNull(VoicePackCatalog.byId(packId)) { "no catalog pack $packId" }
            assertEquals(
                "$packId: catalog declares ${pack.speakers.size} speakers, " +
                    "checkpoint has ${config.numSpeakers}",
                config.numSpeakers,
                pack.speakers.size,
            )
            assertEquals(
                "$packId: catalog sids must be exactly the checkpoint's speaker_id_map values",
                config.speakerIdMap.values.sorted(),
                pack.speakers.map { it.sid }.sorted(),
            )
        }
    }

    @Test
    fun everyMultiSpeakerCatalogPackHasACheckedInConfigAndViceVersa() {
        // Guards the test above from silently covering nothing: a new
        // multi-speaker pack without a fixture would skip the sid check.
        val declared = VoicePackCatalog.forEngine(VoicePackCatalog.VITS_MARMALADE_ENGINE)
            .filter { it.speakers.isNotEmpty() }
            .map { it.id }
        assertEquals(listOf("uk-ukrainian_tts-medium"), declared)
    }

    @Test
    fun phonemeTypeIsReadFromTheConfig() {
        assertEquals(
            VitsPhonemeType.TEXT,
            VitsTestFixtures.config("uk-ukrainian_tts-medium").phonemeType,
        )
        assertEquals(
            VitsPhonemeType.PINYIN,
            VitsTestFixtures.config("zh-chaowen-medium").phonemeType,
        )
    }

    @Test
    fun anEspeakPackIsRejected() {
        // #235: espeak left the app, so an espeak pack (`"espeak"` spelled
        // out, or no `phoneme_type` at all, upstream's default) has no
        // frontend. Reading its IPA ids any other way would render noise.
        val text = VitsTestFixtures.configJson("uk-ukrainian_tts-medium")
        val variants = mapOf(
            "spelled out" to text.replace("\"phoneme_type\": \"text\"", "\"phoneme_type\": \"espeak\""),
            "empty" to text.replace("\"phoneme_type\": \"text\"", "\"phoneme_type\": \"\""),
            "absent" to text.replace("\"phoneme_type\": \"text\",", ""),
        )
        for ((label, json) in variants) {
            assertTrue("$label: fixture edit must take", json != text)
            val error = runCatching { VitsPackConfig.parse(json, origin = "packs/e") }.exceptionOrNull()
            assertTrue("$label: expected IllegalStateException, got $error", error is IllegalStateException)
            assertTrue(
                "$label: message should name espeak, was '${error?.message}'",
                error?.message?.contains("'espeak'") == true,
            )
        }
    }

    @Test
    fun parsesTheRealGraphemeUkrainianConfig() {
        val config = VitsTestFixtures.config("uk-ukrainian_tts-medium")

        assertEquals(22_050, config.sampleRate)
        assertEquals(0.667f, config.noiseScale, 1e-6f)
        assertEquals(1.0f, config.lengthScale, 1e-6f)
        assertEquals(0.8f, config.noiseW, 1e-6f)
        assertEquals("uk_UA", config.languageCode)
        assertEquals("ukrainian_tts", config.dataset)
        assertEquals(3, config.numSpeakers)
        assertTrue("a 3-speaker pack must request a sid input", config.isMultiSpeaker)
        assertEquals(mapOf("lada" to 0, "mykyta" to 1, "tetiana" to 2), config.speakerIdMap)
        // The three wrapping markers the encoder needs, by value.
        assertEquals(listOf(1), config.phonemeIdMap["^"])
        assertEquals(listOf(0), config.phonemeIdMap["_"])
        assertEquals(listOf(2), config.phonemeIdMap["$"])
        // A grapheme map is small: Ukrainian letters + punctuation, no IPA.
        assertEquals(49, config.phonemeIdMap.size)
        assertTrue(
            "a grapheme map must carry punctuation as its own entries",
            config.phonemeIdMap.containsKey("!") && config.phonemeIdMap.containsKey(","),
        )
    }

    @Test
    fun parsesTheRealPinyinChaowenConfig() {
        val config = VitsTestFixtures.config("zh-chaowen-medium")

        assertEquals(VitsPhonemeType.PINYIN, config.phonemeType)
        assertEquals(22_050, config.sampleRate)
        assertEquals(1, config.numSpeakers)
        assertEquals("zh_CN", config.languageCode)
        // Initials, finals, tones 1-5 and punctuation, each a whole-token key.
        assertEquals(85, config.phonemeIdMap.size)
        assertEquals(listOf(18), config.phonemeIdMap["zh"])
        assertEquals(listOf(46), config.phonemeIdMap["iang"])
        assertEquals(listOf(3), config.phonemeIdMap[PinyinUnit.ZERO_INITIAL])
        assertEquals(listOf(68), config.phonemeIdMap["5"])
    }

    @Test
    fun anUnknownPhonemeTypeIsRejectedRatherThanDefaulted() {
        // Reading the ids some other way would feed them into a table they
        // don't belong to: no error, pure noise.
        val doctored = VitsTestFixtures.configJson("uk-ukrainian_tts-medium")
            .replace("\"phoneme_type\": \"text\"", "\"phoneme_type\": \"runes\"")
        val error = runCatching { VitsPackConfig.parse(doctored, origin = "packs/w") }
            .exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "message should name the offending value, was '${error?.message}'",
            error?.message?.contains("runes") == true,
        )
    }

    @Test
    fun malformedJsonFailsWithTheOffendingOrigin() {
        val error = runCatching { VitsPackConfig.parse("{not json", origin = "packs/x") }
            .exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "message should name the origin, was '${error?.message}'",
            error?.message?.contains("packs/x") == true,
        )
    }

    @Test
    fun aConfigMissingTheWrappingMarkersIsRejected() {
        // A phoneme map without `_` would silently encode without pad
        // interspersal — audio would come out as noise, so this must fail loud.
        val stripped = VitsTestFixtures.configJson("uk-ukrainian_tts-medium")
            .replace("\"_\": [\n      0\n    ],", "")
        assertTrue("fixture edit must take", "\"_\"" !in stripped)
        val error = runCatching { VitsPackConfig.parse(stripped, origin = "packs/y") }
            .exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }

    @Test
    fun aConfigMissingARequiredSectionIsRejected() {
        val error = runCatching {
            VitsPackConfig.parse("""{"audio": {"sample_rate": 16000}}""", origin = "packs/z")
        }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }
}
