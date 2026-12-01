package app.marmalade.tts.service

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.AppUpgrade

/**
 * What one speech attempt puts in the notification shade (#302, Max
 * 2026-11-30). [decide] is the one place that says which notice an attempt
 * gets; [onSpeechAttempt] reads the phone's state and posts it.
 *
 * A speech attempt is a system-TTS synthesis request with text
 * ([MarmaladeTtsService.onSynthesizeText]). In-app speech doesn't count: the
 * user is looking at Marmalade then, which opens on the upgrade intro while
 * it is due.
 *
 * **The upgrade notice comes back.** While the 1.4.0 upgrade intro is due
 * ([AppUpgrade.introPending]), an attempt by someone without a screen reader
 * posts the upgrade notice again ([FirstVoiceNotification.postUpgradeNotice],
 * same id, so never two), with sound, when it isn't showing (swiped away, or
 * gone after a reboot). While it shows, nothing: no second notification and
 * no sound. A screen-reader user gets no re-post: the start-up posted it once,
 * and a grace user hears the spoken warning every ten minutes
 * ([app.marmalade.tts.engine.GraceWarning]).
 *
 * "Screen reader on" is [ScreenReaderGrace.screenReaderOn], the grace
 * period's own definition, so the users the ruling sends to the spoken
 * warning are the ones the grace period judged: explore-by-touch on, or an
 * enabled accessibility service that gives spoken feedback.
 */
object SpeechNotices {

    /** What [decide] says one attempt posts. */
    sealed interface Notice {
        /** Nothing new: what's due is showing already, or nothing is due. */
        data object None : Notice

        /** Post the 1.4.0 upgrade notice again, with sound: the intro is due and it isn't showing. */
        data object Upgrade : Notice
    }

    /** The phone's state at one speech attempt, as far as [decide] needs it. */
    data class Attempt(
        val introPending: Boolean,
        val screenReaderOn: Boolean,
        /** The upgrade notice (or anything on its id) is in the shade. */
        val upgradeShowing: Boolean,
    )

    /** Which notice [attempt] posts: the one source of truth (#302). */
    fun decide(attempt: Attempt): Notice = when {
        attempt.introPending -> if (attempt.screenReaderOn || attempt.upgradeShowing) Notice.None else Notice.Upgrade
        else -> Notice.None
    }

    /**
     * A system-TTS speech attempt: post what [decide] says. The common case
     * (no intro due) costs one stat call; the screen-reader and shade checks
     * run only when something could be due. True when a notice was posted.
     */
    fun onSpeechAttempt(context: Context): Boolean {
        val introPending = AppUpgrade.introPending(context.filesDir)
        if (!introPending) return false
        val attempt = Attempt(
            introPending = true,
            screenReaderOn = ScreenReaderGrace.screenReaderOn(context),
            upgradeShowing = isShowing(context, FirstVoiceNotification.NOTIFICATION_ID),
        )
        return when (decide(attempt)) {
            Notice.None -> {
                Log.i(TAG, "speech attempt, intro due: upgrade notice not re-posted (screenReader=${attempt.screenReaderOn} showing=${attempt.upgradeShowing})")
                false
            }
            Notice.Upgrade -> {
                val systemLanguage = android.os.LocaleList.getDefault()[0]?.language
                FirstVoiceNotification.postUpgradeNotice(context, systemLanguage).also {
                    Log.i(TAG, "speech attempt, intro due: upgrade notice re-posted=$it")
                }
            }
        }
    }

    /** Whether this app's notification [id] is in the shade now. */
    internal fun isShowing(context: Context, id: Int): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == id }

    private const val TAG = "SpeechNotices"
}
