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
 * alert once). A screen-reader user gets it once per alias, and not again
 * after dismissing it until its voice speaks again or the alias is fixed
 * ([TOLD_FILE]). It replaces the engine-missing notice
 * for that request ([engineMissingMayPost]), except when no voice is
 * installed at all: then picking a voice can't help and engine-missing's
 * Engines tab can.
 *
 * **"<stand-in> is speaking for <alias>" (#302C, #302E, Max 2026-12-01).**
 * A system-TTS request whose alias can't speak (an app's alias or the
 * primary) gets a stand-in ([MarmaladeTtsService.SynthParams.fellBack]):
 * the primary when it works and speaks the request's language, else the
 * user's first other alias whose on-device voice works and speaks it (#314),
 * else the default voice of an installed engine that speaks it, else the
 * working primary in any language, else a screen-reader grace user's kept
 * voice (#302G). That posts a silent notice ([FELL_BACK_ID]: no
 * sound, no vibration, no heads-up) naming both (a stand-in voice by its
 * display name),
 * at most once every [FELL_BACK_INTERVAL_MS] whichever alias it names
 * ([FELL_BACK_FILE] keeps the last time across restarts), one at a time.
 * Its tap opens the alias in the editor. Screen-reader users get the same
 * silent notice and no spoken warning (Max: "we don't want to double up
 * screen reader speech").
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

        /** Post the silent "[FellBack.to] is speaking for [FellBack.from]" ([FELL_BACK_INTERVAL_MS] has passed). */
        data class SpokeInstead(val fellBack: FellBack) : Notice
    }

    /**
     * The alias [from] can't speak, so a stand-in spoke for it (#302C,
     * #302E): [to] is its name, an alias's (the primary, the user's alias of
     * the request's language (#314), or [from]'s offline fallback alias) or a
     * voice's display name (an engine's default voice, a grace voice).
     */
    data class FellBack(val from: VoiceAlias, val to: String)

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
        /** A stand-in spoke for an alias that can't (#302C, #302E). */
        val fellBack: FellBack? = null,
        /** [FELL_BACK_INTERVAL_MS] has passed since the last silent notice (or there was none). */
        val fellBackDue: Boolean = true,
    )

    /** Which notice [attempt] posts: the one source of truth (#302). */
    fun decide(attempt: Attempt): Notice {
        if (attempt.introPending) {
            return if (attempt.screenReaderOn || attempt.upgradeShowing) Notice.None else Notice.Upgrade
        }
        attempt.fellBack?.let { return if (attempt.fellBackDue) Notice.SpokeInstead(it) else Notice.None }
        val alias = attempt.emptyAlias ?: return Notice.None
        return when {
            !attempt.voiceInstalled -> Notice.None
            attempt.emptyNoticeFor == alias.id -> Notice.None
            // Before the change to another alias: two apps on two empty
            // aliases would otherwise swap the showing notice for ever.
            attempt.screenReaderOn && attempt.toldScreenReader -> Notice.None
            attempt.emptyNoticeFor != null -> Notice.EmptyAlias(alias, newlyShown = false)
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
    fun onSpeechAttempt(
        context: Context,
        emptyAlias: VoiceAlias? = null,
        voiceInstalled: Boolean = true,
        fellBack: FellBack? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val introPending = AppUpgrade.introPending(context.filesDir)
        if (!introPending && fellBack == null && (emptyAlias == null || !voiceInstalled)) return false
        // Shortcuts to [decide]'s None before the binder calls, for the two
        // states that repeat on every utterance: a fall-back whose notice
        // isn't due, and a screen-reader user while the intro is due.
        val fellBackDue = fellBack != null && fellBackDue(context.filesDir, nowMs)
        if (!introPending && fellBack != null && !fellBackDue) return false
        val screenReaderOn = ScreenReaderGrace.screenReaderOn(context)
        if (introPending && screenReaderOn) return false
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
            fellBack = fellBack,
            fellBackDue = fellBackDue,
        )
        return when (val notice = decide(attempt)) {
            Notice.None -> {
                Log.d(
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
                if (posted && screenReaderOn) tell(context.filesDir, notice.alias)
                Log.i(TAG, "speech attempt: alias ${notice.alias.id} has no voice, posted=$posted newlyShown=${notice.newlyShown}")
            }
            is Notice.SpokeInstead -> postSpokeInstead(context, notice.fellBack).also { posted ->
                if (posted) runCatching { File(context.filesDir, FELL_BACK_FILE).writeText(nowMs.toString()) }
                Log.i(TAG, "speech attempt: ${notice.fellBack.to} spoke for ${notice.fellBack.from.id}, silent notice posted=$posted")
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

    /**
     * The aliases a screen-reader user was shown the notice for, in filesDir:
     * one "<alias id> <voice id>" per line. A line goes when that voice
     * speaks again ([cancelIfSpeaks]) or the alias is fixed or deleted
     * ([aliasFixedOrDeleted]), so a later break tells them again.
     */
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
    private fun postEmptyAlias(context: Context, alias: VoiceAlias): Boolean =
        post(
            context,
            EMPTY_ALIAS_ID,
            alias,
            context.getString(R.string.empty_alias_notice_title, alias.name),
            context.getString(R.string.empty_alias_notice_text, alias.name),
            silent = false,
        )

    /** Post the silent "[FellBack.to] is speaking for [FellBack.from]" (#302C). */
    private fun postSpokeInstead(context: Context, fellBack: FellBack): Boolean =
        post(
            context,
            FELL_BACK_ID,
            fellBack.from,
            context.getString(R.string.alias_fell_back_notice_title, fellBack.from.name, fellBack.to),
            context.getString(R.string.alias_fell_back_notice_text, fellBack.from.name, fellBack.to),
            silent = true,
        )

    /**
     * Post notification [id] about [alias], whose tap opens it in the editor.
     * [silent]: no sound or vibration ever; otherwise it alerts when newly
     * shown and not when it changes while showing (only alert once).
     */
    private fun post(context: Context, id: Int, alias: VoiceAlias, title: String, text: String, silent: Boolean): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        FirstVoiceNotification.ensureChannel(context)
        val tap = PendingIntent.getActivity(
            context,
            // Its own request code: the other notice's tap keeps its alias.
            id,
            Intent(ACTION_OPEN_ALIAS).setClassName(context, FirstVoiceNotification.ENTRY)
                .putExtra(EXTRA_ALIAS_ID, alias.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, FirstVoiceNotification.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .addExtras(Bundle().apply {
                putString(EXTRA_ALIAS_ID, alias.id)
                putString(EXTRA_VOICE_ID, alias.voiceId)
            })
            .build()
        return try {
            manager.notify(id, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "notification not posted", e)
            false
        }
    }

    // -- the silent "spoke instead" notice (#302C) ---------------------------

    /** Its notification id: one at a time, whichever alias it names. */
    const val FELL_BACK_ID = 3021

    /** At most one silent notice per this long (Max 2026-12-01: "every 6 hours"). */
    const val FELL_BACK_INTERVAL_MS = 6 * 60 * 60_000L

    /** When the last silent notice was posted (epoch ms), in filesDir, so a restart keeps the interval. */
    const val FELL_BACK_FILE = "alias-fell-back-notice-at.txt"

    private fun fellBackDue(filesDir: File, nowMs: Long): Boolean {
        val last = runCatching { File(filesDir, FELL_BACK_FILE).readText().trim().toLong() }.getOrNull() ?: return true
        val since = nowMs - last
        // A clock set back counts as due rather than silencing it for good.
        return since < 0 || since >= FELL_BACK_INTERVAL_MS
    }

    /**
     * After an engine or pack install: take either alias notice down when
     * the voice it was posted for speaks now, and forget the screen-reader
     * "told" lines of voices that speak again ([TOLD_FILE]).
     */
    fun cancelIfSpeaks(context: Context) {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.id == EMPTY_ALIAS_ID || it.id == FELL_BACK_ID }
            .forEach { showing ->
                val voiceId = showing.notification.extras.getString(EXTRA_VOICE_ID) ?: return@forEach
                if (emptyVoiceOf(voiceId, context.filesDir) == null) NotificationManagerCompat.from(context).cancel(showing.id)
            }
        rewriteTold(context.filesDir) { (_, voiceId) -> voiceId != null && emptyVoiceOf(voiceId, context.filesDir) == null }
    }

    /**
     * The user saved [aliasId] with a voice that speaks, or deleted it (#302
     * review F10): its notices go, and its screen-reader "told" line, so a
     * later break tells them again.
     */
    fun aliasFixedOrDeleted(context: Context, aliasId: String) {
        cancelFor(context, aliasId)
        rewriteTold(context.filesDir) { (id, _) -> id == aliasId }
    }

    /** An app's route to [aliasId] was removed (#302 review F10): its notices go. */
    fun aliasUnrouted(context: Context, aliasId: String) = cancelFor(context, aliasId)

    /** Take down notices 302 and 3021 when they name [aliasId]. */
    private fun cancelFor(context: Context, aliasId: String) {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { (it.id == EMPTY_ALIAS_ID || it.id == FELL_BACK_ID) && it.notification.extras.getString(EXTRA_ALIAS_ID) == aliasId }
            .forEach { NotificationManagerCompat.from(context).cancel(it.id) }
    }

    /** [TOLD_FILE]'s lines as (alias id, voice id or null for a line without one). */
    private fun toldLines(filesDir: File): List<Pair<String, String?>> =
        runCatching { File(filesDir, TOLD_FILE).readLines() }.getOrDefault(emptyList())
            .mapNotNull { line -> line.trim().takeIf { it.isNotEmpty() }?.split(' ', limit = 2)?.let { it[0] to it.getOrNull(1) } }

    private fun told(filesDir: File): Set<String> = toldLines(filesDir).mapTo(HashSet()) { it.first }

    private fun tell(filesDir: File, alias: VoiceAlias) {
        if (alias.id !in told(filesDir)) runCatching { File(filesDir, TOLD_FILE).appendText("${alias.id} ${alias.voiceId}\n") }
    }

    /** Drop the [TOLD_FILE] lines [drop] picks. */
    private fun rewriteTold(filesDir: File, drop: (Pair<String, String?>) -> Boolean) {
        val lines = toldLines(filesDir)
        val kept = lines.filterNot(drop)
        if (kept.size == lines.size) return
        runCatching { File(filesDir, TOLD_FILE).writeText(kept.joinToString("") { (id, voice) -> if (voice == null) "$id\n" else "$id $voice\n" }) }
    }

    /** [AliasNotices] on this install. */
    fun aliasNotices(context: Context): AliasNotices = object : AliasNotices {
        override fun fixedOrDeleted(aliasId: String) = aliasFixedOrDeleted(context, aliasId)
        override fun unrouted(aliasId: String) = aliasUnrouted(context, aliasId)
    }

    private const val TAG = "SpeechNotices"
}

/**
 * Takes an alias's notices (#302) down when the user fixes it in the app
 * (#302 review F10): the alias editor and the routing sheet call it. Bound
 * in `AppModule` to [SpeechNotices.aliasNotices]; tests pass [NONE] or a
 * recorder.
 */
interface AliasNotices {
    /** [aliasId] was saved with a voice that speaks, or deleted. */
    fun fixedOrDeleted(aliasId: String)

    /** An app's route to [aliasId] was removed. */
    fun unrouted(aliasId: String)

    companion object {
        val NONE: AliasNotices = object : AliasNotices {
            override fun fixedOrDeleted(aliasId: String) = Unit
            override fun unrouted(aliasId: String) = Unit
        }
    }
}
