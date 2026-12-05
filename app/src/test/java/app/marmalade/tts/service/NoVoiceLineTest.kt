package app.marmalade.tts.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.preprocessing.PreprocessingRules
import app.marmalade.tts.preprocessing.Preprocessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #327's line in each app locale, as the voices of that language read it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NoVoiceLineTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A voice of each language the app has the line in. */
    private val voices = mapOf(
        "en" to PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        "es" to PocketLanguages.SPANISH.defaultVoiceId,
        "fr" to PocketLanguages.FRENCH.defaultVoiceId,
        "hi" to PocketLanguages.HINDI.defaultVoiceId,
        "it" to PocketLanguages.ITALIAN.defaultVoiceId,
        "ja" to PocketLanguages.JAPANESE.defaultVoiceId,
        "pt" to PocketLanguages.PORTUGUESE.defaultVoiceId,
        "zh" to VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id),
    )

    @Test
    fun theEnglishIsMaxsApprovedText() {
        assertEquals(
            "TalkBack requested a language with no voice set up",
            NoVoiceLine.text(context, "en", NoVoiceLine.TALKBACK, "TalkBack"),
        )
        assertEquals("Jieshuo requested a language with no voice set up", NoVoiceLine.text(context, "en", "com.jieshuo", "Jieshuo"))
    }

    /** Every app locale translates it, and its voices read all of it: nothing is skipped by their text rules. */
    @Test
    fun everyLocaleHasIt_andItsVoicesReadAllOfIt() {
        val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })
        val english = NoVoiceLine.text(context, "en", NoVoiceLine.TALKBACK, "TalkBack")
        assertEquals(NoVoiceLine.APP_LOCALES.keys, voices.keys)
        for ((language, voice) in voices) {
            val line = NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack")!!
            if (language != "en") assertFalse("$language is translated", line == english)
            val prepared = preprocessor.prepare(line, emptySet(), voice.substringBefore(':'), voice)
            assertTrue("$language: ${prepared.skipped}", prepared.skipped.isEmpty())
            assertTrue(language, prepared.text.isNotBlank())
        }
    }

    /** A Hindi or Japanese voice spells Latin letters out one by one: TalkBack's name is written in their own letters. */
    @Test
    fun hindiAndJapaneseSayTalkBackInTheirOwnLetters() {
        for (language in listOf("hi", "ja")) {
            val line = NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack")!!
            assertTrue("$language: $line", line.none { it in 'A'..'Z' || it in 'a'..'z' })
        }
    }

    /** A voice of a language the app has no translation in doesn't say it (Max 2026-12-04). */
    @Test
    fun noLineWithoutATranslation() {
        assertNull(NoVoiceLine.text(context, "de", NoVoiceLine.TALKBACK, "TalkBack"))
        assertNull(NoVoiceLine.text(context, "nl", NoVoiceLine.TALKBACK, "TalkBack"))
    }
}
