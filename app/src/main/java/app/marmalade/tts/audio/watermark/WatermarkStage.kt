package app.marmalade.tts.audio.watermark

import java.util.concurrent.Executor

/**
 * The watermark as the last step before audio leaves the app (#163): PCM goes
 * in as it is produced ([submit]), the same samples come out marked ([poll]),
 * in order and cut where they went in, each piece with its [T] tag.
 *
 * Marking runs on [executor], one window at a time, while the producer keeps
 * producing. A window starts once [minWindowFrames] are waiting, or at once
 * for everything submitted before a [flush] (the producer has nothing more
 * for now: never hold audio back for a fuller window then). Each window takes
 * at most [maxWindowFrames], and no more than the marked audio still ahead of
 * the listener (the stage models it: each window plays in real time from
 * when it is ready), so a window is marked while the audio before it plays.
 * On the 6a, with an engine rendering alongside, a second of audio took
 * 730 ms to mark: a 1 s window after a 0.34 s one stalled the speech 0.39 s
 * (#163). With nothing ahead (a stream's start, or after a wait) a window
 * takes at most [firstWindowFrames], the wait the first sound may cost; and
 * never less than [MIN_WINDOW_MS], below which the per-window cost (~0.13 s
 * there, plus 0.1 s of context) outruns the audio. [WatermarkWindows] keeps
 * the 20 ms grid across windows of any length.
 *
 * If marking throws (an Error too), that window goes out unmarked and [log]
 * says so: speech a screen reader is waiting for matters more than the label.
 *
 * [clear] (the listener stopped: a TalkBack swipe, a reader tap) makes the
 * stream's queued windows no-ops and asks [abort] to stop its window being
 * marked, if one is: the marker thread is shared, and the next utterance must not wait
 * behind work nobody will hear.
 *
 * [onMarked] times the marker for the engines' pacing ([MarkingLatency]):
 * for each piece submitted while nothing else waited for a window, when it
 * went in and when its first samples were ready ([clock] nanoseconds); the
 * rest of a long piece is marked faster than its start plays. A piece queued
 * behind others waits while they play, which costs the listener nothing, so
 * it isn't timed; nor is a window that waited for the shared marker thread
 * (another stage's window, or a cleared one being stopped).
 *
 * The producer side ([submit], [flush], [skip], [poll], [clear]) may be one
 * thread; [onReady] is called on the executor's thread when marked audio is
 * ready to poll.
 */
