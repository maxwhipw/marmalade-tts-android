package app.marmalade.tts.service

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.install.VoicePackCatalog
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
import org.junit.Assert.assertNull
import org.junit.Test

/** The Narrator's per-segment language and rules (#134, #136): reader, share and Speak screen. */
class NarratorPreparerTest {

    private var locale: Locale = Locale.ENGLISH
    private val preparer = NarratorPreparer(
        Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name }),
        LanguageRoute(LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { locale },
    )

    /** An English Pocket alias on auto-detect. */
    private val defaultVoice = ResolvedVoice(
        engine = PocketVoiceCatalog.ENGINE,
        voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        effectBlocks = emptyList(),
        phonemizationLanguage = LangDetector.AUTO,
        aliasSpeed = 1f,
        cloud = false,
        rules = EngineProfiles.defaultsFor(PocketVoiceCatalog.ENGINE),
    )

    /** A Ukrainian VITS pack voice: every rule enabled, as VITS has by default. */
    private val ukrainian = ResolvedVoice(
        engine = VitsVoiceCatalog.ENGINE,
        voiceId = VitsVoiceCatalog.voiceId(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.voices.first().voiceKey),
        effectBlocks = emptyList(),
        phonemizationLanguage = null,
        aliasSpeed = 1f,
        cloud = false,
        rules = EngineProfiles.defaultsFor(VitsVoiceCatalog.ENGINE),
    )

    @Test
    fun `an English paragraph keeps the English rules, and no engine is handed a phonemization language`() = runBlocking {
        val p = preparer.prepare("Marco Polo left at 9:30.", defaultVoice)

        // No engine phonemizes through espeak since #235, so auto resolves to the voice's own.
        assertNull(p.phonemizationLanguage)
        assertEquals("Marco Polo left at nine thirty.", p.text)
    }

    @Test
    fun `a VITS pack in another language runs only the structural rules`() = runBlocking {
        val p = preparer.prepare("Зустрінемось о 9:30.", ukrainian)

        assertEquals("Зустрінемось о 9:30.", p.text)
    }

    /** #295: the reader's and Speak's segments skip what their voice can't read; one it can't read at all is blank. */
    @Test
    fun `a segment loses what its voice can't read`() = runBlocking {
        val english = defaultVoice.copy(phonemizationLanguage = null)
        assertEquals("Play for me.", preparer.prepare("Play 東京 for me.", english).text)
        assertEquals("", preparer.prepare("नमस्ते दुनिया", english).text)
        assertEquals("", preparer.prepare("…", english).text)
        val bella = english.copy(engine = KittenDirectVoiceCatalog.ENGINE, voiceId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        assertEquals("नमस्ते दुनिया", preparer.prepare("नमस्ते दुनिया", bella).text.trimEnd('.'))
    }
}
