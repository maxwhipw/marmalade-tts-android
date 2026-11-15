package app.marmalade.tts.service

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.playback.ResolvedVoice
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.PreprocessingRules
import app.marmalade.tts.preprocessing.Preprocessor
import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Narrator's per-segment language and rules (#134, #136): reader, share and Speak screen. */
class NarratorPreparerTest {

    private var locale: Locale = Locale.ENGLISH
    private val preparer = NarratorPreparer(
        Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name }),
        LanguageRoute(LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { locale },
    )

    /** A Kitten alias on auto-detect: it phonemizes each segment's language. */
    private val bella = ResolvedVoice(
        engine = KittenDirectVoiceCatalog.ENGINE,
        voiceId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID,
        effectBlocks = emptyList(),
        phonemizationLanguage = LangDetector.AUTO,
        aliasSpeed = 1f,
        cloud = false,
        rules = EngineProfiles.defaultsFor(KittenDirectVoiceCatalog.ENGINE),
    )

    @Test
    fun `a Spanish paragraph on auto Kitten keeps its numbers for espeak`() = runBlocking {
        val p = preparer.prepare("Nos vemos mañana a las 9:30 en la estación de tren.", bella)

        assertEquals("es", p.phonemizationLanguage)
        assertEquals("Nos vemos mañana a las 9:30 en la estación de tren.", p.text)
    }

    @Test
    fun `an English paragraph with a name keeps the English rules`() = runBlocking {
        val p = preparer.prepare("Marco Polo left at 9:30.", bella)

        assertEquals("en-us", p.phonemizationLanguage)
        assertEquals("Marco Polo left at nine thirty.", p.text)
    }

    @Test
    fun `a heading follows its article's language, not the locale`() = runBlocking {
        locale = Locale.FRANCE
        assertEquals("en-us", preparer.prepare("Introduction", bella.copy(textLanguage = "en")).phonemizationLanguage)
        // With no article language the locale is the prior.
        assertEquals("fr-fr", preparer.prepare("Introduction", bella).phonemizationLanguage)
    }
}
