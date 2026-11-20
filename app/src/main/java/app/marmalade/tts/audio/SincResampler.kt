package app.marmalade.tts.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * torchaudio's windowed-sinc resampler (`torchaudio.functional.resample`),
 * ported. Input past either end counts as silence, as torchaudio pads it, and
 * output sample m sits at input time m · fromRate / toRate (no delay).
 *
 * The setting is torchaudio's default (Hann window, 6 zero crossings, rolloff
 * 0.99): the watermark's path to 16 kHz and back, matching the desktop it was
 * tested on (#163). (Its "kaiser_best" setting resampled Pocket voice clips
 * until #241 removed every path from audio to a voice; the voice tools keep a
 * numpy port in `scripts/pocket-bundle/make_voice_cache.py`.)
 */
class SincResampler(
    fromRate: Int,
    toRate: Int,
    private val zeroCrossings: Double = 6.0,
    rolloff: Double = 0.99,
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
        for (k in 0 until new) {
            for (i in 0 until taps) {
                val t = (-k.toDouble() / new + (i - width).toDouble() / orig) * base
                // torchaudio clamps t to ±zeroCrossings, which leaves ~1e-23 there (sin(64π) isn't
                // exactly 0); call it 0, so each row is only its window and the sum skips the rest.
                if (t <= -zeroCrossings || t >= zeroCrossings) continue
                val window = cos(t * PI / zeroCrossings / 2).let { it * it }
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

    private companion object {
        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
