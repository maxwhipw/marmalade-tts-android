package app.marmalade.tts.engine

import android.app.Application
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.PreprocessingRules
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C M2: grace Siwis with no language set reads the text's language
 * ([GraceWarning.siwisReading]), so the text rules picked before the engine
 * runs are that language's: English keeps its English rules instead of being
 * narrowed for her own French.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GraceRulesLanguageTest {

    private val route = LanguageRoute(LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { Locale.US }
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
    private val all = PreprocessingRules.ALL.map { it.name }.toSet()
    private val english = "Please visit the website at five thirty today and tell me what you think of the new design."
    private val french = "Le temps est très beau aujourd'hui et nous allons au grand parc avec les enfants de la voisine."

    private fun rulesFor(voiceId: String, text: String, requested: String?): Set<String> =
        EngineProfiles.forUtterance(
            voiceId.substringBefore(':'),
            voiceId,
            all,
            GraceWarning.rulesLanguage(route, voiceId, text, requested),
        )

    @Test
    fun `Siwis reading English keeps the English rules`() {
        assertEquals("en-us", GraceWarning.rulesLanguage(route, siwis, english, null))
        assertEquals(all, rulesFor(siwis, english, null))
        assertEquals(all, rulesFor(siwis, english, LangDetector.AUTO))
    }

    @Test
    fun `Siwis reading French, or a language set for her, keeps today's choice`() {
        assertEquals(all intersect EngineProfiles.STRUCTURAL, rulesFor(siwis, french, null))
        assertEquals(all intersect EngineProfiles.STRUCTURAL, rulesFor(siwis, english, "fr-fr"))
    }

    @Test
    fun `every other voice keeps the language it was given`() {
        assertEquals(null, GraceWarning.rulesLanguage(route, PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, french, null))
        assertEquals("de", GraceWarning.rulesLanguage(route, PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, english, "de"))
    }
}
