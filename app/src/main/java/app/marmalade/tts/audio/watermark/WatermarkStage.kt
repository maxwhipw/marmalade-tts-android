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
 * at most [maxWindowFrames]. The stream's first takes at most
 * [firstWindowFrames] (the first sound waits for it), and each later one no
 * more than has been marked before it, so a window is marked while the
 * audio ahead of it plays (0.25 s, 0.25, 0.5, 1 …). [WatermarkWindows] keeps
 * the 20 ms grid across windows of any length.
 *
 * If marking throws, that window goes out unmarked and [log] says so: speech
 * a screen reader is waiting for matters more than the label.
 *
 * [onMarked] times the marker for the engines' pacing ([MarkingLatency]):
 * for each piece submitted while nothing else waited for a window, when it
 * went in and when all of it was ready ([clock] nanoseconds). A piece queued
 * behind others waits while they play, which costs the listener nothing, so
 * it isn't timed.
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
) {
    /** Marked samples of one submitted piece, or part of it ([first]: its start), with that piece's tag. */
    class Segment<T>(val pcm: ShortArray, val tag: T, val first: Boolean)

    /** [end]: the stream frame it ends at; [submittedNs]: when it went in, or [UNTIMED]. */
    private class Item<T>(var frames: Int, val tag: T, val end: Long, var submittedNs: Long) {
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

    private var busy = false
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
            submitted += pcm.size
            items.addLast(Item(pcm.size, tag, submitted, if (alone) clock() else UNTIMED))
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

    /** Drop everything; the next submit starts a new stream. A window being marked is thrown away. */
    fun clear() {
        synchronized(lock) {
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
        }
    }

    private fun schedule() {
        val job = synchronized(lock) {
            if (busy) return
            val w = windows
            val available = w.available
            if (available == 0 || (available < minWindowFrames && w.taken >= flushTo)) return
            val window = w.take(w.taken.coerceIn(firstWindowFrames.toLong(), maxWindowFrames.toLong()).toInt()) ?: return
            busy = true
            val gen = generation
            Runnable { run(window, gen) }
        }
        executor.execute(job)
    }

    private fun run(window: WatermarkWindows.Window, gen: Int) {
        val out = try {
            mark(window)
        } catch (e: Exception) {
            log("watermark failed, ${window.frames} frames go out unmarked: $e")
            window.input.copyOfRange(window.discard, window.discard + window.frames)
        }
        val timed = synchronized(lock) {
            if (gen != generation) return
            addReady(out)
            marked += out.size
            busy = false
            val now = clock()
            items.filter { it.end <= marked && it.submittedNs != UNTIMED }.map { item ->
                (item.submittedNs to now).also { item.submittedNs = UNTIMED }
            }
        }
        for ((submittedNs, readyNs) in timed) onMarked(submittedNs, readyNs)
        onReady()
        schedule()
    }

    private fun addReady(pcm: ShortArray) {
        if (readyStart > 0) {
            ready.copyInto(ready, 0, readyStart, readyStart + readySize)
            readyStart = 0
        }
        if (readySize + pcm.size > ready.size) ready = ready.copyOf(maxOf(readySize + pcm.size, ready.size * 2))
        pcm.copyInto(ready, readySize)
        readySize += pcm.size
    }

    private companion object {
        const val UNTIMED = Long.MIN_VALUE
    }
}
