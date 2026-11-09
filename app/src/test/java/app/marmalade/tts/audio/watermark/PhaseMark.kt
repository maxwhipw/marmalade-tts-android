package app.marmalade.tts.audio.watermark

/**
 * A stand-in for the generator that exposes the grid (#163): it adds to each
 * sample 1 + its offset within the model input, modulo the grid. Every input
 * must start on a grid point, so when the stream is cut right, every marked
 * sample g of the stream comes out as x[g] + 1 + g % grid, whatever the
 * windows, discards, flushes and skips were.
 */
class PhaseMark(private val grid: Int) : (WatermarkWindows.Window) -> ShortArray {
    val windows = ArrayList<WatermarkWindows.Window>()

    override fun invoke(w: WatermarkWindows.Window): ShortArray {
        windows += w
        return ShortArray(w.frames) { i ->
            val at = w.discard + i
            (w.input[at] + 1 + at % grid).toShort()
        }
    }

    companion object {
        fun expected(x: ShortArray, grid: Int, from: Long = 0): ShortArray =
            ShortArray(x.size) { (x[it] + 1 + ((from + it) % grid).toInt()).toShort() }
    }
}
