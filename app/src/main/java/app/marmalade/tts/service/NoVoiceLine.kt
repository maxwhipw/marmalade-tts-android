package app.marmalade.tts.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.res.Configuration
import android.view.accessibility.AccessibilityManager
import app.marmalade.tts.R
import java.util.Locale

/**
 * The line a screen reader hears instead of silence when nothing in its text
 * can be read here (#327, Max 2026-12-04): "TalkBack requested a language
 * with no voice set up", in the language of the voice that says it. Who says
 * it is [SpeakerResolver.noVoiceLine]'s; the service speaks it like any
 * utterance (start, audio, done; never an error to the screen reader).
 */
internal object NoVoiceLine {

    /** TalkBack's package: its name is said as the line's language reads it ([R.string.screen_reader_talkback_spoken_name]). */
    const val TALKBACK = "com.google.android.marvin.talkback"

    /** The app's translations, by the ISO-639-1 language of a voice. */
    val APP_LOCALES = mapOf(
        "en" to "en", "es" to "es", "fr" to "fr", "hi" to "hi", "it" to "it",
        "ja" to "ja", "pt" to "pt-BR", "zh" to "zh-CN",
    )

    /**
     * The line in [language] for the screen reader [callerPackage] called
     * [label], or null when the app has no translation in [language]: a
     * voice says it only in its own language (Max 2026-12-04).
     */
    fun text(context: Context, language: String, callerPackage: String, label: String): String? {
        val tag = APP_LOCALES[language] ?: return null
        val resources = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) },
        ).resources
        val name = if (callerPackage == TALKBACK) resources.getString(R.string.screen_reader_talkback_spoken_name) else label
        return resources.getString(R.string.screen_reader_no_voice_line, name)
    }

    /**
     * The name of the screen reader [callerPackage] when it is one that is on
     * (an enabled spoken-feedback accessibility service, as
     * [app.marmalade.tts.data.ScreenReaderGrace.screenReaderPackages]), else
     * null. Its service's label ("TalkBack"), not its app's ("Android
     * Accessibility Suite").
     */
    fun screenReaderLabel(context: Context, callerPackage: String): String? {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return null
        val service = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            .firstOrNull { it.resolveInfo?.serviceInfo?.packageName == callerPackage } ?: return null
        return service.resolveInfo.loadLabel(context.packageManager)?.toString()?.takeIf { it.isNotBlank() } ?: callerPackage
    }
}
