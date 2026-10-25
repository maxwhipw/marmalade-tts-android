package app.marmalade.tts.lang

import android.content.res.Resources
import java.util.Locale

/**
 * The user's languages, in the order Android's Settings → Languages lists
 * them (#99). The system list, not this app's: a per-app language choice
 * sets Marmalade's UI, while recommendations follow what the user reads.
 */
object UserLanguages {
    fun current(): List<Locale> {
        val list = Resources.getSystem().configuration.locales
        return (0 until list.size()).map { list[it] }
    }
}
