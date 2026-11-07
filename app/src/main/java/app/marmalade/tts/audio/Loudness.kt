package app.marmalade.tts.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.tan

// -----------------------------------------------------------------------------
// ITU-R BS.1770-4 loudness for one mono channel, and the reference-clip
// normaliser Pocket cloning uses (issue #154).
//
// This is a port of marmalade-tts-cli's (#56) `loudness`, `true_peak_db`,
// `_limit` and `normalise_loudness`: the app and the CLI must turn the same
// clip into the same clone. `LoudnessParityTest` holds the two to the CLI's
// numbers on shared fixtures (`test/resources/loudness/`). Change both
// together.
//
// Integrated loudness: K-weighting (the high shelf, then the high pass, with
// coefficients derived for any rate, so 48 kHz gives the standard's table),
// mean square over 400 ms blocks every 100 ms (floored at 1e-30), an absolute
// gate at -70 LUFS, then a relative gate 10 LU under the mean of the blocks
// that pass. The CLI filters in the frequency domain, we run the biquads: the
// two agree to 0.001 LU.
//
// True peak: 4x oversampled, taking the max against the sample peak. The CLI
// interpolates the whole clip by FFT; a phone can't afford a 4x FFT of a 30 s
// clip, so ours is a Hann-windowed sinc, 64 taps per phase. On speech the two
// read within 0.05 dB (most clips within 0.01); near-Nyquist content is where
// a finite filter reads a little low. On a sine at fs/4 sampled 45 degrees
// off its peak (sample peak -3.01 dBFS) it reads 0.00 dBTP.
// -----------------------------------------------------------------------------

/** What [Loudness.measure] read off a clip. */
data class LoudnessReading(
    /**
     * Gated integrated loudness, LUFS. Null (the CLI's -inf) when the clip is
     * shorter than one 400 ms block or no block passes the gates: silence.
     */
    val integratedLufs: Double?,
    /** 4x-oversampled true peak, dBTP; negative infinity for digital silence. */
    val truePeakDbtp: Double,
)

/** A clip after [Loudness.normalize]: always a new array; the input is never modified. */
class LoudnessNormalized(val pcm: FloatArray, val input: LoudnessReading, val output: LoudnessReading)

object Loudness {

    /** The absolute gate, LUFS: a clip with no block above it has no loudness. */
    const val ABSOLUTE_GATE_LUFS = -70.0

    fun measure(pcm: FloatArray, sampleRate: Int): LoudnessReading =
        LoudnessReading(integratedLufs(pcm, sampleRate), truePeakDbtp(pcm))

    fun integratedLufs(pcm: FloatArray, sampleRate: Int): Double? =
        integratedLufs(DoubleArray(pcm.size) { pcm[it].toDouble() }, sampleRate)

    fun truePeakDbtp(pcm: FloatArray): Double {
        val env = envelope(DoubleArray(pcm.size) { pcm[it].toDouble() })
        var peak = 0.0
        for (e in env) peak = max(peak, e)
        return 20 * log10(peak)
    }

    /**
     * A copy of [pcm] at [targetLufs] with its true peak at or under
     * [ceilingDbtp] (the CLI's `normalise_loudness`). Non-finite samples
     * become 0 and DC is removed (it adds no loudness but eats the peak
     * headroom). A clip with no loudness comes back as that cleaned copy.
     * Otherwise four rounds of a flat gain to the target and then [limit]
     * on whatever peaks that pushed over the ceiling, so the loudness the
     * limiter took is made up; then, in float, a last flat cut if a peak is
     * still over (only a clip that is nearly all peak ends up under the
     * target).
     */
    fun normalize(pcm: FloatArray, sampleRate: Int, targetLufs: Double, ceilingDbtp: Double): LoudnessNormalized {
        var x = DoubleArray(pcm.size) { pcm[it].toDouble().takeIf(Double::isFinite) ?: 0.0 }
        if (x.isNotEmpty()) {
            val mean = x.average()
            for (i in x.indices) x[i] -= mean
        }
        val input = LoudnessReading(integratedLufs(x, sampleRate), 20 * log10(envelope(x).maxOrNull() ?: 0.0))
        if (input.integratedLufs == null) {
            val out = FloatArray(x.size) { x[it].toFloat() }
            return LoudnessNormalized(out, input, input)
        }
        val ceiling = 10.0.pow(ceilingDbtp / 20)
        repeat(LIMIT_ROUNDS) {
            val lufs = integratedLufs(x, sampleRate) ?: return@repeat
            val g = 10.0.pow((targetLufs - lufs) / 20)
            x = limit(DoubleArray(x.size) { x[it] * g }, sampleRate, ceiling)
        }
        var out = FloatArray(x.size) { x[it].toFloat() }
        var truePeak = truePeakDbtp(out)
        val over = truePeak - ceilingDbtp
        if (over > 0) {
            // 0.01 dB more: float rounding could leave it a hair over.
            val cut = 10.0.pow(-(over + 0.01) / 20).toFloat()
            out = FloatArray(out.size) { out[it] * cut }
            truePeak -= over + 0.01 // a flat gain moves the true peak by as much
        }
        return LoudnessNormalized(out, input, LoudnessReading(integratedLufs(out, sampleRate), truePeak))
    }

