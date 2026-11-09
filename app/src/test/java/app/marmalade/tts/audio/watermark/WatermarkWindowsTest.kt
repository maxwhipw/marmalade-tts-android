package app.marmalade.tts.audio.watermark

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkWindowsTest {

    @Test
    fun `grid is 20 ms at each engine rate`() {
        assertEquals(480, WatermarkWindows(24_000).grid)
        assertEquals(441, WatermarkWindows(22_050).grid)
        assertEquals(320, WatermarkWindows(16_000).grid)
        assertEquals(1, WatermarkWindows(11_111).grid)
    }

    /**
     * Random slicings, random window sizes and silence skips (#163, the trap
     * #158 found): every window's input starts on the stream's grid, holds the
     * stream's own samples, and the windows cover every frame once, in order.
     */
    @Test
    fun `random slicings keep every window on the grid`() {
        for (rate in listOf(24_000, 22_050, 16_000)) repeat(20) { seed ->
            val rnd = Random(seed * 31 + rate)
            val w = WatermarkWindows(rate)
            val stream = ArrayList<Short>()
            val skipped = HashSet<Long>()
            val out = ArrayList<Pair<Long, ShortArray>>()
            val mark = PhaseMark(w.grid)
            repeat(60) {
                when (rnd.nextInt(4)) {
                    0, 1 -> {
                        val pcm = ShortArray(rnd.nextInt(1, rate / 2)) { rnd.nextInt(0, 100).toShort() }
                        w.append(pcm)
                        stream += pcm.toList()
                    }
                    2 -> w.take(rnd.nextInt(1, rate))?.let { out += it.start to mark(it) }
                    else -> if (w.available == 0) {
                        val n = rnd.nextInt(1, rate / 10)
                        for (i in 0 until n) skipped += stream.size.toLong() + i
                        repeat(n) { stream += 0 }
                        w.skip(n)
                    }
                }
            }
            while (true) out += (w.take(Int.MAX_VALUE) ?: break).let { it.start to mark(it) }
            val x = stream.toShortArray()
            for (win in mark.windows) {
                val inputStart = win.start - win.discard
                assertEquals("rate $rate: input off the grid", 0L, inputStart % w.grid)
                assertArrayEquals(x.copyOfRange(inputStart.toInt(), (win.start + win.frames).toInt()), win.input)
            }
            // Covered once, in order, marked in phase with the stream.
            var next = 0L
            val expected = PhaseMark.expected(x, w.grid)
            for ((start, pcm) in out) {
                while (next in skipped) next++
                assertEquals(next, start)
                for (i in pcm.indices) assertEquals("rate $rate frame ${start + i}", expected[(start + i).toInt()], pcm[i])
                next += pcm.size
            }
            while (next in skipped) next++
            assertEquals(x.size.toLong(), next)
        }
    }

    @Test
    fun `each window gets a tenth of a second of the audio before it`() {
        val w = WatermarkWindows(24_000)
        w.append(ShortArray(24_000))
        assertEquals(0, w.take(10_000)!!.discard) // the stream's start has no context
        val win = w.take(5_000)!!
        // 10_000 is 400 past grid point 9_600; 2_400 (0.1 s, 5 grid steps) before that.
        assertEquals(7_200L, win.start - win.discard)
        assertEquals(2_800, win.discard)
        assertEquals(5_000, win.frames)
    }

    @Test
    fun `nothing waiting gives no window`() {
        val w = WatermarkWindows(24_000)
        assertNull(w.take(100))
        w.append(ShortArray(10))
        assertEquals(10, w.take(100)!!.frames)
        assertNull(w.take(100))
        assertTrue(w.available == 0)
    }
}
