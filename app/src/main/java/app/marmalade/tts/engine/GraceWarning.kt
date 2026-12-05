package app.marmalade.tts.engine

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.media.AudioManager
import android.util.Log
import app.marmalade.tts.R
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * The spoken warning of the screen-reader grace period (#266,
 * [ScreenReaderGrace]): before speech in a kept Kitten or Kokoro voice, at
 * most once every [ScreenReaderGrace.WARNING_INTERVAL_MS], the same engine
 * and voice say that Marmalade has updated, that a Pocket voice needs
 * installing, and that a future update removes Kokoro and Kitten. Never on
 * any other voice, even for the same user. The app stays usable; switching
 * voices is how it stops.
 *
 * It wraps the engines in [EngineRegistry] ([wrap]), so every path that
 * speaks (system TTS, the Narrator, the Speak screen) gets it through the
 * normal pipeline: chunk mode, effects, the watermark.
 *
 * The same wrapper picks the language [ScreenReaderGrace.SIWIS] reads in
 * when nothing set one (#267, [siwisReading]): the text's language, with
 * the phone's as the prior, through Kokoro's phonemizer for it. System TTS
 * can't tell: Android stamps a request with the voice's own locale (French)
 * once a client has called setLanguage.
 */
@Singleton
class GraceWarning internal constructor(
    private val filesDir: File,
    /** The warning in the voice's language: its text and the phonemization language to read it with (null = the voice's own). */
    private val textFor: (voiceId: String) -> WarningText,
    /** A call is ringing or active ([ScreenReaderGrace.SKIP_DURING_CALLS]). */
    private val inCall: () -> Boolean,
    /** The packages of the screen readers that are on ([ScreenReaderGrace.WARN_ON_ANY_CALLER] off). */
    private val screenReaders: () -> Set<String>,
    /** The language of [text] (ISO-639-1) for Siwis to read it in ([ScreenReaderGrace.siwisPhonemization]). */
    private val textLanguage: (text: String) -> String,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** A monotonic clock for how long the warning has played. */
    internal val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Where the "heard" check waits ([heardUnlessStopped]). */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    @Inject
    constructor(@ApplicationContext context: Context, route: LanguageRoute) : this(
        filesDir = context.filesDir,
        textFor = { voiceId -> warningText(context, voiceId) },
        inCall = {
            context.getSystemService(AudioManager::class.java)?.mode in
                setOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)
        },
        screenReaders = { ScreenReaderGrace.screenReaderPackages(context) },
        textLanguage = { text -> siwisTextLanguage(route, text) },
    )

    /**
     * The phonemization language for [voiceId] reading [text], given the
     * caller's [requested] one: [ScreenReaderGrace.SIWIS] with none set (or
     * "auto") reads the text's language when Kokoro has a phonemizer for it,
     * else her own French; every other voice keeps [requested].
     */
    internal fun siwisReading(voiceId: String, text: String, requested: String?): String? {
        if (!readsTextLanguage(voiceId, requested)) return requested
        val language = textLanguage(text)
        // So logcat tells which phonemizer each Siwis utterance used.
        return ScreenReaderGrace.siwisPhonemization(language).also { Log.i(TAG, "Siwis reads $language as ${it ?: "fr-fr (her own)"}") }
    }

    /** What the warning says and how to read it. */
    data class WarningText(val text: String, val phonemizationLanguage: String?)

    /** When the warning last counted as heard, in [nowMs] time; kept in a file so a process restart doesn't repeat it early. */
    private val heardFile = File(filesDir, HEARD_FILE)

    @Volatile
    private var lastHeardMs: Long? = null

    private fun lastHeard(): Long =
        lastHeardMs ?: (runCatching { heardFile.readText().trim().toLong() }.getOrDefault(NEVER)).also { lastHeardMs = it }

    internal fun markHeard() {
        val now = nowMs()
        lastHeardMs = now
        runCatching { heardFile.writeText(now.toString()) }
        Log.i(TAG, "warning heard")
    }

    /** The warning to speak before [voiceId]'s speech now, or null. */
    internal suspend fun dueFor(voiceId: String): WarningText? {
        // Decided and kept only: before start-up decides, a kept-looking
        // voice still speaks ([ScreenReaderGrace.isKept]) but isn't warned.
        if (ScreenReaderGrace.read(filesDir)?.contains(voiceId) != true) return null
        if (!isDue(nowMs(), lastHeard())) return null
        if (ScreenReaderGrace.SKIP_DURING_CALLS && inCall()) return null
        if (!ScreenReaderGrace.WARN_ON_ANY_CALLER) {
            val caller = currentCoroutineContext()[SpeechRequest]?.callerPackage
            if (caller == null || caller !in screenReaders()) return null
        }
        // Siwis reads the warning in its own language too (#267).
        return textFor(voiceId).let { w -> if (w.phonemizationLanguage != null) w else w.copy(phonemizationLanguage = siwisReading(voiceId, w.text, null)) }
    }

    /**
     * Count the warning heard once it has played [ScreenReaderGrace.HEARD_AFTER_MS]
     * (or all of it, when it plays for less: [playMs]) from its first audio
     * at [startedAt] ([elapsedMs] time), unless [request] was stopped by
     * then. An engine renders ahead of playback, so the render finishing
     * says nothing; the request is what a screen reader cancels when the
     * user swipes on, and a request that ran to its end was played out.
     */
    internal fun heardUnlessStopped(request: Job?, startedAt: Long, playMs: Long) {
        val waitMs = startedAt + minOf(ScreenReaderGrace.HEARD_AFTER_MS, playMs) - elapsedMs()
        scope.launch {
            delay(waitMs.coerceAtLeast(0))
            if (request?.isCancelled != true) markHeard()
        }
    }

    /** [engine], with the warning in front of a kept voice's speech when it is due. */
    fun wrap(engine: TtsEngine): TtsEngine = WarningEngine(engine, this)

    companion object {
        private const val TAG = "GraceWarning"

        const val HEARD_FILE = "screen-reader-grace-heard.txt"

        private const val NEVER = Long.MIN_VALUE

        /** Silence between the warning and the speech it precedes. */
        internal const val GAP_MS = 500

        /** Whether [voiceId] reads the text's own language ([siwisReading]): Siwis, with no language [requested]. */
        private fun readsTextLanguage(voiceId: String, requested: String?): Boolean =
            voiceId == ScreenReaderGrace.SIWIS && (requested == null || requested == LangDetector.AUTO)

        /** The language of [text] Siwis reads: the phone's language as the prior, not the app's (a per-app language): it's what the screen reader speaks. */
        fun siwisTextLanguage(route: LanguageRoute, text: String): String =
            route.utteranceLanguage(text, route.requestOrLocale(Resources.getSystem().configuration.locales[0]?.language))

        /**
         * The language whose text rules [voiceId] reading [text] gets, for
         * callers that pick the rules before the engine runs: [requested],
         * except Siwis with none set, who reads the text's language
         * ([siwisReading], the same choice), so her rules are that
         * language's (review C M2: English read by Siwis lost its English
         * rules, narrowed for her own French).
         */
        fun rulesLanguage(route: LanguageRoute, voiceId: String, text: String, requested: String?): String? =
            if (readsTextLanguage(voiceId, requested)) ScreenReaderGrace.siwisPhonemization(siwisTextLanguage(route, text)) else requested

        /** Due when never heard, [ScreenReaderGrace.WARNING_INTERVAL_MS] after it was, or when the clock went back. */
        internal fun isDue(nowMs: Long, lastHeardMs: Long): Boolean =
            lastHeardMs == NEVER || nowMs < lastHeardMs || nowMs - lastHeardMs >= ScreenReaderGrace.WARNING_INTERVAL_MS

        /** Locales of the app's translations, by the ISO-639-1 language of a voice. */
        private val APP_LOCALES = mapOf(
            "en" to "en", "es" to "es", "fr" to "fr", "hi" to "hi", "it" to "it",
            "ja" to "ja", "pt" to "pt-BR", "zh" to "zh-CN",
        )

        /**
         * The warning for [voiceId]: in its language ([ScreenReaderGrace.SIWIS]:
         * the phone's) when the app has a
         * translation that differs from the English text, else the English
         * text, read as English ([ScreenReaderGrace.ENGLISH_WHERE_UNTRANSLATED]).
         * All 8 app locales translate it (approved English, #287).
         */
        internal fun warningText(context: Context, voiceId: String): WarningText {
            fun inLocale(tag: String): String =
                context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
                    .getString(R.string.grace_warning)
            val english = inLocale("en")
            // Siwis reads the phone's language (#267), so her warning is in it too.
            val language = if (voiceId == ScreenReaderGrace.SIWIS) {
                Resources.getSystem().configuration.locales[0]?.language ?: "en"
            } else {
                ScreenReaderGrace.languageOf(voiceId) ?: "en"
            }
            if (language == "en") return WarningText(english, null)
            val local = APP_LOCALES[language]?.let(::inLocale)
            return if (local != null && (local != english || !ScreenReaderGrace.ENGLISH_WHERE_UNTRANSLATED)) {
                WarningText(local, null)
            } else {
                WarningText(english, ENGLISH_PHONEMIZATION)
            }
        }

        /** The espeak language an English warning is read in on a voice of another language. */
        internal const val ENGLISH_PHONEMIZATION = "en-us"
    }
}

