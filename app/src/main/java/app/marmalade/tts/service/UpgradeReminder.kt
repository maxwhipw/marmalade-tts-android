package app.marmalade.tts.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.AppUpgrade
import java.io.File

/**
 * The 2.0.0 upgrade notice again every [INTERVAL_MS] until the upgrade is set
 * up (#342, Max 2026-12-05: "repeat every 12 hours, maybe 24, until they do").
 * Wanted while the upgrade intro is still due ([AppUpgrade.introPending]: setup
 * hasn't reached "Update completed") and no Pocket engine speaks yet
 * ([ScreenReaderGrace.pocketSpeaks]). The repeats are silent; the first post
 * ([FirstVoiceNotification.postAfterUpgrade]) and a speech attempt's re-post
 * ([SpeechNotices]) keep their sound. Every post of the notice restarts the
 * 12 hours ([FirstVoiceNotification.postUpgradeNotice] records it).
 *
 * Checked at every process start ([check], from start-up) and by an inexact,
 * non-waking alarm ([UpgradeReminderReceiver]) that each check sets for the
 * next one: no library (WorkManager would be a new dependency) and no boot
 * permission. Android drops the alarm at a reboot or force stop; the next
 * process start, which any app's speech request causes, sets it again and
 * posts at once if one is overdue.
 */
object UpgradeReminder {

    const val INTERVAL_MS = 12 * 60 * 60_000L

    /** Epoch ms of the upgrade notice's last post, in `filesDir`. */
    internal const val LAST_POSTED_FILE = "upgrade-notice-at.txt"

    private const val TAG = "UpgradeReminder"

    /** Whether the reminder is wanted: the upgrade intro is due and no Pocket engine speaks. */
    fun wanted(filesDir: File): Boolean = AppUpgrade.introPending(filesDir) && !anyPocketSpeaks(filesDir)

    private fun anyPocketSpeaks(filesDir: File): Boolean =
        (listOf(PocketVoiceCatalog.ENGINE) + PocketLanguages.engineNames)
            .any { !HiddenLanguages.hidesEngine(it) && ScreenReaderGrace.pocketSpeaks(filesDir, it) }

    fun recordPosted(filesDir: File, nowMs: Long) {
        runCatching { File(filesDir, LAST_POSTED_FILE).writeText(nowMs.toString()) }
            .onFailure { Log.w(TAG, "couldn't record the post", it) }
    }

    private fun lastPosted(filesDir: File): Long? =
        runCatching { File(filesDir, LAST_POSTED_FILE).readText().trim().toLong() }.getOrNull()

    /**
     * How long until the next reminder: 0 when one is due now (never posted,
     * [INTERVAL_MS] since the last post, or a clock set back before it).
     */
    internal fun dueInMs(lastPostedMs: Long?, nowMs: Long): Long {
        if (lastPostedMs == null || nowMs < lastPostedMs) return 0L
        return (lastPostedMs + INTERVAL_MS - nowMs).coerceAtLeast(0L)
    }

    /**
     * Post the notice silently when a reminder is [wanted] and due, then set
     * the alarm for the next one; when it isn't wanted, cancel the alarm.
     * True when it posted.
     */
    fun check(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (!wanted(context.filesDir)) {
            alarms.cancel(alarmIntent(context))
            return false
        }
        val due = dueInMs(lastPosted(context.filesDir), nowMs) == 0L
        val posted = due && FirstVoiceNotification.postUpgradeNotice(
            context,
            android.os.LocaleList.getDefault()[0]?.language,
            silent = true,
            nowMs = nowMs,
        )
        if (due) Log.i(TAG, "reminder due: posted=$posted")
        // A due reminder that couldn't show (notifications off) waits a full interval too.
        val next = if (due) INTERVAL_MS else dueInMs(lastPosted(context.filesDir), nowMs)
        alarms.set(AlarmManager.RTC, nowMs + next, alarmIntent(context))
        return posted
    }

    private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, UpgradeReminderReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** [UpgradeReminder]'s alarm. Not exported: only this app's alarm reaches it. */
class UpgradeReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        UpgradeReminder.check(context)
    }
}
