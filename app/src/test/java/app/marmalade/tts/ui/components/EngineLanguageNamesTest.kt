package app.marmalade.tts.ui.components

import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every language an engine card shows has a name: without one the card would
 * be titled with the raw code ("nl-NL").
 */
class EngineLanguageNamesTest {

    @Test
    fun `every catalog language has a name`() {
        val codes = EngineCatalog.all.flatMap { it.languageCodes }.distinct()
        assertEquals(emptyList<String>(), codes.filter { languageNameResOrNull(it) == null })
    }
}
