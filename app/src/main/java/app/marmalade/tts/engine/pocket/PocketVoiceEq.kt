package app.marmalade.tts.engine.pocket

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A per-voice tone fix on Pocket's output (#237), picked by ear, like the
 * voice's gain: today one entry, Thorsten on German Pocket, whose clone
 * sounds dull without it (Max, 2026-11-19: +3.5 dB from 3 kHz). #255's new
 * reference clip keeps it: the lab clone Max picked it from played through it.
 *
 * It sits between the gain and the limiter (`PocketEngine.SliceDecoder`:
 * fade, [PocketPcm.scale], this, [PocketLimiter], [PocketPcm.toPcm16]).
 * The gain table measures the voice with its shelf on, so the shelf doesn't
 * make the voice louder than the rest.
 *
 * Mirrored in `scripts/voice-roster/pocketpcm.py` (`VOICE_EQ`): its test
 * checks the two tables agree, and both sides check their biquad against the
 * same ffmpeg output (`app/src/test/resources/pocket/eq-highshelf-vector.txt`).
 */
internal object PocketVoiceEq {

    /** Engine name -> voice key -> its high shelf. */
    val highShelves: Map<String, Map<String, PocketShelf>> = mapOf(
        "pocket-tts-de" to mapOf("thorsten" to PocketShelf(freqHz = 3000.0, gainDb = 3.5, slope = 1.0)),
    )

    fun shelfFor(engine: String, voice: String): PocketShelf? = highShelves[engine]?.get(voice)
}

/** A high shelf as ffmpeg's `highshelf=f=…:width_type=s:w=…:g=…` takes it. */
internal data class PocketShelf(val freqHz: Double, val gainDb: Double, val slope: Double)

/**
 * A biquad in direct form I, in double, state carried across [process]
 * calls: one per request, fed its slices in order. Its coefficients are
 * ffmpeg's (RBJ's cookbook, normalised by a0), and so is the form: ffmpeg's
 * default transform for a double input, so the output matches its to
 * rounding (`PocketVoiceEqTest`).
 */
internal class PocketBiquad(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    /** Filters [samples] in place. */
    fun process(samples: FloatArray) {
        for (i in samples.indices) {
            val x = samples[i].toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            samples[i] = y.toFloat()
        }
    }

    companion object {
        /** ffmpeg's highshelf (af_biquads.c, width_type s): RBJ's high shelf with the slope form of alpha. */
        fun highShelf(sampleRate: Int, shelf: PocketShelf): PocketBiquad {
            val a = 10.0.pow(shelf.gainDb / 40)
            val w0 = 2 * PI * shelf.freqHz / sampleRate
            val c = cos(w0)
            val alpha = sin(w0) / 2 * sqrt((a + 1 / a) * (1 / shelf.slope - 1) + 2)
            val beta = 2 * sqrt(a)
            val a0 = (a + 1) - (a - 1) * c + beta * alpha
            return PocketBiquad(
                b0 = a * ((a + 1) + (a - 1) * c + beta * alpha) / a0,
                b1 = -2 * a * ((a - 1) + (a + 1) * c) / a0,
                b2 = a * ((a + 1) + (a - 1) * c - beta * alpha) / a0,
                a1 = 2 * ((a - 1) - (a + 1) * c) / a0,
                a2 = ((a + 1) - (a - 1) * c - beta * alpha) / a0,
            )
        }
    }
}