/**
 * The system TTS request a synthesis serves, set by MarmaladeTtsService: its
 * [job], which a client's stop cancels ([GraceWarning.heardUnlessStopped]),
 * and the app that asked ([callerPackage], read only with
 * [ScreenReaderGrace.WARN_ON_ANY_CALLER] off). Absent in-app, where the
 * collecting coroutine's own job stands in.
 */
class SpeechRequest(val callerPackage: String?, val job: Job) : AbstractCoroutineContextElement(SpeechRequest) {
    companion object Key : CoroutineContext.Key<SpeechRequest>
}

/** The job that stands for the speech being made: the system TTS request's, else the caller's own. */
private suspend fun requestJob(): Job? = currentCoroutineContext().let { it[SpeechRequest]?.job ?: it[Job] }

/** How long [samples] samples play, in ms, at [sampleRate] and [playbackRate]. */
private fun playMs(samples: Long, sampleRate: Int, playbackRate: Float): Long =
    (samples * 1000 / sampleRate / playbackRate.coerceAtLeast(0.1f)).toLong()

/**
 * [inner] with [GraceWarning]'s warning in front of the speech when it is
 * due: the warning, [GraceWarning.GAP_MS] of silence, then the text. It
 * counts as heard once it has played [ScreenReaderGrace.HEARD_AFTER_MS]
 * (or to its end) without the request being stopped
 * ([GraceWarning.heardUnlessStopped]): a screen reader cutting it off
 * sooner (a swipe cancels the request) leaves it due, so the next speech
 * starts with it again.
 */
