package app.marmalade.tts.service

import android.content.Intent
import android.speech.tts.TextToSpeech
import app.marmalade.tts.service.GetSampleTextActivity.Companion.SAMPLE_LOCALES
import app.marmalade.tts.service.GetSampleTextActivity.Companion.sampleLocaleFor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Settings' "Listen to an example" gets a sample in the language it asks for (#312 M9). */
@RunWith(RobolectricTestRunner::class)
class SampleTextTest {

    private fun result(language: String?): Pair<Int, String?> {
        val intent = Intent(TextToSpeech.Engine.ACTION_GET_SAMPLE_TEXT).apply {
            language?.let { putExtra(GetSampleTextActivity.EXTRA_LANGUAGE, it) }
        }
        val activity = Robolectric.buildActivity(GetSampleTextActivity::class.java, intent).create().get()
        val shadow = shadowOf(activity)
        return shadow.resultCode to shadow.resultIntent?.getStringExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT)
    }

    @Test
    fun `the sample is in the language asked for, whatever the app's language`() {
        assertEquals(TextToSpeech.LANG_AVAILABLE to "Hola, te habla Marmalade.", result("es"))
        assertEquals(TextToSpeech.LANG_AVAILABLE to "Hola, te habla Marmalade.", result("spa"))
        assertEquals(TextToSpeech.LANG_AVAILABLE to "こんにちは。マーマレードがお話ししています。", result("ja"))
        assertEquals(TextToSpeech.LANG_AVAILABLE to "Olá, aqui é o Marmalade falando.", result("pt"))
        assertEquals(TextToSpeech.LANG_AVAILABLE to "Hello, this is Marmalade speaking.", result("eng"))
    }

    @Test
    fun `a language with no sample is not supported, so Settings uses its own`() {
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, result("de").first)
        assertNull(result("de").second)
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, result("nld").first)
        assertNull(sampleLocaleFor("sv"))
    }

    @Test
    fun `the sample languages are exactly the translated resources`() {
        val translated = File("src/main/res").listFiles()!!
            .filter { it.name.startsWith("values-") }
            .filter { File(it, "strings_service.xml").let { f -> f.exists() && f.readText().contains("name=\"service_sample_text\"") } }
            .map { it.name.removePrefix("values-").substringBefore("-") }
            .toSet() + "en"
        assertEquals(translated, SAMPLE_LOCALES.keys)
    }
}
