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

/** #327's and #335's lines in each app locale, as the voices of that language read them. */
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
        "de" to PocketLanguages.GERMAN.defaultVoiceId,
        "nl" to PocketLanguages.DUTCH.defaultVoiceId,
    )

    @Test
    fun theEnglishIsMaxsApprovedText() {
        assertEquals(
            "TalkBack requested a language with no voice set up",
            NoVoiceLine.text(context, "en", NoVoiceLine.TALKBACK, "TalkBack"),
        )
        assertEquals("Jieshuo requested a language with no voice set up", NoVoiceLine.text(context, "en", "com.jieshuo", "Jieshuo"))
    }

    /** Max 2026-12-05 (#335 B2), his English. */
    @Test
    fun theOnlineVoiceLineIsMaxsApprovedText() {
        assertEquals(
            "TalkBack requested a language whose online voice isn't available",
            NoVoiceLine.text(context, "en", NoVoiceLine.TALKBACK, "TalkBack", NoVoiceLine.Line.ONLINE_VOICE_UNAVAILABLE),
        )
    }

    /** Every app locale translates each line, and its voices read all of it: nothing is skipped by their text rules. */
    @Test
    fun everyLocaleHasIt_andItsVoicesReadAllOfIt() {
        val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })
        for (which in NoVoiceLine.Line.entries) {
            val english = NoVoiceLine.text(context, "en", NoVoiceLine.TALKBACK, "TalkBack", which)
            assertEquals(NoVoiceLine.APP_LOCALES.keys + which.voiceOnly.keys, voices.keys)
            for ((language, voice) in voices) {
                val line = NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack", which)!!
                if (language != "en") assertFalse("$which $language is translated", line == english)
                val prepared = preprocessor.prepare(line, emptySet(), voice.substringBefore(':'), voice)
                assertTrue("$which $language: ${prepared.skipped}", prepared.skipped.isEmpty())
                assertTrue("$which $language", prepared.text.isNotBlank())
            }
        }
    }

    /** The two lines differ in every language. */
    @Test
    fun theTwoLinesDiffer() {
        for (language in voices.keys) {
            assertFalse(
                language,
                NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack") ==
                    NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack", NoVoiceLine.Line.ONLINE_VOICE_UNAVAILABLE),
            )
        }
    }

    /** A Hindi or Japanese voice spells Latin letters out one by one: TalkBack's name is written in their own letters. */
    @Test
    fun hindiAndJapaneseSayTalkBackInTheirOwnLetters() {
        for (which in NoVoiceLine.Line.entries) for (language in listOf("hi", "ja")) {
            val line = NoVoiceLine.text(context, language, NoVoiceLine.TALKBACK, "TalkBack", which)!!
            assertTrue("$which $language: $line", line.none { it in 'A'..'Z' || it in 'a'..'z' })
        }
    }

    /** German and Dutch voices have the line too, with the screen reader's name as written (review M2). */
    @Test
    fun germanAndDutchHaveTheLine() {
        assertEquals(
            "TalkBack hat eine Sprache angefordert, für die keine Stimme eingerichtet ist",
            NoVoiceLine.text(context, "de", NoVoiceLine.TALKBACK, "TalkBack"),
        )
        assertEquals("Jieshuo vroeg om een taal waarvoor geen stem is ingesteld", NoVoiceLine.text(context, "nl", "com.jieshuo", "Jieshuo"))
        val online = NoVoiceLine.Line.ONLINE_VOICE_UNAVAILABLE
        assertEquals(
            "TalkBack hat eine Sprache angefordert, deren Online-Stimme nicht verfügbar ist",
            NoVoiceLine.text(context, "de", NoVoiceLine.TALKBACK, "TalkBack", online),
        )
        assertEquals("Jieshuo vroeg om een taal waarvan de online stem niet beschikbaar is", NoVoiceLine.text(context, "nl", "com.jieshuo", "Jieshuo", online))
    }

    /** Ukrainian (the developer-only pack) is the voice language left without the line: its voice doesn't say it. */
    @Test
    fun noLineInUkrainian() {
        for (which in NoVoiceLine.Line.entries) assertNull(NoVoiceLine.text(context, "uk", NoVoiceLine.TALKBACK, "TalkBack", which))
    }

    /**
     * Review M3, seen on the 6a: Select to Speak declares spoken feedback and
     * ships in TalkBack's package, but can't explore by touch. On alone, the
     * package has no screen reader; with TalkBack on, it's TalkBack's.
     */
    @Test
    fun aScreenReaderExploresByTouch_selectToSpeakAloneIsNone() {
        val talkBack = NoVoiceLine.EnabledService(NoVoiceLine.TALKBACK, "TalkBack", exploresByTouch = true)
        val selectToSpeak = NoVoiceLine.EnabledService(NoVoiceLine.TALKBACK, "Select to Speak", exploresByTouch = false)
        assertNull(NoVoiceLine.screenReaderOf(listOf(selectToSpeak), NoVoiceLine.TALKBACK))
        assertEquals("TalkBack", NoVoiceLine.screenReaderOf(listOf(selectToSpeak, talkBack), NoVoiceLine.TALKBACK))
        assertNull(NoVoiceLine.screenReaderOf(listOf(talkBack), "com.example.other"))
        assertEquals("Jieshuo", NoVoiceLine.screenReaderOf(listOf(NoVoiceLine.EnabledService("com.jieshuo", "Jieshuo", true)), "com.jieshuo"))
    }
}
