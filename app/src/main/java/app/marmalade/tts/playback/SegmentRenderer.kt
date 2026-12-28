package app.marmalade.tts.playback

import app.marmalade.tts.engine.EngineNotInstalledException
import app.marmalade.tts.engine.SentenceGaps
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.lang.UtteranceLanguage
import app.marmalade.tts.preprocessing.Emotion
import app.marmalade.tts.preprocessing.ProsodyApplier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first

/** What one render job reports back to the Narrator's loop. */
internal sealed interface RenderEvent {
    /**
     * One engine chunk, raw (no speed, no effects — those run in the writer).
     * [renderMs] excludes any wait for a budget permit. [skewed] marks every
     * chunk collected after the job's first such wait: the engines render
     * ahead into their own buffer (a 64-chunk channelFlow) while the collector
     * waits, so those chunks arrive with near-zero gaps and would drag the
     * RTF far below the truth — they are neither sampled nor recorded. That
     * buffer is cut to [SegmentRenderer.ENGINE_AHEAD_CHUNKS].
     */
    class Chunk(val index: Int, val audio: SynthAudio, val renderMs: Long, val skewed: Boolean) : RenderEvent

    data object Done : RenderEvent

    data class Failed(val kind: FailureKind, val message: String?) : RenderEvent
}

/**
 * Renders one segment: prepare the text (rules, emoji strip, per-segment
 * phonemizer language), stream the engine at 1.0 (the session speed is a
 * time-stretch in the writer), and hand each chunk to [emit] as it arrives.
 * Between chunks it waits for [permit] — the Narrator's ahead budget — so the
 * engine is at most one chunk ahead of what the Narrator allowed.
 *
 * A non-neutral emotion runs each chunk through [ProsodyApplier.Stream] as
 * it arrives (its resample is the emotion's own), so it streams like any
 * other segment; the session chain still applies at playback, so a live
 * speed change reaches it too.
 *
 * Bookkeeping it owns (§2.9): one time-to-first-audio sample per job, and one
 * warm, unskewed RTF sample per job.
 *
 * The alias's pause between sentences (#96): the engine adds it inside the
 * segment ([ResolvedVoice.sentencePauseMs]); a segment followed by another
 * (a paragraph break) ends with [pauseAfterMs] of silence, a chunk of its own
 * that is neither a resume point nor an RTF sample.
 */
internal class SegmentRenderer(
    private val preparer: SegmentPreparer,
    private val stats: SynthStatsPort,
    private val clock: () -> Long,
) {
    suspend fun render(
        engine: TtsEngine,
        voice: ResolvedVoice,
        text: String,
        playbackRate: Float,
        permit: StateFlow<Boolean>,
        pauseAfterMs: Int = 0,
        emit: (RenderEvent) -> Unit,
    ) {
        try {
            val prepared = preparer.prepare(text, voice)
            if (prepared.text.isBlank()) {
                // Nothing to say is no error, but an engine that isn't downloaded still is (#295).
                if (text.isNotBlank() && !engine.isInstalled()) engine.ensureModelLoaded()
                emit(RenderEvent.Done)
                return
            }
            // Model load is not render speed: load first, then time chunks.
            val warm = engine.isLoaded(voice.voiceId)
            engine.ensureModelLoaded(voice.voiceId)
            // Fuses with the engines' channelFlow (64 by default): while the
            // permit is closed the engine renders at most this far ahead.
            val stream = engine.synthesizeStream(
                prepared.text, voice.voiceId, 1f, prepared.phonemizationLanguage, playbackRate,
                voice.sentencePauseMs,
            ).buffer(ENGINE_AHEAD_CHUNKS)
            val startedAt = clock()
            var lastResume = startedAt
            var first = true
            var waited = false
            var index = 0
            var renderSum = 0L
            var audioSum = 0.0
            // A non-neutral emotion shapes each chunk as it streams (Fa M12).
            var shaper: ProsodyApplier.Stream? = null
            var resumeOwed = false
            var rate = 0
            stream.collect { audio ->
                rate = audio.sampleRate
                val now = clock()
                val renderMs = now - lastResume
                if (first) {
                    first = false
                    stats.recordLatency(voice.voiceId, voice.engine, now - startedAt, text.length)
                }
                if (!waited) {
                    // Chunk mode's extra generator calls don't count (#54).
                    renderSum += (renderMs - audio.extraRenderMs).coerceAtLeast(0)
                    // An alias's added pause renders in no time (#96): it isn't the engine's pace.
                    audioSum += audio.renderedMs
                }
                val heard = if (prepared.emotion == Emotion.Neutral) audio else {
                    val st = shaper ?: ProsodyApplier.Stream(audio.sampleRate, prepared.emotion).also { shaper = it }
                    shaped(st, audio, resumePoint = audio.resumePoint || resumeOwed).also { resumeOwed = false }
                }
                if (heard.pcm.isEmpty() && audio.pcm.isNotEmpty()) {
                    // A piece too short to yield a shaped sample: its resume point goes to the next one.
                    resumeOwed = heard.resumePoint
                } else {
                    emit(RenderEvent.Chunk(index++, heard, renderMs, skewed = waited))
                }
                if (!permit.value) {
                    permit.first { it }
                    waited = true
                }
                lastResume = clock()
            }
            // The shaped stream's last sample or two need the input's end (R3 review L5).
            shaper?.finish()?.takeIf { it.isNotEmpty() }?.let { tail ->
                emit(RenderEvent.Chunk(index++, SynthAudio(tail, rate, resumePoint = false), 0, skewed = true))
            }
            if (warm && audioSum >= MIN_RTF_AUDIO_MS && renderSum > 0) {
                val language = UtteranceLanguage.renderLanguage(voice.engine, voice.voiceId, prepared.phonemizationLanguage)
                stats.recordRtf(voice.engine, renderSum / audioSum, language)
            }
            if (pauseAfterMs > 0 && rate > 0) {
                emit(RenderEvent.Chunk(index, SentenceGaps.silence(pauseAfterMs, rate), 0, skewed = true))
            }
            emit(RenderEvent.Done)
        } catch (e: CancellationException) {
            throw e
        } catch (e: EngineNotInstalledException) {
            emit(RenderEvent.Failed(FailureKind.MODEL_MISSING, e.message))
        } catch (e: UnsupportedOperationException) {
            // The direct engines' "model files absent" signal.
            emit(RenderEvent.Failed(FailureKind.MODEL_MISSING, e.message))
        } catch (t: Throwable) {
            emit(RenderEvent.Failed(FailureKind.FAILED, t.message))
        }
    }

    /** [audio] through [stream]; its added pause scales with it, so the RTF still leaves that silence out. */
    private fun shaped(stream: ProsodyApplier.Stream, audio: SynthAudio, resumePoint: Boolean): SynthAudio {
        if (audio.pcm.isEmpty()) return audio.copy(resumePoint = resumePoint)
        val pcm = stream.process(audio.pcm)
        val silence = (audio.addedSilence.toLong() * pcm.size / audio.pcm.size).toInt()
        return audio.copy(pcm = pcm, addedSilence = silence, resumePoint = resumePoint)
    }

    companion object {
        /** Same floor as the service's RTF sampling: shorter audio is too noisy. */
        const val MIN_RTF_AUDIO_MS = 200.0

        /**
         * Chunks an engine may render past a closed permit — the old service's
         * SYNTH_BUFFER_CHUNKS bound, until C3 makes it RENDEZVOUS.
         */
        const val ENGINE_AHEAD_CHUNKS = 8
    }
}
