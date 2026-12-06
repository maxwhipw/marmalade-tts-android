package app.marmalade.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.marmalade.tts.R
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.FirstVoice
import app.marmalade.tts.ui.formatBytes
import java.io.File
import java.util.Locale

/**
 * The one notification an update posts. An upgrade from 1.3.x or earlier always
 * gets the 2.0.0 upgrade notice (#268, Max's approved text, [postUpgradeNotice]):
 * its tap opens the upgrade intro and downloads nothing, and it replaces the
 * first-voice and install-Pocket texts below for those upgraders. A later
 * upgrade posts it when the phone has no Pocket engine
 * ([FirstVoice.pocketNeeded]; #235 posted it only with no voice at all, #267
 * for everyone without Pocket): it reaches someone who never opens the app,
 * such as a TalkBack user whose engine the update removed, or one who still
 * speaks with Kitten or Kokoro through the screen-reader grace period. Only
 * after an upgrade, never on a fresh install ([AppUpgrade]). It never
 * downloads: a tap opens the app on the Engines tab, where the user picks
 * what to download (#270, Max 2026-11-27: downloads start only in setup, on
 * the Engines tab, or as opted-in automatic updates). It goes once a Pocket engine is
 * installed ([cancelForInstalled]). Posted by the first start after the
 * upgrade ([postAfterUpgrade]); the 2.0.0 upgrade notice comes back silently
 * every 12 hours until that upgrade is set up ([UpgradeReminder], #342).
 *
 * With no voice at all it says so ([R.string.first_voice_notification_offer]);
 * with one that isn't Pocket it asks to install the new engine to keep using
 * Marmalade (`strings_pocket_notice.xml`, a DRAFT for Max's sign-off). An
 * app's request for a missing language posts [engineMissingFor]'s approved
 * text (`strings_pocket_missing.xml`).
 */
object FirstVoiceNotification {

    const val CHANNEL_ID = "first_voice"
    internal const val NOTIFICATION_ID = 235

    /** The notification's tap: open the Engines tab, download nothing (#270). */
    const val ACTION_OPEN = "app.marmalade.tts.action.FIRST_VOICE_OPEN"

    /** The engine the notification offers ([EngineDescriptor.name]): the Engines tab shows it (#300). */
    const val EXTRA_ENGINE = "app.marmalade.tts.extra.ENGINE"

    /** A start through [ENTRY] from the 2.0.0 upgrade notice: open the upgrade intro (#268). */
    const val EXTRA_OPEN_INTRO = "app.marmalade.tts.extra.OPEN_UPGRADE_INTRO"

    /**
     * A non-exported alias of MainActivity: only this app can start it, so a
     * start through it is the notification's tap, never another app's intent.
     */
    const val ENTRY = "app.marmalade.tts.FirstVoiceEntry"

    /** Whether a start of MainActivity is the notification's tap ([ACTION_OPEN] through [ENTRY]): open Engines. */
    fun opensEngines(context: Context, intent: Intent?): Boolean =
        intent?.component == ComponentName(context, ENTRY) && intent.action == ACTION_OPEN

    /**
     * The engine a tap on the notification offered, for the Engines tab to
     * show (#300); null when [intent] isn't the tap ([opensEngines]) or names
     * no engine of the catalog (a notification an older version posted).
     */
    fun engineToShow(context: Context, intent: Intent?): String? =
        intent?.takeIf { opensEngines(context, it) }?.getStringExtra(EXTRA_ENGINE)
            ?.takeIf { EngineCatalog.byName(it) != null }

    /** Whether a start of MainActivity is the upgrade notice's tap: only through [ENTRY] (#268). */
    fun opensIntro(context: Context, intent: Intent?): Boolean =
        intent?.component == ComponentName(context, ENTRY) && intent.getBooleanExtra(EXTRA_OPEN_INTRO, false)

