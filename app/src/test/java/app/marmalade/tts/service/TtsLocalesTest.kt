package app.marmalade.tts.service

import android.speech.tts.TextToSpeech
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PreferredEngine
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.isVoiceReleased
import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [TtsLocales] — the shared BCP-47 ↔ framework mapping
 * behind CHECK_TTS_DATA and the service's language negotiation. These two
 * used to keep their own copies and drifted apart: the check activity
 * advertised eight non-English locales that the service then rejected.
 */
class TtsLocalesTest {

    private fun voice(id: String, engine: String, lang: String) = VoiceMeta(
        id = id,
        engine = engine,
        displayName = id.substringAfter(':'),
        languageCode = lang,
        sampleRate = 24_000,
        gender = null,
    )

    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val kitten = "kitten-direct-v0_8"

    // -- code normalisation ------------------------------------------------

    @Test
    fun `language codes normalise from both ISO2 and ISO3`() {
        assertEquals("ja", TtsLocales.toIso2Language("ja"))
        assertEquals("ja", TtsLocales.toIso2Language("jpn"))
        assertEquals("es", TtsLocales.toIso2Language("SPA"))
        assertEquals("en", TtsLocales.toIso2Language("eng"))
        // German is now a known code shape (the partial-support tier), even
        // though no trained German voice ships — so it normalises rather than
        // dropping. Availability still gates on an installed voice (below).
        assertEquals("de", TtsLocales.toIso2Language("deu"))
        assertEquals("bg", TtsLocales.toIso2Language("bul"))
        assertNull(TtsLocales.toIso2Language("xyz"))
        assertNull(TtsLocales.toIso2Language(""))
        assertNull(TtsLocales.toIso2Language(null))
    }

    @Test
    fun `region codes normalise from both ISO2 and ISO3`() {
        assertEquals("JP", TtsLocales.toIso2Region("JPN"))
        assertEquals("US", TtsLocales.toIso2Region("us"))
        // Regions we don't map pass through rather than vanishing.
        assertEquals("ZZ", TtsLocales.toIso2Region("zz"))
        assertNull(TtsLocales.toIso2Region(""))
    }

    @Test
    fun `bcp47 converts to the CHECK_TTS_DATA tag shape`() {
        assertEquals("eng-USA", TtsLocales.bcp47ToTtsTag("en-US"))
        assertEquals("por-BRA", TtsLocales.bcp47ToTtsTag("pt-BR"))
        assertNull(TtsLocales.bcp47ToTtsTag("xx-YY"))
    }

    // -- availability ------------------------------------------------------

