package app.marmalade.tts.data

import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.install.EngineCatalog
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
    fun `Kyutai's six 6-layer languages, each its own engine`() {
        assertEquals(listOf("de", "fr", "es", "pt", "it", "nl"), PocketLanguages.all.map { it.code })
        assertEquals(
            listOf("de-DE", "fr-FR", "es-ES", "pt-BR", "it-IT", "nl-NL"),
            PocketLanguages.all.map { it.languageTag },
        )
        PocketLanguages.all.forEach { assertEquals("pocket-tts-${it.code}", it.engine) }
        assertEquals("Pocket TTS German", PocketLanguages.GERMAN.displayName)
    }

    @Test
    fun `every language offers English Pocket's voices under its own ids`() {
        val englishKeys = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') }
        for (language in PocketLanguages.all) {
            val voices = language.voices
            assertEquals(englishKeys, voices.map { it.id.substringAfter(':') })
            voices.forEach {
                assertEquals(language.engine, it.engine)
                assertEquals(language.languageTag, it.languageCode)
                assertTrue(it.id.startsWith("${language.engine}:"))
                // Same people, same credits.
                assertEquals(PocketVoiceCatalog.creditFor(it.id.substringAfter(':')), VoiceCredits.forVoice(it))
            }
            assertEquals("${language.engine}:alba", language.defaultVoiceId)
            assertEquals(PocketVoiceCatalog.voices.map { it.displayName }, voices.map { it.displayName })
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
            assertTrue(descriptor.archive.url.endsWith("/${language.engine}-v2026_10.tar.gz"))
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
                "email", "url", "math", "ampersand", "hashtag", "heart", "number_sign", "heteronym", "respell")) {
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
}
