package app.marmalade.tts.audio

import android.content.Context
import android.content.Intent
import android.util.Log
import app.marmalade.tts.data.liveVoiceId
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.service.MarmaladeSynthService
import app.marmalade.tts.service.PreviewCompletions
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   ViewModel.speak(text, voiceId, speed, effectBlocks, lang)
//     │
//     ▼
//   Synthesizer.speak(...)   — a thin client of MarmaladeSynthService
//     │
//     ├── requestId = PreviewCompletions.newRequestId()
//     ├── subscribe to PreviewCompletions.events (BEFORE the start)
//     ├── startForegroundService(ACTION_SPEAK + explicit voice/speed/
//     │     effect-blocks-JSON/lang + requestId; a preview flag, #204)
//     │       └── the service owns the WHOLE pipeline: preprocessing,
//     │           language auto-detect, prosody, effects, streaming,
//     │           AudioTrack, audio focus, MediaSession, residency,
//     │           TTFA latency sampling
//     └── await the requestId's completion  ──► Result
//
//   Why not a local AudioTrack (the pre-2026-08-09 design): Android 16's
//   audio hardening mutes-and-parks a bare activity's track (gain -inf,
//   frames never consumed) while the service's playback mixes normally.
//
//   Errors (posted by the service through PreviewCompletions):
//     MODEL_MISSING ──► Result.failure(SynthesizerException.ModelMissing)
//     FAILED        ──► Result.failure(SynthesizerException.SynthesisFailed)
// -----------------------------------------------------------------------------

/** Typed errors so callers can switch on the failure mode without parsing strings. */
sealed class SynthesizerException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    /** Engine assets haven't been downloaded yet. UI routes user to Engines screen. */
    object ModelMissing : SynthesizerException("TTS engine not installed")

    /** Anything else — JNI failure, invalid voice ID, AudioTrack init, etc. */
    class SynthesisFailed(cause: Throwable) :
        SynthesizerException(cause.message ?: "synthesis failed", cause)
}

/**
 * Surface area that the ViewModels actually consume from [Synthesizer].
 *
 * Extracted so JVM unit tests can substitute a fake without standing up
 * a real engine (which needs an Android Context for asset access and an
 * ONNX Runtime session).
 */
interface SpeechPlayer {
    /**
     * Synthesize [text] using [voiceId], optionally rate-scaled by [speed]
     * (1.0 = native pace) and shaped by the [effectBlocks] chain (empty =
     * dry). Returns when audio has finished playing (or been cancelled).
     *
     * Defaults are provided so existing callers that don't care about
     * speed / effect can keep calling `speak(text, voiceId)`.
     */
    suspend fun speak(
        text: String,
        voiceId: String,
        speed: Float = 1.0f,
        effectBlocks: List<EffectBlock> = emptyList(),
        /**
         * Optional phonemization language (e.g. `"en-us"`), from the alias.
         * No engine acts on it since #235 (Kitten read an auto-detect
         * alias's detected language from it); it is still passed through.
         */
        phonemizationLanguage: String? = null,
        /** The applied alias's pause between sentences, ms; 0 = Natural. */
        sentencePauseMs: Int = 0,
    ): Result<Unit>

    /**
     * A voice preview: [speak] [phrase] in [voiceId] as is (native pace, no
     * effects, the engine's defaults). When the APK holds the voice's
     * audition sample of exactly [phrase] ([app.marmalade.tts.data.VoiceSamples],
     * #204) the service plays that instead of loading the engine (the
     * Narrator's resolver decides, off the main thread); it still renders
     * live when the voice's engine isn't installed, so a missing engine reads
     * as [SynthesizerException.ModelMissing] as before.
     */
    suspend fun preview(phrase: String, voiceId: String): Result<Unit> = speak(phrase, voiceId)

    /**
     * Stop this client's own request: the latest [speak] or [preview] made
     * through it. Each ViewModel is given a client of its own (#421), so one
     * screen's Stop neither misses its read nor stops another screen's.
     */
    fun cancel()

    /** Stop every in-app request, whichever screen made it: a preview about to play takes over. */
    fun cancelAll() = cancel()

    /**
     * Eagerly load the engine that backs [voiceId] so a subsequent
     * [speak] call doesn't pay model-load + warmup latency on the user's
     * critical path. Idempotent + non-throwing — a failure logs and
     * returns; the first real `speak` will surface the error.
     *
     * The Speak screen calls this on voice-selection so navigating to
     * Speak with voice X selected starts a background pre-load.
     */
    /** Returns true if the engine for [voiceId] is present + loaded. */
    suspend fun preload(voiceId: String): Boolean

    /**
     * True if the engine backing [voiceId] is already resident, so a
     * [speak] call starts synthesising immediately rather than paying a
     * cold model load first.
     *
     * Cheap + non-blocking (a volatile field read per [app.marmalade.tts.engine.TtsEngine.isLoaded]),
     * so the Speak screen can call it on the main thread to decide between
     * showing "Loading <engine>…" and going straight to "Speaking…".
     */
    fun isWarm(voiceId: String): Boolean
}

