package app.marmalade.tts.playback

import app.marmalade.tts.audio.watermark.WatermarkStage
import app.marmalade.tts.audio.watermark.WatermarkWindows
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Narrator's half of #163: the writer marks a session's audio as the last step before the track. */
class TrackWriterWatermarkTest {

    /** Keeps every frame written; plays instantly (the head follows the writes). */
    private class RecordingTrack(override val sampleRate: Int) : PcmTrack {
        val frames = ArrayList<Pair<Short, ChunkTag?>>()
        override val capacityFrames = sampleRate * 10
        override fun write(pcm: ShortArray, offset: Int, size: Int, tag: ChunkTag?): Int {
            for (i in offset until offset + size) frames += pcm[i] to tag
            return size
        }
        override fun head(): Long = frames.size.toLong()
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() = frames.clear()
        override fun release() = Unit
    }

    private class ManualExecutor : Executor {
        val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            jobs.addLast(command)
        }
        fun runAll() {
            while (jobs.isNotEmpty()) jobs.removeFirst().run()
        }
    }

    private val marked: Short = 1234

    /** Every marked frame reads [marked]; the engine's audio here is silence, so an unmarked frame reads 0. */
    private val mark: (WatermarkWindows.Window) -> ShortArray = { w -> ShortArray(w.frames) { marked } }

    private class Rig(executor: Executor, mark: (WatermarkWindows.Window) -> ShortArray) {
        var track: RecordingTrack? = null
        val events = ArrayList<OutputEvent>()
        var stagesMade = 0
        val writer = TrackWriter(
            track = Track.Main,
            factory = { rate -> RecordingTrack(rate).also { track = it } },
            clock = { 0L },
            emit = { events += it },
            markStage = { rate ->
                stagesMade++
                WatermarkStage(rate, mark, executor, minWindowFrames = rate / 4, maxWindowFrames = rate / 2)
            },
        )

        fun steps(n: Int = 10_000) {
            repeat(n) { if (writer.step() == TrackWriter.UNTIL_COMMAND) return }
        }
    }

    private fun session(rig: Rig, id: Long, chunks: Int, frames: Int, watermark: Boolean) {
        rig.writer.apply(OutputCommand.Begin(Track.Main, id, 0, 24_000, emptyList(), 1f, watermark))
        repeat(chunks) { rig.writer.apply(OutputCommand.Write(Track.Main, ChunkTag(id, 0, 0, it), ShortArray(frames))) }
        rig.writer.apply(OutputCommand.End(Track.Main, id, 0))
    }

    @Test
    fun `an on-device session reaches the track marked, every frame`() {
        val rig = Rig(Executor { it.run() }, mark)
        rig.writer.apply(OutputCommand.Play(Track.Main))
        session(rig, 1, chunks = 7, frames = 5_000, watermark = true)
        rig.steps()
        val real = rig.track!!.frames.filter { it.second != null }
        assertTrue(real.size >= 7 * 5_000 - 2_000) // Tempo may keep back its last frame until the end
        assertTrue(real.all { it.first == marked })
        assertEquals(7, rig.events.count { it is OutputEvent.ChunkFinished })
        assertEquals(1, rig.events.count { it is OutputEvent.SessionEnded })
    }

    @Test
    fun `a track only unmarked audio uses makes no stage, and a marked session after it gets one (#204)`() {
        val rig = Rig(Executor { it.run() }, mark)
        rig.writer.apply(OutputCommand.Play(Track.Main))
        session(rig, 1, chunks = 2, frames = 4_000, watermark = false)
        rig.steps()
        assertEquals("a voice sample or cloud read never loads the marker", 0, rig.stagesMade)
        session(rig, 2, chunks = 3, frames = 4_000, watermark = true)
        rig.steps()
        assertEquals(1, rig.stagesMade)
        val real = rig.track!!.frames.filter { it.second != null }
        assertTrue(real.filter { it.second!!.sessionId == 1L }.all { it.first == 0.toShort() })
        val second = real.filter { it.second!!.sessionId == 2L }
        assertTrue(second.size >= 3 * 4_000 - 2_000 && second.all { it.first == marked })
        assertEquals(2, rig.events.count { it is OutputEvent.SessionEnded })
    }

    @Test
    fun `a cloud session is not marked, and waits for the marked audio ahead of it`() {
        val exec = ManualExecutor()
        val rig = Rig(exec, mark)
        rig.writer.apply(OutputCommand.Play(Track.Main))
        session(rig, 1, chunks = 3, frames = 4_000, watermark = true)
        session(rig, 2, chunks = 3, frames = 4_000, watermark = false)
        repeat(50) {
            rig.steps(200)
            exec.runAll()
        }
        rig.steps()
        val real = rig.track!!.frames.filter { it.second != null }
        val first = real.filter { it.second!!.sessionId == 1L }
        val second = real.filter { it.second!!.sessionId == 2L }
        assertTrue(first.isNotEmpty() && first.all { it.first == marked })
        assertTrue(second.isNotEmpty() && second.all { it.first == 0.toShort() })
        // In order: all of session 1, then session 2.
        assertEquals(first.size, real.indexOfFirst { it.second!!.sessionId == 2L })
        assertEquals(2, rig.events.count { it is OutputEvent.SessionEnded })
    }

    @Test
    fun `nothing reaches the track before it is marked, and a flush drops the window being marked`() {
        val exec = ManualExecutor()
        val rig = Rig(exec, mark)
        rig.writer.apply(OutputCommand.Play(Track.Main))
        rig.writer.apply(OutputCommand.Begin(Track.Main, 1, 0, 24_000, emptyList(), 1f))
        rig.writer.apply(OutputCommand.Write(Track.Main, ChunkTag(1, 0, 0, 0), ShortArray(12_000)))
        rig.steps(500)
        assertTrue(exec.jobs.isNotEmpty())
        assertTrue(rig.track!!.frames.none { it.second != null })
        rig.writer.apply(OutputCommand.Flush(Track.Main, 1, 1))
        exec.runAll()
        rig.steps()
        assertTrue(rig.track!!.frames.none { it.second != null })
        // The next epoch plays, marked.
        rig.writer.apply(OutputCommand.Begin(Track.Main, 1, 1, 24_000, emptyList(), 1f))
        rig.writer.apply(OutputCommand.Write(Track.Main, ChunkTag(1, 1, 0, 0), ShortArray(3_000)))
        rig.writer.apply(OutputCommand.End(Track.Main, 1, 1))
        repeat(20) {
            rig.steps(200)
            exec.runAll()
        }
        val real = rig.track!!.frames.filter { it.second != null }
        assertTrue(real.isNotEmpty() && real.all { it.first == marked && it.second!!.epoch == 1 })
    }

    @Test
    fun `without a stage nothing is marked`() {
        var track: RecordingTrack? = null
        val writer = TrackWriter(Track.Main, { rate -> RecordingTrack(rate).also { track = it } }, { 0L }, {})
        writer.apply(OutputCommand.Play(Track.Main))
        writer.apply(OutputCommand.Begin(Track.Main, 1, 0, 24_000, emptyList(), 1f))
        writer.apply(OutputCommand.Write(Track.Main, ChunkTag(1, 0, 0, 0), ShortArray(4_000)))
        writer.apply(OutputCommand.End(Track.Main, 1, 0))
        repeat(1_000) { if (writer.step() == TrackWriter.UNTIL_COMMAND) return@repeat }
        assertTrue(track!!.frames.all { it.first == 0.toShort() })
    }

    /** Takes nothing while [paused] (a full track nobody drains), everything otherwise. */
    private class GatedTrack(override val sampleRate: Int) : PcmTrack {
        @Volatile var paused = false
        val frames = ArrayList<Pair<Short, ChunkTag?>>()
        override val capacityFrames = sampleRate
        override fun write(pcm: ShortArray, offset: Int, size: Int, tag: ChunkTag?): Int {
            if (paused) return 0
            for (i in offset until offset + size) frames += pcm[i] to tag
            return size
        }
        override fun head(): Long = frames.size.toLong()
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() = frames.clear()
        override fun release() = Unit
    }

    @Test
    fun `a starved writer keeps every frame, marked and in order, while a window is marked`() {
        val exec = Executors.newSingleThreadExecutor()
        try {
            var track: GatedTrack? = null
            val events = ArrayList<OutputEvent>()
            // A slow marker on its own thread: each window takes 20 ms.
            val slowMark: (WatermarkWindows.Window) -> ShortArray = { w -> Thread.sleep(20); ShortArray(w.frames) { marked } }
            val writer = TrackWriter(
                track = Track.Main,
                factory = { rate -> GatedTrack(rate).also { track = it } },
                clock = { 0L },
                emit = { events += it },
                markStage = { rate -> WatermarkStage(rate, slowMark, exec, minWindowFrames = rate / 4, maxWindowFrames = rate / 2) },
            )
            writer.apply(OutputCommand.Play(Track.Main))
            writer.apply(OutputCommand.Begin(Track.Main, 1, 0, 24_000, emptyList(), 1f, true))
            repeat(6) { writer.apply(OutputCommand.Write(Track.Main, ChunkTag(1, 0, 0, it), ShortArray(5_000))) }
            writer.apply(OutputCommand.End(Track.Main, 1, 0))
            // Let a window get going, then starve the writer for a while.
            repeat(50) { writer.step() }
            track!!.paused = true
            val until = System.nanoTime() + 300_000_000L
            while (System.nanoTime() < until) {
                writer.step()
                Thread.sleep(1)
            }
            track!!.paused = false
            val deadline = System.nanoTime() + 5_000_000_000L
            while (events.none { it is OutputEvent.SessionEnded } && System.nanoTime() < deadline) {
                if (writer.step() > 0) Thread.sleep(1)
            }
            val real = track!!.frames.filter { it.second != null }
            assertTrue("${real.size}", real.size >= 6 * 5_000 - 2_000)
            assertTrue(real.all { it.first == marked })
            // In order: chunk indices never go back.
            val order = real.map { it.second!!.chunk }
            assertEquals(order.sorted(), order)
            assertEquals(6, events.count { it is OutputEvent.ChunkFinished })
            assertEquals(1, events.count { it is OutputEvent.SessionEnded })
        } finally {
            exec.shutdownNow()
        }
    }
}
