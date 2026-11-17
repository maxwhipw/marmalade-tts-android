package app.marmalade.tts.engine.pocket

/**
 * Decides where Pocket's EOS head ends a mini-chunk (#101). Fed each AR
 * frame's `eos_logit` in order; [onFrame] answers whether that frame was the
 * chunk's last.
 *
 * Upstream ends a chunk [framesAfterEos] frames after the first frame whose
 * logit passes [THRESHOLD]. The Portuguese model often passes it for a frame
 * or two mid-text, mostly at the end of a short first sentence merged into
 * the chunk ("Bom dia.", "Cuidado!") or before the first word, and the rest
 * of the chunk was dropped. At a real end the logit keeps climbing: within
 * [WINDOW] frames of the crossing it reaches [confirmLogit]. A crossing that
 * doesn't is ignored and generation goes on. Those frames are ones the chunk
 * renders after a crossing anyway, so a confirmed end stops on the same frame
 * as before.
 *
 * A crossing whose logit stays above [THRESHOLD] through the whole window
 * confirms too (#207). Japanese's real ends jump from about −10 to just under
 * 0 and hold there for 20 frames or more without reaching [confirmLogit], so
 * the gate ignored them and the chunk ran on to its frame cap. Portuguese's
 * ignored crossings are one-frame spikes: every one of #101's fell back to
 * −8.5 or lower inside the window.
 *
 * The small English models (#219) end on pocket-tts 4.x's rule: [threshold]
 * −1, no crossing before frame [minFrame] 6. The gate runs on top with those
 * values: on 240 desktop chunks (2M, 7M, 18M, 16 sentences, 5 seeds) every
 * crossing reached [confirmLogit] within the window (lowest peak +5.2), so it
 * stopped on the plain rule's frame every time.
 *
 * Pocket Japanese skips the confirmation (#221, [confirmLogitFor]). Its
 * real ends also come as a one- or two-frame spike that falls back, and the
 * gate ignored those too: the chunk ran on 0.6 s or more, to a later
 * crossing, in 3.6% of #207's desktop renders and 3 of 49 on the 6a. Every
 * crossing it ignored in Japanese, in #207's renders and in renders with a
 * short opening sentence merged in, was the real end (Whisper). In
 * Portuguese a spike just as high, with the logit as high after it, can come
 * before the last word, so the other languages keep the gate.
 *
 * Numbers and the higher levels that were measured: REPO-MAP, Pocket section.
 */
internal class PocketEosGate(
    private val framesAfterEos: Int,
    private val confirmLogit: Float = CONFIRM_LOGIT,
    private val threshold: Float = THRESHOLD,
    private val minFrame: Int = 0,
) {
    /** The crossing that ended the chunk; -1 until one is confirmed. */
    var firedAt = -1
        private set

    /** Crossings ignored because the logit fell back below [threshold] short of [confirmLogit], with their peak, for the log. */
    val rejected = ArrayList<Pair<Int, Float>>(0)

    // The confirmation must land before the chunk would stop.
    private val window = minOf(WINDOW, framesAfterEos)
    private var candidateAt = -1
    private var peak = Float.NEGATIVE_INFINITY
    private var low = Float.POSITIVE_INFINITY

    fun onFrame(frame: Int, logit: Float): Boolean {
        if (firedAt < 0) {
            if (candidateAt < 0) {
                if (frame >= minFrame && logit > threshold) {
                    candidateAt = frame
                    peak = logit
                    low = logit
                }
            } else {
                peak = maxOf(peak, logit)
                low = minOf(low, logit)
            }
            if (candidateAt >= 0) {
                val windowDone = frame - candidateAt + 1 >= window
                if (peak >= confirmLogit || (windowDone && low > threshold)) {
                    firedAt = candidateAt
                } else if (windowDone) {
                    rejected.add(candidateAt to peak)
                    candidateAt = -1
                }
            }
        }
        return firedAt >= 0 && frame - firedAt + 1 >= framesAfterEos
    }

    companion object {
        /** Raw `eos_logit` threshold of the 100M models' export wrapper (upstream's default then); a bundle may say another. */
        const val THRESHOLD = -4.0f

        /** Frames, counting the crossing, in which the logit must reach [confirmLogit] or stay above the threshold. */
        const val WINDOW = 3

        /**
         * The highest level that moved no real end in #101's measurements
         * (REPO-MAP): higher ones also catch most stops after "Cuidado!",
         * but let some real ends run on into an extra word.
         */
        const val CONFIRM_LOGIT = 0.0f

        /** The confirmation level for a language: its [threshold] where the first crossing ends the chunk (#221). */
        fun confirmLogitFor(endsOnFirstEos: Boolean, threshold: Float): Float =
            if (endsOnFirstEos) threshold else CONFIRM_LOGIT
    }
}
