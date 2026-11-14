package app.marmalade.tts.data

import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.PocketBundleReleases
import app.marmalade.tts.install.SpeedTier
import app.marmalade.tts.perf.EngineRecommender
import app.marmalade.tts.preprocessing.EngineProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Pocket language engines (#68) agree with every table that lists engines. */
class PocketLanguagesTest {

    @Test
    fun `Kyutai's six 6-layer languages and the two community ones, each its own engine`() {
        assertEquals(listOf("de", "fr", "es", "pt", "it", "nl", "hi", "ja"), PocketLanguages.all.map { it.code })
        assertEquals(
            listOf("de-DE", "fr-FR", "es-ES", "pt-BR", "it-IT", "nl-NL", "hi-IN", "ja-JP"),
            PocketLanguages.all.map { it.languageTag },
        )
        PocketLanguages.all.forEach { assertEquals("pocket-tts-${it.code}", it.engine) }
        assertEquals("Pocket TTS German", PocketLanguages.GERMAN.displayName)
        assertEquals("Pocket TTS Hindi", PocketLanguages.HINDI.displayName)
        assertEquals("Pocket TTS Japanese", PocketLanguages.JAPANESE.displayName)
    }

    @Test
    fun `every language offers the shared voices under its own ids, natives first`() {
        for (language in PocketLanguages.all) {
            val voices = language.voices
            assertEquals(SharedVoices.forEngine(language.engine).map { it.key }, voices.map { it.id.substringAfter(':') })
            voices.forEachIndexed { i, it ->
                assertEquals(language.engine, it.engine)
                assertEquals(language.languageTag, it.languageCode)
                assertTrue(it.id.startsWith("${language.engine}:"))
                assertEquals(i, it.sortOrder)
                // Same people, same names and credits on every engine.
                val key = it.id.substringAfter(':')
                assertEquals(PocketVoiceCatalog.creditFor(key), VoiceCredits.forVoice(it))
                assertEquals(PocketVoiceCatalog.displayNameFor(key), it.displayName)
            }
            val natives = voices.takeWhile { SharedVoices.byKey(it.id.substringAfter(':'))!!.language == language.code }
            assertEquals(voices.count { SharedVoices.byKey(it.id.substringAfter(':'))!!.language == language.code }, natives.size)
            if (language.ownVoices.isEmpty()) assertEquals("${language.engine}:alba", language.defaultVoiceId)
        }
    }

    @Test
    fun `catalog, registry, profiles and the speed model know every language`() {
        for (language in PocketLanguages.all) {
            val descriptor = EngineCatalog.byName(language.engine)
            assertNotNull(language.engine, descriptor)
            descriptor!!
            assertEquals(listOf(language.languageTag), descriptor.languageCodes)
            assertEquals(language.displayName, descriptor.displayName)
            assertEquals("${language.engine}/", descriptor.archive.archiveRoot)
            assertEquals(PocketBundleReleases.url(language.engine), descriptor.archive.url)
            assertEquals(SpeedTier.FAST, descriptor.speedTier)
            assertFalse(descriptor.developerOnly || descriptor.fdroidOnly)
            assertTrue(EngineRegistry.isSystemTtsEngine(language.engine))
            assertTrue(PocketLanguages.isPocket(language.engine))
            assertTrue(Expressiveness.appliesTo(language.engine))
            assertEquals(
                EngineRecommender.REFERENCE_COST[PocketVoiceCatalog.ENGINE],
                EngineRecommender.REFERENCE_COST[language.engine],
            )
            // No English expanders, no espeak fixups.
            val rules = EngineProfiles.defaultsFor(language.engine)
            for (english in listOf("number", "currency", "percentage", "ordinal", "time", "date", "abbreviation",
                "email", "url", "math", "ampersand", "hashtag", "heart", "number_sign", "year", "heteronym", "respell")) {
                assertFalse("${language.engine} enables $english", english in rules)
            }
        }
        assertFalse(PocketLanguages.isPocket(PocketDevVoiceCatalog.ENGINE))
    }

    @Test
    fun `decision 1 is open, so each language with a Kokoro prefers Kokoro`() {
        // #99: Kokoro (Kokoro German) until an intelligibility measurement
        // decides; flipping one is one entry in PREFERRED_ENGINE.
        for (code in listOf("de", "fr", "pt", "it")) {
            assertEquals(code, PreferredEngine.KOKORO, PocketLanguages.PREFERRED_ENGINE[code])
            assertFalse(code, PocketLanguages.prefersPocket(code))
            assertTrue(code, PocketLanguages.prefersPocket(code, mapOf(code to PreferredEngine.POCKET)))
        }
        // No Kokoro speaks Dutch, nor Spanish since #171; English isn't a Pocket language.
        assertTrue(PocketLanguages.prefersPocket("nl"))
        assertTrue(PocketLanguages.prefersPocket("es"))
        assertTrue(PocketLanguages.prefersPocket("en"))
    }

    @Test
    fun `Hindi and Japanese lead with their own consented voices, with their own credits`() {
        // The ids #171's Kokoro retirements point at: never rename a key.
        assertEquals(
            listOf("pocket-tts-hi:rasa_female", "pocket-tts-hi:rasa_male"),
            PocketLanguages.HINDI.voices.take(2).map { it.id },
        )
        assertEquals(
            listOf("kurage", "mahiro", "ei", "ritsu", "fm44", "matsukaze").map { "pocket-tts-ja:$it" },
            PocketLanguages.JAPANESE.voices.take(6).map { it.id },
        )
        assertEquals("pocket-tts-hi:rasa_female", PocketLanguages.HINDI.defaultVoiceId)
        assertEquals("pocket-tts-ja:kurage", PocketLanguages.JAPANESE.defaultVoiceId)
        // Hadou's licence bans religious use: not offered until Max decides.
        assertFalse(PocketLanguages.JAPANESE.voiceKeys.any { it == "hadou" })
        for (language in listOf(PocketLanguages.HINDI, PocketLanguages.JAPANESE)) {
            // No VCTK retirements (they never had them); only their own exclusions (#206).
            assertEquals(language.excludedVoices.associate { language.voiceId(it.key) to language.voiceId(it.replacement) }, language.retiredVoices)
            assertEquals(language.defaultVoiceKey, PocketLanguages.defaultVoiceKeyFor(language.engine))
            for (own in language.ownVoices) {
                val voice = language.voices.single { it.id == language.voiceId(own.key) }
                assertNotNull(voice.id, VoiceCredits.forVoice(voice)?.source)
                assertEquals(own.displayName, voice.displayName)
            }
            // The shared voices too (#175), but not Alba (pending Max) nor the other language's own.
            val excluded = PocketLanguages.excludedKeys(language.engine)
            assertTrue(VoiceLibraryData.voices.filter { it.key !in excluded }.all { language.voiceId(it.key) in language.voices.map { v -> v.id } })
            assertFalse("alba" in language.voiceKeys)
        }
        assertFalse("kurage" in PocketLanguages.HINDI.voiceKeys)
        assertFalse("rasa_female" in PocketVoiceCatalog.voices.map { it.id.substringAfter(':') })
        assertEquals("Rasa (AI4Bharat), via Indic Tiny TTS", VoiceCredits.forVoice(PocketLanguages.HINDI.voices[0])?.source)
        assertEquals("CC BY 4.0", VoiceCredits.forVoice(PocketLanguages.JAPANESE.voices[0])?.license)
        assertEquals("alba", PocketLanguages.defaultVoiceKeyFor(PocketVoiceCatalog.ENGINE))
    }

    @Test
    fun `every Pocket bundle points at the staged shared-voice release and Hindi and Japanese prefer their own Pocket`() {
        for (root in listOf("pocket-tts-en") + PocketLanguages.all.map { it.engine }) {
            val release = PocketBundleReleases.byRoot.getValue(root)
            assertEquals(
                "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/${PocketBundleReleases.TAG}/${release.file}",
                PocketBundleReleases.url(root),
            )
            assertEquals(64, release.sha256.length)
            assertTrue(root, release.installedSizeBytes > release.sizeBytes)
        }
        assertEquals(PocketBundleReleases.url("pocket-tts-en"), EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!.archive.url)
        for (language in listOf(PocketLanguages.HINDI, PocketLanguages.JAPANESE)) {
            // No Kokoro row: a language missing from PREFERRED_ENGINE prefers its Pocket.
            assertTrue(PocketLanguages.prefersPocket(language.code))
        }
    }

    @Test
    fun `Pocket Hindi offers neither Jessica nor Pierre and moves each to a voice of the same gender (#206)`() {
        val hi = PocketLanguages.HINDI
        assertEquals(setOf("jessica", "pierre"), PocketLanguages.excludedKeys(hi.engine))
        assertFalse("jessica" in hi.voiceKeys)
        assertFalse("pierre" in hi.voiceKeys)
        assertEquals(hi.voiceId("camille"), allRetiredVoices[hi.voiceId("jessica")])
        assertEquals(hi.voiceId("erick"), allRetiredVoices[hi.voiceId("pierre")])
        // A woman's voice never falls back to a man's (#198), on any install.
        for (fallback in allRetirements.getValue(hi.voiceId("jessica")).fallbacks) {
            assertTrue(fallback, SharedVoices.byKey(fallback.substringAfter(':'))?.gender != "male")
        }
        assertTrue(PocketLanguages.isExcluded(hi.voiceId("jessica")))
        // Every other Pocket engine still offers both, and retires neither.
        for (engine in SharedVoices.engines - hi.engine) {
            val keys = SharedVoices.forEngine(engine).map { it.key }
            assertTrue(engine, "jessica" in keys && "pierre" in keys)
            assertFalse(engine, PocketLanguages.isExcluded("$engine:jessica"))
            assertFalse(engine, "$engine:jessica" in allRetirements)
        }
    }

    @Test
    fun `every language exclusion is a shared voice, moved to one its engine offers, of the same gender, with a latent and a reason`() {
        for (language in PocketLanguages.all) {
            for (exclusion in language.excludedVoices) {
                val voice = SharedVoices.byKey(exclusion.key)
                val replacement = SharedVoices.byKey(exclusion.replacement)
                assertNotNull(exclusion.key, voice)
                assertNotNull(exclusion.replacement, replacement)
                assertTrue(exclusion.replacement, exclusion.replacement in language.voiceKeys)
                assertEquals(exclusion.key, voice?.gender, replacement?.gender)
                assertTrue(exclusion.replacement, exclusion.replacement in PocketVoiceLatentsData.voices)
                assertTrue(exclusion.reason, Regex("#[0-9]+").containsMatchIn(exclusion.reason))
            }
        }
    }
}
