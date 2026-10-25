package app.marmalade.tts.ui.components

import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every language an engine card lists has a name and a flag. An unnamed code
 * falls back to "English" on the card, which is how Pocket Dutch read as an
 * English engine (#68).
 */
class EngineLanguageNamesTest {

    @Test
    fun `every catalog language has a name and a flag`() {
        val codes = EngineCatalog.all.flatMap { it.languageCodes + it.partialLanguageCodes }.distinct()
        assertEquals(emptyList<String>(), codes.filter { languageNameResOrNull(it) == null })
        assertEquals(emptyList<String>(), codes.filter { languageFlagOrNull(it) == null })
    }
}
