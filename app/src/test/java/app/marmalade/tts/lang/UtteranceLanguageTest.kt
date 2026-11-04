package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JVM tests for the per-engine auto-detect rules the three
 * synthesis routes share. Real table off disk, same as [LangDetectorTest]
 * — a fake detector would only pin the fake.
 */
class UtteranceLanguageTest {

    private var locale: Locale = Locale.ENGLISH
    private val route = LanguageRoute(
        LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null),
    ) { locale }

    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val pocket = PocketVoiceCatalog.ENGINE

    private val bella = "kokoro-direct-v1_0:af_bella"
    private val lewis = "kokoro-direct-v1_0:bm_lewis"
    private val kittenBella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID

    private val spanish = "La descarga ha terminado y el archivo está listo para usar."
    private val english = "Your download has finished and the file is ready."

    // -- which stored values mean "detect" ----------------------------------

    @Test
    fun nullMeansDetectOnKokoroAndNowhereElse() {
        assertTrue(UtteranceLanguage.isAuto(kokoro, null))
        assertFalse("Kitten's detection is opt-in", UtteranceLanguage.isAuto(kitten, null))
        assertFalse(UtteranceLanguage.isAuto(pocket, null))
    }

    @Test
    fun theSentinelMeansDetectEverywhere() {
        assertTrue(UtteranceLanguage.isAuto(kokoro, LangDetector.AUTO))
        assertTrue(UtteranceLanguage.isAuto(kitten, LangDetector.AUTO))
        assertTrue(UtteranceLanguage.isAuto(pocket, LangDetector.AUTO))
    }

    @Test
    fun anExplicitCodeIsNeverDetection() {
        assertFalse(UtteranceLanguage.isAuto(kokoro, "ja"))
        assertFalse(UtteranceLanguage.isAuto(kitten, "en-us"))
        assertEquals("ja", UtteranceLanguage.resolve(route, kokoro, bella, "ja", spanish))
        assertEquals("en-us", UtteranceLanguage.resolve(route, kitten, kittenBella, "en-us", spanish))
    }

    // -- Kitten renders the detected language itself -------------------------

    @Test
    fun kittenAutoEnglishStaysEnglish() {
        assertEquals(
            "en-us",
            UtteranceLanguage.resolve(route, kitten, kittenBella, LangDetector.AUTO, english),
        )
    }

    @Test
    fun kittenAutoSpanishPhonemizesInSpanish() {
        // Max, 2026-08-08: accented Spanish from Kitten beats Spanish read
        // through English letter rules. The reroute to a Kokoro voice is
        // the system TTS service's business, above this.
        assertEquals(
            "es",
            UtteranceLanguage.resolve(route, kitten, kittenBella, LangDetector.AUTO, spanish),
        )
    }

    @Test
    fun kittenAutoJapaneseUsesJaEspeak() {
        // The roughest allowed case: ja espeak IPA on an en-us-trained
        // vocab. It exists because silence is worse (Max, 2026-08-08).
        assertEquals(
            "ja",
            UtteranceLanguage.resolve(
                route, kitten, kittenBella, LangDetector.AUTO, "\u3053\u3093\u306b\u3061\u306f\u3001\u5143\u6c17\u3067\u3059\u304b\uff1f",
            ),
        )
    }

    @Test
    fun unclearTextFollowsTheSystemLocale() {
        // #134: "OK" is no evidence of any language, so it is the locale's.
        locale = Locale.FRANCE
        assertEquals("fr-fr", UtteranceLanguage.resolve(route, kitten, kittenBella, LangDetector.AUTO, "OK"))
        assertEquals("fr-fr", UtteranceLanguage.resolve(route, kokoro, bella, null, "OK"))
        locale = Locale.US
        assertEquals("en-us", UtteranceLanguage.resolve(route, kokoro, bella, null, "OK"))
    }

    @Test
    fun unclearTextOnANonEnglishKokoroVoiceFollowsTheVoice() {
        // #44b: an auto Kokoro voice that isn't English is the prior.
        val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
        assertEquals("fr-fr", UtteranceLanguage.resolve(route, kokoro, siwis, null, "Marco Polo"))
        assertEquals("en-us", UtteranceLanguage.resolve(route, kokoro, siwis, null, english))
    }

    @Test
    fun aLoneNameNeverFlipsTheLanguage() {
        assertEquals("en-us", UtteranceLanguage.resolve(route, kokoro, bella, null, "Marco Polo traveled to China."))
    }

    @Test
    fun kittenNeverInheritsAnotherVoicesRegion() {
        // Kitten's model is en-us; there is no British Kitten to keep
        // British, so detected English always resolves to en-us.
        assertEquals(
            "en-us",
            UtteranceLanguage.espeakFor(kitten, kittenBella, "en"),
        )
    }

    // -- the other engines ---------------------------------------------------

    @Test
    fun kokoroTakesItsRegionFromTheVoice() {
        assertEquals("en-us", UtteranceLanguage.espeakFor(kokoro, bella, "en"))
        assertEquals("en-gb", UtteranceLanguage.espeakFor(kokoro, lewis, "en"))
        assertEquals(
            "es",
            UtteranceLanguage.resolve(route, kokoro, bella, null, spanish),
        )
    }

    @Test
    fun kokoroRoutesThePartialTierToItsOwnEspeakVoice() {
        // Partial-support tier (Max, 2026-09-20): an explicit German/Bulgarian
        // choice on a Kokoro voice phonemizes with that espeak voice — no
        // reroute, no region borrowed from the voice.
        assertEquals("de", UtteranceLanguage.espeakFor(kokoro, bella, "de"))
        assertEquals("bg", UtteranceLanguage.espeakFor(kokoro, lewis, "bg"))
        // Explicit codes always pass through resolve untouched (never detection).
        assertEquals("de", UtteranceLanguage.resolve(route, kokoro, bella, "de", english))
    }

    @Test
    fun pocketHasNoEspeakToPointAnywhere() {
        // Pocket doesn't phonemize through espeak, so a leftover sentinel
        // clears to the engine's own English rather than naming a language
        // it can't act on.
        assertNull(UtteranceLanguage.espeakFor(pocket, PocketVoiceCatalog.DEFAULT_VOICE_ID, "es"))
        assertNull(
            UtteranceLanguage.resolve(
                route, pocket, PocketVoiceCatalog.DEFAULT_VOICE_ID, LangDetector.AUTO, spanish,
            ),
        )
    }

    // -- renderLanguage: what a measured render speed is kept per (#54) -------

    @Test
    fun `no language is the voice's own`() {
        assertEquals("en-us", UtteranceLanguage.renderLanguage(KokoroDirectVoiceCatalog.ENGINE, "af_heart", null))
        assertEquals("en-gb", UtteranceLanguage.renderLanguage(KokoroDirectVoiceCatalog.ENGINE, "bf_alice", null))
        assertEquals("en-us", UtteranceLanguage.renderLanguage(KittenDirectVoiceCatalog.ENGINE, "Leo", null))
        assertNull(UtteranceLanguage.renderLanguage(PocketVoiceCatalog.ENGINE, "alba", null))
    }

    @Test
    fun `a resolved language stands`() {
        assertEquals("es", UtteranceLanguage.renderLanguage(KokoroDirectVoiceCatalog.ENGINE, "af_heart", "es"))
    }
}