/**
 * The ViewModels' door into speech playback — a thin client of
 * [MarmaladeSynthService], which owns the one real pipeline (see the
 * data-flow chart above). [speak] carries the request over the service's
 * intent contract and suspends until the service posts the request's
 * terminal state through [PreviewCompletions]; engine warm-up management
 * ([preload]/[isWarm]) stays here because the engines are
 * process-wide singletons shared with the service.
 *
 * Not a singleton: every ViewModel gets its own, so [cancel] knows whose
 * request to stop when two are in flight (an effect preview queued behind a
 * Speak read, #421). [InAppRequests] is what they share.
 *
 * One playback at a time from the UI's perspective: the Speak screen
 * gates its button. (A speak issued while shared text is playing queues behind
 * it, and one issued while the reader plays reads over it; a read the user
 * paused is replaced, #418.)
 */
class Synthesizer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val engines: EngineRegistry,
    private val residency: app.marmalade.tts.service.EngineResidency,
    private val completions: PreviewCompletions,
    private val requests: InAppRequests,
) : SpeechPlayer {

    /**
     * Synthesize [text] using [voiceId], play it, and return when playback
     * has fully drained.
     *
     * Returns:
     *   Result.success(Unit)              — played to completion (or cancelled)
     *   Result.failure(ModelMissing)      — engine assets not yet bundled
     *   Result.failure(SynthesisFailed)   — anything else
     */
    override suspend fun speak(
        text: String,
        voiceId: String,
        speed: Float,
        effectBlocks: List<EffectBlock>,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): Result<Unit> = send(text, voiceId, speed, effectBlocks, phonemizationLanguage, sentencePauseMs, preview = false)

    // No suspension before send() registers the request: a stop or another
    // preview right after the tap must find this request to cancel (#204's
    // review: a manifest lookup here let a stopped preview play on).
    override suspend fun preview(phrase: String, voiceId: String): Result<Unit> =
        send(phrase, voiceId, 1f, emptyList(), null, 0, preview = true)

    private suspend fun send(
        text: String,
        voiceId: String,
        speed: Float,
        effectBlocks: List<EffectBlock>,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
        preview: Boolean,
    ): Result<Unit> = coroutineScope {
        if (text.isBlank()) return@coroutineScope Result.success(Unit)
        // Playback runs inside MarmaladeSynthService, not on a local
        // AudioTrack: Android 16's audio hardening mutes-and-parks a bare
        // activity's track (gain forced to -inf, frames never consumed)
        // while the service's playback — foreground service + MediaSession
        // + audio focus — mixes normally; both were observed side by side
        // in audio_flinger on device, 2026-08-09. The service owns the
        // whole pipeline (preprocessing, language auto-detection, prosody,
        // effects, streaming, focus, residency, TTFA latency sampling), so
        // this class only carries the request over and waits.
        //
        // The suspend-until-done contract survives via [PreviewCompletions]:
        // the service posts this request id's terminal state on every exit,
        // including its own teardown.
        val requestId = completions.newRequestId()
        // Before the first suspension (#204's review, B L2): a Stop during the
        // large-text file write below must find this request.
        requests.active += requestId
        ownRequestId = requestId
        val done = try {
            // Subscribe BEFORE the service starts so a fast completion can't
            // slip through between startForegroundService and the collector.
            val completion = async(start = CoroutineStart.UNDISPATCHED) {
                completions.events.first { it.requestId == requestId }
            }
            // Intent extras cross a binder transaction (~1 MB cap) even
            // same-process; the old in-process path had no cap, so huge pastes
            // travel as a cache file the service consumes (reads + deletes).
            // Every way out before the service has it deletes it: it holds the
            // user's text (Fa L11).
            val textFile = if (text.length > LARGE_TEXT_CHARS) {
                val file = java.io.File(appContext.cacheDir, "speak-$requestId.txt")
                try {
                    withContext(Dispatchers.IO) { file.writeText(text) }
                } catch (t: Throwable) {
                    file.delete()
                    completion.cancel()
                    // Storage full (#318): a failed speak. A cancel goes on up.
                    if (t is java.io.IOException) return@coroutineScope Result.failure(SynthesizerException.SynthesisFailed(t))
                    throw t
                }
                file
            } else {
                null
            }
            // Stopped while the file was written: nothing to send.
            if (requestId !in requests.active) {
                textFile?.delete()
                completion.cancel()
                return@coroutineScope Result.success(Unit)
            }
            val intent = Intent(appContext, MarmaladeSynthService::class.java).apply {
                action = MarmaladeSynthService.ACTION_SPEAK
                if (textFile == null) {
                    putExtra(MarmaladeSynthService.EXTRA_TEXT, text)
                } else {
                    putExtra(MarmaladeSynthService.EXTRA_TEXT_FILE, textFile.absolutePath)
                }
                // Explicit voice → the service skips its primary-alias rerouting.
                putExtra(MarmaladeSynthService.EXTRA_VOICE, voiceId)
                putExtra(MarmaladeSynthService.EXTRA_SPEED, speed)
                putExtra(
                    MarmaladeSynthService.EXTRA_EFFECT_BLOCKS,
                    EffectBlockJson.encode(effectBlocks),
                )
                phonemizationLanguage?.let { putExtra(MarmaladeSynthService.EXTRA_LANG, it) }
                if (sentencePauseMs > 0) putExtra(MarmaladeSynthService.EXTRA_SENTENCE_PAUSE_MS, sentencePauseMs)
                if (preview) putExtra(MarmaladeSynthService.EXTRA_PREVIEW, true)
                putExtra(MarmaladeSynthService.EXTRA_REQUEST_ID, requestId)
            }
            try {
                appContext.startForegroundService(intent)
            } catch (t: Throwable) {
                textFile?.delete()
                completion.cancel()
                return@coroutineScope Result.failure(SynthesizerException.SynthesisFailed(t))
            }
            try {
                completion.await()
            } catch (e: CancellationException) {
                // Caller's scope died (ViewModel teardown) — nobody is left
                // to hear the result, so stop this request on the way out.
                stop(requestId)
                throw e
            }
        } finally {
            requests.active -= requestId
        }
        when (done.error) {
            null -> Result.success(Unit)
            PreviewCompletions.ErrorKind.MODEL_MISSING ->
                Result.failure(SynthesizerException.ModelMissing)
            PreviewCompletions.ErrorKind.FAILED -> Result.failure(
                SynthesizerException.SynthesisFailed(
                    RuntimeException(done.message ?: "synthesis failed"),
                ),
            )
        }
    }

    override suspend fun preload(voiceId: String): Boolean = withContext(Dispatchers.IO) {
        // The engine the service will speak [voiceId] on: a retired voice maps
        // to its replacement's (#264: a held Kokoro Hindi voice to Pocket Hindi,
        // not installed, rather than English Pocket, the default engine).
        val live = liveVoiceId(voiceId, appContext.filesDir)
        val engineName = EngineRegistry.engineNameFor(live)
        // The Speak screen pre-loads on every voice change, which makes this
        // the in-app "currently selected engine" signal residency protects —
        // and the moment the previously selected engine stops being special.
        // Recorded for the cloud engine too; residency simply has nothing to
        // evict for it.
        residency.select(engineName)
        try {
            engines[engineName].ensureModelLoaded(live)
            true
        } catch (t: Throwable) {
            // Pre-load is best-effort. ModelMissing is the common case
            // (user hasn't downloaded the engine yet) — surface only on
            // explicit speak(). Returns false so callers can clear a stale
            // ModelMissing banner once the engine IS present (true).
            Log.d(TAG, "preload($voiceId) skipped: ${t.message}")
            false
        }
    }

    override fun isWarm(voiceId: String): Boolean {
        val live = liveVoiceId(voiceId, appContext.filesDir)
        return engines[EngineRegistry.engineNameFor(live)].isLoaded(live)
    }

    override fun cancel() {
        // Scoped stop: only this client's own request is cancelled —
        // never the whole service queue. ViewModels call cancel() from
        // lifecycle teardown (onCleared, preview pre-cancel),
        // and a global ACTION_STOP there would kill an unrelated
        // share-sheet read in progress, which is exactly the long-form
        // playback the foreground service exists to protect. The awaiting
        // speak() resolves through its completion (cancel = success).
        // No-op once that request has ended.
        stop(ownRequestId)
    }

    override fun cancelAll() = requests.active.toList().forEach { stop(it, forNewSpeech = true) }

    private fun stop(id: Long, forNewSpeech: Boolean = false) {
        // A request still writing its text file isn't at the service yet:
        // send() finds it gone from the list and sends nothing.
        if (!requests.active.remove(id)) return
        // runCatching because a background-state start can legitimately be
        // refused — in which case the service isn't running and there is
        // nothing to stop.
        runCatching {
            appContext.startService(
                Intent(appContext, MarmaladeSynthService::class.java)
                    .setAction(MarmaladeSynthService.ACTION_STOP_REQUEST)
                    .putExtra(MarmaladeSynthService.EXTRA_REQUEST_ID, id)
                    .putExtra(MarmaladeSynthService.EXTRA_FOR_NEW_SPEECH, forNewSpeech),
            )
        }
    }

    /** The latest request made through this client; ids are never reused. */
    @Volatile
    private var ownRequestId: Long = 0L

    companion object {
        private const val TAG = "Synthesizer"

        /** Above this many chars the text travels as a cache file, not an extra. */
        private const val LARGE_TEXT_CHARS = 50_000

    }
}

/** The in-app requests in flight, of every [Synthesizer]; one that was stopped is no longer in it. */
@Singleton
class InAppRequests @Inject constructor() {
    internal val active: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
}
