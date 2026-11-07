package app.marmalade.tts.engine.pocket

import app.marmalade.tts.audio.Loudness
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** #154: what a reference clip goes through before `mimi_encoder`. */
class PocketReferenceTest {

    /** A 997 Hz tone that reads [lufs] (a full-scale 1 kHz sine reads -3.01 LUFS). */
    private fun toneAt(lufs: Double, seconds: Double, fs: Int): FloatArray {
        val amp = 10.0.pow((lufs + 3.0103) / 20)
        return FloatArray((seconds * fs).toInt()) { (amp * sin(2 * PI * 997 * it / fs)).toFloat() }
    }

    @Test
    fun aQuietCloneReferenceIsBroughtToMinus19Lufs() {
        // A -41 LUFS clip (data-curator's quietest) at 48 kHz.
        val pcm = toneAt(-41.0, 8.0, 48_000)
        val before = pcm.copyOf()
        val prepared = PocketAudio.prepareReference(pcm, 48_000, 24_000, clone = true)
        assertEquals(8 * 24_000, prepared.pcm.size)
        assertEquals(-19.0, Loudness.integratedLufs(prepared.pcm, 24_000)!!, 0.05)
        assertEquals(-41.0, prepared.loudness!!.input.integratedLufs!!, 0.05)
        assertArrayEquals("the caller's clip is untouched", before, pcm, 0f)
    }

    @Test
    fun aBuiltInVoiceEncodesAsItAlwaysHas() {
        val pcm = toneAt(-23.0, 5.0, 48_000)
        val prepared = PocketAudio.prepareReference(pcm, 48_000, 24_000, clone = false)
        assertNull(prepared.loudness)
        assertArrayEquals(PocketAudio.resample(pcm, 48_000, 24_000), prepared.pcm, 0f)
    }

    @Test
    fun loudnessIsMeasuredOnTheCappedClip() {
        // 30 s at -40 LUFS, then 10 s at -10 the cap cuts off: the gain is for
        // what the encoder hears.
        val pcm = toneAt(-40.0, 30.0, 24_000) + toneAt(-10.0, 10.0, 24_000)
        val prepared = PocketAudio.prepareReference(pcm, 24_000, 24_000, clone = true)
        assertEquals(30 * 24_000, prepared.pcm.size)
        assertEquals(-40.0, prepared.loudness!!.input.integratedLufs!!, 0.05)
        assertEquals(-19.0, prepared.loudness!!.output.integratedLufs!!, 0.01)
    }

    @Test
    fun theClippingGuardNoLongerWritesIntoTheCallersArray() {
        // Same rate: resample hands back the caller's array, which the old
        // normalizeIfClipping then scaled in place.
        val pcm = FloatArray(24_000) { if (it == 100) 2f else 0.25f }
        val before = pcm.copyOf()
        val prepared = PocketAudio.prepareReference(pcm, 24_000, 24_000, clone = false)
        assertArrayEquals(before, pcm, 0f)
        assertEquals(1f, prepared.pcm[100], 0f)
    }

    @Test
    fun aClipUnderHalfASecondIsRefused() {
        for (clone in listOf(true, false)) {
            assertThrows(IllegalArgumentException::class.java) {
                PocketAudio.prepareReference(toneAt(-20.0, 0.49, 24_000), 24_000, 24_000, clone)
            }
            PocketAudio.prepareReference(toneAt(-20.0, 0.5, 24_000), 24_000, 24_000, clone)
        }
    }

    @Test
    fun theCloneTargetIsTheOneTheCliParityFixturesUse() {
        // LoudnessParityTest holds Loudness to the CLI at the fixtures' target;
        // the app must clone at that same target.
        val json = javaClass.classLoader!!.getResource("loudness/loudness-parity.json")!!.readText()
        assertEquals(true, json.contains("\"target_lufs\": ${PocketAudio.CLONE_REFERENCE_LUFS},"))
        assertEquals(true, json.contains("\"ceiling_dbtp\": ${PocketAudio.REFERENCE_CEILING_DBTP},"))
    }
}
