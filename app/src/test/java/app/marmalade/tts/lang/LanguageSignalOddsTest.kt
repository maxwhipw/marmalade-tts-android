package app.marmalade.tts.lang

import app.marmalade.tts.ui.components.languageName
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The odd values real phones hand "Languages you speak" (#159): keyboards'
 * loosely filled subtypes, Developer options' pseudo-locales, tags that
 * aren't languages. A junk signal is dropped silently (the user can still
 * tick the language by hand); no row may show a bare code or a blank name.
 */
class LanguageSignalOddsTest {

    private fun locales(vararg tags: String) = tags.map(Locale::forLanguageTag)

    private fun rowCodes(signals: LanguageSignals) = UserLanguages.rows(signals, LanguageChoices()).map { it.code }

    private fun keyboard(languageTag: String, legacyLocale: String = "") =
        UserLanguages.keyboardLocale(languageTag, legacyLocale)?.toLanguageTag()

    // -- keyboard subtypes ----------------------------------------------------

    @Test
    fun `an empty languageTag falls back to the old locale string`() {
        assertEquals("en-US", keyboard("", "en_US"))
        assertEquals("de", keyboard("", "de"))
    }

    @Test
    fun `the old locale string's script form is read`() {
        assertEquals("sr-Latn", keyboard("", "sr__#Latn"))
        assertEquals("sr-Latn-RS", keyboard("", "sr_RS_#Latn"))
        assertEquals("zh-Hant-TW", keyboard("", "zh_TW_#Hant"))
        assertEquals("sr-Latn", keyboard("", "sr_Latn"))
    }

    @Test
    fun `a languageTag written with underscores still names its language`() {
        assertEquals("en-US", keyboard("en_US"))
        assertEquals("pt-BR", keyboard("pt_BR", "pt_BR"))
    }

    @Test
    fun `a languageTag with no language falls back to the old locale string`() {
        assertEquals("he-IL", keyboard("und", "iw_IL"))
    }

    @Test
    fun `case and extra suffixes are tolerated`() {
        assertEquals("en-US", keyboard("EN-us"))
        assertEquals("en-US", keyboard("", "EN_us"))
        assertEquals("en-US-POSIX", keyboard("", "en_US_POSIX"))
        assertEquals("ja-JP-x-qwerty", keyboard("ja-JP-x-qwerty"))
    }

    @Test
    fun `a subtype naming no language gives nothing`() {
        assertNull(keyboard(""))
        assertNull(keyboard("", ""))
        assertNull(keyboard("und", ""))
    }

    @Test
    fun `odd keyboard values end up as the right rows`() {
        val keyboards = listOf(
            "" to "en_US", "" to "sr__#Latn", "zz" to "zz", "" to "zz", "und" to "", "FIL" to "", "" to "yue",
            "pt_BR" to "", "" to "iw_IL", "en-US" to "en_US",
        ).mapNotNull { (tag, legacy) -> UserLanguages.keyboardLocale(tag, legacy) }
        assertEquals(listOf("en", "sr", "fil", "yue", "pt", "he"), rowCodes(LanguageSignals(keyboards = keyboards)))
    }

    // -- junk that isn't a language -------------------------------------------

    @Test
    fun `AOSP's no-language keyboard (zz) adds no row`() {
        val signals = LanguageSignals(system = locales("en-US"), keyboards = locales("zz", "zz-ZZ"))
        assertEquals(listOf("en"), rowCodes(signals))
    }

    @Test
    fun `und adds no row`() {
        assertEquals(listOf("en"), rowCodes(LanguageSignals(system = locales("en-US", "und"), keyboards = locales("und-Latn"))))
    }

    @Test
    fun `pseudo-locales from Developer options add no rows`() {
        assertEquals(listOf("en"), rowCodes(LanguageSignals(system = locales("en-US", "ar-XB"))))
        assertEquals(listOf("de"), rowCodes(LanguageSignals(system = locales("en-XA", "de-DE"))))
        assertEquals("only pseudo-locales: English", listOf(Locale.ENGLISH), UserLanguages.of(LanguageSignals(system = locales("en-XA", "ar-XB")), LanguageChoices()))
    }

    @Test
    fun `a script-only tag adds no row`() {
        // Locale.forLanguageTag("Latn") reads the script as a language "latn".
        assertEquals(listOf("sr"), rowCodes(LanguageSignals(system = locales("Latn", "sr-Latn"), keyboards = locales("Hant"))))
    }

    @Test
    fun `a code with no name, or one ISO keeps for no language, adds no row`() {
        val signals = LanguageSignals(system = locales("en-US", "qaa", "xx", "mul"), keyboards = locales("zxx", "mis"))
        assertEquals(listOf("en"), rowCodes(signals))
    }

    @Test
    fun `three-letter codes with names are kept`() {
        assertEquals(listOf("fil", "yue", "en"), rowCodes(LanguageSignals(system = locales("fil-PH", "yue-HK", "en"))))
    }

    @Test
    fun `no row ever shows a bare code or a blank name`() {
        val odd = locales("zz", "und", "en-XA", "ar-XB", "Latn", "qaa", "xx", "zxx", "EN-us", "fil", "yue", "iw", "in", "ji", "sr-Latn", "zh-Hant", "mis", "mul")
        val rows = UserLanguages.rows(LanguageSignals(system = odd, keyboards = odd), LanguageChoices())
        for (row in rows) {
            val name = languageName(row.code, Locale.ENGLISH)
            assertNotEquals(row.code, name.lowercase(Locale.ROOT))
            assertNotEquals("", name.trim())
        }
        assertEquals(listOf("en", "fil", "yue", "he", "id", "yi", "sr", "zh"), rows.map { it.code })
    }
}
