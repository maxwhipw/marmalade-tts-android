package app.marmalade.tts.reader

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

/** #347 q17: the reader sends the phone's languages the way browsers do. */
class AcceptLanguageTest {

    private fun header(vararg tags: String) = AcceptLanguage.header(tags.map(Locale::forLanguageTag))

    @Test
    fun `the phone's languages in order, each followed by its bare language, q falling by a tenth`() {
        assertEquals("en-US,en;q=0.9,fr;q=0.8", header("en-US", "fr"))
        assertEquals("de-DE,de;q=0.9,en-GB;q=0.8,en;q=0.7", header("de-DE", "en-GB"))
        assertEquals("ja", header("ja"))
    }

    @Test
    fun `a language already listed is not repeated`() {
        assertEquals("en-US,en;q=0.9,en-GB;q=0.8", header("en-US", "en-GB", "en"))
        assertEquals("fr,fr-CA;q=0.9", header("fr", "fr-CA"))
    }

    @Test
    fun `scripts are kept, regional preference extensions dropped`() {
        assertEquals("zh-Hans-CN,zh;q=0.9", header("zh-Hans-CN"))
        assertEquals("en-US,en;q=0.9", header("en-US-u-mu-celsius-fw-mon"))
    }

    @Test
    fun `at most eight tags, so every q stays above zero`() {
        val many = header("en-US", "fr-FR", "de-DE", "es-ES", "it-IT", "pt-BR")
        assertEquals("en-US,en;q=0.9,fr-FR;q=0.8,fr;q=0.7,de-DE;q=0.6,de;q=0.5,es-ES;q=0.4,es;q=0.3", many)
    }

    @Test
    fun `an undetermined locale is skipped`() {
        assertEquals("en", header("und", "en"))
        assertEquals("", header("und"))
    }
}
