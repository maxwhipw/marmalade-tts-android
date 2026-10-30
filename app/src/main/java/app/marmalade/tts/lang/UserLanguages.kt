package app.marmalade.tts.lang

import android.content.res.Resources
import java.util.Locale

/**
 * The user's languages, in the order Android's Settings → Languages lists
 * them (#99). A per-app language (Settings → Apps → Marmalade → Language)
 * comes first: Android folds it into this process's LocaleList, so
 * `Resources.getSystem()` reads it too (Pixel 6a, Android 16, 2026-10-29).
 * Kept on purpose: a language the user picked for the app is one they read.
 */
object UserLanguages {
    fun current(): List<Locale> {
        val list = Resources.getSystem().configuration.locales
        return (0 until list.size()).map { list[it] }
    }
}
