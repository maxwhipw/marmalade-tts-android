package app.marmalade.tts.engine.pocket

import kotlin.math.PI
import kotlin.math.cos

/**
 * Ends each Pocket mini-chunk with a short fade-out (#223), so its last
 * sample never stops at speech level.
 *
 * A chunk keeps a few frames after its EOS crossing (`framesAfterEosFor`:
 * 5 for a chunk of up to 4 words, else 3), and the next chunk, or the
 * alias's pause between sentences, follows its last sample directly. In a
 * short chunk ("Good morning." kept apart by a sentence pause, or French and
 * Portuguese short openings) the model often starts something new in those
 * last frames: a breath, a hiss or the start of a syllable, near speech
 * level. The chunk then stopped dead on it. The fade lies inside the
 * chunk's last frame, two or more frames after the crossing, so no word
 * is touched and no stop moves. Numbers: REPO-MAP, Pocket section.
 *
 * Fed one chunk's decoded slices in order. Slices are sent as they are
 * decoded and the chunk's end is known only on its last (possibly empty)
 * slice, so each slice's last [fadeSamples] are held back and go out in
 * front of the next one, or faded on the last.
 */
internal class PocketChunkFade(private val fadeSamples: Int) {
    private var held = FloatArray(0)

    /** The audio to send for one decoded slice ([pcm] may be empty); [last] ends the chunk. */
    fun next(pcm: FloatArray, last: Boolean): FloatArray {
        val all = if (held.isEmpty()) pcm else held + pcm
        if (last) {
            held = FloatArray(0)
            fadeOut(all, fadeSamples)
            return all
        }
        val keep = minOf(fadeSamples, all.size)
        held = all.copyOfRange(all.size - keep, all.size)
        return all.copyOfRange(0, all.size - keep)
    }

    /** Drops what is held (a new chunk starts). */
    fun reset() {
        held = FloatArray(0)
    }

    companion object {
        /** Fade length: inside one 80 ms frame, and long enough that a speech-level tail ends 40+ dB down. */
        const val FADE_MS = 40

        /** A raised-cosine fade-out over the last [n] samples of [pcm], in place. */
        fun fadeOut(pcm: FloatArray, n: Int) {
            val len = minOf(n, pcm.size)
            val start = pcm.size - len
            for (i in 0 until len) {
                pcm[start + i] *= (0.5 + 0.5 * cos(PI * (i + 1) / len)).toFloat()
            }
        }
    }
}
