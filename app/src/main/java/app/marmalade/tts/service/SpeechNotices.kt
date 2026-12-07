package app.marmalade.tts.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.R
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.downloadEngineFor
import app.marmalade.tts.data.downloadName
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.UnreadLanguage
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.ui.formatBytes
import java.io.File
import java.util.Locale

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
 * **The upgrade notice comes back (#302A).** While the 2.0.0 upgrade intro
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
 * A system-TTS request whose alias can't speak gets a stand-in, always
 * on-device ([SpeakerResolver], rows a to e;
 * [MarmaladeTtsService.SynthParams.fellBack]). That posts a silent notice
 * ([FELL_BACK_ID]: no sound, no vibration, no heads-up) naming both (a
 * stand-in voice by its display name), at most once every
 * [FELL_BACK_INTERVAL_MS] whichever alias it names ([FELL_BACK_FILE] keeps
 * the last time across restarts), one at a time. Its tap opens the alias in
 * the editor. Screen-reader users get the same silent notice and no spoken
 * warning (Max: "we don't want to double up screen reader speech"). An
 * alias whose voice failed (a cloud provider, an on-device engine that
 * wouldn't load: q11) gets its own wording (#371, Max 2026-12-07): "Cloud
 * voice for Nova failed" or "Offline voice for Nova failed", then "Alba
 * spoke instead." or, when nothing else could, "Nothing else could read
 * it." ([failedVoiceNotice]); not when the phone was offline (Max
 * 2026-12-02, [NetworkState.looksOffline]), at most once every
 * [FELL_BACK_INTERVAL_MS] on its own clock ([CLOUD_FAILED_FILE], review
 * L21): a stand-in for an alias with no voice doesn't keep a provider's
 * failure unannounced.
 *
 * **"Couldn't read some text" (#295, Max 2026-12-02).** A request whose text
 * had letters, none of which the voice that spoke (a stand-in, an offline
 * fallback) can read, so nothing was said ([app.marmalade.tts.preprocessing.PreparedText.unread]):
 * a silent notice on its own id ([UNREAD_ID]), at most once every
 * [FELL_BACK_INTERVAL_MS] whichever language ([UNREAD_FILE]). Not for partly
 * skipped text, nor blank, emoji-only or punctuation-only text. It names the
 * text's language when the text settles it ([UnreadLanguage]) and never holds
 * the text. It comes after the upgrade notice and "has no voice", and takes
 * the place of "is speaking for", since nobody spoke. Fresh installs get it
 * too, the download offer included ([OFFER_DOWNLOAD_ON_FRESH_INSTALLS]).
 *
 * **"Looks like you're reading Italian" (#334, Max 2026-12-05).** A request
 * whose text is clearly in a language the app recognises (English included,
 * #339), with no alias or installed voice for it, is read by a voice of
 * another language, accent and all ([SpeakerResolver.downloadHint]); when
 * this build's catalog has that language's engine ([offerFor]), a silent
 * notice on its own id ([HINT_ID]) offers it. At most once every
 * [FELL_BACK_INTERVAL_MS] whichever language ([HINT_FILE], its own file,
 * mirroring [UNREAD_FILE]'s limit); never for a language the user tapped
 * "Don't remind me for <language>" on ([DownloadHintReceiver]), nor while the
 * engine is downloading or installed, nor while engine-missing offers it.
 * Its tap opens the Engines tab, which downloads nothing by itself. It comes
 * last: any other notice that is due takes its place. Screen-reader users
 * get it too. Never the text; each post or suppression logs one line.
 *
 * "Screen reader on" is [screenReaderOn]: explore-by-touch on, or an
 * enabled spoken-feedback service that can explore by touch (TalkBack).
 * Not Select to Speak, which declares spoken feedback too but reads only
 * what a sighted user selects (review L22, as [NoVoiceLine.screenReaderOf]).
 */
object SpeechNotices {

    /** What [decide] says one attempt posts. */
    sealed interface Notice {
        /** Nothing new: what's due is showing already, or nothing is due. */
        data object None : Notice

        /** Post the 2.0.0 upgrade notice again, with sound: the intro is due and it isn't showing. */
        data object Upgrade : Notice

        /**
         * Post "[alias] has no voice". [newlyShown]: nothing on its id was
         * showing, so it alerts; false: it replaces another alias's showing
         * notice, silently.
         */
        data class EmptyAlias(val alias: VoiceAlias, val newlyShown: Boolean) : Notice

        /** Post the silent "[FellBack.to] is speaking for [FellBack.from]" ([FELL_BACK_INTERVAL_MS] has passed). */
        data class SpokeInstead(val fellBack: FellBack) : Notice

        /** Post the silent "couldn't read some text" (#295). */
        data class Unread(val about: UnreadAbout) : Notice

        /** Post the silent "Looks like you're reading <language>" (#334). */
        data class DownloadHint(val offer: Offer) : Notice
    }

    /**
     * A request's text, clearly in [language], that a voice of another
     * language read because nothing here speaks it (#334,
     * [SpeakerResolver.downloadHint]). [muted]: the languages the user said
     * not to be reminded of ([app.marmalade.tts.data.SettingsRepository.downloadHintMuted]),
     * null when unreadable; [fetched]: whether an engine (or its [Offer.pack])
     * is downloading or installed. Both asked only when the hint is due.
     */
    class ForeignText(val language: String, val muted: () -> Set<String>?, val fetched: (engine: String, pack: String?) -> Boolean)

    /** What this build's catalog offers for [language]: [engine], or its [pack], a [sizeBytes] download. */
    data class Offer(val language: String, val engine: String, val pack: String?, val sizeBytes: Long)

    /**
     * The download this build's catalog has for [language]: the first engine
     * [EngineCatalog.visibleTo] lists for it without developer mode (so a
     * hidden language's engine is in neither flavour and an F-Droid-only one
     * not on Play), and a pack-based engine's pack of it; null when none.
     */
    internal fun offerFor(language: String, flavor: String = BuildConfig.FLAVOR): Offer? {
        val engine = EngineCatalog.visibleTo(showDeveloper = false, flavor = flavor)
            .firstOrNull { e -> e.languageCodes.any { UserLanguages.code(it) == language } } ?: return null
        val pack = VoicePackCatalog.packFor(engine.name, language)
        return Offer(language, engine.name, pack?.id, (pack?.archive ?: engine.archive).sizeBytes)
    }

    /**
     * A request's text the voice could read none of; [language], the one it
     * is clearly in when its letters don't say ([SpeakerChoice.unreadLanguage],
     * Latin text); and the languages (BCP-47) this install has an on-device
     * voice for, asked only when needed.
     */
    class UnreadText(val text: String, val language: String? = null, val spokenLanguages: () -> Collection<String>)

    /** What the "couldn't read some text" notice says about the text (#295). */
    sealed interface UnreadAbout {
        /** Its language ([language], ISO-639-1) has no voice in this build: a hidden one (Hindi, Chinese, Ukrainian) included. */
        data class Unsupported(val language: String) : UnreadAbout

        /** This build's catalog has [engine] for it, a [sizeBytes] download. */
        data class Downloadable(val language: String, val engine: String, val sizeBytes: Long) : UnreadAbout

        /** The text doesn't settle its language, or a voice for it is installed but another one was asked. */
        data object Unclear : UnreadAbout
    }

    /**
     * Whether the "couldn't read some text" notice offers a download on a
     * fresh install too. Engine-missing never posts there (Max's older rule,
     * [FirstVoiceNotification.engineMissingFor]); his words on this notice
     * (2026-12-02) set no such limit. **Asked of Max, not yet answered**:
     * false gives a fresh install [UnreadAbout.Unclear]'s text instead.
     */
    const val OFFER_DOWNLOAD_ON_FRESH_INSTALLS = true

    /**
     * What the notice says about [text]: its language when the text settles
     * it ([UnreadLanguage], else [clearLanguage], the resolver's for Latin
     * text, #354 F1; never the request's label), and whether this
     * build's catalog ([EngineCatalog.visibleTo] without developer mode, so a
     * hidden language's engine is in neither flavour and an F-Droid-only one
     * not on Play) has a voice for it. [spokenLanguages]: see [UnreadText].
     */
    internal fun unreadAbout(
        text: String,
        spokenLanguages: () -> Collection<String>,
        mayOfferDownload: Boolean,
        flavor: String = BuildConfig.FLAVOR,
        clearLanguage: String? = null,
    ): UnreadAbout {
        val language = UnreadLanguage.of(text) ?: clearLanguage ?: return UnreadAbout.Unclear
        if (spokenLanguages().any { UserLanguages.code(it) == language }) return UnreadAbout.Unclear
        val offer = offerFor(language, flavor) ?: return UnreadAbout.Unsupported(language)
        if (!mayOfferDownload) return UnreadAbout.Unclear
        return UnreadAbout.Downloadable(language, offer.engine, offer.sizeBytes)
    }

    /**
     * The alias [from] can't speak, so a stand-in spoke for it (#302C,
     * #302E): [to] is its name, an alias's (the primary, the user's alias of
     * the text's language, or [from]'s offline fallback alias) or a
     * voice's display name (an engine's default voice, a grace voice).
     * Null [to] only with [failed]: nobody spoke for it (a screen reader
     * heard #335's line instead, review F5; or nobody could, #354 F3).
     */
    data class FellBack(
        val from: VoiceAlias,
        val to: String?,
        /**
         * Which of [from]'s voices failed: a cloud provider's call (#317), or
         * an on-device engine that wouldn't load (q11). Null: [from] has no
         * voice ("is speaking for", whose text says so).
         */
        val failed: FailedVoice? = null,
    ) {
        val voiceFailed: Boolean get() = failed != null
    }

    /** The kind of voice whose failure a [FellBack] reports (#371): its notice's title names it. */
    enum class FailedVoice { CLOUD, ON_DEVICE }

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
        /** The voice could read none of the text (#295): what its notice would say. */
        val unread: UnreadAbout? = null,
        /** [FELL_BACK_INTERVAL_MS] has passed since the last "couldn't read some text" (or there was none). */
        val unreadDue: Boolean = true,
        /** The engine-missing notice offers [unread]'s download already ([FirstVoiceNotification.offers]). */
        val engineMissingOffersIt: Boolean = false,
        /** The download hint's offer (#334): a clear paragraph in a language with no voice was read by another one. */
        val hint: Offer? = null,
        /** [FELL_BACK_INTERVAL_MS] has passed since the last download hint (or there was none). */
        val hintDue: Boolean = true,
    )

    /** Which notice [attempt] posts: the one source of truth (#302). */
    fun decide(attempt: Attempt): Notice {
        if (attempt.introPending) {
            return if (attempt.screenReaderOn || attempt.upgradeShowing) Notice.None else Notice.Upgrade
        }
        // A stand-in that could read nothing spoke for nobody (#295).
        if (attempt.unread == null) {
            attempt.fellBack?.let {
                if (attempt.fellBackDue) return Notice.SpokeInstead(it)
                // Within its six hours only the download hint may still come (#334).
                if (attempt.emptyAlias != null) return Notice.None
            }
        }
        val alias = attempt.emptyAlias ?: return when {
            attempt.unread != null -> attempt.unread.takeIf { attempt.unreadDue && !attempt.engineMissingOffersIt }?.let(Notice::Unread)
            // Last of all: the text was read, by a voice of another language (#334).
            else -> attempt.hint?.takeIf { attempt.hintDue }?.let(Notice::DownloadHint)
        } ?: Notice.None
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

    /** Whether a screen reader is on (see the class doc): [touchExploration], else a [services] one that explores by touch. */
    internal fun screenReaderOn(touchExploration: Boolean, services: () -> List<NoVoiceLine.EnabledService>): Boolean =
        touchExploration || services().any { it.exploresByTouch }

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
     * its voice speaks), with [voiceInstalled], a stand-in that spoke
     * ([fellBack]) or text nobody could read ([unread]): post what [decide]
     * says. The
     * common case (no intro due, no empty alias) costs one stat call; the
     * screen-reader and shade checks run only when something could be due.
     * True when a notice was posted or changed.
     */
    fun onSpeechAttempt(
        context: Context,
        emptyAlias: VoiceAlias? = null,
        voiceInstalled: Boolean = true,
        fellBack: FellBack? = null,
        unread: UnreadText? = null,
        foreign: ForeignText? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val introPending = AppUpgrade.introPending(context.filesDir)
        if (!introPending && fellBack == null && unread == null && foreign == null && (emptyAlias == null || !voiceInstalled)) return false
        // Shortcuts to [decide]'s None before the binder calls, for the
        // states that repeat on every utterance: a fall-back or unreadable
        // text whose notice isn't due, and a screen-reader user while the
        // intro is due.
        val fellBackDue = fellBack != null && silentDue(context.filesDir, fellBackFile(fellBack), nowMs)
        // The download hint only counts when nothing else could be due: it comes last ([decide]).
        val hintAlone = foreign != null && unread == null && emptyAlias == null && (fellBack == null || !fellBackDue)
        val hintDue = hintAlone && silentDue(context.filesDir, HINT_FILE, nowMs)
        if (!introPending && hintAlone && !hintDue) return hintSuppressed(foreign, "within six hours of the last one")
        // Its own checks first, before any binder call: a muted language repeats on every utterance.
        val hint = if (hintDue && !introPending) hintOffer(context, foreign!!, nowMs) else null
        if (!introPending && unread == null && fellBack != null && !fellBackDue && hint == null) return false
        if (!introPending && hintAlone && hint == null) return false
        val unreadDue = unread != null && silentDue(context.filesDir, UNREAD_FILE, nowMs)
        if (!introPending && unread != null && emptyAlias == null && !unreadDue) return false
        // Nothing could show, so nothing is recorded as shown and every notice stays due (#318).
        if (!FirstVoiceNotification.canShow(context)) {
            if (hint != null) hintSuppressed(foreign, "notifications are off")
            return false
        }
        val screenReaderOn = screenReaderOn(context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true) {
            NoVoiceLine.enabledServices(context)
        }
        if (introPending && screenReaderOn) return false
        val shade = context.getSystemService(NotificationManager::class.java).activeNotifications
        val about = unread?.let {
            unreadAbout(it.text, it.spokenLanguages, OFFER_DOWNLOAD_ON_FRESH_INSTALLS || AppUpgrade.wasUpgraded(context.filesDir), clearLanguage = it.language)
        }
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
            unread = about,
            unreadDue = unreadDue,
            engineMissingOffersIt = about is UnreadAbout.Downloadable && FirstVoiceNotification.offers(context, about.engine, nowMs),
            hint = hint,
            hintDue = hintDue,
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
                if (posted) runCatching { File(context.filesDir, fellBackFile(notice.fellBack)).writeText(nowMs.toString()) }
                // Null "to": nobody spoke for a voice that failed ("Nothing else could read it.").
                Log.i(TAG, "speech attempt: ${notice.fellBack.to ?: "nobody"} spoke for ${notice.fellBack.from.id}, silent notice posted=$posted")
            }
            is Notice.Unread -> postUnread(context, notice.about, nowMs).also { posted ->
                // Its kind and language only, never the text.
                Log.i(TAG, "speech attempt: text the voice can't read (${notice.about}), silent notice posted=$posted")
            }
            is Notice.DownloadHint -> postDownloadHint(context, notice.offer, nowMs).also { posted ->
                // Its language and engine only, never the text.
                Log.i(TAG, "speech attempt: clear ${notice.offer.language} text read by another language's voice, download hint posted=$posted (${notice.offer.engine})")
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

    /** Post (or change) "[alias] has no voice". False when it can't show. */
    private fun postEmptyAlias(context: Context, alias: VoiceAlias): Boolean =
        post(
            context,
            EMPTY_ALIAS_ID,
            alias,
            context.getString(R.string.empty_alias_notice_title, alias.name),
            context.getString(R.string.empty_alias_notice_text, alias.name),
            silent = false,
        )

    /** Post the silent "[FellBack.to] is speaking for [FellBack.from]" (#302C), or a failed voice's notice ([failedVoiceNotice]). */
    private fun postSpokeInstead(context: Context, fellBack: FellBack): Boolean {
        val (title, text) = fellBack.failed?.let { failedVoiceNotice(context, fellBack.from, it, fellBack.to) }
            ?: (context.getString(R.string.alias_fell_back_notice_title, fellBack.from.name, fellBack.to) to
                context.getString(R.string.alias_fell_back_notice_text, fellBack.from.name, fellBack.to))
        return post(context, FELL_BACK_ID, fellBack.from, title, text, silent = true, offerDownload = !fellBack.voiceFailed)
    }

    /**
     * A failed voice's notice, title and text (#371, Max 2026-12-07): "Cloud
     * voice for Nova failed" ([FailedVoice.CLOUD]) or "Offline voice for Nova
     * failed" ([FailedVoice.ON_DEVICE]), then "Alba spoke instead." ([to]) or
     * "Nothing else could read it." (null [to]).
     */
    internal fun failedVoiceNotice(context: Context, alias: VoiceAlias, failed: FailedVoice, to: String?): Pair<String, String> {
        val title = when (failed) {
            FailedVoice.CLOUD -> R.string.voice_failed_cloud_title
            FailedVoice.ON_DEVICE -> R.string.voice_failed_offline_title
        }
        val text = to?.let { context.getString(R.string.voice_failed_spoke_instead, it) } ?: context.getString(R.string.voice_failed_nobody)
        return context.getString(title, alias.name) to text
    }

    /**
     * Post notification [id] about [alias], whose tap opens it in the editor.
     * [silent]: no sound or vibration ever; otherwise it alerts when newly
     * shown and not when it changes while showing (only alert once).
     *
     * [offerDownload]: when the alias's voice isn't on the phone and Engines
     * lists its engine, the notice offers what its card does (#354 U5, Max
     * 2026-12-02 C): the card's reason in place of [text], and "Download",
     * which, like the tap, opens Engines on that engine.
     */
    private fun post(
        context: Context,
        id: Int,
        alias: VoiceAlias,
        title: String,
        text: String?,
        silent: Boolean,
        offerDownload: Boolean = true,
    ): Boolean {
        val extras = Bundle().apply {
            putString(EXTRA_ALIAS_ID, alias.id)
            putString(EXTRA_VOICE_ID, alias.voiceId)
        }
        val empty = if (offerDownload) emptyVoiceOf(alias.voiceId, context.filesDir) as? EmptyVoice.NotDownloaded else null
        val engine = empty?.let { downloadEngineFor(it, EngineCatalog.visibleTo(showDeveloper = false).mapTo(HashSet()) { e -> e.name }) }
        if (engine != null) {
            // Its own request code: the other notices' taps keep their engine or alias.
            val tap = FirstVoiceNotification.openEnginesTap(context, engine, id)
            val download = NotificationCompat.Action(0, context.getString(R.string.alias_empty_download), tap)
            val reason = context.getString(R.string.alias_empty_not_downloaded, empty.downloadName())
            return post(context, id, title, reason, silent, tap, extras, download)
        }
        val tap = PendingIntent.getActivity(
            context,
            // Its own request code: the other notice's tap keeps its alias.
            id,
            Intent(ACTION_OPEN_ALIAS).setClassName(context, FirstVoiceNotification.ENTRY)
                .putExtra(EXTRA_ALIAS_ID, alias.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return post(context, id, title, text, silent, tap, extras)
    }

    /** Post notification [id] on the "Voice setup" channel; false when it can't show ([FirstVoiceNotification.canShow]). */
    private fun post(
        context: Context,
        id: Int,
        title: String,
        text: String?,
        silent: Boolean,
        tap: PendingIntent,
        extras: Bundle,
        action: NotificationCompat.Action? = null,
    ): Boolean {
        if (!FirstVoiceNotification.canShow(context)) return false
        val notification = NotificationCompat.Builder(context, FirstVoiceNotification.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_marmalade)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .addExtras(extras)
            .apply { action?.let(::addAction) }
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(id, notification)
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

    /** When a failed voice's notice was last posted (epoch ms): its own six hours, apart from [FELL_BACK_FILE]'s. The name is from when only cloud voices failed over; it stays, as it is on disk. */
    const val CLOUD_FAILED_FILE = "cloud-failed-notice-at.txt"

    private fun fellBackFile(fellBack: FellBack) = if (fellBack.voiceFailed) CLOUD_FAILED_FILE else FELL_BACK_FILE

    /** Whether [FELL_BACK_INTERVAL_MS] has passed since the time in [file] ([FELL_BACK_FILE], [UNREAD_FILE]). */
    private fun silentDue(filesDir: File, file: String, nowMs: Long): Boolean {
        val last = runCatching { File(filesDir, file).readText().trim().toLong() }.getOrNull() ?: return true
        val since = nowMs - last
        // A clock set back counts as due rather than silencing it for good.
        return since < 0 || since >= FELL_BACK_INTERVAL_MS
    }

    // -- the silent "couldn't read some text" notice (#295) -------------------

    /** Its notification id: one at a time, whichever language. */
    const val UNREAD_ID = 295

    /** When it was last posted (epoch ms), in filesDir: its own limit, apart from [FELL_BACK_FILE]'s. */
    const val UNREAD_FILE = "unread-text-notice-at.txt"

    /**
     * Post the silent "couldn't read some text". The time is stored first, and
     * without it nothing is posted: TalkBack may read the notification aloud
     * through this engine, and on a phone in a language the voice can't read
     * that request is itself unreadable, so an unlimited post could go round
     * for ever.
     */
    private fun postUnread(context: Context, about: UnreadAbout, nowMs: Long): Boolean {
        if (runCatching { File(context.filesDir, UNREAD_FILE).writeText(nowMs.toString()) }.isFailure) return false
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        fun name(language: String) = Locale.forLanguageTag(language).getDisplayLanguage(locale)
        val text = when (about) {
            is UnreadAbout.Unsupported -> context.getString(R.string.unread_notice_unsupported, name(about.language))
            is UnreadAbout.Downloadable ->
                context.getString(R.string.unread_notice_downloadable, name(about.language), formatBytes(context, about.sizeBytes))
            UnreadAbout.Unclear -> context.getString(R.string.unread_notice_unclear)
        }
        val engine = (about as? UnreadAbout.Downloadable)?.engine
        val tap = if (engine != null) {
            FirstVoiceNotification.openEnginesTap(context, engine, requestCode = UNREAD_ID)
        } else {
            // Just the app: no action or extra that [MainActivity] acts on.
            PendingIntent.getActivity(
                context,
                UNREAD_ID,
                Intent(Intent.ACTION_MAIN).setClassName(context, FirstVoiceNotification.ENTRY)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val extras = Bundle().apply { engine?.let { putString(FirstVoiceNotification.EXTRA_ENGINE, it) } }
        return post(context, UNREAD_ID, context.getString(R.string.unread_notice_title), text, silent = true, tap, extras)
    }

    // -- the silent download hint (#334) --------------------------------------

    /** Its notification id: one at a time, whichever language. */
    const val HINT_ID = 334

    /** When it was last posted (epoch ms), in filesDir: its own six hours, apart from the other silent notices' (mirrors [UNREAD_FILE]). */
    const val HINT_FILE = "download-hint-notice-at.txt"

    /** Its button's action ([DownloadHintReceiver]): don't remind me for [EXTRA_HINT_LANGUAGE]. */
    const val ACTION_MUTE_HINT = "app.marmalade.tts.action.MUTE_DOWNLOAD_HINT"

    /** The hint's language (ISO-639-1), on its button's intent and in its extras. */
    const val EXTRA_HINT_LANGUAGE = "app.marmalade.tts.extra.HINT_LANGUAGE"

    /**
     * [foreign]'s offer, when the hint may post: the catalog has its engine,
     * the user didn't turn the language off, the engine isn't downloading or
     * installed, and engine-missing isn't offering it already. Logs why not.
     */
    private fun hintOffer(context: Context, foreign: ForeignText, nowMs: Long): Offer? {
        val language = foreign.language
        val offer = offerFor(language) ?: return null.also { hintSuppressed(foreign, "this build's catalog has no engine for it") }
        val muted = foreign.muted() ?: return null.also { hintSuppressed(foreign, "the settings couldn't be read") }
        if (language in muted) return null.also { hintSuppressed(foreign, "the user said not to be reminded") }
        if (foreign.fetched(offer.engine, offer.pack)) return null.also { hintSuppressed(foreign, "${offer.engine} is downloading or installed") }
        if (FirstVoiceNotification.offers(context, offer.engine, nowMs)) return null.also { hintSuppressed(foreign, "engine-missing offers ${offer.engine}") }
        return offer
    }

    /**
     * One log line for a hint that isn't posted, and why; false, for
     * [onSpeechAttempt]. Info the first time in a row for that language and
     * reason, debug after: a screen reader repeats it on every utterance.
     */
    private fun hintSuppressed(foreign: ForeignText?, why: String): Boolean {
        val line = "speech attempt: clear ${foreign?.language} text read by another language's voice, no download hint: $why"
        if (line != lastSuppressed) Log.i(TAG, line) else Log.d(TAG, line)
        lastSuppressed = line
        return false
    }

    @Volatile private var lastSuppressed: String? = null

    /**
     * Post the silent "Looks like you're reading <language>". The time is
     * stored first, and without it nothing is posted: TalkBack may read the
     * notification aloud through this engine, in a language that may be the
     * very one, so an unlimited post could go round (as [postUnread]).
     */
    private fun postDownloadHint(context: Context, offer: Offer, nowMs: Long): Boolean {
        if (runCatching { File(context.filesDir, HINT_FILE).writeText(nowMs.toString()) }.isFailure) return false
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val name = Locale.forLanguageTag(offer.language).getDisplayLanguage(locale)
        val text = context.getString(R.string.download_hint_text, name, formatBytes(context, offer.sizeBytes))
        val mute = PendingIntent.getBroadcast(
            context,
            HINT_ID,
            Intent(ACTION_MUTE_HINT).setClass(context, DownloadHintReceiver::class.java).putExtra(EXTRA_HINT_LANGUAGE, offer.language),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val extras = Bundle().apply {
            putString(FirstVoiceNotification.EXTRA_ENGINE, offer.engine)
            putString(EXTRA_HINT_LANGUAGE, offer.language)
        }
        return post(
            context,
            HINT_ID,
            context.getString(R.string.download_hint_title, name),
            text,
            silent = true,
            FirstVoiceNotification.openEnginesTap(context, offer.engine, requestCode = HINT_ID),
            extras,
            NotificationCompat.Action(0, context.getString(R.string.download_hint_mute, name), mute),
        )
    }

    /**
     * The language "Don't remind me for <language>" was tapped for, from its
     * button's [intent] (null for anything else); the hint goes. The caller
     * stores it ([DownloadHintReceiver]).
     */
    fun hintMuteRequested(context: Context, intent: Intent?): String? {
        if (intent?.action != ACTION_MUTE_HINT) return null
        val language = intent.getStringExtra(EXTRA_HINT_LANGUAGE)?.takeIf { it.isNotBlank() } ?: return null
        NotificationManagerCompat.from(context).cancel(HINT_ID)
        Log.i(TAG, "download hint: the user said not to be reminded for $language")
        return language
    }

    /** [engine] was just installed: a notice offering its download goes. */
    fun cancelOfferOf(context: Context, engine: String) {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { (it.id == UNREAD_ID || it.id == HINT_ID) && it.notification.extras.getString(FirstVoiceNotification.EXTRA_ENGINE) == engine }
            .forEach { NotificationManagerCompat.from(context).cancel(it.id) }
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
