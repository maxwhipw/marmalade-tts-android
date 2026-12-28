package app.marmalade.tts.engine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One system TTS request's measured render speed (#404): the engine reports
 * each piece it renders, the service files the request's RTF in
 * [app.marmalade.tts.data.SettingsRepository.systemTtsRtf], and the next
 * request's chunk mode decides on it ([app.marmalade.tts.perf.RenderPace]).
 * Carried around the render like [MarkingDelay]; its presence is also how an
 * engine knows a request is system TTS's. Absent, nothing is measured (the
 * in-app reader times its own segments,
 * [app.marmalade.tts.playback.SegmentRenderer]).
 *
 * It measures how fast a piece's audio follows its FIRST slice: from that
 * slice's decode to the piece's last, over the audio in between. That is what
 * decides whether playback runs dry inside the piece. What comes before the
 * first slice (the text prefill, the first frames) only delays the start, but
 * weighs heavily on a short sentence: on an idle 64-bit Pixel 6a, which
 * renders long text at 0.36, sentences of ~2 s spoken one by one read up to
 * 0.79 over the whole piece, and at most 0.45 here (#403's takes).
 *
 * On the engine's own clock, and within a piece only: an engine never waits
 * for its consumer there ([LockedRender]), so a client that takes audio no
 * faster than it plays doesn't skew it.
 */
class RenderMeter : AbstractCoroutineContextElement(RenderMeter) {

    private var firstSliceAtMs = 0.0
    private var firstSliceAudioMs = 0.0
    private var renderMs = 0.0
    private var audioMs = 0.0

    /** A piece's first slice, [sliceAudioMs] long at 1.0×, is rendered at [nowMs]. */
    @Synchronized
    fun firstSlice(nowMs: Double, sliceAudioMs: Double) {
        firstSliceAtMs = nowMs
        firstSliceAudioMs = sliceAudioMs
    }

    /** That piece, [pieceAudioMs] long at 1.0×, is fully rendered at [nowMs]. */
    @Synchronized
    fun pieceDone(nowMs: Double, pieceAudioMs: Double) {
        val rest = pieceAudioMs - firstSliceAudioMs
        if (rest <= 0.0) return
        renderMs += nowMs - firstSliceAtMs
        audioMs += rest
    }

    /** Pocket's decoder finished [job] at [nowMs]: a mini-chunk is a piece, its frames [frameMs] of audio each. */
    internal fun decoded(job: PocketEngine.DecodeJob, nowMs: Double, frameMs: Double) {
        if (job.slice == 0) firstSlice(nowMs, job.frames * frameMs)
        if (job.last && job.chunkFrames > 0) pieceDone(nowMs, job.chunkFrames * frameMs)
    }

    /** Render ms per audio ms over the pieces rendered, or null when they are too short to tell. */
    @Synchronized
    fun rtf(): Double? = if (audioMs >= MIN_AUDIO_MS) renderMs / audioMs else null

    companion object Key : CoroutineContext.Key<RenderMeter> {
        /** Less audio than this after the first slices is one or two decodes: too noisy to file. */
        const val MIN_AUDIO_MS = 1_000.0
    }
}