    @Test
    fun `english is available whatever voice is installed`() {
        val japaneseOnly = listOf("ja-JP")
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            TtsLocales.availability("eng", "USA", japaneseOnly),
        )
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            TtsLocales.availability("en", "GB", japaneseOnly),
        )
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            TtsLocales.availability("en", null, japaneseOnly),
        )
    }

    @Test
    fun `an installed british voice makes en-GB a country match`() {
        // #116: the English branch counted only US as a country match, so
        // en-GB stayed LANG_AVAILABLE with Kokoro's bf_*/bm_* voices or the
        // Jenny pack installed.
        val british = listOf("en-US", "en-GB")
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability("en", "GB", british))
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability("eng", "GBR", british))
        // en-US stays the country match it always was, British voices only.
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability("eng", "USA", listOf("en-GB")))
        // Another English region with no voice of its own is language-level.
        assertEquals(TextToSpeech.LANG_AVAILABLE, TtsLocales.availability("en", "AU", british))
    }

    @Test
    fun `every language and region a listed voice carries is a country match`() {
        // Each released catalog row the system route can advertise, with
        // only that voice installed, in both the alpha-2 and the alpha-3
        // forms callers use. A newly released pack in an unmapped language
        // fails here instead of shipping as LANG_NOT_SUPPORTED.
        val catalog = KokoroDirectVoiceCatalog.voices + KokoroGermanVoiceCatalog.voices +
            KittenDirectVoiceCatalog.voices + PocketVoiceCatalog.voices +
            PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
        val tags = catalog.filter { isVoiceReleased(it) }.map { it.languageCode }.distinct()
        for (tag in tags) {
            val (lang, region) = tag.split('-')
            val iso3 = TtsLocales.iso3TripleFor(tag)
            assertNotNull("$tag has no ISO-639-3 mapping", iso3)
            assertEquals(tag, TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability(lang, region, listOf(tag)))
            assertEquals(tag, TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability(iso3!![0], iso3[1], listOf(tag)))
        }
        // The catalog does reach beyond US English and the Kokoro set.
        assertTrue(tags.containsAll(listOf("en-US", "en-GB", "de-DE", "nl-NL", "pt-BR", "zh-CN")))
    }

    @Test
    fun `with no voice installed english is missing data`() {
        // A fresh install: the APK carries no voice (#112).
        assertEquals(TextToSpeech.LANG_MISSING_DATA, TtsLocales.availability("eng", "USA", emptyList()))
        assertEquals(TextToSpeech.LANG_MISSING_DATA, TtsLocales.availability("en", null, emptyList()))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, TtsLocales.availability("jpn", "JPN", emptyList()))
    }

    @Test
    fun `installed non-english voices make their locale available`() {
        val installed = listOf("en-US", "ja-JP", "fr-FR")
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            TtsLocales.availability("jpn", "JPN", installed),
        )
        // Language matches, country doesn't — language-level answer.
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            TtsLocales.availability("fra", "CAN", installed),
        )
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            TtsLocales.availability("ja", null, installed),
        )
    }

    @Test
    fun `languages with nothing installed are not supported`() {
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            TtsLocales.availability("jpn", "JPN", listOf("en-US")),
        )
        // German is a mappable code (the partial-support tier) but has no
        // trained voice, so with no German voice installed the system-TTS
        // route reports it unsupported — the tier is reached through the
        // in-app phonemization-language picker, not framework advertising.
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            TtsLocales.availability("deu", "DEU", listOf("en-US", "ja-JP")),
        )
    }

    // -- default voice per locale ------------------------------------------

    @Test
    fun `English defaults to Pocket's English default ahead of Kitten, never Kokoro (#171)`() {
        val pocket = PocketVoiceCatalog.ENGINE
        val voices = listOf(
            voice("$kitten:Rosie", kitten, "en-US"),
            voice("$pocket:alba", pocket, "en-US"),
            voice("$pocket:mary", pocket, "en-US"),
            voice("$kokoro:ff_siwis", kokoro, "fr-FR"),
        )
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("eng", "USA", voices)?.id)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("en", "GB", voices)?.id)
        // A Pocket voice to keep wins over the default.
        assertEquals("$pocket:alba", TtsLocales.defaultVoiceFor("en", "US", voices, preferVoiceKey = "alba")?.id)
        // No Pocket: Kitten.
        assertEquals("$kitten:Rosie", TtsLocales.defaultVoiceFor("en", "US", voices.filter { it.engine != pocket })?.id)
        // The Kokoro catalog speaks no English any more.
        assertTrue(KokoroDirectVoiceCatalog.voices.none { it.languageCode.startsWith("en") })
    }

    @Test
    fun `default voice prefers kokoro and an exact region match`() {
        val voices = listOf(
            voice("$kitten:Bella", kitten, "en-US"),
            voice("$kokoro:af_bella", kokoro, "en-US"),
            voice("$kokoro:bf_emma", kokoro, "en-GB"),
            voice("$kokoro:jf_alpha", kokoro, "ja-JP"),
        )
        assertEquals(
            "$kokoro:af_bella",
            TtsLocales.defaultVoiceFor("eng", "USA", voices)?.id,
        )
        assertEquals(
            "$kokoro:bf_emma",
            TtsLocales.defaultVoiceFor("en", "GB", voices)?.id,
        )
        assertEquals(
            "$kokoro:jf_alpha",
            TtsLocales.defaultVoiceFor("jpn", "JPN", voices)?.id,
        )
        // No region match → first voice of the language, kokoro first.
        assertEquals(
            "$kokoro:af_bella",
            TtsLocales.defaultVoiceFor("en", "AU", voices)?.id,
        )
        assertNull(TtsLocales.defaultVoiceFor("deu", "DEU", voices))
    }

    @Test
    fun `an installed chaowen reads Chinese ahead of Kokoro (#173)`() {
        val vits = VitsVoiceCatalog.ENGINE
        val voices = listOf(
            voice("$kokoro:zf_xiaobei", kokoro, "zh-CN"),
            voice("$vits:zh-chaowen-medium", vits, "zh-CN"),
            voice("$vits:en-jenny_dioco-medium", vits, "en-GB"),
            voice("$kokoro:bf_emma", kokoro, "en-GB"),
        )
        assertEquals("$vits:zh-chaowen-medium", TtsLocales.defaultVoiceFor("zho", "CHN", voices)?.id)
        assertEquals("$vits:zh-chaowen-medium", TtsLocales.defaultVoiceFor("zh", null, voices)?.id)
        // Only Mandarin has a preferred pack: English keeps Kokoro first.
        assertEquals("$kokoro:bf_emma", TtsLocales.defaultVoiceFor("en", "GB", voices)?.id)
    }

    @Test
    fun `Kokoro and Kokoro German outrank a language's own Pocket while decision 1 is open (#99)`() {
        val german = PocketLanguages.GERMAN.voices
        val french = PocketLanguages.FRENCH.voices
        val voices = listOf(
            voice("$kokoro:ff_siwis", kokoro, "fr-FR"),
            voice("kokoro-de-v1_0:thorsten", "kokoro-de-v1_0", "de-DE"),
        ) + german + french
        assertEquals("kokoro-de-v1_0:thorsten", TtsLocales.defaultVoiceFor("deu", "DEU", voices)?.id)
        assertEquals("$kokoro:ff_siwis", TtsLocales.defaultVoiceFor("fr", null, voices)?.id)
        // A Pocket primary goes to Kokoro German too, as before #68.
        assertEquals("kokoro-de-v1_0:thorsten", TtsLocales.defaultVoiceFor("de", null, voices, "jenny")?.id)
        // The language's Pocket still answers when Kokoro doesn't speak it here,
        // in its first voice: a German speaker (#175).
        assertEquals(german.first().id, TtsLocales.defaultVoiceFor("de", null, german + french)?.id)
        assertEquals("pocket-tts-de:jenny", TtsLocales.defaultVoiceFor("de", null, german, "jenny")?.id)
    }

    @Test
    fun `flipped to Pocket, a language's own Pocket outranks Kokoro and Kokoro German (#68)`() {
        val pocketFirst = PocketLanguages.PREFERRED_ENGINE.mapValues { PreferredEngine.POCKET }
        val german = PocketLanguages.GERMAN.voices
        val french = PocketLanguages.FRENCH.voices
        val voices = listOf(
            voice("$kokoro:ff_siwis", kokoro, "fr-FR"),
            voice("kokoro-de-v1_0:thorsten", "kokoro-de-v1_0", "de-DE"),
        ) + german + french
        assertEquals(
            german.first().id,
            TtsLocales.defaultVoiceFor("deu", "DEU", voices, preferred = pocketFirst)?.id,
        )
        assertEquals(
            french.first().id,
            TtsLocales.defaultVoiceFor("fr", null, voices, preferred = pocketFirst)?.id,
        )
        assertEquals("pocket-tts-de:jenny", TtsLocales.defaultVoiceFor("de", null, voices, "jenny", pocketFirst)?.id)
        // Kokoro still answers a language no Pocket engine speaks, or one not installed.
        assertEquals(
            "$kokoro:ff_siwis",
            TtsLocales.defaultVoiceFor("fr", "FR", voices - french.toSet(), preferred = pocketFirst)?.id,
        )
    }

    @Test
    fun `Dutch, which only Pocket speaks, gets Pocket Dutch`() {
        // In its first voice, a Dutch speaker (#175: natives first).
        val dutch = TtsLocales.defaultVoiceFor("nld", "NLD", PocketLanguages.DUTCH.voices)!!
        assertEquals(PocketLanguages.DUTCH.voices.first().id, dutch.id)
        assertEquals("nl", SharedVoices.byKey(dutch.id.substringAfter(':'))!!.language)
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability("nld", "NLD", listOf("nl-NL")))
    }

    @Test
    fun `Hindi and Japanese go to their own Pocket ahead of Kokoro, in its first voice (#172)`() {
        val voices = listOf(
            voice("$kokoro:hf_alpha", kokoro, "hi-IN"),
            voice("$kokoro:jf_alpha", kokoro, "ja-JP"),
        ) + PocketLanguages.HINDI.voices + PocketLanguages.JAPANESE.voices
        assertEquals("pocket-tts-hi:rasa_female", TtsLocales.defaultVoiceFor("hin", "IND", voices)?.id)
        assertEquals("pocket-tts-ja:kurage", TtsLocales.defaultVoiceFor("ja", "JP", voices)?.id)
        // A shared voice follows its user there (#175); a voice only Hindi has doesn't.
        assertEquals("pocket-tts-ja:jenny", TtsLocales.defaultVoiceFor("ja", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-en-v2026_04:jenny"))?.id)
        assertEquals("pocket-tts-ja:kurage", TtsLocales.defaultVoiceFor("ja", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-hi:rasa_female"))?.id)
        // Kokoro answers when the Pocket isn't installed.
        assertEquals("$kokoro:jf_alpha", TtsLocales.defaultVoiceFor("ja", null, voices - PocketLanguages.JAPANESE.voices.toSet())?.id)
    }

    @Test
    fun `a Hindi or Japanese voice has no twin to keep in another language`() {
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-hi:rasa_female"))
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-ja:kurage"))
        // So reading English, English Pocket doesn't jump the queue for them.
        val english = PocketVoiceCatalog.voices + voice("kitten-direct-v0_8:Bella", "kitten-direct-v0_8", "en-US")
        assertEquals(
            TtsLocales.defaultVoiceFor("en", "US", english)?.id,
            TtsLocales.defaultVoiceFor("en", "US", english, TtsLocales.pocketVoiceKeyOf("pocket-tts-ja:kurage"))?.id,
        )
    }

    @Test
    fun `a Pocket voice keeps its voice in the language's Pocket`() {
        val voices = PocketLanguages.GERMAN.voices
        assertEquals(
            "pocket-tts-de:jenny",
            TtsLocales.defaultVoiceFor("de", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-en-v2026_04:jenny"))?.id,
        )
        assertEquals("jenny", TtsLocales.pocketVoiceKeyOf("pocket-tts-fr:jenny"))
        assertNull(TtsLocales.pocketVoiceKeyOf("$kokoro:af_heart"))
        assertNull(TtsLocales.pocketVoiceKeyOf(null))
        // A key the language lacks falls back to catalog order: German's featured native (#175).
        assertEquals("pocket-tts-de:thorsten", TtsLocales.defaultVoiceFor("de", null, voices, "nobody")?.id)
    }

    @Test
    fun `a Pocket German primary reading English keeps its voice in English Pocket`() {
        val voices = listOf(voice("$kitten:Rosie", kitten, "en-US")) + PocketVoiceCatalog.voices
        assertEquals(
            "${PocketVoiceCatalog.ENGINE}:jenny",
            TtsLocales.defaultVoiceFor("en", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-de:jenny"))?.id,
        )
        // With no Pocket voice to keep, English takes Pocket's English default (#171).
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("en", null, voices)?.id)
    }

    @Test
    fun `default voice falls back to a non-kokoro engine when it is all there is`() {
        val voices = listOf(voice("$kitten:Bella", kitten, "en-US"))
        assertEquals("$kitten:Bella", TtsLocales.defaultVoiceFor("eng", "USA", voices)?.id)
    }

    @Test
    fun `iso3 triple is the onGetLanguage shape`() {
        assertEquals(
            listOf("jpn", "JPN", ""),
            TtsLocales.iso3TripleFor("ja-JP")?.toList(),
        )
        assertNull(TtsLocales.iso3TripleFor("xx-YY"))
    }
}
