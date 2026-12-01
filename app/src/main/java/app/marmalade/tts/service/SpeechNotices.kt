package app.marmalade.tts.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.marmalade.tts.R
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.install.AppUpgrade
import java.io.File

/**
 * What one speech attempt puts in the notification shade (#302, Max
 * 2026-11-30). [decide] is the one place that says which notice an attempt
 * gets; [onSpeechAttempt] reads the phone's state and posts it.
 *
 * A speech attempt is a system-TTS synthesis request with text
 * ([MarmaladeTtsService.onSynthesizeText]). In-app speech doesn't count: the
 * user is looking at Marmalade then, which opens on the upgrade intro while
 * it is due and marks an alias with no voice on screen (#294).
 *
 * **The upgrade notice comes back (#302A).** While the 1.4.0 upgrade intro
 * is due ([AppUpgrade.introPending]), an attempt by someone without a screen
 * reader posts the upgrade notice again
 * ([FirstVoiceNotification.postUpgradeNotice], same id, so never two), with
 * sound, when it isn't showing (swiped away, or gone after a reboot). While
 * it shows, nothing: no second notification and no sound. A screen-reader
 * user gets no re-post: the start-up posted it once, and a grace user hears
 * the spoken warning every ten minutes ([app.marmalade.tts.engine.GraceWarning]).
 * Nothing else is posted while the intro is due: the upgrade notice has
 * priority (#287).
 *
 * **"<alias> has no voice" (#302B).** A request routed to an alias whose
 * voice can't speak here ([emptyVoiceOf], #294; an app's alias, else the
 * primary, [MarmaladeTtsService.SynthParams.emptyAlias]) posts its own
 * notice ([EMPTY_ALIAS_ID]), whose tap opens that alias in the editor. With
 * sound when newly shown; while it shows for that alias, nothing; while it
 * shows for another alias, it changes to this one silently (one id, only
 * alert once). A screen-reader user gets it once per alias and never again
 * after dismissing it ([TOLD_FILE]). It replaces the engine-missing notice
 * for that request ([engineMissingMayPost]), except when no voice is
 * installed at all: then picking a voice can't help and engine-missing's
 * Engines tab can.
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

        /**
         * Post "[alias] has no voice". [newlyShown]: nothing on its id was
         * showing, so it alerts; false: it replaces another alias's showing
         * notice, silently.
         */
        data class EmptyAlias(val alias: VoiceAlias, val newlyShown: Boolean) : Notice
    }

    /** The phone's state at one speech attempt, as far as [decide] needs it. */
    data class Attempt(
        val introPending: Boolean,
        val screenReaderOn: Boolean,
        /** The upgrade notice (or anything on its id) is in the shade. */
        val upgradeShowing: Boolean,
        /** The alias the request was routed to, when its voice can't speak. */
        val emptyAlias: VoiceAlias? = null,
        /** Some voice is installed at all. */
        val voiceInstalled: Boolean = true,
        /** The alias id the "has no voice" notice in the shade names; null when it isn't showing. */
        val emptyNoticeFor: String? = null,
        /** A screen-reader user was already shown [emptyAlias]'s notice ([TOLD_FILE]). */
        val toldScreenReader: Boolean = false,
    )

    /** Which notice [attempt] posts: the one source of truth (#302). */
    fun decide(attempt: Attempt): Notice {
        if (attempt.introPending) {
            return if (attempt.screenReaderOn || attempt.upgradeShowing) Notice.None else Notice.Upgrade
        }
        val alias = attempt.emptyAlias ?: return Notice.None
        return when {
            !attempt.voiceInstalled -> Notice.None
            attempt.emptyNoticeFor == alias.id -> Notice.None
            attempt.emptyNoticeFor != null -> Notice.EmptyAlias(alias, newlyShown = false)
            attempt.screenReaderOn && attempt.toldScreenReader -> Notice.None
            else -> Notice.EmptyAlias(alias, newlyShown = true)
        }
    }

    /**
     * Whether a failure of a request may post the engine-missing notice
     * ([FirstVoiceNotification.engineMissingFor], which also stays quiet
     * while the upgrade intro is due, #287): not when the request reached
     * an alias with no voice ([emptyAlias]) and some voice is installed,
     * whose own notice ([decide]) says what to do.
     */
    fun engineMissingMayPost(emptyAlias: VoiceAlias?, voiceInstalled: Boolean): Boolean =
        emptyAlias == null || !voiceInstalled

    /**
     * A system-TTS speech attempt that reached [emptyAlias] (null: none, or
     * its voice speaks), with [voiceInstalled]: post what [decide] says. The
     * common case (no intro due, no empty alias) costs one stat call; the
     * screen-reader and shade checks run only when something could be due.
     * True when a notice was posted or changed.
     */
    fun onSpeechAttempt(context: Context, emptyAlias: VoiceAlias? = null, voiceInstalled: Boolean = true): Boolean {
        val introPending = AppUpgrade.introPending(context.filesDir)
        if (!introPending && (emptyAlias == null || !voiceInstalled)) return false
        val screenReaderOn = ScreenReaderGrace.screenReaderOn(context)
        val shade = context.getSystemService(NotificationManager::class.java).activeNotifications
        val attempt = Attempt(
            introPending = introPending,
            screenReaderOn = screenReaderOn,
            upgradeShowing = shade.any { it.id == FirstVoiceNotification.NOTIFICATION_ID },
            emptyAlias = emptyAlias,
            voiceInstalled = voiceInstalled,
            emptyNoticeFor = shade.firstOrNull { it.id == EMPTY_ALIAS_ID }
                ?.let { it.notification.extras.getString(EXTRA_ALIAS_ID).orEmpty() },
            toldScreenReader = emptyAlias != null && screenReaderOn && emptyAlias.id in told(context.filesDir),
        )
        return when (val notice = decide(attempt)) {
            Notice.None -> {
                Log.i(
                    TAG,
                    "speech attempt: nothing posted (introDue=$introPending screenReader=$screenReaderOn " +
                        "upgradeShowing=${attempt.upgradeShowing} emptyAlias=${emptyAlias?.id} showingFor=${attempt.emptyNoticeFor})",
                )
                false
            }
            Notice.Upgrade -> {
                val systemLanguage = android.os.LocaleList.getDefault()[0]?.language
                FirstVoiceNotification.postUpgradeNotice(context, systemLanguage).also {
                    Log.i(TAG, "speech attempt, intro due: upgrade notice re-posted=$it")
                }
            }
            is Notice.EmptyAlias -> postEmptyAlias(context, notice.alias).also { posted ->
                if (posted && screenReaderOn) tell(context.filesDir, notice.alias.id)
                Log.i(TAG, "speech attempt: alias ${notice.alias.id} has no voice, posted=$posted newlyShown=${notice.newlyShown}")
            }
        }
    }

    // -- the "has no voice" notice (#302B) -----------------------------------

    /** Its notification id: one at a time, whichever alias it names. */
    const val EMPTY_ALIAS_ID = 302

    /** Its tap: open the alias [EXTRA_ALIAS_ID] in the editor, through [FirstVoiceNotification.ENTRY]. */
    const val ACTION_OPEN_ALIAS = "app.marmalade.tts.action.OPEN_ALIAS"

    /** The alias id, on the tap's intent and in the notification's extras. */
    const val EXTRA_ALIAS_ID = "app.marmalade.tts.extra.ALIAS_ID"

    /** The alias's voice when posted, in the notification's extras ([cancelIfSpeaks]). */
    private const val EXTRA_VOICE_ID = "app.marmalade.tts.extra.VOICE_ID"

    /** The alias ids a screen-reader user was shown the notice for, one per line, in filesDir. */
    const val TOLD_FILE = "empty-alias-notice-told.txt"

    /**
     * The alias a start of MainActivity should open in the editor: the
     * notice's tap only (the non-exported [FirstVoiceNotification.ENTRY]),
     * never another app's intent.
     */
    fun aliasToOpen(context: Context, intent: Intent?): String? =
        intent?.takeIf {
            it.component == ComponentName(context, FirstVoiceNotification.ENTRY) && it.action == ACTION_OPEN_ALIAS
        }?.getStringExtra(EXTRA_ALIAS_ID)

    /** Post (or change) "[alias] has no voice". False when notifications are off for the app. */
    private fun postEmptyAlias(context: Context, alias: VoiceAlias): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        FirstVoiceNotification.ensureChannel(context)
        val tap = PendingIntent.getActivity(
            context,
            EMPTY_ALIAS_ID,
            Intent(ACTION_OPEN_ALIAS).setClassName(context, FirstVoiceNotification.ENTRY)
                .putExtra(EXTRA_ALIAS_ID, alias.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = context.getString(R.string.empty_alias_notice_text, alias.name)
        val notification = NotificationCompat.Builder(context, FirstVoiceNotification.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(context.getString(R.string.empty_alias_notice_title, alias.name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            // A change to another alias while it shows makes no sound; a post after a dismissal does.
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply {
                putString(EXTRA_ALIAS_ID, alias.id)
                putString(EXTRA_VOICE_ID, alias.voiceId)
            })
            .build()
        return try {
            manager.notify(EMPTY_ALIAS_ID, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "notification not posted", e)
            false
        }
    }

    /**
     * After an engine or pack install: take the notice down when the voice
     * it was posted for speaks now.
     */
    fun cancelIfSpeaks(context: Context) {
        val showing = context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == EMPTY_ALIAS_ID } ?: return
        val voiceId = showing.notification.extras.getString(EXTRA_VOICE_ID) ?: return
        if (emptyVoiceOf(voiceId, context.filesDir) == null) NotificationManagerCompat.from(context).cancel(EMPTY_ALIAS_ID)
    }

    private fun told(filesDir: File): Set<String> =
        runCatching { File(filesDir, TOLD_FILE).readLines().filterTo(HashSet()) { it.isNotBlank() } }.getOrDefault(emptySet())

    private fun tell(filesDir: File, aliasId: String) {
        if (aliasId !in told(filesDir)) runCatching { File(filesDir, TOLD_FILE).appendText("$aliasId\n") }
    }

    private const val TAG = "SpeechNotices"
}
