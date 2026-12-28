package app.marmalade.tts.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.res.Configuration
import android.view.accessibility.AccessibilityManager
import app.marmalade.tts.R
import java.util.Locale

/**
 * The lines a screen reader hears instead of silence ([Line]), in the
 * language of the voice that says it. Who says one is
 * [SpeakerResolver.noVoiceLine]'s or [SpeakerResolver.unavailableLine]'s; the
 * service speaks it like any utterance (start, audio, done; never an error to
 * the screen reader).
 */
internal object NoVoiceLine {

    /**
     * Which line (Max 2026-12-05: "be specific about what's wrong").
     *
     * @property voiceOnly the line in languages the app has voices for but no
     *   translation in (review M2): said by voices of those languages only.
     *   Kept here, not in `values-de`/`values-nl`, which would make the app's
     *   own text resolve to those locales. Ukrainian (a developer-only pack)
     *   has no line.
     */
    enum class Line(val res: Int, val voiceOnly: Map<String, String>) {
        /** #327 (Max 2026-12-04): nothing in the text can be read, its language has no voice set up. Max's English: "%1$s requested a language with no voice set up". */
        NO_VOICE(
            R.string.screen_reader_no_voice_line,
            mapOf(
                "de" to "%1${'$'}s hat eine Sprache angefordert, für die keine Stimme eingerichtet ist",
                "nl" to "%1${'$'}s vroeg om een taal waarvoor geen stem is ingesteld",
            ),
        ),

        /** #335 B2 (Max 2026-12-05): its language's cloud voice can't be reached and nothing of it stands in. Max's English: "%1$s requested a language whose online voice isn't available". */
        ONLINE_VOICE_UNAVAILABLE(
            R.string.screen_reader_online_voice_unavailable_line,
            mapOf(
                "de" to "%1${'$'}s hat eine Sprache angefordert, deren Online-Stimme nicht verfügbar ist",
                "nl" to "%1${'$'}s vroeg om een taal waarvan de online stem niet beschikbaar is",
            ),
        ),
    }

    /** TalkBack's package: its name is said as the line's language reads it ([R.string.screen_reader_talkback_spoken_name]). */
    const val TALKBACK = "com.google.android.marvin.talkback"

    /** The app's translations, by the ISO-639-1 language of a voice. */
    val APP_LOCALES = mapOf(
        "en" to "en", "es" to "es", "fr" to "fr", "hi" to "hi", "it" to "it",
        "ja" to "ja", "pt" to "pt-BR", "zh" to "zh-CN",
    )

    /**
     * [line] in [language] for the screen reader [callerPackage] called
     * [label], or null when we have no line in [language]: a voice says it
     * only in its own language (Max 2026-12-04).
     */
    fun text(context: Context, language: String, callerPackage: String, label: String, line: Line = Line.NO_VOICE): String? {
        // TalkBack's name reads as written in these languages' voices.
        line.voiceOnly[language]?.let { return String.format(Locale.ROOT, it, label) }
        val tag = APP_LOCALES[language] ?: return null
        val resources = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) },
        ).resources
        val name = if (callerPackage == TALKBACK) resources.getString(R.string.screen_reader_talkback_spoken_name) else label
        return resources.getString(line.res, name)
    }

    /**
     * The name of the screen reader [callerPackage] when one of its enabled
     * accessibility services is a screen reader ([screenReaderOf]), else null.
     * Its service's label ("TalkBack"), not its app's ("Android
     * Accessibility Suite").
     */
    fun screenReaderLabel(context: Context, callerPackage: String): String? = screenReaderOf(enabledServices(context), callerPackage)

    /** The enabled spoken-feedback accessibility services. */
    fun enabledServices(context: Context): List<EnabledService> {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return emptyList()
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).mapNotNull { info ->
            val resolved = info.resolveInfo ?: return@mapNotNull null
            EnabledService(
                packageName = resolved.serviceInfo?.packageName ?: return@mapNotNull null,
                label = resolved.loadLabel(context.packageManager)?.toString().orEmpty(),
                exploresByTouch = exploresByTouch(info),
            )
        }
    }

    /** Whether the accessibility service [info] describes can explore by touch, as a screen reader does. */
    fun exploresByTouch(info: AccessibilityServiceInfo): Boolean =
        info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION != 0

    /** An enabled spoken-feedback accessibility service, as [screenReaderOf] needs it. */
    data class EnabledService(val packageName: String, val label: String, val exploresByTouch: Boolean)

    /**
     * The label of [callerPackage]'s screen reader among [services] (all of
     * them spoken feedback): one that can explore by touch. Select to Speak
     * declares spoken feedback too and ships in TalkBack's package, but reads
     * only what the user selects (#327 review M3, seen on the 6a): with it on
     * alone, the package gets no line. With TalkBack on as well, their
     * requests share a package and can't be told apart: both get TalkBack's.
     */
    fun screenReaderOf(services: List<EnabledService>, callerPackage: String): String? =
        services.firstOrNull { it.packageName == callerPackage && it.exploresByTouch }
            ?.let { it.label.ifBlank { callerPackage } }
}
