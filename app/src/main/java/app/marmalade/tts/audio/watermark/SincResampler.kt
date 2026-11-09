package app.marmalade.tts.audio.watermark

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * torchaudio's default resampler (`torchaudio.functional.resample`: windowed
 * sinc, Hann window, 6 zero crossings, rolloff 0.99), ported so the app's
 * watermark matches the desktop path it was tested on (#163): engine rate to
 * the generator's 16 kHz and back. Input past either end counts as silence,
 * as torchaudio pads it.
 */
class SincResampler(fromRate: Int, toRate: Int) {

    private val orig: Int
    private val new: Int
    private val width: Int
    private val taps: Int

    /** [new] rows of [taps] coefficients: output phase k's filter over input orig·j − width … */
    private val kernel: FloatArray

    init {
        require(fromRate > 0 && toRate > 0)
        val g = gcd(fromRate, toRate)
        orig = fromRate / g
        new = toRate / g
        val base = min(orig, new) * ROLLOFF
        width = ceil(ZERO_CROSSINGS * orig / base).toInt()
        taps = 2 * width + orig
        kernel = FloatArray(new * taps)
        for (k in 0 until new) {
            for (i in 0 until taps) {
                var t = (-k.toDouble() / new + (i - width).toDouble() / orig) * base
                t = t.coerceIn(-ZERO_CROSSINGS, ZERO_CROSSINGS)
                val window = cos(t * PI / ZERO_CROSSINGS / 2).let { it * it }
                val x = t * PI
                val sinc = if (x == 0.0) 1.0 else sin(x) / x
                kernel[k * taps + i] = (sinc * window * base / orig).toFloat()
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
            val row = (m - j * new) * taps
            // Input index of tap 0: torchaudio pads `width` zeros in front.
            val start = j * orig - width
            val from = maxOf(0, -start)
            val to = minOf(taps, n - start)
            var acc = 0f
            for (i in from until to) acc += x[start + i] * kernel[row + i]
            y[m] = acc
        }
        return y
    }

    private companion object {
        const val ZERO_CROSSINGS = 6.0
        const val ROLLOFF = 0.99

        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
