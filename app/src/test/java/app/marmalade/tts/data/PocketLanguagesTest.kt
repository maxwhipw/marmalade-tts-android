package app.marmalade.tts.data

import app.marmalade.tts.engine.EngineRegistry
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
    fun `only Japanese ends a chunk on its first EOS crossing`() {
        assertEquals(listOf("ja"), PocketLanguages.all.filter { it.endsOnFirstEos }.map { it.code })
    }

    @Test
    fun `every language offers the voices recorded in its language under its own ids`() {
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
            // #259: natives only.
            assertTrue(language.engine, voices.all { SharedVoices.byKey(it.id.substringAfter(':'))!!.language == language.code })
        }
    }

    @Test
    fun `each language's default is its featured voice, else its first in rank order (#259's interim, until #205)`() {
        assertEquals(
            mapOf(
                "de" to "thorsten", "fr" to "estelle", "es" to "rita", "pt" to "cadu", "it" to "paola",
                "nl" to "alex", "hi" to "rasa_female", "ja" to "mahiro",
            ),
            PocketLanguages.all.associate { it.code to it.defaultVoiceKey },
        )
        for (language in PocketLanguages.all) {
            assertEquals(language.defaultVoiceKey, PocketLanguages.defaultVoiceKeyFor(language.engine))
            assertEquals(language.voiceId(language.defaultVoiceKey), language.defaultVoiceId)
            VoiceLibraryData.featured[language.code]?.let { assertEquals(it, language.defaultVoiceKey) }
        }
        assertEquals("alba", PocketLanguages.defaultVoiceKeyFor(PocketVoiceCatalog.ENGINE))
        assertEquals("alba", PocketLanguages.defaultVoiceKeyFor(SmallPocket.ENGINE))
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, PocketVoiceCatalog.voiceId(PocketLanguages.defaultVoiceKeyFor(PocketVoiceCatalog.ENGINE)))
        // THE table is the mechanical rule today (featured, else first in rank): #205 replaces both with Max's picks.
        for (engine in SharedVoices.engines) {
            assertEquals(engine, SharedVoices.forEngine(engine).first().key, PocketLanguages.defaultVoiceKeyFor(engine))
        }
        assertEquals((SharedVoices.engines.map(SharedVoices::languageOf)).toSet(), PocketLanguages.DEFAULT_VOICE_KEYS.keys)
    }

    @Test
    fun `a voice an engine can't speak falls back to its own voice of the same gender, else its default (#259)`() {
        // English's defaults by gender (Max, 2026-11-27, #269): women Kathleen, men Alba.
        assertEquals(listOf("kathleen"), PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "female"))   // Jenny is withheld
        // Javert is withheld (#276); #283's seven men follow Ramone.
        assertEquals(
            listOf("alba", "ramone", "brokenhypocrite", "dwp", "greggy", "midlands_bedfordshire_dialect", "robert", "sp46", "youfied"),
            PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "male"),
        )
        // Japanese's default, Mahiro (Max, #205), leads its women.
        assertEquals("mahiro", PocketLanguages.fallbackKeysFor(PocketLanguages.JAPANESE.engine, "female").first())
        assertEquals(listOf("matsukaze"), PocketLanguages.fallbackKeysFor(PocketLanguages.JAPANESE.engine, "male"))   // FM44 is withheld (#274)
        // German offers only Thorsten in 1.4.0 (#261): no woman, so its default.
        assertEquals(listOf("thorsten"), PocketLanguages.fallbackKeysFor(PocketLanguages.GERMAN.engine, "female"))
        assertEquals(listOf("thorsten"), PocketLanguages.fallbackKeysFor(PocketLanguages.GERMAN.engine, "male"))
        // Portuguese has no woman, Italian no man: the default, for now (Portuguese: Cadu since #274 withheld Edresson).
        assertEquals(listOf("cadu"), PocketLanguages.fallbackKeysFor(PocketLanguages.PORTUGUESE.engine, "female"))
        assertEquals(listOf("paola"), PocketLanguages.fallbackKeysFor(PocketLanguages.ITALIAN.engine, "male"))
        // An unknown gender takes the default.
        assertEquals(listOf("alex"), PocketLanguages.fallbackKeysFor(PocketLanguages.DUTCH.engine, null))
        for (engine in SharedVoices.engines) {
            for (gender in listOf("female", "male", null)) {
                val offered = SharedVoices.forEngine(engine).map { it.key }
                assertTrue("$engine $gender", PocketLanguages.fallbackKeysFor(engine, gender).all { it in offered })
            }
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
        assertFalse(PocketLanguages.isPocket(SmallPocket.ENGINE))
    }

    @Test
    fun `Hindi and Japanese lead with their own consented voices, with their own credits`() {
        // The ids #171's Kokoro retirements point at: never rename a key. Withheld voices (#274: Ritsu,
        // FM44) stay in code and come back with a data flip, but no engine offers them; Hindi's Rasa stays on
        // hidden Hindi (#264), which nothing offers.
        assertEquals(
            listOf("pocket-tts-hi:rasa_female", "pocket-tts-hi:rasa_male"),
            PocketLanguages.HINDI.voices.map { it.id },
        )
        assertEquals(listOf("mahiro", "kurage", "ei", "ritsu", "fm44", "matsukaze"), PocketLanguages.JAPANESE.ownVoices.map { it.key })
        assertEquals(
            listOf("mahiro", "kurage", "ei", "matsukaze").map { "pocket-tts-ja:$it" },
            PocketLanguages.JAPANESE.voices.map { it.id },
        )
        assertEquals("pocket-tts-hi:rasa_female", PocketLanguages.HINDI.defaultVoiceId)
        assertEquals("pocket-tts-ja:mahiro", PocketLanguages.JAPANESE.defaultVoiceId)
        // Hadou's terms ban religious or political use: never offered (Max, 2026-11-21).
        assertFalse(PocketLanguages.JAPANESE.voiceKeys.any { it == "hadou" })
        for (language in listOf(PocketLanguages.HINDI, PocketLanguages.JAPANESE)) {
            // No VCTK retirements: they never had them.
            assertEquals(emptyMap<String, String>(), language.retiredVoices)
            assertEquals(language.defaultVoiceKey, PocketLanguages.defaultVoiceKeyFor(language.engine))
            val notOffered = if (language.code in HiddenLanguages.CODES) emptySet() else VoiceLibraryData.withheld
            for (own in language.ownVoices.filter { it.key !in notOffered }) {
                val voice = language.voices.single { it.id == language.voiceId(own.key) }
                assertNotNull(voice.id, VoiceCredits.forVoice(voice)?.source)
                assertEquals(own.displayName, voice.displayName)
            }
            // Only their own (#259): no library voice, not Alba, not the other language's.
            assertEquals(language.ownVoices.map { it.key } - notOffered, language.voiceKeys)
            assertFalse("alba" in language.voiceKeys)
        }
        assertFalse("kurage" in PocketLanguages.HINDI.voiceKeys)
        assertFalse("rasa_female" in PocketVoiceCatalog.voices.map { it.id.substringAfter(':') })
        assertEquals("Rasa (AI4Bharat), via Indic Tiny TTS", VoiceCredits.forVoice(PocketLanguages.HINDI.voices[0])?.source)
        assertEquals("CC BY 4.0", VoiceCredits.forVoice(PocketLanguages.JAPANESE.voices[0])?.license)
        assertEquals("alba", PocketLanguages.defaultVoiceKeyFor(PocketVoiceCatalog.ENGINE))
    }

    @Test
    fun `every Pocket bundle points at the staged shared-voice release`() {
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
    }
}
