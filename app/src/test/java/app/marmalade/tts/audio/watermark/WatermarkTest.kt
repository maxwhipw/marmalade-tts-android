package app.marmalade.tts.audio.watermark

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkTest {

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

}

