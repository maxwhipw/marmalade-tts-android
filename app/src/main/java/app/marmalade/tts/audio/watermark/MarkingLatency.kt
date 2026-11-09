package app.marmalade.tts.audio.watermark

/**
 * A running estimate of how long audio waits to be marked (#163): from the
 * moment it reaches the marker to the moment it can play. The engines' pacing
 * allows for it ([app.marmalade.tts.engine.MarkingDelay]), so a fast phone
 * pays its own delay and not a slow phone's.
 *
 * It starts cautious ([startMs]) until measured, jumps straight up to a slower
 * sample, and drifts down by [FALL] of the difference with each faster one:
 * one quick window on a busy phone mustn't promise what the next can't keep.
 */
class MarkingLatency(startMs: Long = START_MS) {

    private var estimate = startMs.toDouble()

    @Synchronized
    fun record(ms: Long) {
        estimate = if (ms > estimate) ms.toDouble() else estimate + FALL * (ms - estimate)
    }

    @Synchronized
    fun ms(): Long = estimate.toLong()

    companion object {
        /**
         * Before any measurement. The 6a measured 0.36-0.72 s with Kokoro rendering
         * alongside (#163); the first slow sample lifts the estimate at once, so
         * the start only needs to cover the first few windows of a fresh process.
         */
        const val START_MS = 400L

        /** How far each faster sample pulls the estimate down. */
        const val FALL = 0.1
    }
}