/**
 * How [due] is read on [voiceId] for a request read in [requested]: its own
 * reading when it names one; else the request's while that is in the voice's
 * own language (an en-gb Kitten alias reads it en-gb); else the voice's own.
 * A null reading is the voice's language, the one its warning is in, so a
 * Kitten voice reading German text (auto-detect, #306 L10; a stand-in, #302G)
 * still reads its English warning as English.
 */
private fun warningReading(due: GraceWarning.WarningText, voiceId: String, requested: String?): String? =
    due.phonemizationLanguage
        ?: requested?.takeIf { it.substringBefore('-').lowercase() == ScreenReaderGrace.languageOf(voiceId) }

private class WarningEngine(private val inner: TtsEngine, private val warning: GraceWarning) : TtsEngine by inner {

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): SynthAudio {
        val reading = warning.siwisReading(voiceId, text, phonemizationLanguage)
        val due = warning.dueFor(voiceId)
            ?: return inner.synthesize(text, voiceId, speed, reading, sentencePauseMs)
        val first = inner.synthesize(due.text, voiceId, speed, warningReading(due, voiceId, phonemizationLanguage), sentencePauseMs)
        val rest = inner.synthesize(text, voiceId, speed, reading, sentencePauseMs)
        // Played as one piece, from about now.
        warning.heardUnlessStopped(requestJob(), warning.elapsedMs(), playMs(first.pcm.size.toLong(), first.sampleRate, 1f))
        val gap = ShortArray(rest.sampleRate * GraceWarning.GAP_MS / 1000)
        return rest.copy(pcm = first.pcm + gap + rest.pcm, addedSilence = gap.size + first.addedSilence + rest.addedSilence)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = flow {
        val reading = warning.siwisReading(voiceId, text, phonemizationLanguage)
        val due = warning.dueFor(voiceId)
        if (due == null) {
            inner.synthesizeStream(text, voiceId, speed, reading, playbackRate, sentencePauseMs).collect { emit(it) }
            return@flow
        }
        var startedAt = -1L
        var played = 0L
        inner.synthesizeStream(due.text, voiceId, speed, warningReading(due, voiceId, phonemizationLanguage), playbackRate, sentencePauseMs)
            .collect { audio ->
                if (startedAt < 0 && audio.pcm.isNotEmpty()) {
                    startedAt = warning.elapsedMs()
                    // From its first audio (review L6): a render no faster than
                    // playback can be stopped after the warning has played
                    // long enough but before it has all rendered.
                    warning.heardUnlessStopped(requestJob(), startedAt, ScreenReaderGrace.HEARD_AFTER_MS)
                }
                played += playMs(audio.pcm.size.toLong(), audio.sampleRate, playbackRate)
                emit(audio)
            }
        // All of it rendered (a stop before this cancelled the collection): a
        // warning shorter than HEARD_AFTER_MS counts once it has all played.
        if (startedAt >= 0 && played < ScreenReaderGrace.HEARD_AFTER_MS) warning.heardUnlessStopped(requestJob(), startedAt, played)
        val gap = inner.sampleRate * GraceWarning.GAP_MS / 1000
        emit(SynthAudio(ShortArray(gap), inner.sampleRate, resumePoint = false, addedSilence = gap))
        inner.synthesizeStream(text, voiceId, speed, reading, playbackRate, sentencePauseMs).collect { emit(it) }
    }
}
