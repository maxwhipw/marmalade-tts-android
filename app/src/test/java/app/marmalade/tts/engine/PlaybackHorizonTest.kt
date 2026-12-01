package app.marmalade.tts.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackHorizonTest {

    private var nowMs = 0L
    private val horizon = PlaybackHorizon { nowMs * 1_000_000 }

    @Test
    fun nothingEmittedMeansNothingAhead() {
        assertEquals(0, horizon.remainingMs())
    }

    @Test
    fun emittedAudioDrainsInRealTime() {
        horizon.onEmitted(3000)
        assertEquals(3000, horizon.remainingMs())
        nowMs = 1000
        assertEquals(2000, horizon.remainingMs())
        nowMs = 5000
        assertEquals(0, horizon.remainingMs())
    }

    @Test
    fun chunksQueueBehindEachOther() {
        horizon.onEmitted(3000)
        nowMs = 1000
        horizon.onEmitted(2000) // plays after the first: busy until 5 s
        assertEquals(4000, horizon.remainingMs())
    }

    @Test
    fun aChunkAfterAStallStartsFromNow() {
        horizon.onEmitted(1000)
        nowMs = 4000
        horizon.onEmitted(2000)
        assertEquals(2000, horizon.remainingMs())
    }

    @Test
    fun clearDropsWhatWasQueued() {
        horizon.onEmitted(3000)
        horizon.clear()
        assertEquals(0, horizon.remainingMs())
        horizon.onEmitted(500)
        assertEquals(500, horizon.remainingMs())
    }

    // -- the watermark's delay (#163) -------------------------------------------

    @Test
    fun markedAudioCoversLessByTheMarkingDelay() {
        var delay = 300L
        horizon.delayedBy { delay }
        horizon.startRequest(1f)
        horizon.onEmitted(1000)
        // Emitted now, heard once marked: only 700 ms can still cover a render.
        assertEquals(700, horizon.remainingMs())
        assertEquals(300, horizon.delayMs())
        // The request's own queue stays what was sent: the gate charges the
        // delay to the slices still to render instead.
        assertEquals(1000, horizon.requestRemainingMs())
        // The delay is read live: a faster marker frees up cover.
        delay = 100
        assertEquals(900, horizon.remainingMs())
        // Never below nothing.
        nowMs = 950
        assertEquals(0, horizon.remainingMs())
    }

    @Test
    fun aRequestWithoutADelayReadsAsBefore() {
        horizon.delayedBy { 300L }
        horizon.onEmitted(1000)
        horizon.delayedBy(MarkingDelay.of(kotlin.coroutines.EmptyCoroutineContext))
        assertEquals(1000, horizon.remainingMs())
        assertEquals(0, horizon.delayMs())
    }

    /**
     * #309 review: two renders on one engine take turns at its lock. Audio the
     * first one's forwarder delivers, or its cancellation, after the second
     * took the lock must not touch the second's request model.
     */
    @Test
    fun onlyTheRenderWithTheTurnWritesTheHorizon() {
        val turns = HorizonTurns(horizon)
        val reader = turns.turn({ 250L }, { 1f })
        val talkBack = turns.turn({ 0L }, { 1f })
        reader.take()
        reader.emitted(5_000)
        assertEquals(250, horizon.delayMs())
        assertEquals(5_000, horizon.requestRemainingMs())

        talkBack.take() // the reader handed the lock over
        assertEquals(0, horizon.delayMs())
        assertEquals("a new request counts only its own audio", 0, horizon.requestRemainingMs())
        reader.emitted(3_000) // the reader's forwarder delivers queued audio
        assertEquals("the reader's audio counted as TalkBack's cover", 0, horizon.requestRemainingMs())
        talkBack.emitted(1_000)
        reader.clear() // the reader is stopped while TalkBack holds the lock
        assertEquals("the reader's Stop wiped TalkBack's queue", 1_000, horizon.requestRemainingMs())

        reader.take() // the reader takes the lock back: its request model starts again
        assertEquals(250, horizon.delayMs())
        assertEquals(0, horizon.requestRemainingMs())
        reader.take() // taking it again with the turn changes nothing
        reader.emitted(2_000)
        reader.take()
        assertEquals(2_000, horizon.requestRemainingMs())
    }
}
