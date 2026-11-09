package app.marmalade.tts.audio.watermark

/**
 * Cuts one continuous audio stream into the windows the marker marks one at a
 * time (#163). Pure bookkeeping; [WatermarkStage] runs it.
 *
 * AudioSeal's generator works in 20 ms frames (320 samples at 16 kHz). A
 * window whose input doesn't start on the stream's 20 ms grid puts its mark
 * out of phase with the audio before it, and a detector run over the whole
 * stream loses it after that point (#158: 0.43 of the frames detected
 * without the grid, 1.00 with it). So every window's model input starts on
 * a grid point, [grid] samples apart at the stream's rate (480 at 24 kHz,
 * 441 at 22.05 kHz, 320 at 16 kHz).
 *
 * A window may still end anywhere, so nothing waits for a grid point: the
 * next window's input starts back at the last grid point, plus up to
 * [contextFrames] of earlier audio, and the marked samples already handed
 * out are dropped from its output ([Window.discard]). The context also does
 * the mark good: the generator starts each input cold, and its first ~0.1 s
 * comes out louder (PESQ 3.94 with 0.5 s windows and no context, 4.11 with
 * 0.1 s, 4.23 marking a whole clip at once; tools/watermark/simulate.py).
 */
class WatermarkWindows(
    val sampleRate: Int,
    private val contextFrames: Int = sampleRate / 10,
) {
    /** Samples per 20 ms; 1 (no grid) for a rate that has no whole number of them. */
    val grid: Int = if (sampleRate % 50 == 0) sampleRate / 50 else 1

    /** Unmarked input from stream position [historyStart] on (context and not yet taken). */
    private var history = ShortArray(sampleRate)
    private var historyStart = 0L
    private var historySize = 0

    /** Stream frames appended so far. */
    var appended = 0L
        private set

    /** Stream frames handed out in windows (or skipped). */
    var taken = 0L
        private set

    /** Frames appended and not yet in a window. */
    val available: Int get() = (appended - taken).toInt()

    /** One unit of work: mark [input], keep its output from [discard] on ([frames] samples). */
    class Window(val input: ShortArray, val discard: Int, val frames: Int, val start: Long)

    fun append(pcm: ShortArray, offset: Int = 0, size: Int = pcm.size - offset) {
        ensure(historySize + size)
        pcm.copyInto(history, historySize, offset, offset + size)
        historySize += size
        appended += size
    }

    /**
     * [frames] of silence that go out unmarked (the writer's padding): they
     * keep their place in the stream, so the grid after them still matches
     * the stream's, and count as taken.
     */
    fun skip(frames: Int) {
        check(available == 0) { "skip with $available frames waiting" }
        ensure(historySize + frames)
        history.fill(0, historySize, historySize + frames)
        historySize += frames
        appended += frames
        taken += frames
        trim()
    }

    /** The next window: up to [maxFrames] of the frames waiting; null when none are. */
    fun take(maxFrames: Int): Window? {
        val n = minOf(available, maxFrames)
        if (n <= 0) return null
        val begin = inputStart()
        val from = (begin - historyStart).toInt()
        val to = (taken + n - historyStart).toInt()
        val w = Window(history.copyOfRange(from, to), (taken - begin).toInt(), n, taken)
        taken += n
        trim()
        return w
    }

    /** Where the next window's input starts: the grid point at or before [taken], minus the context, never before the stream. */
    private fun inputStart(): Long {
        val gridPoint = taken / grid * grid
        val ctx = contextFrames / grid * grid
        return maxOf(maxOf(0L, gridPoint - ctx), historyStart)
    }

    /** Drop history no later window can read. */
    private fun trim() {
        val keepFrom = inputStart()
        val drop = (keepFrom - historyStart).toInt()
        if (drop <= 0) return
        history.copyInto(history, 0, drop, historySize)
        historySize -= drop
        historyStart = keepFrom
    }

    private fun ensure(capacity: Int) {
        if (capacity > history.size) history = history.copyOf(maxOf(capacity, history.size * 2))
    }
}
