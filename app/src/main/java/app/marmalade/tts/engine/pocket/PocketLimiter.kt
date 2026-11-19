package app.marmalade.tts.engine.pocket

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * Look-ahead brickwall limiter on Pocket's output (#233), so voices can play
 * at −14 LUFS without the true peak passing −1 dBTP.
 *
 * A detector estimates each sample interval's peak: the sample and three
 * points between it and the next (4× oversampling by a 12-tap Hann-windowed
 * sinc, [DETECTOR_LAG] samples behind the input). Pocket's loud syllables
 * carry so much energy near Nyquist that the peaks between samples run up to
 * 3 dB over the samples themselves, so a sample-peak limiter let true peaks
 * reach +1.4 dBTP on the roster. The gain a peak needs (ceiling / peak, at
 * most 1) is held for the ramp window (a sliding minimum), released towards
 * 1 exponentially ([RELEASE_MS]), then smoothed by a moving average over the
 * same window, so the gain ramps down ahead of the peak and reaches the
 * needed value exactly when the peak's sample leaves the delay line: instant
 * attack, no overshoot. Output is the input delayed by [LOOKAHEAD_MS] times
 * that gain, clamped to the ceiling as a last guard against rounding. Where
 * nothing in reach needs limiting the gain is exactly 1 (bit-exact).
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
    /** Input to output, in samples: the detector's lag plus the gain ramp. */
    private val latency = sampleRate * lookaheadMs / 1000

    /** The hold and smoothing window, in samples. */
    private val window = latency - DETECTOR_LAG + 1
    private val release = exp(-1000.0 / (releaseMs.toDouble() * sampleRate))
    private var i = 0L

    // The detector's input history x[m-5 .. m+6], a ring; histPos is the oldest.
    private val hist = DoubleArray(TAPS)
    private var histPos = 0

    // Sliding minimum of the needed gain: a monotonic queue (increasing gains) in a ring. It holds
    // up to window + 1 entries: a push lands before the eviction of the entry that just left.
    private val holdCap = window + 1
    private val holdIdx = LongArray(holdCap)
    private val holdGain = DoubleArray(holdCap)
    private var holdHead = 0
    private var holdSize = 0

    // Moving average of the envelope.
    private val box = DoubleArray(window) { 1.0 }
    private var boxPos = 0
    private var boxSum = window.toDouble()
    private var belowOne = 0
    private var env = 1.0

    // The look-ahead delay line; `virtual` leading entries are padding.
    private val delay = FloatArray(latency)
    private var delayPos = 0
    private var virtual = latency

    /** Samples between a sample going in and coming out. */
    val latencySamples: Int get() = latency

    /** The limited audio for one slice ([pcm] may be empty); [last] ends the chunk and flushes the look-ahead. */
    fun next(pcm: FloatArray, last: Boolean): FloatArray {
        val outCap = maxOf(0, pcm.size + (if (last) latency else 0) - virtual)
        val out = FloatArray(outCap)
        var n = 0
        for (x in pcm) n = step(x, out, n)
        if (last) {
            repeat(latency) { n = step(0f, out, n) }
            delay.fill(0f)
            virtual = latency
        }
        check(n == out.size) { "limiter emitted $n of ${out.size}" }
        return out
    }

    private fun step(x: Float, out: FloatArray, n: Int): Int {
        hist[histPos] = x.toDouble()
        histPos = (histPos + 1) % TAPS
        // histPos is the oldest again: hist[(histPos + j) % TAPS] = x[m - 5 + j].
        var peak = abs(hist[(histPos + DETECTOR_LAG - 1) % TAPS])
        for (c in COEF) {
            var v = 0.0
            for (j in 0 until TAPS) v += c[j] * hist[(histPos + j) % TAPS]
            v = abs(v)
            if (v > peak) peak = v
        }
        val need = if (peak > ceiling) ceiling / peak else 1.0
        // Sliding minimum over the last `window` samples.
        while (holdSize > 0 && holdGain[(holdHead + holdSize - 1) % holdCap] >= need) holdSize--
        val tail = (holdHead + holdSize) % holdCap
        holdIdx[tail] = i
        holdGain[tail] = need
        holdSize++
        while (holdIdx[holdHead] <= i - window) {
            holdHead = (holdHead + 1) % holdCap
            holdSize--
        }
        val held = holdGain[holdHead]
        // Within 1e-9 of 1 the release snaps to 1, so the gain is exactly 1 again once it has recovered.
        val released = if (1.0 - env < SNAP) 1.0 else 1.0 - (1.0 - env) * release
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
        /** −1.5 dB on the detector's estimate: room for what 4× oversampling misses, so true peak stays ≤ −1 dBTP. */
        const val CEILING_DBFS = -1.5
        val CEILING: Double = 10.0.pow(CEILING_DBFS / 20.0)
        const val LOOKAHEAD_MS = 5
        const val RELEASE_MS = 100
        const val DETECTOR_LAG = 6
        private const val TAPS = 12
        private const val HANN_HALF_WIDTH = 6.5
        private const val SNAP = 1e-9

        /** Per phase (¼, ½, ¾), the coefficients for x[m-5 .. m+6] estimating x(m + phase), unit DC gain. */
        private val COEF: Array<DoubleArray> = arrayOf(0.25, 0.5, 0.75).map { f ->
            val raw = DoubleArray(TAPS) { j ->
                val t = f - (j - (DETECTOR_LAG - 1))
                sin(PI * t) / (PI * t) * (0.5 + 0.5 * cos(PI * t / HANN_HALF_WIDTH))
            }
            var total = 0.0
            for (r in raw) total += r
            DoubleArray(TAPS) { raw[it] / total }
        }.toTypedArray()
    }
}
