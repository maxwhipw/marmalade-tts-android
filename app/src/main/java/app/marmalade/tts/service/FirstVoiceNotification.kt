package app.marmalade.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.marmalade.tts.R
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FirstVoice
import app.marmalade.tts.ui.onboarding.formatBytes
import app.marmalade.tts.ui.screen.languageName
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The one notification an update posts when the phone has no Pocket engine
 * ([FirstVoice.pocketNeeded]; #235 posted it only with no voice at all, #267
 * for everyone without Pocket): it reaches someone who never opens the app,
 * such as a TalkBack user whose engine the update removed, or one who still
 * speaks with Kitten or Kokoro through the screen-reader grace period. Only
 * after an upgrade, never on a fresh install ([AppUpgrade]). Tapping it, or
 * its button, starts the same download as the card on Speak; it goes once a
 * Pocket engine is installed ([cancelForInstalled]).
 *
 * With no voice at all it says so ([R.string.first_voice_notification_text]);
 * with one that isn't Pocket it asks to install the new engine to keep using
 * Marmalade (`strings_pocket_notice.xml`, a DRAFT for Max's sign-off).
 */
object FirstVoiceNotification {

    const val CHANNEL_ID = "first_voice"
    private const val NOTIFICATION_ID = 235

    /** The engine to download, on a start through [ENTRY]. */
    const val EXTRA_ENGINE = "app.marmalade.tts.extra.FIRST_VOICE_ENGINE"

    /**
     * A non-exported alias of MainActivity: only this app can start it, so a
     * start through it is the notification's tap, never another app's intent.
     */
    const val ENTRY = "app.marmalade.tts.FirstVoiceEntry"

    /** The engine a start of MainActivity asks to download: only through [ENTRY], and only a catalog engine. */
    fun engineToDownload(context: Context, intent: Intent?): EngineDescriptor? {
        if (intent?.component != ComponentName(context, ENTRY)) return null
        return intent.getStringExtra(EXTRA_ENGINE)?.let(EngineCatalog::byName)
    }

    /**
     * Post the notification when no Pocket engine is [installed]; false when
     * it wasn't needed or notifications are off for the app.
     * [speaksWithoutPocket]: something outside the catalog still speaks (a
     * screen-reader grace user's Kitten or Kokoro), so the phone isn't
     * voiceless even when no catalog engine is installed.
     */
    fun postIfNeeded(
        context: Context,
        installed: (engineName: String) -> Boolean,
        systemLanguage: String?,
        speaksWithoutPocket: Boolean = false,
    ): Boolean {
        if (!FirstVoice.pocketNeeded(installed)) return false
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        val engine = FirstVoice.engineFor(systemLanguage)
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val language = languageName(engine, locale)
        ensureChannel(context)
        val tap = PendingIntent.getActivity(
            context,
            0,
            Intent().setClassName(context, ENTRY)
                .putExtra(EXTRA_ENGINE, engine.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val sizeText = formatBytes(engine.archive.sizeBytes)
        val voiceless = FirstVoice.needed(installed) && !speaksWithoutPocket
        val title = context.getString(if (voiceless) R.string.first_voice_title else R.string.pocket_notice_title)
        val text = context.getString(
            if (voiceless) R.string.first_voice_notification_text else R.string.pocket_notice_text,
            language,
            sizeText,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .addAction(0, context.getString(R.string.first_voice_download, language), tap)
            .setAutoCancel(true)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            // The permission went away between the check and the post.
            Log.w(TAG, "notification not posted", e)
            false
        }
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)

    /** Take the notification down when [engineName], just installed, is a Pocket engine: the phone has Pocket now. */
    fun cancelForInstalled(context: Context, engineName: String) {
        if (FirstVoice.isPocket(engineName) && !HiddenLanguages.hidesEngine(engineName)) cancel(context)
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.first_voice_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private const val TAG = "FirstVoiceNotification"
}

/**
 * After an update ([Intent.ACTION_MY_PACKAGE_REPLACED]): [FirstVoiceNotification]
 * when the phone has no Pocket engine, and only when the version before was
 * older ([AppUpgrade.takeNotice]; a reinstall of the same version sends the
 * broadcast too).
 */
@AndroidEntryPoint
class PackageReplacedReceiver : BroadcastReceiver() {

    @Inject lateinit var installer: EngineInstaller

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!AppUpgrade.takeNotice(context.filesDir)) {
            Log.i("PackageReplaced", "not an upgrade from an older version: no notification")
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val usable = FirstVoice.usableEngines(installer)
                val posted = FirstVoiceNotification.postIfNeeded(
                    context,
                    installed = { it in usable },
                    systemLanguage = android.os.LocaleList.getDefault()[0]?.language,
                    // Kitten or Kokoro still on disk: a screen-reader grace user, or
                    // one start-up hasn't cleaned up yet. Either way not voiceless now.
                    speaksWithoutPocket = ScreenReaderGrace.ENGINES.any { File(context.filesDir, "engines/$it").isDirectory },
                )
                Log.i("PackageReplaced", "first-voice notification posted=$posted")
            } finally {
                pending.finish()
            }
        }
    }
}