    /**
     * The 2.0.0 upgrade notice (#268): Max's approved title and text, no
     * button; its tap opens the upgrade intro, which leads into setup. For
     * every upgrade from 1.3.x or earlier, whatever is installed, a screen-reader
     * grace user too. [silent]: [UpgradeReminder]'s repeats (#342). Each post
     * restarts the reminder's 12 hours. False when it can't show ([canShow]).
     */
    fun postUpgradeNotice(
        context: Context,
        systemLanguage: String?,
        silent: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!canShow(context)) return false
        val tap = PendingIntent.getActivity(
            context,
            0,
            Intent().setClassName(context, ENTRY)
                .putExtra(EXTRA_OPEN_INTRO, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = context.getString(R.string.upgrade_notice_text)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(context.getString(R.string.upgrade_notice_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .build()
        return notify(NotificationManagerCompat.from(context), notification).also { posted ->
            if (!posted) return@also
            // An app's request for the phone's language moments later doesn't replace it.
            recordMissing(context, FirstVoice.engineFor(systemLanguage).name, nowMs)
            UpgradeReminder.recordPosted(context.filesDir, nowMs)
        }
    }

    /**
     * Post the notification when no Pocket engine is [installed]; false when
     * it wasn't needed or can't show ([canShow]).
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
        val voiceless = FirstVoice.needed(installed) && !speaksWithoutPocket
        val engine = FirstVoice.engineFor(systemLanguage)
        return post(
            context,
            engine,
            if (voiceless) R.string.first_voice_title else R.string.pocket_notice_title,
            if (voiceless) R.string.first_voice_notification_offer else R.string.pocket_notice_text,
        ).also { posted ->
            // It offers [engine] already: an app's request for its language moments later doesn't replace it.
            if (posted) recordMissing(context, engine.name, System.currentTimeMillis())
        }
    }

    /**
     * The one entry point for "speech failed: engine missing for [language]"
     * (#267, #269): a client asked for a voice, an alias or a language
     * (ISO-639-1 or -3) whose Pocket engine isn't installed, so it would be
     * silent. On an upgraded install ([AppUpgrade.wasUpgraded]), or a fresh
     * one whose setup is done and that has no working voice
     * ([setUpWithoutVoice], #317, Max 2026-12-02; with one, a fresh install
     * gets nothing), the notification (the same one, updated) offers that
     * language's Pocket. Nothing for a language with no Pocket to install: a
     * hidden one (Hindi, Chinese, [HiddenLanguages]) or one Pocket doesn't
     * speak ([FirstVoice.pocketEngineFor]). System TTS calls it whenever a
     * client's language query finds no voice (Android's setLanguage only
     * queries an unsupported language), with no voice installed, and when a
     * Pocket voice's engine is missing. [engineInstalled]: whether an
     * engine is installed; an installed one means the failure was something
     * else. Rate-limited ([mayPost]): one notification, not one per request.
     * Nothing while the 2.0.0 upgrade intro is due ([AppUpgrade.introPending],
     * #287, Max 2026-11-29): the upgrade notice stays until the user has been
     * through the intro. True when it was posted or updated.
     */
    fun engineMissingFor(
        context: Context,
        language: String?,
        engineInstalled: (engineName: String) -> Boolean,
        nowMs: Long = System.currentTimeMillis(),
        setUpWithoutVoice: () -> Boolean = { false },
    ): Boolean {
        if (!AppUpgrade.wasUpgraded(context.filesDir) && !setUpWithoutVoice()) return false
        val engine = FirstVoice.pocketEngineFor(language) ?: return false
        if (AppUpgrade.introPending(context.filesDir)) {
            Log.i(TAG, "engine missing for $language: not posted, the upgrade intro is still due")
            return false
        }
        if (engineInstalled(engine.name) || !mayPost(context, engine.name, nowMs)) return false
        return post(context, engine, R.string.pocket_missing_title, R.string.pocket_missing_text).also { posted ->
            if (posted) recordMissing(context, engine.name, nowMs)
            Log.i(TAG, "engine missing for $language: ${engine.name} posted=$posted")
        }
    }

    /**
     * Whether this notification offers [engine] already: it is in the shade
     * offering it, or did so within its own limit ([SAME_ENGINE_MS]). The
     * "couldn't read some text" notice ([SpeechNotices], #295) then doesn't
     * offer the same download a second time.
     */
    internal fun offers(context: Context, engine: String, nowMs: Long): Boolean {
        val recent = lastMissing(context)?.let { (last, at) -> last == engine && nowMs - at in 0 until SAME_ENGINE_MS } == true
        return recent || context.getSystemService(NotificationManager::class.java).activeNotifications
            .any { it.id == NOTIFICATION_ID && it.notification.extras.getString(EXTRA_ENGINE) == engine }
    }

    /**
     * The engine [engineMissingFor] last offered, and when (epoch ms), from
     * [MISSING_FILE]: the limit outlives the process, as the other notices'
     * do (review M1: in memory it reset at every cold start of the service).
     */
    private fun lastMissing(context: Context): Pair<String, Long>? = runCatching {
        val (engine, at) = File(context.filesDir, MISSING_FILE).readText().trim().split('\t')
        engine to at.toLong()
    }.getOrNull()

    private fun recordMissing(context: Context, engine: String, nowMs: Long) {
        runCatching { File(context.filesDir, MISSING_FILE).writeText("$engine\t$nowMs") }
            .onFailure { Log.w(TAG, "couldn't keep the engine-missing limit", it) }
    }

    /** The same engine again at most every [SAME_ENGINE_MS]; another engine's update at most every [OTHER_ENGINE_MS]. */
    private fun mayPost(context: Context, engine: String, nowMs: Long): Boolean {
        val (lastEngine, at) = lastMissing(context) ?: return true
        val since = nowMs - at
        return since < 0 || since >= if (engine == lastEngine) SAME_ENGINE_MS else OTHER_ENGINE_MS
    }

    /** For tests: forget the rate limit. */
    internal fun resetRateLimit(context: Context) {
        File(context.filesDir, MISSING_FILE).delete()
    }

    /** "<engine>\t<epoch ms>" of the last offer, in filesDir ([lastMissing]). */
    internal const val MISSING_FILE = "engine-missing-notice-at.txt"
    internal const val SAME_ENGINE_MS = 6 * 60 * 60_000L
    internal const val OTHER_ENGINE_MS = 60_000L

    /** Post (or update) the notification offering [engine], with [titleRes] and [textRes] (language name, size). */
    private fun post(context: Context, engine: EngineDescriptor, titleRes: Int, textRes: Int): Boolean {
        if (!canShow(context)) return false
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val language = languageName(engine, locale)
        val tap = openEnginesTap(context, engine.name, requestCode = 0)
        val text = context.getString(textRes, language, formatBytes(context, engine.archive.sizeBytes))
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(context.getString(titleRes, language))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putString(EXTRA_ENGINE, engine.name) })
            .build()
        return notify(NotificationManagerCompat.from(context), notification)
    }

    /**
     * A notification's tap that opens the Engines tab showing [engine]
     * ([opensEngines], [engineToShow]), or just the tab when null. Downloads nothing.
     */
    internal fun openEnginesTap(context: Context, engine: String?, requestCode: Int): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(ACTION_OPEN).setClassName(context, ENTRY)
            .apply { engine?.let { putExtra(EXTRA_ENGINE, it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notify(manager: NotificationManagerCompat, notification: android.app.Notification): Boolean =
        try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            // The permission went away between the check and the post.
            Log.w(TAG, "notification not posted", e)
            false
        }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)

    /**
     * The upgrade's setup reached "Update completed" (#290): the intro is no
     * longer due ([AppUpgrade.clearIntro]), and the upgrade notice goes too
     * (R4 Fa L8). Opened from the launcher instead, with no Pocket download
     * in setup to take it down ([cancelForInstalled]), it stayed, and a tap on
     * it later ran the whole upgrade flow again. While the intro was due
     * nothing else posts this notification ([engineMissingFor]).
     */
    fun upgradeCompleted(context: Context) {
        AppUpgrade.clearIntro(context.filesDir)
        cancel(context)
    }

    /**
     * At start-up, once the grace period's start-up has run: post the
     * notification when this start follows an upgrade whose notice is still
     * pending ([AppUpgrade.takeNotice]), never on a fresh install. An upgrade
     * from 1.3.x or earlier ([AppUpgrade.introPending]) gets the upgrade notice
     * ([postUpgradeNotice], #268) and nothing else. [usable]: the catalog
     * engines that can speak ([FirstVoice.usableEngines]), asked only for a
     * later upgrade: every other start skips the disk checks.
     */
    suspend fun postAfterUpgrade(context: Context, usable: suspend () -> Set<String>): Boolean {
        if (!AppUpgrade.noticePending(context.filesDir)) return false
        val systemLanguage = android.os.LocaleList.getDefault()[0]?.language
        if (AppUpgrade.introPending(context.filesDir)) {
            if (!AppUpgrade.takeNotice(context.filesDir)) return false
            return postUpgradeNotice(context, systemLanguage).also { Log.i(TAG, "after the upgrade to 2.0.0: posted=$it") }
        }
        val engines = usable()
        if (!AppUpgrade.takeNotice(context.filesDir)) return false
        val posted = postIfNeeded(
            context,
            installed = { it in engines },
            systemLanguage = systemLanguage,
            // A screen-reader grace user still speaks with Kitten or Siwis.
            speaksWithoutPocket = ScreenReaderGrace.read(context.filesDir)?.isNotEmpty() == true,
        )
        Log.i(TAG, "after the upgrade: posted=$posted")
        return posted
    }

    /** Take the notification down when [engineName], just installed, is a Pocket engine: the phone has Pocket now. */
    fun cancelForInstalled(context: Context, engineName: String) {
        if (FirstVoice.isPocket(engineName) && !HiddenLanguages.hidesEngine(engineName)) cancel(context)
    }

    /**
     * Whether a notice on the "Voice setup" channel would show: notifications
     * are on for the app and for the channel (#318). Posting to a channel the
     * user turned off "succeeds" and shows nothing, so without this a notice
     * counted as shown. Creates the channel.
     */
    internal fun canShow(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureChannel(context)
        return context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    internal fun ensureChannel(context: Context) {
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

/** [engine]'s language named in [inLocale]: "English", "anglais". */
internal fun languageName(engine: EngineDescriptor, inLocale: Locale): String =
    Locale.forLanguageTag(engine.languageCodes.first()).getDisplayLanguage(inLocale)

/**
 * After an update ([Intent.ACTION_MY_PACKAGE_REPLACED]): only wakes the
 * process. Its start-up ([app.marmalade.tts.MarmaladeTtsApplication]) posts
 * [FirstVoiceNotification] when the version before was older ([AppUpgrade])
 * and the phone has no Pocket engine, after the grace period's start-up has
 * run. The start-up does it, not this receiver, because Android doesn't
 * deliver the broadcast to an app in the stopped state (force-stopped, seen
 * on the 6a, #267): its next start, whatever starts it, posts it then.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Log.i("PackageReplaced", "updated")
    }
}
