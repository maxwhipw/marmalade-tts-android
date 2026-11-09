package app.marmalade.tts.audio.watermark

import app.marmalade.tts.engine.MarkingDelay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Runs [produce] and hands what it emits to [consume] marked, in order, with
 * marking pipelined between them (#163, system TTS): the producer keeps
 * rendering while earlier audio is marked, and each piece reaches [consume]
 * as soon as it is marked. [consume] runs in the caller's coroutine,
 * [produce] on [producerContext]: system TTS's `audioAvailable` blocks while
 * ~0.5 s of audio waits to play, and a producer sharing that thread could
 * not hand the next piece to the marker meanwhile, so its marking started
 * only once the queue had nearly drained and was heard as a gap (#163,
 * Kokoro chunk mode on the 6a).
 *
 * [stage] builds the [WatermarkStage] around the ready signal it must call;
 * null (a cloud voice, or marking off) passes audio straight through.
 * Everything emitted is flushed to the marker at once: the producer emits
 * whole engine slices, so there is no fuller window worth waiting for. If
 * [produce] fails, what it emitted before still reaches [consume], then the
 * failure is thrown.
 *
 * While marking, [produce] runs with a [MarkingDelay] of [delayMs]: the
 * engine's pacing then allows for the time its audio waits to be marked.
 */
suspend fun <T> markedInOrder(
    stage: (onReady: () -> Unit) -> WatermarkStage<T>?,
    produce: suspend (emit: suspend (pcm: ShortArray, tag: T) -> Unit) -> Unit,
    consume: suspend (pcm: ShortArray, tag: T, first: Boolean) -> Unit,
    producerContext: CoroutineContext = Dispatchers.Default,
    delayMs: () -> Long = { 0L },
) {
    val ready = Channel<Unit>(Channel.CONFLATED)
    val s = stage { ready.trySend(Unit) }
    if (s == null) {
        produce { pcm, tag -> consume(pcm, tag, true) }
        return
    }
    try {
        coroutineScope {
            val produced = AtomicBoolean(false)
            val failure = AtomicReference<Exception?>(null)
            launch(producerContext + MarkingDelay(delayMs)) {
                try {
                    produce { pcm, tag ->
                        s.submit(pcm, tag)
                        s.flush()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Audio produced before the failure still goes out first,
                    // as it did before the mark (a fallback voice must not
                    // re-speak an utterance the listener partly heard).
                    failure.set(e)
                } finally {
                    produced.set(true)
                    ready.trySend(Unit)
                }
            }
            while (true) {
                while (true) {
                    val seg = s.poll() ?: break
                    consume(seg.pcm, seg.tag, seg.first)
                }
                if (produced.get() && s.idle) break
                ready.receive()
            }
            failure.get()?.let { throw it }
        }
    } finally {
        s.clear()
    }
}
