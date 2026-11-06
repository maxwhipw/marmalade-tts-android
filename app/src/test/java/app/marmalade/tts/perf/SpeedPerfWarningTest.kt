package app.marmalade.tts.perf

import app.marmalade.tts.data.db.VoiceAlias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// -----------------------------------------------------------------------------
// Covers the pure speed-up warning trigger (SpeedPerfWarning) and the rolling
// RTF math (RollingRtf). The resolution order — measured RTF beats predicted
// RTF beats the static speed fallback — is pinned here for SpeedGuess on, and
// "measured only" for off; the ViewModel tests only verify the wiring.
// -----------------------------------------------------------------------------

class SpeedPerfWarningTest {

    /** The resolution order below is the guessing path ([SpeedGuess] on). */
    private fun warnWithGuesses(measuredRtf: Double?, predictedRtf: Double?, effectiveSpeed: Float) =
        SpeedPerfWarning.shouldWarn(measuredRtf, predictedRtf, effectiveSpeed, guesses = true)

    // -- SpeedGuess off: only a measured RTF warns (#145) ---------------------

    @Test
    fun `without guesses nothing warns before the engine has been used`() {
        assertFalse(SpeedPerfWarning.shouldWarn(null, 0.9, 1.0f, guesses = false))
        assertFalse("not even the static rule", SpeedPerfWarning.shouldWarn(null, null, 2.0f, guesses = false))
        assertFalse("a measured zero is no measurement", SpeedPerfWarning.shouldWarn(0.0, 0.9, 2.0f, guesses = false))
    }

    @Test
    fun `without guesses a measured RTF above the line still warns`() {
        assertTrue(SpeedPerfWarning.shouldWarn(0.9, null, 1.0f, guesses = false))
        assertTrue(SpeedPerfWarning.shouldWarn(0.43, 0.1, 1.5f, guesses = false))
        assertFalse(SpeedPerfWarning.shouldWarn(0.43, 0.9, 1.25f, guesses = false))
        assertFalse("exactly at the line", SpeedPerfWarning.shouldWarn(0.6, null, 1.0f, guesses = false))
    }

    @Test
    fun `the shipped default is the switch`() {
        assertEquals(
            SpeedPerfWarning.shouldWarn(null, 0.9, 1.0f, guesses = SpeedGuess.ENABLED),
            SpeedPerfWarning.shouldWarn(null, 0.9, 1.0f),
        )
        assertFalse("off until #146 proves a guess", SpeedGuess.ENABLED)
    }

    // -- Resolution order -----------------------------------------------------

    @Test
    fun `measured RTF is preferred over predicted`() {
        // Measured says "too slow" (0.9 × 1.0 > 0.6); predicted would say
        // "fine" (0.1). Measured wins → warn.
        assertTrue(
            warnWithGuesses(
                measuredRtf = 0.9,
                predictedRtf = 0.1,
                effectiveSpeed = 1.0f,
            ),
        )
        // And the reverse: measured "fine" overrides predicted "too slow".
        assertFalse(
            warnWithGuesses(
                measuredRtf = 0.1,
                predictedRtf = 0.9,
                effectiveSpeed = 1.0f,
            ),
        )
    }

    @Test
    fun `predicted RTF is used when there is no measured value`() {
        assertTrue(
            warnWithGuesses(
                measuredRtf = null,
                predictedRtf = 0.9,
                effectiveSpeed = 1.0f,
            ),
        )
        assertFalse(
            warnWithGuesses(
                measuredRtf = null,
                predictedRtf = 0.3,
                effectiveSpeed = 1.0f,
            ),
        )
    }

    @Test
    fun `RTF path multiplies by effective speed against the 0_6 threshold`() {
        // Kokoro on the Pixel 6a (0.43): fine at 1.25× (0.54), warned at 1.5× (0.65).
        assertFalse(warnWithGuesses(null, 0.43, 1.25f))
        assertTrue(warnWithGuesses(null, 0.43, 1.5f))
    }

    @Test
    fun `exactly at the threshold does not warn`() {
        // 0.6 × 1.0 == 0.6, and the check is strictly greater-than.
        assertFalse(warnWithGuesses(null, 0.6, 1.0f))
    }

    @Test
    fun `a measured zero is no signal, not an infinitely fast engine`() {
        assertTrue(warnWithGuesses(0.0, 0.9, 1.0f))
        assertTrue(warnWithGuesses(0.0, null, 1.4f))
    }

    @Test
    fun `falls back to the static speed rule when there is no RTF signal`() {
        // With neither measured nor predicted RTF, the old rule applies:
        // effective speed past VoiceAlias.SPEED_PERF_WARNING_THRESHOLD (1.35).
        assertFalse(warnWithGuesses(null, null, 1.3f))
        assertTrue(warnWithGuesses(null, null, 1.4f))
        // Exactly at the static threshold does not warn either.
        assertFalse(
            warnWithGuesses(
                null,
                null,
                VoiceAlias.SPEED_PERF_WARNING_THRESHOLD,
            ),
        )
    }

    // -- Rolling RTF math -----------------------------------------------------

    @Test
    fun `first sample becomes the average outright`() {
        assertEquals(0.5, RollingRtf.update(previous = null, sample = 0.5), 1e-9)
    }

    @Test
    fun `subsequent samples fold in at ALPHA weight`() {
        // previous 0.5, sample 1.0, alpha 0.3 → 0.5 + 0.3 × 0.5 = 0.65.
        assertEquals(0.65, RollingRtf.update(previous = 0.5, sample = 1.0), 1e-9)
    }

    @Test
    fun `a run of identical samples converges to that value`() {
        var avg: Double? = null
        repeat(50) { avg = RollingRtf.update(avg, 0.42) }
        assertEquals(0.42, avg!!, 1e-6)
    }

    @Test
    fun `a single outlier moves the average only partway`() {
        // Warm at 0.4, one spike to 1.4: EMA lands at 0.4 + 0.3 × 1.0 = 0.7,
        // not the spike itself — the whole point of smoothing.
        val after = RollingRtf.update(previous = 0.4, sample = 1.4)
        assertEquals(0.7, after, 1e-9)
    }
}
