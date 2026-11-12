package app.marmalade.tts.engine.pocket

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** What a voice's reference clip goes through before `mimi_encoder`. */
class PocketReferenceTest {

    /** A 997 Hz tone that reads [lufs] (a full-scale 1 kHz sine reads -3.01 LUFS). */
    private fun toneAt(lufs: Double, seconds: Double, fs: Int): FloatArray {
        val amp = 10.0.pow((lufs + 3.0103) / 20)
        return FloatArray((seconds * fs).toInt()) { (amp * sin(2 * PI * 997 * it / fs)).toFloat() }
    }

    @Test
    fun aVoiceEncodesAtItsOwnLevel() {
        val pcm = toneAt(-23.0, 5.0, 48_000)
        val before = pcm.copyOf()
        val prepared = PocketAudio.prepareReference(pcm, 48_000, 24_000)
        assertArrayEquals(PocketAudio.resample(pcm, 48_000, 24_000), prepared, 0f)
        assertArrayEquals("the caller's clip is untouched", before, pcm, 0f)
    }

    @Test
    fun aLongClipIsCutTo30Seconds() {
        val prepared = PocketAudio.prepareReference(toneAt(-20.0, 40.0, 24_000), 24_000, 24_000)
        assertEquals(30 * 24_000, prepared.size)
    }

    @Test
    fun theClippingGuardNoLongerWritesIntoTheCallersArray() {
        // Same rate: resample hands back the caller's array, which the old
        // normalizeIfClipping then scaled in place.
        val pcm = FloatArray(24_000) { if (it == 100) 2f else 0.25f }
        val before = pcm.copyOf()
        val prepared = PocketAudio.prepareReference(pcm, 24_000, 24_000)
        assertArrayEquals(before, pcm, 0f)
        assertEquals(1f, prepared[100], 0f)
    }

    @Test
    fun aClipUnderHalfASecondIsRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            PocketAudio.prepareReference(toneAt(-20.0, 0.49, 24_000), 24_000, 24_000)
        }
        PocketAudio.prepareReference(toneAt(-20.0, 0.5, 24_000), 24_000, 24_000)
    }

    /**
     * The bundle builder's resampler (scripts/pocket-bundle/make_voice_cache.py) must
     * match this one, or a built-in voice's precomputed embedding drifts from what the
     * phone would encode. Library clips come at 16, 22.05, 24, 44.1 and 48 kHz.
     * scripts/pocket-bundle/test_make_voice_cache.py holds the same table.
     */
    @Test
    fun resampleMatchesTheBundleBuilder() {
        val ramp = FloatArray(96) { ((it * 7919) % 2001 - 1000) / 1000f }
        val golden = mapOf(
            48_000 to (48 to mapOf(1 to 0.78849995f, 5 to 0.1085f, 13 to 0.74950004f, 24 to 0.88049996f, 47 to -0.027999997f)),
            44_100 to (52 to mapOf(1 to 0.84481245f, 5 to 0.22006251f, 13 to 0.74645f, 26 to 0.4918999f, 51 to -0.9615625f)),
            22_050 to (104 to mapOf(1 to 0.760325f, 5 to 0.6105312f, 13 to -0.01421875f, 52 to 0.4918999f, 103 to 0.22347507f)),
            16_000 to (144 to mapOf(1 to 0.27733338f, 5 to 0.7176666f, 13 to 0.26433334f, 72 to 0.923f, 143 to 0.92999995f)),
        )
        for ((rate, expected) in golden) {
            val out = PocketAudio.resample(ramp, rate, 24_000)
            assertEquals("$rate Hz length", expected.first, out.size)
            for ((i, v) in expected.second) assertEquals("$rate Hz, sample $i", v, out[i], 0f)
        }
    }
}
