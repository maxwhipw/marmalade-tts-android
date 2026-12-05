package app.marmalade.tts.preprocessing

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   text (with emojis)
//      │
//      ├── EmojiProsody.detect(text)  ──► ProsodyHint(emotion, intensity)
//      │
//      ▼
//   pcm (ShortArray, mono PCM16, native sample rate)
//      │
//      ▼
//   ProsodyApplier.apply(pcm, sampleRate, emotion)
//      │
//      ├── lookup Emotion ──► ProsodyParams(rateRatio, semitones, dB, extras)
//      │
//      ├── pitch + rate in one linear resample at pitchRatio / rateRatio
//      │      (coupled in v0.1: pitch and duration both move by that one
//      │       ratio, as two passes at pitchRatio then 1/rateRatio did).
//      │
//      // TODO: decouple pitch and rate with the WSOLA Tempo stage in
//      //   audio/StreamingEffectChain.kt (#91), as sox `tempo` + `pitch` do
//      //   in the desktop CLI's audio/effects.py.
//      │
//      ├── volume scale (linear gain from dB)
//      │
//      └── per-emotion extras: tremolo (Nervous), distortion (Angry),
//          gentle LPF (Loving). All in-place on the resampled buffer.
//
//   Output: a new ShortArray. Input is never mutated. [ProsodyApplier.Stream]
//   does the same piece by piece, carrying its state, for streamed audio.
// -----------------------------------------------------------------------------

/**
 * DSP parameters for each [Emotion]. Centralized so the values can be
 * tuned by ear in one place, without rewriting `apply`. Starting points
 * came from the v0.1 task spec; revisit when we collect listener feedback.
 *
 * `rateRatio`: how much faster than native (1.0 = native, 1.05 = +5%).
 *              The output is *shorter* than the input when `rateRatio > 1`.
 * `semitones`: pitch shift; +12 = octave up, -12 = octave down.
 * `gainDb`:    volume change in decibels (signed).
 * `tremoloDb`: depth of an AM-style amplitude wobble; 0 = off.
 *              When > 0, applied at 5 Hz to mimic a "nervous" voice.
 * `distortion`: 0..1 soft-clip strength; 0 = off.
 * `lowpassHz`: one-pole low-pass cutoff in Hz; 0 = off.
 */
private data class ProsodyParams(
    val rateRatio: Float = 1f,
    val semitones: Float = 0f,
    val gainDb: Float = 0f,
    val tremoloDb: Float = 0f,
    val distortion: Float = 0f,
    val lowpassHz: Float = 0f,
)

private val PARAMS: Map<Emotion, ProsodyParams> = mapOf(
    Emotion.Amused to ProsodyParams(rateRatio = 1.05f, semitones = 2f, gainDb = 1f),
    Emotion.Sad to ProsodyParams(rateRatio = 0.92f, semitones = -2f, gainDb = -3f),
    Emotion.Angry to ProsodyParams(rateRatio = 1.03f, semitones = 1f, gainDb = 3f, distortion = 0.25f),
    Emotion.Loving to ProsodyParams(rateRatio = 0.97f, semitones = -1f, gainDb = -1f, lowpassHz = 4000f),
    Emotion.Cool to ProsodyParams(rateRatio = 1.0f, semitones = -1f, gainDb = 0f),
    Emotion.Sarcastic to ProsodyParams(rateRatio = 0.98f, semitones = 1f, gainDb = 0f),
    Emotion.Happy to ProsodyParams(rateRatio = 1.03f, semitones = 1f, gainDb = 1f),
    Emotion.Calm to ProsodyParams(rateRatio = 0.95f, semitones = 0f, gainDb = -2f),
    Emotion.Surprised to ProsodyParams(rateRatio = 1.08f, semitones = 3f, gainDb = 2f),
    Emotion.Nervous to ProsodyParams(rateRatio = 1.0f, semitones = 0.5f, gainDb = 0f, tremoloDb = 2f),
    Emotion.Thoughtful to ProsodyParams(rateRatio = 0.97f, semitones = 0f, gainDb = -1f),
    Emotion.Neutral to ProsodyParams(),
)

/**
 * Apply an [Emotion]'s prosody curve to a mono PCM16 buffer.
 *
 * The hard requirements:
 *   - Neutral is identity. Callers can call this unconditionally; the
 *     no-op path returns the input unchanged.
 *   - The returned array is a new allocation for every non-Neutral emotion
 *     (so the caller can safely retain the original).
 *
 * The compromises (v0.1):
 *   - Pitch shift and rate change both ride on linear-interpolated
 *     resampling, so they are coupled: shifting pitch up by N semitones
 *     also shortens the sample by the same ratio, and vice versa.
 *     In v0.1, pitch and rate share a single resample pass whose ratio
 *     combines both. See the TODO at the top of the file.
 *   - The extras (tremolo, distortion, low-pass) are applied at the
 *     output sample rate after resampling. They're cheap and stable.
 */
