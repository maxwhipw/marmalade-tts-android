package app.marmalade.tts.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.marmalade.tts.data.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The download hint's "Don't remind me for <language>" button (#334, Max
 * 2026-12-05): the hint goes ([SpeechNotices.hintMuteRequested]) and the
 * language is stored in the settings
 * ([SettingsRepository.muteDownloadHint]), so it survives restarts. Not
 * exported: only the notification's own PendingIntent reaches it.
 */
@AndroidEntryPoint
class DownloadHintReceiver : BroadcastReceiver() {

    @Inject lateinit var settings: SettingsRepository

    override fun onReceive(context: Context, intent: Intent) {
        val language = SpeechNotices.hintMuteRequested(context, intent) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                settings.muteDownloadHint(language)
            } catch (e: Exception) {
                Log.w(TAG, "couldn't store 'don't remind me' for $language", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "DownloadHintReceiver"
    }
}
