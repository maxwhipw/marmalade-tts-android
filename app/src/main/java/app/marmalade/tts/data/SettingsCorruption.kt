package app.marmalade.tts.data

import android.util.Log
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences

/**
 * What the settings DataStore (`marmalade_settings.preferences_pb`) does when
 * its file can't be parsed (#312 L7): start over with empty settings. Without
 * it every read threw CorruptionException, crashing the app and system TTS
 * until the user cleared the app's data, which also wiped what they made.
 *
 * Nothing the user made lives in this file: aliases, app routes and effects
 * are in Room, cloud API keys in their own encrypted file. A reset loses only
 * settings: the onboarded flag (setup runs again, and offers "Finish setup"
 * since the aliases are still there), the primary-alias pointers (each
 * language's self-healed to its first on-device alias that speaks; a cloud
 * primary isn't chosen again by itself, and the aliases keep their languages,
 * [PrimaryAliasRepository.ensureOneLanguage]) and default voice, theme, reader and
 * per-engine text-rule settings, "Languages you speak", keep-loaded and
 * auto-update choices, speed measurements, the What's new and cloud
 * disclaimer flags, the saved cloud key URLs (re-recorded from the provider
 * list on first use), and the retired-voice records.
 */
internal val SettingsCorruptionHandler = ReplaceFileCorruptionHandler<Preferences> { e ->
    Log.w("SettingsCorruption", "settings file unreadable (${e.javaClass.simpleName}); starting with empty settings")
    emptyPreferences()
}
