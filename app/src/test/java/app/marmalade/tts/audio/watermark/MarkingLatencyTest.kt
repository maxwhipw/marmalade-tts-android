package app.marmalade.tts.audio.watermark

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkingLatencyTest {

    @Test
    fun `cautious until measured, up at once, down slowly`() {
        val latency = MarkingLatency(startMs = 400)
        assertEquals(400, latency.ms())
        // A fast phone: each faster sample pulls it down a tenth of the way.
        latency.record(100)
        assertEquals(370, latency.ms())
        repeat(60) { latency.record(100) }
        assertEquals(100.0, latency.ms().toDouble(), 1.0)
        // One slow window and the estimate is that slow again.
        latency.record(600)
        assertEquals(600, latency.ms())
    }
}
