package app.marmalade.tts.engine

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * An engine's synth lock that counts who is waiting for it (#309 H1), so a
 * render holding it across pieces ([LockedRender]) can see that another caller
 * (a system TTS request, a release, the warmup) wants it.
 */
internal class SynthLock(private val mutex: Mutex = Mutex()) {
    private val waiting = AtomicInteger()

    /** Someone is queued for the lock. */
    val wanted: Boolean get() = waiting.get() > 0

    /**
     * Takes the lock. Cancelled while waiting, it throws without the lock
     * (kotlinx's prompt-cancellation guarantee), so a caller never unlocks a
     * lock it didn't get.
     */
    suspend fun lock() {
        waiting.incrementAndGet()
        try {
            mutex.lock()
        } finally {
            waiting.decrementAndGet()
        }
    }

    /**
     * Takes the lock if it is free, without counting as a waiter: for work
     * that should give way to a render rather than make it hand over (the
     * engine's async warmup).
     */
    fun tryLock(): Boolean = mutex.tryLock()

    fun unlock() = mutex.unlock()
}

internal suspend inline fun <T> SynthLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

/**
 * A streamed render that holds an engine's [SynthLock] but never suspends on
 * its consumer while holding it (#309 H1).
 *
 * Why: a render that sends into its flow while holding the lock parks there
 * whenever the consumer stops taking audio. The reader's renderer does that by
 * design (its read-ahead permit closes, or the article is paused), and the
 * lock then stayed held until the article resumed: TalkBack on the same engine
 * went silent, and `release()` (an update's swap, an uninstall) hung.
 *
 * How:
 * - [put] never suspends. The render calls it under the lock; a forwarder
 *   coroutine in the flow's producer scope, which holds no lock, does the
 *   sends that can park.
 * - At each piece boundary the render asks [shouldHandOver]: the consumer has
 *   stopped taking audio ([backedUp]), or someone is waiting for the lock. If
 *   so, and nothing of the render is running under the lock any more, it calls
 *   [handOver]: let go, wait until the consumer has taken everything put so
 *   far, take the lock back. That wait is the render's back-pressure. It is
 *   loose: [backedUp] is read when a piece's frames are done, before its tail
 *   is decoded and put, and a chunk-mode gate can hold a whole piece's audio,
 *   so a parked consumer can let the render start one more piece. What waits
 *   in the queue is bounded at about two pieces, beyond the consumer's own
 *   buffer.
 * - A caller that starts waiting just after a boundary waits for the next
 *   piece to finish (a sentence: seconds on a slow phone). `release()` doesn't
 *   wait for it: Pocket's AR loop checks its release flag every frame.
 * - Uncontended and keeping up, it never lets go, so a render keeps its
 *   overlap of one piece's tail with the next one's start.
 *
 * Safe because a piece starts from fresh model state (Pocket: each mini-chunk
 * from the voice prompt's state, its decoder from the init state), so between
 * pieces nothing the render owns is tied to the engine's sessions. What another
 * caller can change meanwhile is the caller's to re-check after [handOver]: an
 * engine released in the gap (Pocket loads it again), or engine fields a
 * later request reset.
 */
internal class LockedRender<T>(
    scope: CoroutineScope,
    private val out: SendChannel<T>,
    private val lock: SynthLock,
    /** Called after each item is accepted by the consumer (on the forwarder). */
    private val onSent: (T) -> Unit = {},
) {
    private val queue = Channel<T>(Channel.UNLIMITED)
    private val unsent = MutableStateFlow(0)
    private var held = false

    /** The forwarder is parked on the consumer: it isn't taking audio. */
    @Volatile
    var backedUp = false
        private set

    private val forwarder = scope.launch {
        for (item in queue) {
            if (!out.trySend(item).isSuccess) {
                backedUp = true
                try {
                    out.send(item)
                } finally {
                    backedUp = false
                }
            }
            unsent.update { it - 1 }
            onSent(item)
        }
    }

    /**
     * Takes the lock with the engine loaded. [load] is the engine's
     * ensure-loaded step (it must not take the lock) and [isLoaded] its
     * publish-last marker, read again under the lock.
     *
     * A render can pass the loaded check, then queue on the lock behind a
     * `release()` (an uninstall, an update's swap): it then finds the engine
     * unloaded and loads it again, rather than reading the state the release
     * cleared (#142: Pocket deleted a voice's prepared embedding). The reload
     * sees whatever is on disk at that moment: after an uninstall's delete it
     * fails with [EngineNotInstalledException]; in the middle of an update's
     * swap it can fail to load, or load the old copy until the next release.
     */
    suspend fun lockLoaded(load: suspend () -> Unit, isLoaded: () -> Boolean) {
        while (true) {
            load()
            lock.lock()
            if (isLoaded()) {
                held = true
                return
            }
            lock.unlock()
        }
    }

    /** Queues [item] for the consumer. Never suspends. */
    fun put(item: T) {
        unsent.update { it + 1 }
        queue.trySend(item).getOrThrow()
    }

    /** The render should let go of the lock at this boundary. */
    val shouldHandOver: Boolean get() = backedUp || lock.wanted

    /**
     * A boundary between two pieces, holding the lock. If [shouldHandOver]:
     * waits for [idle] (until nothing of the render runs under the lock, e.g.
     * its decoder has finished the piece), lets the lock go until the consumer
     * has taken everything ([handOver]), and calls [retaken] once it has the
     * lock back, to re-check what another caller may have changed meanwhile.
     * Returns whether it handed the lock over.
     */
    suspend fun boundary(idle: suspend () -> Unit, retaken: suspend () -> Unit): Boolean {
        if (!shouldHandOver) return false
        idle()
        handOver()
        retaken()
        return true
    }

    /**
     * Lets go of the lock until the consumer has taken everything put so far,
     * then takes it back. Call it only with nothing of this render running
     * under the lock.
     */
    private suspend fun handOver() {
        check(held) { "handOver without the lock" }
        held = false
        lock.unlock()
        unsent.first { it == 0 }
        lock.lock()
        held = true
    }

    /** Lets go of the lock if this render holds it (the render's `finally`). */
    fun unlock() {
        if (held) {
            held = false
            lock.unlock()
        }
    }

    /**
     * The render failed with [cause] (an error, not a cancellation): lets go of
     * the lock, hands everything put to the flow, then throws [cause], as a
     * render that sent straight into its flow did before #309 H1. Without it the
     * queued items die with the forwarder when the scope fails. (The error
     * still cancels the collector, so the flow's own buffer is lost, as before.)
     */
    suspend fun failed(cause: Throwable): Nothing {
        unlock()
        if (cause !is kotlinx.coroutines.CancellationException) finish()
        throw cause
    }

    /** No more items: waits, without the lock, until the consumer has taken them all. */
    suspend fun finish() {
        check(!held) { "finish with the lock held" }
        queue.close()
        forwarder.join()
    }
}