    internal fun integratedLufs(x: DoubleArray, sampleRate: Int): Double? {
        // round() ties to even, as Python's round() does in the CLI.
        val block = round(0.4 * sampleRate).toInt()
        val hop = round(0.1 * sampleRate).toInt()
        if (x.size < block) return null
        val s1 = Biquad(shelfCoeffs(sampleRate))
        val s2 = Biquad(highPassCoeffs(sampleRate))
        val acc = DoubleArray(x.size + 1)
        for (i in x.indices) {
            val y = s2.step(s1.step(x[i]))
            acc[i + 1] = acc[i] + y * y
        }
        val count = (x.size - block) / hop + 1
        val z = DoubleArray(count) { j -> (acc[j * hop + block] - acc[j * hop]) / block }
        val lufs = DoubleArray(count) { lufs(max(z[it], 1e-30)) }
        val passed = z.indices.filter { lufs[it] > ABSOLUTE_GATE_LUFS }
        if (passed.isEmpty()) return null
        val relativeGate = lufs(passed.sumOf { z[it] } / passed.size) - 10.0
        val kept = passed.filter { lufs[it] > relativeGate }
        return lufs(kept.sumOf { z[it] } / kept.size)
    }

    /**
     * [x] with a smooth gain envelope that keeps its 4x-oversampled peaks at
     * or under [ceiling] (linear): the gain each sample needs, held as the
     * minimum over +-5 ms, then averaged over +-2.5 ms. Each average spans
     * only holds that include the sample, so it never exceeds what the
     * sample needs, and nothing more than 7.5 ms from a peak is touched.
     * Returns [x] itself when nothing is over.
     */
    private fun limit(x: DoubleArray, sampleRate: Int, ceiling: Double): DoubleArray {
        val n = x.size
        val env = envelope(x)
        val need = DoubleArray(n) { min(1.0, ceiling / max(env[it], 1e-30)) }
        if (need.all { it >= 1.0 }) return x
        val w = max(1, round(0.005 * sampleRate).toInt())
        val held = slidingMin(need, w)
        val h = w / 2
        val acc = DoubleArray(n + 2 * h + 1)
        for (k in 0 until n + 2 * h) acc[k + 1] = acc[k] + held[(k - h).coerceIn(0, n - 1)]
        return DoubleArray(n) { i -> x[i] * (acc[i + 2 * h + 1] - acc[i]) / (2 * h + 1) }
    }

    /**
     * min of [v] over [i - w, i + w] (a monotonic deque). The CLI pads the
     * ends with 1.0; every value here is at most 1, so that changes nothing.
     */
    private fun slidingMin(v: DoubleArray, w: Int): DoubleArray {
        val n = v.size
        val out = DoubleArray(n)
        val deque = IntArray(n)
        var head = 0
        var tail = 0
        var next = 0 // next index of v to admit
        for (i in 0 until n) {
            while (next < n && next <= i + w) {
                while (tail > head && v[deque[tail - 1]] >= v[next]) tail--
                deque[tail++] = next++
            }
            while (deque[head] < i - w) head++
            out[i] = v[deque[head]]
        }
        return out
    }

    /** Per sample: the largest magnitude of the sample and its three 4x in-between points. */
    private fun envelope(x: DoubleArray): DoubleArray {
        val env = DoubleArray(x.size) { abs(x[it]) }
        for (taps in PHASES) {
            for (i in x.indices) {
                var y = 0.0
                val from = i - (TP_HALF_WIDTH - 1)
                for (t in max(0, -from) until min(taps.size, x.size - from)) y += x[from + t] * taps[t]
                env[i] = max(env[i], abs(y))
            }
        }
        return env
    }

    private fun lufs(meanSquare: Double): Double = -0.691 + 10 * log10(meanSquare)

    private const val LIMIT_ROUNDS = 4

    /** Direct form I, in double. Coefficients: b0, b1, b2, a1, a2 (a0 = 1). */
    private class Biquad(c: DoubleArray) {
        private val b0 = c[0]
        private val b1 = c[1]
        private val b2 = c[2]
        private val a1 = c[3]
        private val a2 = c[4]
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun step(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    /** Stage 1 of the K-weighting: the +4 dB high shelf (head effects). */
    private fun shelfCoeffs(fs: Int): DoubleArray {
        val f0 = 1681.974450955533
        val gainDb = 3.999843853973347
        val q = 0.7071752369554196
        val k = tan(PI * f0 / fs)
        val vh = 10.0.pow(gainDb / 20)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        return doubleArrayOf(
            (vh + vb * k / q + k * k) / a0,
            2 * (k * k - vh) / a0,
            (vh - vb * k / q + k * k) / a0,
            2 * (k * k - 1) / a0,
            (1 - k / q + k * k) / a0,
        )
    }

    /** Stage 2 of the K-weighting: the RLB high pass. */
    private fun highPassCoeffs(fs: Int): DoubleArray {
        val f0 = 38.13547087602444
        val q = 0.5003270373238773
        val k = tan(PI * f0 / fs)
        val a0 = 1 + k / q + k * k
        return doubleArrayOf(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

    /** Input samples each side of an interpolated point. */
    private const val TP_HALF_WIDTH = 32

    /**
     * Taps for the three in-between phases (1/4, 2/4, 3/4 of a sample); phase 0
     * is the sample itself. Tap t weighs input sample i + t - (half - 1) for the
     * point at i + p/4.
     */
    private val PHASES: List<DoubleArray> = (1..3).map { p ->
        DoubleArray(2 * TP_HALF_WIDTH) { t ->
            val x = (t - (TP_HALF_WIDTH - 1)) - p / 4.0
            val sinc = sin(PI * x) / (PI * x)
            sinc * 0.5 * (1 + cos(PI * x / TP_HALF_WIDTH))
        }
    }
}
