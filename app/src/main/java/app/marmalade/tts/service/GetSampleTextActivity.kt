package app.marmalade.tts.service

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.speech.tts.TextToSpeech
import app.marmalade.tts.R
import app.marmalade.tts.ui.intent.OutsideIntent.readOrNull
import java.util.Locale

/**
 * Returns the sample sentence Android speaks when the user taps "Listen to
 * an example" in Settings → Languages → Text-to-speech. No UI; themed
 * `@android:style/Theme.NoDisplay` and finished from [onCreate].
 *
 * The sentence is in the language Settings asks for (its `language` extra,
 * alpha-2 or alpha-3; the phone's language when absent), read from that
 * language's resources, never the app's UI language: since 2.0.0 each voice
 * speaks only its own language, so German Pocket must not get the English
 * line (#312 M9). A language with no translated sample ([SAMPLE_LOCALES])
 * answers `LANG_NOT_SUPPORTED`, and Settings uses its own sentence.
 */
class GetSampleTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val asked = intent?.readOrNull { getStringExtra(EXTRA_LANGUAGE) }?.takeIf { it.isNotBlank() } ?: Locale.getDefault().language
        val locale = sampleLocaleFor(asked)
        if (locale == null) {
            setResult(TextToSpeech.LANG_NOT_SUPPORTED)
        } else {
            val config = Configuration(resources.configuration).apply { setLocale(locale) }
            val sample = createConfigurationContext(config).getString(R.string.service_sample_text)
            setResult(TextToSpeech.LANG_AVAILABLE, Intent().putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT, sample))
        }
        finish()
    }

    internal companion object {
        /** What Settings' TTS page sends: the voice's language, as `Locale.getLanguage()`. */
        const val EXTRA_LANGUAGE = "language"

        /**
         * The languages `service_sample_text` is translated into (`values-<lang>`;
         * English is `values/`), each with the locale its resources load
         * under. `SampleTextTest` checks this against the resource files.
         */
        val SAMPLE_LOCALES: Map<String, Locale> = mapOf(
            "en" to Locale.ENGLISH,
            "es" to Locale("es"),
            "fr" to Locale.FRENCH,
            "hi" to Locale("hi"),
            "it" to Locale.ITALIAN,
            "ja" to Locale.JAPANESE,
            "pt" to Locale("pt", "BR"),
            "zh" to Locale.SIMPLIFIED_CHINESE,
        )

        /** The locale to read [language]'s sample from, or null when there is none. */
        fun sampleLocaleFor(language: String?): Locale? = TtsLocales.toIso2Language(language)?.let(SAMPLE_LOCALES::get)
    }
}
