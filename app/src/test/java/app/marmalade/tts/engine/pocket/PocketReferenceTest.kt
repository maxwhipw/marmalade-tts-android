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
     * match this one, or a built-in voice's latent drifts from what the phone would
     * encode. Library clips come at 16, 22.05, 24, 32, 44.1 and 48 kHz.
     * scripts/pocket-bundle/test_make_voice_cache.py holds the same table, made by its
     * port of [app.marmalade.tts.audio.SincResampler.kaiserBest] (#229): same kernel,
     * same float32 summation order, so the two agree to the bit.
     */
    @Test
    fun resampleMatchesTheBundleBuilder() {
        val ramp = FloatArray(96) { ((it * 7919) % 2001 - 1000) / 1000f }
        val golden = mapOf(
            48_000 to (48 to mapOf(1 to 0.8784934282302856f, 5 to 0.14468106627464294f, 13 to 0.9490928053855896f, 24 to 0.38648521900177f, 47 to -0.40612897276878357f)),
            44_100 to (53 to mapOf(1 to 0.8542781472206116f, 5 to 0.18709929287433624f, 13 to 0.3775758445262909f, 26 to 0.2435661405324936f, 52 to 0.40542072057724f)),
            32_000 to (72 to mapOf(1 to 0.8773618340492249f, 5 to 0.40492889285087585f, 13 to -0.4707912802696228f, 36 to 0.6442134976387024f, 71 to 0.233515202999115f)),
            22_050 to (105 to mapOf(1 to 0.699871301651001f, 5 to 0.5261390209197998f, 13 to -0.008192122913897038f, 52 to 0.5210666656494141f, 104 to 0.6670188903808594f)),
            16_000 to (144 to mapOf(1 to 0.19428610801696777f, 5 to 0.7831565141677856f, 13 to 0.24712586402893066f, 72 to 0.8713847398757935f, 143 to 0.8655011057853699f)),
        )
        for ((rate, expected) in golden) {
            val out = PocketAudio.resample(ramp, rate, 24_000)
            assertEquals("$rate Hz length", expected.first, out.size)
            for ((i, v) in expected.second) assertEquals("$rate Hz, sample $i", v, out[i], 0f)
        }
    }
}
