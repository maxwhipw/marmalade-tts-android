package app.marmalade.tts.service

import android.speech.tts.TextToSpeech
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.isVoiceReleased
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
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

    private val vits = VitsVoiceCatalog.ENGINE
    /** A voice of another engine for a language: a cloud row (Venice's hosted Kokoro). */
    private val cloud = CloudApiVoiceCatalog.ENGINE
    /** An English voice of an engine other than Pocket. */
    private val otherEnglish = voice("$cloud:venice:tts-kokoro:af_bella", cloud, "en-US")

    // -- code normalisation ------------------------------------------------

    @Test
    fun `language codes normalise from both ISO2 and ISO3`() {
        assertEquals("ja", TtsLocales.toIso2Language("ja"))
        assertEquals("ja", TtsLocales.toIso2Language("jpn"))
        assertEquals("es", TtsLocales.toIso2Language("SPA"))
        assertEquals("en", TtsLocales.toIso2Language("eng"))
        // Bulgarian is a known code shape though no voice speaks it since
        // #209, so it normalises rather than dropping. Availability still
        // gates on an installed voice (below).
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
        val catalog = PocketVoiceCatalog.voices +
            PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices
        val tags = catalog.filter { isVoiceReleased(it) }.map { it.languageCode }.distinct()
        for (tag in tags) {
            val (lang, region) = tag.split('-')
            val iso3 = TtsLocales.iso3TripleFor(tag)
            assertNotNull("$tag has no ISO-639-3 mapping", iso3)
            assertEquals(tag, TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability(lang, region, listOf(tag)))
            assertEquals(tag, TextToSpeech.LANG_COUNTRY_AVAILABLE, TtsLocales.availability(iso3!![0], iso3[1], listOf(tag)))
        }
        // The catalog does reach beyond US English.
        assertTrue(tags.containsAll(listOf("en-US", "de-DE", "nl-NL", "pt-BR", "zh-CN")))
    }

    @Test
    fun `with no voice installed english is missing data`() {
        // A fresh install: the APK carries no voice (#112).
        assertEquals(TextToSpeech.LANG_MISSING_DATA, TtsLocales.availability("eng", "USA", emptyList()))
        assertEquals(TextToSpeech.LANG_MISSING_DATA, TtsLocales.availability("en", null, emptyList()))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, TtsLocales.availability("jpn", "JPN", emptyList()))
    }

    @Test
    fun `without the baseline english is available only through a voice of its own`() {
        // #351 M1: only cloud primaries listed, German's: English isn't available by itself.
        assertEquals(TextToSpeech.LANG_MISSING_DATA, TtsLocales.availability("eng", "USA", listOf("de"), baseline = false))
        assertEquals(TextToSpeech.LANG_AVAILABLE, TtsLocales.availability("deu", "DEU", listOf("de"), baseline = false))
        // An English cloud primary: English, as its own language.
        assertEquals(TextToSpeech.LANG_AVAILABLE, TtsLocales.availability("eng", "USA", listOf("en"), baseline = false))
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
        // With no German voice installed the system-TTS route reports German
        // unsupported. Bulgarian has no voice at all (Kokoro's accented
        // reading of it went with Kokoro, #209).
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            TtsLocales.availability("deu", "DEU", listOf("en-US", "ja-JP")),
        )
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, TtsLocales.availability("bul", "BGR", listOf("en-US")))
    }

    // -- default voice per locale ------------------------------------------

    @Test
    fun `English defaults to Pocket's English default ahead of another engine's voice (#171)`() {
        val pocket = PocketVoiceCatalog.ENGINE
        val voices = listOf(
            otherEnglish,
            voice("$pocket:alba", pocket, "en-US"),
            voice("$pocket:kathleen", pocket, "en-US"),
            voice("${PocketLanguages.FRENCH.engine}:estelle", PocketLanguages.FRENCH.engine, "fr-FR"),
        )
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("eng", "USA", voices)?.id)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("en", "GB", voices)?.id)
        // A Pocket voice to keep wins over the default.
        assertEquals("$pocket:alba", TtsLocales.defaultVoiceFor("en", "US", voices, preferVoiceKey = "alba")?.id)
        // No Pocket: the other engine's voice.
        assertEquals(otherEnglish.id, TtsLocales.defaultVoiceFor("en", "US", voices.filter { it.engine != pocket })?.id)
    }

    @Test
    fun `default voice prefers an exact region match`() {
        val voices = listOf(
            otherEnglish,
            voice("$cloud:venice:tts-kokoro:bf_emma", cloud, "en-GB"),
            voice("pocket-tts-ja:kurage", PocketLanguages.JAPANESE.engine, "ja-JP"),
        )
        assertEquals(
            otherEnglish.id,
            TtsLocales.defaultVoiceFor("eng", "USA", voices)?.id,
        )
        assertEquals(
            "$cloud:venice:tts-kokoro:bf_emma",
            TtsLocales.defaultVoiceFor("en", "GB", voices)?.id,
        )
        assertEquals(
            "pocket-tts-ja:kurage",
            TtsLocales.defaultVoiceFor("jpn", "JPN", voices)?.id,
        )
        // No region match → first voice of the language.
        assertEquals(
            otherEnglish.id,
            TtsLocales.defaultVoiceFor("en", "AU", voices)?.id,
        )
        assertNull(TtsLocales.defaultVoiceFor("deu", "DEU", voices))
    }

    @Test
    fun `no pack is preferred while Chinese is hidden (#264), so Chinese keeps list order`() {
        // An installed chaowen read Chinese ahead of the other voices (#173); hidden, it is never
        // advertised (MarmaladeTtsService.advertisableVoices), and Mandarin has no preferred pack.
        assertEquals(emptyMap<String, String>(), VoicePackCatalog.PREFERRED_PACK)
        val voices = listOf(
            voice("$cloud:venice:tts-kokoro:zf_xiaobei", cloud, "zh-CN"),
            voice("$vits:zh-chaowen-medium", vits, "zh-CN"),
            voice("$cloud:venice:tts-kokoro:bf_isabella", cloud, "en-GB"),
            voice("$cloud:venice:tts-kokoro:bf_emma", cloud, "en-GB"),
        )
        assertEquals("$cloud:venice:tts-kokoro:zf_xiaobei", TtsLocales.defaultVoiceFor("zho", "CHN", voices)?.id)
        // No preferred pack while Chinese is hidden (#264): every language keeps list order.
        assertEquals("$cloud:venice:tts-kokoro:bf_isabella", TtsLocales.defaultVoiceFor("en", "GB", voices)?.id)
    }

    @Test
    fun `a language's own Pocket answers for it, ahead of another engine's voice (#68)`() {
        val german = PocketLanguages.GERMAN.voices
        val french = PocketLanguages.FRENCH.voices
        val cloudFrench = voice("$cloud:venice:tts-kokoro:ff_siwis", cloud, "fr-FR")
        val voices = listOf(cloudFrench) + german + french
        // In its first voice: a speaker of the language (#175).
        assertEquals(german.first().id, TtsLocales.defaultVoiceFor("deu", "DEU", voices)?.id)
        assertEquals(french.first().id, TtsLocales.defaultVoiceFor("fr", null, voices)?.id)
        assertEquals(french[1].id, TtsLocales.defaultVoiceFor("fr", null, voices, french[1].id.substringAfter(':'))?.id)
        // Another engine's voice answers when the language's Pocket isn't installed.
        assertEquals(cloudFrench.id, TtsLocales.defaultVoiceFor("fr", "FR", voices - french.toSet())?.id)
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
    fun `Hindi and Japanese go to their own Pocket, in its first voice (#172)`() {
        val voices = PocketLanguages.HINDI.voices + PocketLanguages.JAPANESE.voices
        assertEquals("pocket-tts-hi:rasa_female", TtsLocales.defaultVoiceFor("hin", "IND", voices)?.id)
        assertEquals("pocket-tts-ja:mahiro", TtsLocales.defaultVoiceFor("ja", "JP", voices)?.id)
        // #259: no voice is offered in two languages, so neither an English voice nor a Hindi one follows its user there.
        assertEquals("pocket-tts-ja:mahiro", TtsLocales.defaultVoiceFor("ja", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-en-v2026_04:jenny"))?.id)
        assertEquals("pocket-tts-ja:mahiro", TtsLocales.defaultVoiceFor("ja", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-hi:rasa_female"))?.id)
    }

    @Test
    fun `a Hindi or Japanese voice has no twin to keep in another language`() {
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-hi:rasa_female"))
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-ja:kurage"))
        // So reading English, English Pocket doesn't jump the queue for them.
        val english = PocketVoiceCatalog.voices + otherEnglish
        assertEquals(
            TtsLocales.defaultVoiceFor("en", "US", english)?.id,
            TtsLocales.defaultVoiceFor("en", "US", english, TtsLocales.pocketVoiceKeyOf("pocket-tts-ja:kurage"))?.id,
        )
    }

    @Test
    fun `no Pocket voice has a twin to keep in another language's Pocket (#259)`() {
        val voices = PocketLanguages.GERMAN.voices
        // A Jenny user reading German gets German's usual first voice, its featured native.
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-en-v2026_04:jenny"))
        assertEquals(
            "pocket-tts-de:thorsten",
            TtsLocales.defaultVoiceFor("de", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-en-v2026_04:jenny"))?.id,
        )
        assertNull(TtsLocales.pocketVoiceKeyOf("pocket-tts-de:thorsten"))
        assertNull(TtsLocales.pocketVoiceKeyOf(otherEnglish.id))
        assertNull(TtsLocales.pocketVoiceKeyOf(null))
        // A key the catalog doesn't know (a retired voice) is kept; the language lacks it: catalog order.
        assertEquals("nobody", TtsLocales.pocketVoiceKeyOf("pocket-tts-de:nobody"))
        assertEquals("pocket-tts-de:thorsten", TtsLocales.defaultVoiceFor("de", null, voices, "nobody")?.id)
    }

    @Test
    fun `a Pocket German primary reading English gets English Pocket's default`() {
        val voices = listOf(otherEnglish) + PocketVoiceCatalog.voices
        assertEquals(
            PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            TtsLocales.defaultVoiceFor("en", null, voices, TtsLocales.pocketVoiceKeyOf("pocket-tts-de:kerstin"))?.id,
        )
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, TtsLocales.defaultVoiceFor("en", null, voices)?.id)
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
