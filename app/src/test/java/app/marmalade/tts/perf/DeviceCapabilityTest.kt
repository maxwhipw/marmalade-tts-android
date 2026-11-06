package app.marmalade.tts.perf

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.engine.kitten.KittenDirectEngine
import app.marmalade.tts.perf.CpuClusterDetector.Cluster
import app.marmalade.tts.phonemizer.SharedEspeakData
import app.marmalade.tts.ui.screen.NoOpPreferencesDataStore
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [DeviceCapability]'s Tier 1 score and its benchmark-retry policy.
 *
 * Robolectric only for the Context the Kitten engine is constructed with; no
 * model is ever loaded: the fake is not installed, or fails to load.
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

    // -- Tier 2 retry policy ---------------------------------------------------

    @Test
    fun `without Kitten a probe checks the disk and loads nothing`() = runTest {
        // A fresh install: the APK carries no engine (#112).
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settings = NoMeasurementSettings()
        val kitten = CountingKitten(ctx, settings)
        val capability = DeviceCapability(kitten, settings)

        assertNull(capability.probe().measuredKittenRtf)
        assertNull(capability.probe().measuredKittenRtf)

        assertEquals(2, kitten.installChecks)
        assertEquals(0, kitten.loads)
    }

    @Test
    fun `Kitten downloaded later is measured by the next probe, and a failed run is not repeated`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settings = NoMeasurementSettings()
        val kitten = CountingKitten(ctx, settings)
        val capability = DeviceCapability(kitten, settings)
        assertNull(capability.probe().measuredKittenRtf)

        kitten.installed = true
        assertNull(capability.probe().measuredKittenRtf)
        assertNull(capability.probe().measuredKittenRtf)

        assertEquals(1, kitten.loads)
    }

    @Test
    fun `a measurement from before the Kitten planner change is measured again`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val stale = KittenRtfMeasurement(0.5, DeviceCapability.MEASURED_SINCE_MILLIS - 1)
        val settings = NoMeasurementSettings(stale)
        val kitten = CountingKitten(ctx, settings)

        // The re-run fails here (the model doesn't load), so the probe falls back to Tier 1.
        kitten.installed = true
        assertNull(DeviceCapability(kitten, settings).probe().measuredKittenRtf)
        assertEquals(1, kitten.loads)
    }

    @Test
    fun `a current measurement is used without measuring`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val current = KittenRtfMeasurement(0.3, DeviceCapability.MEASURED_SINCE_MILLIS)
        val settings = NoMeasurementSettings(current)
        val kitten = CountingKitten(ctx, settings)

        assertEquals(0.3, DeviceCapability(kitten, settings).probe().measuredKittenRtf!!, 0.0)
        assertEquals(0, kitten.installChecks)
    }

    /** [stored] as the persisted measurement (none by default). */
    private class NoMeasurementSettings(
        stored: KittenRtfMeasurement? = null,
    ) : SettingsRepository(NoOpPreferencesDataStore) {
        override val kittenRtfMeasurement: Flow<KittenRtfMeasurement?> = flowOf(stored)
    }

    /** Not installed until [installed] is set, and then fails to load; counts both checks. */
    private class CountingKitten(ctx: Context, settings: SettingsRepository) : KittenDirectEngine(
        ctx,
        settings,
        SharedEspeakData(
            targetDir = File(ctx.filesDir, "espeak-ng-data"),
            dataVersion = "test",
            copyAssets = { },
        ),
    ) {
        var installed = false
        var installChecks = 0
        var loads = 0

        override fun isInstalled(): Boolean {
            installChecks++
            return installed
        }

        override fun ensureModelLoaded() {
            loads++
            throw IllegalStateException("no model in this test")
        }
    }
}