object ProsodyApplier {

    /**
     * Apply [emotion]'s DSP transformation to [pcm] sampled at
     * [sampleRate] Hz. Returns a new buffer (or the input itself for
     * Neutral, since no allocation is necessary).
     */
    fun apply(pcm: ShortArray, sampleRate: Int, emotion: Emotion): ShortArray {
        if (emotion == Emotion.Neutral || pcm.isEmpty()) return pcm
        val stream = Stream(sampleRate, emotion)
        return stream.process(pcm) + stream.finish()
    }

    /**
     * The same shaping applied piece by piece as an engine streams (Fa M12):
     * the resampler, tremolo phase and low-pass carry their state across
     * [process] calls, so slicing the input doesn't change the sound and a
     * segment with an emoji plays as it renders instead of after it.
     * [finish] returns the last output sample or two, which need the input's
     * end; a streaming caller may drop them.
     */
    class Stream(private val sampleRate: Int, emotion: Emotion) {
        private val p: ProsodyParams? = PARAMS[emotion]?.takeIf { emotion != Emotion.Neutral }

        // Pitch and rate share one resample (see the TODO at the top): the
        // pitch resample at P, then the duration resample at 1/rateRatio,
        // read P/rateRatio input samples per output sample.
        private val ratio: Double = p?.let { 2.0.pow(it.semitones.toDouble() / 12.0) / it.rateRatio } ?: 1.0
        private val gain = p?.let { 10.0.pow(it.gainDb.toDouble() / 20.0).toFloat() } ?: 1f
        private val tremoloDepth = p?.let { (10.0.pow(it.tremoloDb.toDouble() / 20.0) - 1.0).toFloat() } ?: 0f
        private val distortionK = p?.let { 1f + 4f * it.distortion.coerceIn(0f, 1f) } ?: 1f
        private val lowpassAlpha = p?.takeIf { it.lowpassHz > 0f }?.let {
            val dt = 1.0 / sampleRate
            val rc = 1.0 / (2.0 * PI * it.lowpassHz)
            (dt / (rc + dt)).toFloat()
        } ?: 0f

        /** Absolute input position of the next output sample. */
        private var pos = 0.0
        /** Input samples received so far. */
        private var consumed = 0L
        /** The previous piece's last sample: the left side of the next interpolation. */
        private var carry: Float = 0f
        /** Output samples produced so far: the tremolo's clock. */
        private var produced = 0L
        private var lowpassPrev = 0f

        fun process(pcm: ShortArray): ShortArray {
            if (p == null) return pcm
            if (pcm.isEmpty()) return pcm
            val start = consumed
            val end = consumed + pcm.size
            val out = resample(end - 1) { i -> if (i < start) carry else pcm[(i - start).toInt()].toFloat() }
            consumed = end
            carry = pcm.last().toFloat()
            return shape(out)
        }

        fun finish(): ShortArray {
            if (p == null || consumed == 0L) return ShortArray(0)
            // Past the end the right side is the last sample, as the whole-buffer resampler did.
            return shape(resample(consumed) { carry })
        }

        /** Output samples whose right-hand input sample is at most [lastIndex]. */
        private inline fun resample(lastIndex: Long, sample: (Long) -> Float): FloatArray {
            var buf = FloatArray(maxOf(16, ((lastIndex - pos) / ratio).toInt() + 2))
            var n = 0
            while (true) {
                val lo = pos.toLong()
                if (lo + 1 > lastIndex) break
                val frac = (pos - lo).toFloat()
                val a = sample(lo)
                val b = sample(lo + 1)
                if (n == buf.size) buf = buf.copyOf(buf.size * 2)
                buf[n++] = a * (1f - frac) + b * frac
                pos += ratio
            }
            return buf.copyOf(n)
        }

        private fun shape(buf: FloatArray): ShortArray {
            val params = p!!
            val full = Short.MAX_VALUE.toFloat()
            for (i in buf.indices) {
                var v = buf[i] * gain
                if (params.tremoloDb > 0f) {
                    // 5 Hz amplitude wobble, for Nervous.
                    val t = (produced + i).toDouble() / sampleRate
                    v *= 1f + tremoloDepth * sin(2.0 * PI * 5.0 * t).toFloat()
                }
                if (params.distortion > 0f) {
                    // Soft saturator x / sqrt(1 + (k·x)²): harmonics without hard clipping.
                    val x = distortionK * v / full
                    v = x / sqrt(1f + x * x) * full
                }
                if (params.lowpassHz > 0f) {
                    // One-pole RC low-pass; all presets sit well under Nyquist.
                    lowpassPrev += lowpassAlpha * (v - lowpassPrev)
                    v = lowpassPrev
                }
                buf[i] = v
            }
            produced += buf.size
            return ShortArray(buf.size) { buf[it].coerceIn(Short.MIN_VALUE.toFloat(), full).toInt().toShort() }
        }
    }
}
