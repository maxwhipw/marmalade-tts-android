package app.marmalade.tts.audio.watermark

import app.marmalade.tts.audio.SincResampler
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** The generator: 16 kHz audio in, the 16 kHz watermark to add out (same length). */
fun interface WatermarkModel {
    fun watermark16k(audio: FloatArray): FloatArray

    /** Stop the run in flight, from another thread (it then throws); nothing when none is. */
    fun abort() {}
}

/**
 * Marks one [WatermarkWindows.Window] at any engine rate: resample to 16 kHz,
 * run the [model], resample the mark back and add it (#163). Thread-safe.
 */
class Watermarker(private val model: WatermarkModel) {

    private val down = ConcurrentHashMap<Int, SincResampler>()
    private val up = ConcurrentHashMap<Int, SincResampler>()

    /** The window's [WatermarkWindows.Window.frames] samples, marked. */
    fun mark(window: WatermarkWindows.Window, sampleRate: Int): ShortArray {
        val pcm = window.input
        val x = FloatArray(pcm.size) { pcm[it] / SCALE }
        val wm = if (sampleRate == MODEL_RATE) {
            model.watermark16k(x)
        } else {
            val x16 = down.getOrPut(sampleRate) { SincResampler(sampleRate, MODEL_RATE) }.process(x)
            val wm16 = model.watermark16k(x16)
            up.getOrPut(sampleRate) { SincResampler(MODEL_RATE, sampleRate) }.process(wm16, pcm.size)
        }
        return ShortArray(window.frames) { i ->
            val at = window.discard + i
            (pcm[at] + (wm[at] * SCALE).roundToInt()).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    companion object {
        /** The rate AudioSeal's generator was trained at. */
        const val MODEL_RATE = 16_000
        private const val SCALE = 32768f
    }
}
