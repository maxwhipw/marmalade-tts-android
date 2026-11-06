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
 * Numbers and the higher levels that were measured: REPO-MAP, Pocket section.
 */
internal class PocketEosGate(
    private val framesAfterEos: Int,
    private val confirmLogit: Float = CONFIRM_LOGIT,
) {
    /** The crossing that ended the chunk; -1 until one is confirmed. */
    var firedAt = -1
        private set

    /** Crossings ignored because the logit fell back, with their peak, for the log. */
    val rejected = ArrayList<Pair<Int, Float>>(0)

    // The confirmation must land before the chunk would stop.
    private val window = minOf(WINDOW, framesAfterEos)
    private var candidateAt = -1
    private var peak = Float.NEGATIVE_INFINITY

    fun onFrame(frame: Int, logit: Float): Boolean {
        if (firedAt < 0) {
            if (candidateAt < 0) {
                if (logit > THRESHOLD) {
                    candidateAt = frame
                    peak = logit
                }
            } else if (logit > peak) {
                peak = logit
            }
            if (candidateAt >= 0) {
                if (peak >= confirmLogit) {
                    firedAt = candidateAt
                } else if (frame - candidateAt + 1 >= window) {
                    rejected.add(candidateAt to peak)
                    candidateAt = -1
                }
            }
        }
        return firedAt >= 0 && frame - firedAt + 1 >= framesAfterEos
    }

    companion object {
        /** Raw `eos_logit` threshold from the export wrapper (upstream's default). */
        const val THRESHOLD = -4.0f

        /** Frames, counting the crossing, in which the logit must reach [confirmLogit]. */
        const val WINDOW = 3

        /**
         * The highest level that moved no real end in #101's measurements
         * (REPO-MAP): higher ones also catch most stops after "Cuidado!",
         * but let some real ends run on into an extra word.
         */
        const val CONFIRM_LOGIT = 0.0f
    }
}
