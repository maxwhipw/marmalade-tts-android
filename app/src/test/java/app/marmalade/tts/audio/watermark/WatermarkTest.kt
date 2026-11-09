package app.marmalade.tts.audio.watermark

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkTest {

    @Test
    fun `a load that fails with an Error isn't retried per window, and the audio flows unmarked`() {
        var loads = 0
        val logs = ArrayList<String>()
        val watermark = Watermark({ loads++; throw OutOfMemoryError("test") }, { true }, Executor { it.run() }, { logs += it })
        val stage = watermark.stage<Int>(24_000, minWindowMs = 0, maxWindowMs = 1_000)!!
        val pcm = ShortArray(60_000) { (it % 300).toShort() }
        stage.submit(pcm, 0)
        stage.flush()
        val out = generateSequence { stage.poll() }.flatMap { it.pcm.toList() }.toList().toShortArray()
        assertArrayEquals(pcm, out)
        assertEquals(1, loads)
        assertTrue(logs.joinToString("\n"), logs.isNotEmpty() && logs.all { "OutOfMemoryError" in it })
    }

    @Test
    fun `a stop aborts its own stage's run, not another's`() {
        val running = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val aborts = AtomicInteger()
        val model = object : WatermarkModel {
            override fun watermark16k(audio: FloatArray): FloatArray {
                running.countDown()
                aborted.await(5, TimeUnit.SECONDS)
                throw IllegalStateException("run terminated")
            }

            override fun abort() {
                aborts.incrementAndGet()
                aborted.countDown()
            }
        }
        val exec = Executors.newSingleThreadExecutor()
        try {
            val watermark = Watermark({ model }, { true }, exec, {})
            val a = watermark.stage<Int>(24_000, minWindowMs = 0, maxWindowMs = 1_000)!!
            val b = watermark.stage<Int>(24_000, minWindowMs = 0, maxWindowMs = 1_000)!!
            a.submit(ShortArray(10_000), 0)
            a.flush()
            assertTrue(running.await(5, TimeUnit.SECONDS))
            // B's window waits behind A's; stopping B leaves A's run alone.
            b.submit(ShortArray(10_000), 0)
            b.flush()
            b.clear()
            assertEquals(0, aborts.get())
            a.clear()
            assertEquals(1, aborts.get())
            exec.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(a.idle && b.idle)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `a first-window knob of 0 is ignored, not an empty window that never comes`() {
        val watermark = Watermark({ WatermarkModel { FloatArray(it.size) { 0.01f } } }, { true }, Executor { it.run() }, {}, firstWindowMsOverride = { 0 })
        val stage = watermark.stage<Int>(24_000, minWindowMs = 0, maxWindowMs = 1_000)!!
        stage.submit(ShortArray(30_000), 0)
        stage.flush()
        val out = generateSequence { stage.poll() }.sumOf { it.pcm.size }
        assertEquals(30_000, out)
    }
}

