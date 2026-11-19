package app.marmalade.tts.perf

import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.perf.CpuClusterDetector.Cluster
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [DeviceCapability]'s Tier 1 score and its Tier 2 reading: the Kitten
 * benchmark a 1.3.x install stored. Nothing runs that benchmark since #235
 * removed Kitten, so its retry policy and tests went with it.
 *
 * Robolectric for the probe's Android reads (the fast-core check, logging).
 */
@RunWith(RobolectricTestRunner::class)
class DeviceCapabilityTest {

    // -- Tier 1 ----------------------------------------------------------------

    @Test
    fun `perf clusters score cores times GHz`() {
        val clusters = listOf(
            Cluster(maxFreqKhz = 1_800_000, cpuCount = 4),
            Cluster(maxFreqKhz = 2_400_000, cpuCount = 3),
            Cluster(maxFreqKhz = 3_000_000, cpuCount = 1),
        )
        assertEquals(3 * 2.4 + 1 * 3.0, computeScoreOf(clusters)!!, 1e-9)
    }

    @Test
    fun `a single cluster counts every core`() {
        assertEquals(8 * 2.0, computeScoreOf(listOf(Cluster(2_000_000, 8)))!!, 1e-9)
    }

    @Test
    fun `no clusters is no signal`() {
        assertNull(computeScoreOf(emptyList()))
    }

    @Test
    fun `clusters without a frequency are no signal, not a zero score`() {
        assertNull(computeScoreOf(List(4) { Cluster(maxFreqKhz = 0, cpuCount = 1) }))
    }

    /**
     * The Android 36 google_apis x86_64 emulator (#77): `scaling_driver` is
     * `dummy`, and each of its four one-CPU policies reports a
     * `cpuinfo_max_freq` of 2 (kHz). That scored 0.00, "slowest phone ever".
     */
    @Test
    fun `the emulator's dummy frequencies are no signal`() {
        assertNull(computeScoreOf(List(4) { Cluster(maxFreqKhz = 2, cpuCount = 1) }))
    }

    /** The reference phone keeps its anchor score ([EngineRecommender.ANCHOR_COMPUTE_SCORE]). */
    @Test
    fun `the Pixel 6a scores the anchor`() {
        val tensorG1 = listOf(
            Cluster(maxFreqKhz = 1_803_000, cpuCount = 4),
            Cluster(maxFreqKhz = 2_253_000, cpuCount = 2),
            Cluster(maxFreqKhz = 2_802_000, cpuCount = 2),
        )
        assertEquals(EngineRecommender.ANCHOR_COMPUTE_SCORE, computeScoreOf(tensorG1)!!, 0.005)
    }

    @Test
    fun `a frequency-less cluster doesn't drag the others down`() {
        val clusters = listOf(Cluster(0, 2), Cluster(1_500_000, 4), Cluster(2_500_000, 2))
        assertEquals(2 * 2.5, computeScoreOf(clusters)!!, 1e-9)
    }

    // -- Tier 2: the stored measurement --------------------------------------

    @Test
    fun `with no stored measurement a probe has no Kitten RTF`() = runTest {
        // Every install since #235: nothing measures Kitten any more.
        assertNull(DeviceCapability(StoredMeasurementSettings()).probe().measuredKittenRtf)
    }

    @Test
    fun `a measurement from before the Kitten planner change doesn't count`() = runTest {
        val stale = KittenRtfMeasurement(0.5, DeviceCapability.MEASURED_SINCE_MILLIS - 1)

        assertNull(DeviceCapability(StoredMeasurementSettings(stale)).probe().measuredKittenRtf)
    }

    @Test
    fun `a current measurement a 1_3 install stored is used`() = runTest {
        val current = KittenRtfMeasurement(0.3, DeviceCapability.MEASURED_SINCE_MILLIS)
        val capability = DeviceCapability(StoredMeasurementSettings(current))

        assertEquals(0.3, capability.probe().measuredKittenRtf!!, 0.0)
        assertEquals(0.3, capability.storedKittenRtf()!!, 0.0)
    }

    /** [stored] as the persisted measurement (none by default). */
    private class StoredMeasurementSettings(
        stored: KittenRtfMeasurement? = null,
    ) : SettingsRepository(NoOpPreferencesDataStore) {
        override val kittenRtfMeasurement: Flow<KittenRtfMeasurement?> = flowOf(stored)
    }
}