class WatermarkStage<T>(
    val sampleRate: Int,
    private val mark: (WatermarkWindows.Window) -> ShortArray,
    private val executor: Executor,
    private val minWindowFrames: Int,
    private val maxWindowFrames: Int,
    private val firstWindowFrames: Int = maxWindowFrames,
    private val onReady: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val onMarked: (submittedNs: Long, readyNs: Long) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::nanoTime,
    private val trace: ((String) -> Unit)? = null,
    private val abort: (WatermarkWindows.Window) -> Unit = {},
) {
    init {
        require(firstWindowFrames > 0 && maxWindowFrames > 0) { "empty windows: first=$firstWindowFrames max=$maxWindowFrames" }
    }

    /** Marked samples of one submitted piece, or part of it ([first]: its start), with that piece's tag. */
    class Segment<T>(val pcm: ShortArray, val tag: T, val first: Boolean)

    /** [start]: the stream frame it starts at; [submittedNs]: when it went in, or [UNTIMED]. */
    private class Item<T>(var frames: Int, val tag: T, val start: Long, var submittedNs: Long) {
        var polled = 0
    }

    private val lock = Any()
    private var windows = WatermarkWindows(sampleRate)
    private val items = ArrayDeque<Item<T>>()
    private var queued = 0

    /** Marked frames not yet polled. */
    private var ready = ShortArray(0)
    private var readyStart = 0
    private var readySize = 0

    /** Frames submitted, and frames marked, since the stream started. */
    private var submitted = 0L
    private var marked = 0L

    /** When the marked audio handed out so far finishes playing, as modelled ([clock] ns). */
    private var playsUntilNs = 0L

    private var busy = false

    /** The window scheduled or being marked, while [busy]. */
    private var inFlight: WatermarkWindows.Window? = null
    private var flushTo = 0L
    private var generation = 0

    /** Frames submitted and not yet polled (waiting, being marked or ready). */
    val queuedFrames: Int get() = synchronized(lock) { queued }

    /** Nothing waiting, being marked or ready. */
    val idle: Boolean get() = synchronized(lock) { queued == 0 && !busy }

    fun submit(pcm: ShortArray, tag: T) {
        if (pcm.isEmpty()) return
        synchronized(lock) {
            val alone = windows.available == 0
            windows.append(pcm)
            items.addLast(Item(pcm.size, tag, submitted, if (alone) clock() else UNTIMED))
            submitted += pcm.size
            queued += pcm.size
        }
        schedule()
    }

    /** Mark everything submitted so far without waiting for a full window. */
    fun flush() {
        synchronized(lock) { flushTo = windows.appended }
        schedule()
    }

    /** [frames] of silence go out around the stage, unmarked; only while it is [idle]. See [WatermarkWindows.skip]. */
    fun skip(frames: Int) {
        synchronized(lock) {
            check(queued == 0 && !busy) { "skip while marking" }
            windows.skip(frames)
        }
    }

    /** The next marked piece, or null when none is ready yet. */
    fun poll(): Segment<T>? = synchronized(lock) {
        val item = items.firstOrNull() ?: return null
        val n = minOf(item.frames, readySize)
        if (n == 0) return null
        val pcm = ready.copyOfRange(readyStart, readyStart + n)
        readyStart += n
        readySize -= n
        queued -= n
        val first = item.polled == 0
        item.polled += n
        item.frames -= n
        if (item.frames == 0) items.removeFirst()
        Segment(pcm, item.tag, first)
    }

    /** Drop everything; the next submit starts a new stream. A window being marked is stopped and thrown away. */
    fun clear() {
        val marking = synchronized(lock) {
            val wasMarking = inFlight
            inFlight = null
            generation++
            windows = WatermarkWindows(sampleRate)
            items.clear()
            queued = 0
            readyStart = 0
            readySize = 0
            busy = false
            flushTo = 0
            submitted = 0
            marked = 0
            playsUntilNs = 0
            wasMarking
        }
        if (marking != null) abort(marking)
    }

    private fun schedule() {
        val job = synchronized(lock) {
            if (busy) return
            val w = windows
            val available = w.available
            if (available == 0 || (available < minWindowFrames && w.taken >= flushTo)) return
            val window = w.take(windowCap()) ?: return
            busy = true
            inFlight = window
            val gen = generation
            val scheduledNs = clock()
            Runnable { run(window, gen, scheduledNs) }
        }
        executor.execute(job)
    }

    /** The next window's size limit (under [lock]): see the class comment. */
    private fun windowCap(): Int {
        val aheadNs = playsUntilNs - clock()
        if (aheadNs <= 0) return firstWindowFrames
        val ahead = (aheadNs * sampleRate / 1_000_000_000L).toInt()
        return ahead.coerceIn(minOf(sampleRate * MIN_WINDOW_MS / 1000, maxWindowFrames), maxWindowFrames)
    }

    private fun run(window: WatermarkWindows.Window, gen: Int, scheduledNs: Long) {
        // A cleared stream's window: nobody will hear it.
        if (stale(gen)) return
        val startNs = clock()
        val out = try {
            mark(window)
        } catch (e: Throwable) {
            // Stopped by clear(): not a failure.
            if (stale(gen)) return
            log("watermark failed, ${window.frames} frames go out unmarked: $e")
            window.input.copyOfRange(window.discard, window.discard + window.frames)
        }
        // Waited for the marker thread: its pieces' times say nothing about this stream.
        val timedWindow = startNs - scheduledNs <= QUEUED_SLACK_NS
        val timed = synchronized(lock) {
            if (gen != generation) return
            addReady(out)
            marked += out.size
            busy = false
            inFlight = null
            val now = clock()
            playsUntilNs = maxOf(playsUntilNs, now) + out.size * 1_000_000_000L / sampleRate
            items.filter { it.start < marked && it.submittedNs != UNTIMED }.mapNotNull { item ->
                (item.submittedNs to now).takeIf { timedWindow }.also { item.submittedNs = UNTIMED }
            }
        }
        for ((submittedNs, readyNs) in timed) onMarked(submittedNs, readyNs)
        trace?.invoke(
            "window at=${window.start} frames=${window.frames} mark=${(clock() - startNs) / 1_000_000}ms " +
                "waiting=${synchronized(lock) { windows.available }}",
        )
        onReady()
        schedule()
    }

    private fun stale(gen: Int) = synchronized(lock) { gen != generation }

    private fun addReady(pcm: ShortArray) {
        if (readyStart > 0) {
            ready.copyInto(ready, 0, readyStart, readyStart + readySize)
            readyStart = 0
        }
        if (readySize + pcm.size > ready.size) ready = ready.copyOf(maxOf(readySize + pcm.size, ready.size * 2))
        pcm.copyInto(ready, readySize)
        readySize += pcm.size
    }

    companion object {
        /** The smallest window once audio is ahead (see the class comment). */
        const val MIN_WINDOW_MS = 300

        private const val UNTIMED = Long.MIN_VALUE

        /** A window that started later than this after it was scheduled waited for the marker thread. */
        private const val QUEUED_SLACK_NS = 20_000_000L
    }
}
