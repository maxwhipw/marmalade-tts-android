package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PocketChunkFadeTest {

    private fun ramp(from: Int, n: Int) = FloatArray(n) { (from + it).toFloat() }

    @Test
    fun `the slices of a chunk come out whole and in order, only the last samples faded`() {
        val f = PocketChunkFade(4)
        val a = f.next(ramp(0, 10), last = false)
        val b = f.next(ramp(10, 10), last = false)
        val c = f.next(ramp(20, 10), last = true)
        val all = a + b + c
        assertEquals(30, all.size)
        // Everything before the fade is the decoder's audio, untouched.
        assertArrayEquals(ramp(0, 26), all.copyOfRange(0, 26), 0f)
        // The fade: a raised cosine down to silence on the very last sample.
        assertEquals(0f, all[29], 0f)
        for (i in 26 until 29) assertTrue("sample $i", all[i] < i.toFloat() && all[i] > 0f)
    }

    @Test
    fun `each slice holds back its tail, so the slice that turns out last can still fade`() {
        val f = PocketChunkFade(4)
        assertEquals(6, f.next(ramp(0, 10), last = false).size)
        // An empty last job (the slice before took every frame): the held tail, faded.
        val tail = f.next(FloatArray(0), last = true)
        assertEquals(4, tail.size)
        assertEquals(0f, tail[3], 0f)
    }

    @Test
    fun `a new chunk drops nothing it shouldn't`() {
        val f = PocketChunkFade(4)
        f.next(ramp(0, 10), last = false)
        f.reset()
        assertArrayEquals(ramp(100, 6), f.next(ramp(100, 10), last = false), 0f)
    }

    @Test
    fun `a speech-level tail ends far below where it started`() {
        // A full-scale 300 Hz tone at 24 kHz, the 40 ms fade on it: the last 2.5 ms are 30+ dB down.
        val sr = 24_000
        val n = sr * PocketChunkFade.FADE_MS / 1000
        val pcm = FloatArray(sr / 5) { kotlin.math.sin(2 * Math.PI * 300 * it / sr).toFloat() }
        PocketChunkFade.fadeOut(pcm, n)
        val w = sr / 400
        val rms = { from: Int -> kotlin.math.sqrt((from until from + w).sumOf { (pcm[it] * pcm[it]).toDouble() } / w) }
        val before = rms(pcm.size - 2 * n)
        val end = rms(pcm.size - w)
        assertTrue("end ${20 * kotlin.math.log10(end / before)} dB", 20 * kotlin.math.log10(end / before) < -30)
        // Nothing before the fade changes.
        val i = pcm.size - n - 1
        assertEquals(kotlin.math.sin(2 * Math.PI * 300 * i / sr).toFloat(), pcm[i], 0f)
    }

    @Test
    fun `a chunk shorter than the fade fades whole`() {
        val pcm = FloatArray(3) { 1f }
        PocketChunkFade.fadeOut(pcm, 8)
        assertEquals(0f, pcm[2], 0f)
        assertTrue(pcm[0] > pcm[1] && pcm[1] > pcm[2])
    }
}
