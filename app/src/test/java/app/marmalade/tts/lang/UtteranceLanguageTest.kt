package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.engine.EngineRegistry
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
 *
 * Kitten's cases (an auto-detected language phonemized by espeak on its
 * English voice, accented) are back for 2.0.0's screen-reader grace period
 * (#266, #306 L10).
 */
class UtteranceLanguageTest {

    private val locale: Locale = Locale.ENGLISH
    private val route = LanguageRoute(
        LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null),
    ) { locale }

    private val pocket = PocketVoiceCatalog.ENGINE
    private val mary = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID

    private val spanish = "La descarga ha terminado y el archivo está listo para usar."
    private val english = "Your download has finished and the file is ready."

    // -- which stored values mean "detect" ----------------------------------

    @Test
    fun aNullColumnIsNeverDetection() {
        // Detection is opt-in on every engine. Kokoro read a null column as
        // auto-detect until #209 removed it.
        assertFalse(UtteranceLanguage.isAuto(null))
        assertNull(UtteranceLanguage.resolve(route, pocket, mary, null, spanish))
    }

    @Test
    fun theSentinelMeansDetect() {
        assertTrue(UtteranceLanguage.isAuto(LangDetector.AUTO))
    }

    @Test
    fun anExplicitCodeIsNeverDetection() {
        assertFalse(UtteranceLanguage.isAuto("ja"))
        assertFalse(UtteranceLanguage.isAuto("en-us"))
        // Explicit codes always pass through resolve untouched.
        assertEquals("ja", UtteranceLanguage.resolve(route, pocket, mary, "ja", spanish))
        assertEquals("en-us", UtteranceLanguage.resolve(route, pocket, mary, "en-us", spanish))
        assertEquals("de", UtteranceLanguage.resolve(route, pocket, mary, "de", english))
    }

    // -- only the grace period's Kitten phonemizes through espeak (#235, #266) --

    @Test
    fun noOtherEngineHasAnEspeakToPointAnywhere() {
        // A leftover sentinel clears to the engine's own language rather than
        // naming one it can't act on.
        val engines = EngineRegistry.ENGINE_NAMES - KittenDirectVoiceCatalog.ENGINE
        for (engine in engines) {
            for (language in listOf("en", "es", "de", "bg", "ja", null)) {
                assertNull("$engine/$language", UtteranceLanguage.espeakFor(engine, "$engine:voice", language))
            }
            for (text in listOf(spanish, english, "OK")) {
                assertNull(
                    "$engine: $text",
                    UtteranceLanguage.resolve(route, engine, "$engine:voice", LangDetector.AUTO, text),
                )
            }
        }
    }

    /**
     * #306 L10: 1.3.4 phonemized an auto Kitten alias's text in its detected
     * language (accented, Max 2026-08-08: "better than nothing"); 2.0.0's
     * restored Kitten (#266) read it all with English rules.
     */
    @Test
    fun aKeptKittenAliasOnAutoReadsTheDetectedLanguage() {
        val kitten = KittenDirectVoiceCatalog.ENGINE
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        assertEquals(RetiredKitten.ENGINE, kitten)
        assertEquals("es", UtteranceLanguage.resolve(route, kitten, bella, LangDetector.AUTO, spanish))
        assertEquals("en-us", UtteranceLanguage.resolve(route, kitten, bella, LangDetector.AUTO, english))
        assertEquals("fr-fr", UtteranceLanguage.espeakFor(kitten, bella, "fr"))
        // A null column stays English, as in 1.3.4.
        assertNull(UtteranceLanguage.resolve(route, kitten, bella, null, spanish))
        // Its headings share its paragraphs' speed record.
        assertEquals("en-us", UtteranceLanguage.renderLanguage(kitten, bella, null))
    }

    // -- renderLanguage: what a measured render speed is kept per (#54) -------

    @Test
    fun `no language is the voice's own`() {
        assertNull(UtteranceLanguage.renderLanguage(PocketVoiceCatalog.ENGINE, "alba", null))
        assertNull(UtteranceLanguage.renderLanguage(VitsVoiceCatalog.ENGINE, VitsVoiceCatalog.DEFAULT_VOICE_ID, null))
    }

    @Test
    fun `a resolved language stands`() {
        assertEquals("es", UtteranceLanguage.renderLanguage(PocketVoiceCatalog.ENGINE, "alba", "es"))
        assertEquals("en", UtteranceLanguage.renderLanguage(VitsVoiceCatalog.ENGINE, VitsVoiceCatalog.DEFAULT_VOICE_ID, "en"))
    }
}
