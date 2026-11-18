package app.marmalade.tts.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * torchaudio's windowed-sinc resampler (`torchaudio.functional.resample`),
 * ported. Input past either end counts as silence, as torchaudio pads it, and
 * output sample m sits at input time m · fromRate / toRate (no delay).
 *
 * Two settings are in use:
 *  - [SincResampler] (fromRate, toRate) is torchaudio's default (Hann window,
 *    6 zero crossings, rolloff 0.99): the watermark's path to 16 kHz and back,
 *    matching the desktop it was tested on (#163).
 *  - [kaiserBest] is torchaudio's "kaiser_best" (Kaiser window, 64 zero
 *    crossings, beta 14.77, rolloff 0.9476): Pocket voice clips to 24 kHz
 *    (#229). Flat to 10.5 kHz from 32/44.1/48 kHz, aliases below −140 dB.
 *
 * `scripts/pocket-bundle/make_voice_cache.py` holds a numpy port of the same
 * arithmetic (same kernel, same float32 summation order) for the APK's voice
 * latents; `PocketReferenceTest` and `test_make_voice_cache.py` pin both with
 * one table of golden values. Change them together.
 */
class SincResampler(
    fromRate: Int,
    toRate: Int,
    private val zeroCrossings: Double = 6.0,
    rolloff: Double = 0.99,
    /** null: Hann window; else the Kaiser window's beta. */
    kaiserBeta: Double? = null,
) {

    private val orig: Int
    private val new: Int
    private val width: Int
    private val taps: Int

    /** [new] rows of [taps] coefficients: output phase k's filter over input orig·j − width … */
    private val kernel: FloatArray

    /** Per row, the first and one past the last tap inside the window. */
    private val rowFrom: IntArray
    private val rowTo: IntArray

    init {
        require(fromRate > 0 && toRate > 0)
        val g = gcd(fromRate, toRate)
        orig = fromRate / g
        new = toRate / g
        val base = min(orig, new) * rolloff
        width = ceil(zeroCrossings * orig / base).toInt()
        taps = 2 * width + orig
        kernel = FloatArray(new * taps)
        rowFrom = IntArray(new) { taps }
        rowTo = IntArray(new)
        val i0Beta = kaiserBeta?.let { besselI0(it) }
        for (k in 0 until new) {
            for (i in 0 until taps) {
                val t = (-k.toDouble() / new + (i - width).toDouble() / orig) * base
                // torchaudio clamps t to ±zeroCrossings, which leaves ~1e-23 there (sin(64π) isn't
                // exactly 0); call it 0, so each row is only its window and the sum skips the rest.
                if (t <= -zeroCrossings || t >= zeroCrossings) continue
                val window = if (kaiserBeta == null) {
                    cos(t * PI / zeroCrossings / 2).let { it * it }
                } else {
                    val r = t / zeroCrossings
                    besselI0(kaiserBeta * sqrt(1 - r * r)) / i0Beta!!
                }
                val x = t * PI
                val sinc = if (x == 0.0) 1.0 else sin(x) / x
                val c = (sinc * window * base / orig).toFloat()
                kernel[k * taps + i] = c
                if (c != 0f) {
                    if (i < rowFrom[k]) rowFrom[k] = i
                    rowTo[k] = i + 1
                }
            }
        }
    }

    /** torchaudio's output length for [n] input samples. */
    fun outputLength(n: Int): Int = ceil(new.toDouble() * n / orig).toInt()

    /** Resample [x]; [outLength] output samples (default [outputLength]). */
    fun process(x: FloatArray, outLength: Int = outputLength(x.size)): FloatArray {
        if (orig == new) return x.copyOf(outLength)
        val y = FloatArray(outLength)
        val n = x.size
        for (m in 0 until outLength) {
            val j = m / new
            val phase = m - j * new
            val row = phase * taps
            // Input index of tap 0: torchaudio pads `width` zeros in front.
            val start = j * orig - width
            val from = maxOf(rowFrom[phase], -start)
            val to = minOf(rowTo[phase], n - start)
            var acc = 0f
            for (i in from until to) acc += x[start + i] * kernel[row + i]
            y[m] = acc
        }
        return y
    }

    companion object {
        /** torchaudio's "kaiser_best" setting (librosa's, from resampy). */
        fun kaiserBest(fromRate: Int, toRate: Int): SincResampler =
            SincResampler(fromRate, toRate, zeroCrossings = 64.0, rolloff = 0.9475937167399596, kaiserBeta = 14.769656459379492)

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        /**
         * The modified Bessel function I0 by its power series, Σ ((x/2)^k / k!)², summed until a
         * term no longer changes the total. make_voice_cache.py sums it the same way.
         */
        internal fun besselI0(x: Double): Double {
            val q = x * x / 4
            var term = 1.0
            var sum = 1.0
            var k = 1
            while (true) {
                term = term * q / (k.toDouble() * k)
                val next = sum + term
                if (next == sum) return sum
                sum = next
                k++
            }
        }
    }
}
