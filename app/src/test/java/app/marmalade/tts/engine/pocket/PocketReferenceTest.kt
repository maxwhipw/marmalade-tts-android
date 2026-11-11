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
}
