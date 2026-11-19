package app.marmalade.tts.engine.pocket

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * Look-ahead brickwall limiter on Pocket's output (#233), so voices can play
 * at −16 LUFS without a sample passing [ceiling].
 *
 * Per input sample the gain it needs (ceiling / |x|, at most 1) is held for
 * the look-ahead window (a sliding minimum), released towards 1
 * exponentially ([RELEASE_MS]), then smoothed by a moving average over the
 * same window. So the gain ramps down across the look-ahead and reaches the
 * needed value exactly when the peak leaves the delay line: instant attack,
 * no overshoot. Output is the input delayed by [LOOKAHEAD_MS] times that
 * gain, clamped to the ceiling as a last guard against rounding. Where no
 * sample in reach needs limiting the gain is exactly 1 (bit-exact).
 *
 * Stateful across [next] calls: fed one request's decoded slices in order,
 * chunk after chunk. A chunk's [next] with `last` flushes the look-ahead, so
 * the chunk's audio all goes out before its pause or the next chunk (a
 * chunk ends faded to silence, [PocketChunkFade], so nothing after it could
 * have needed limiting there); the gain envelope carries on into the next
 * chunk.
 *
 * `scripts/voice-roster/pocketpcm.py` is an exact Python port: the roster
 * measures the app's loudness through it, and `PocketLimiterTest` and its
 * Python test share a test vector. Change them together.
 */
internal class PocketLimiter(
    sampleRate: Int,
    private val ceiling: Double = CEILING,
    lookaheadMs: Int = LOOKAHEAD_MS,
    releaseMs: Int = RELEASE_MS,
) {
    /** Look-ahead + 1: the hold and smoothing window, in samples. */
    private val window = sampleRate * lookaheadMs / 1000 + 1
    private val release = exp(-1000.0 / (releaseMs.toDouble() * sampleRate))
    private var i = 0L

    // Sliding minimum of the needed gain: a monotonic queue (increasing gains) in a ring.
    private val holdIdx = LongArray(window)
    private val holdGain = DoubleArray(window)
    private var holdHead = 0
    private var holdSize = 0

    // Moving average of the envelope.
    private val box = DoubleArray(window) { 1.0 }
    private var boxPos = 0
    private var boxSum = window.toDouble()
    private var belowOne = 0
    private var env = 1.0

    // The look-ahead delay line, window - 1 samples; `virtual` leading entries are padding.
    private val delay = FloatArray(window - 1)
    private var delayPos = 0
    private var virtual = window - 1

    /** Samples between a sample going in and coming out. */
    val latencySamples: Int get() = window - 1

    /** The limited audio for one slice ([pcm] may be empty); [last] ends the chunk and flushes the look-ahead. */
    fun next(pcm: FloatArray, last: Boolean): FloatArray {
        val outCap = maxOf(0, pcm.size + (if (last) window - 1 else 0) - virtual)
        val out = FloatArray(outCap)
        var n = 0
        for (x in pcm) n = step(x, out, n)
        if (last) {
            repeat(window - 1) { n = step(0f, out, n) }
            delay.fill(0f)
            virtual = window - 1
        }
        check(n == out.size) { "limiter emitted $n of ${out.size}" }
        return out
    }

    private fun step(x: Float, out: FloatArray, n: Int): Int {
        val a = abs(x.toDouble())
        val need = if (a > ceiling) ceiling / a else 1.0
        // Sliding minimum over the last `window` samples.
        while (holdSize > 0 && holdGain[(holdHead + holdSize - 1) % window] >= need) holdSize--
        val tail = (holdHead + holdSize) % window
        holdIdx[tail] = i
        holdGain[tail] = need
        holdSize++
        while (holdIdx[holdHead] <= i - window) {
            holdHead = (holdHead + 1) % window
            holdSize--
        }
        val held = holdGain[holdHead]
        val released = 1.0 - (1.0 - env) * release
        env = if (held < released) held else released
        val old = box[boxPos]
        box[boxPos] = env
        boxPos = (boxPos + 1) % window
        boxSum += env - old
        if (old < 1.0) belowOne--
        if (env < 1.0) belowOne++
        val gain = if (belowOne == 0) 1.0 else boxSum / window
        val d = delay[delayPos]
        delay[delayPos] = x
        delayPos = (delayPos + 1) % delay.size
        i++
        if (virtual > 0) {
            virtual--
            return n
        }
        val y = (d * gain).coerceIn(-ceiling, ceiling)
        out[n] = y.toFloat()
        return n + 1
    }

    companion object {
        /** −1.5 dBFS sample peak: leaves room for the peaks between samples, so true peak stays ≤ −1 dBTP. */
        const val CEILING_DBFS = -1.5
        val CEILING: Double = 10.0.pow(CEILING_DBFS / 20.0)
        const val LOOKAHEAD_MS = 5
        const val RELEASE_MS = 100
    }
}
