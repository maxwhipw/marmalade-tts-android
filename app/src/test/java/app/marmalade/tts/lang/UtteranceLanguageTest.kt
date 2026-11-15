package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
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

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val pocket = PocketVoiceCatalog.ENGINE

    private val kittenBella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID

    private val spanish = "La descarga ha terminado y el archivo está listo para usar."
    private val english = "Your download has finished and the file is ready."

    // -- which stored values mean "detect" ----------------------------------

    @Test
    fun aNullColumnIsNeverDetection() {
        // Detection is opt-in on every engine. Kokoro read a null column as
        // auto-detect until #209 removed it.
        assertFalse(UtteranceLanguage.isAuto(null))
        assertNull(UtteranceLanguage.resolve(route, kitten, kittenBella, null, spanish))
    }

    @Test
    fun theSentinelMeansDetect() {
        assertTrue(UtteranceLanguage.isAuto(LangDetector.AUTO))
    }

    @Test
    fun anExplicitCodeIsNeverDetection() {
        assertFalse(UtteranceLanguage.isAuto("ja"))
        assertFalse(UtteranceLanguage.isAuto("en-us"))
        assertEquals("ja", UtteranceLanguage.resolve(route, kitten, kittenBella, "ja", spanish))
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
        // through English letter rules. The reroute to a Spanish voice is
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
        locale = Locale.US
        assertEquals("en-us", UtteranceLanguage.resolve(route, kitten, kittenBella, LangDetector.AUTO, "OK"))
    }

    @Test
    fun aLoneNameNeverFlipsTheLanguage() {
        assertEquals(
            "en-us",
            UtteranceLanguage.resolve(route, kitten, kittenBella, LangDetector.AUTO, "Marco Polo traveled to China."),
        )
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

    @Test
    fun kittenRoutesThePartialTierToItsOwnEspeakVoice() {
        // Partial-support tier (Max, 2026-09-20, written for Kokoro): German
        // or Bulgarian on a Kitten alias phonemizes with that espeak voice,
        // no reroute.
        assertEquals("de", UtteranceLanguage.espeakFor(kitten, kittenBella, "de"))
        assertEquals("bg", UtteranceLanguage.espeakFor(kitten, kittenBella, "bg"))
        // Explicit codes always pass through resolve untouched (never detection).
        assertEquals("de", UtteranceLanguage.resolve(route, kitten, kittenBella, "de", english))
    }

    // -- the other engines ---------------------------------------------------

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
        assertEquals("en-us", UtteranceLanguage.renderLanguage(KittenDirectVoiceCatalog.ENGINE, "Leo", null))
        assertNull(UtteranceLanguage.renderLanguage(PocketVoiceCatalog.ENGINE, "alba", null))
    }

    @Test
    fun `a resolved language stands`() {
        assertEquals("es", UtteranceLanguage.renderLanguage(KittenDirectVoiceCatalog.ENGINE, "Leo", "es"))
    }
}
