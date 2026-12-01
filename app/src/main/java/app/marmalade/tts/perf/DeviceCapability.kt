package app.marmalade.tts.perf

import android.util.Log
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.service.TopAppHold
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   OnboardingViewModel (and the reader and alias screens)
//     │
//     ▼
//   DeviceProbeSource.probe()
//     │
//     ├── Tier 1: CpuClusterDetector.readClusters() ──► compute score
//     │            (synchronous, sysfs only, always available)
//     │
//     └── Tier 2: SettingsRepository.kittenRtfMeasurement
//                   (read only: the Kitten benchmark a 1.3.x install ran;
//                    nothing measures it since #235 removed Kitten)
//     │
//     ▼
//   DeviceProbe ──► EngineRecommender.recommend()
// -----------------------------------------------------------------------------

/**
 * What we know about this device's synthesis throughput.
 *
 * @property measuredKittenRtf Real-time factor from the on-device Kitten
 *   benchmark (inference wall-clock ÷ audio produced) that a 1.3.x install
 *   ran and stored. Null when it never ran, which is every install since
 *   #235 removed Kitten: the compute score is then the only signal.
 * @property computeScore Tier-1 heuristic: Σ over non-efficiency CPU clusters
 *   of `cores × maxGHz`. Null when sysfs is unreadable, which means we know
 *   nothing at all and must not guess.
 * @property readerOnFastCores Whether in-app reading runs on the fast
 *   (`top-app`) cores here: [TopAppHold.supported], Android 12+ (#52).
 *   [EngineRecommender] picks its costs by it.
 */
data class DeviceProbe(
    val measuredKittenRtf: Double?,
    val computeScore: Double?,
    val readerOnFastCores: Boolean = true,
)

/** A stored Kitten benchmark result. See [SettingsRepository.kittenRtfMeasurement]. */
data class KittenRtfMeasurement(
    /** Inference wall-clock ÷ audio duration. Lower is faster. */
    val rtf: Double,
    val measuredAtMillis: Long,
)

/**
 * Seam for "how fast is this phone at synthesis".
 *
 * An interface rather than a concrete dependency so ViewModel unit tests
 * can hand in a canned [DeviceProbe] — the real implementation reads sysfs,
 * which doesn't exist on a plain JVM.
 */
interface DeviceProbeSource {
    /** Report this device's synthesis capability. Cheap and safe to call repeatedly. */
    suspend fun probe(): DeviceProbe
}

/**
 * What this device can do, in two tiers.
 *
 * **Tier 1** is a synchronous CPU-topology heuristic: sum `cores × maxGHz`
 * across the non-efficiency clusters. It costs a few sysfs reads and is
 * always available, including before any engine is installed. It's a proxy,
 * not a measurement — it can't see memory bandwidth or thermal behaviour.
 *
 * **Tier 2** was a real synthesis benchmark on Kitten, the true RTF of this
 * silicon on our ORT graph, which [EngineRecommender] extrapolated the
 * heavier engines from. Kitten left in #235, so nothing measures it any
 * more; a measurement a 1.3.x install stored still counts (it is about the
 * phone, and the costs are expressed in it).
 */
@Singleton
class DeviceCapability @Inject constructor(
    private val settings: SettingsRepository,
) : DeviceProbeSource {

    /**
     * Off the caller's dispatcher: the callers are ViewModels on Main, and
     * the sysfs and DataStore reads would otherwise run on the UI thread.
     */
    override suspend fun probe(): DeviceProbe = withContext(Dispatchers.IO) {
        DeviceProbe(
            measuredKittenRtf = storedKittenRtf(),
            computeScore = computeScore(),
            readerOnFastCores = TopAppHold.supported,
        )
    }

    /**
     * Tier 1. Σ over non-efficiency clusters of `coreCount × maxFreqGhz`,
     * or null when sysfs is unreadable (some manufacturers restrict it) or
     * reports no frequencies — null means "no signal", which callers must
     * not confuse with "slow". See [computeScoreOf].
     *
     * Single-tier devices have no efficiency tier to exclude; they count at
     * most two cores (#309 M8).
     */
    fun computeScore(): Double? {
        val clusters = CpuClusterDetector.readClusters()
        val score = computeScoreOf(clusters)
        if (score == null) {
            Log.i(TAG, "Tier 1 compute score: no signal (${clusters.size} clusters)")
        } else {
            Log.i(TAG, "Tier 1 compute score: %.2f (%d clusters)".format(score, clusters.size))
        }
        return score
    }

    /**
     * Tier 2: the Kitten benchmark a 1.3.x install stored, if it ran since
     * [MEASURED_SINCE_MILLIS]; null otherwise.
     */
    suspend fun storedKittenRtf(): Double? =
        settings.kittenRtfMeasurement.first()
            ?.takeIf { it.measuredAtMillis >= MEASURED_SINCE_MILLIS }
            ?.rtf

    internal companion object {
        private const val TAG = "DeviceCapability"

        /**
         * A stored benchmark older than this doesn't count. #17 swapped
         * Kitten's text encoder for a smaller one (faster on the same text),
         * and #18 re-expressed every engine's cost in the new Kitten's probe
         * RTF (2026-10-09, UTC midnight): an older number would scale those
         * ratios by the old, slower Kitten.
         */
        const val MEASURED_SINCE_MILLIS = 1_791_504_000_000L
    }
}

/**
 * Tier 1's score for [clusters]: Σ over non-efficiency clusters of
 * `coreCount × maxFreqGhz`, or null when there is no signal — no clusters,
 * or none reporting a real frequency ([CpuClusterDetector.MIN_REAL_FREQ_KHZ]).
 * The Android 36 x86_64 emulator's `dummy` cpufreq driver reports 2 kHz per
 * policy, which scored 0.00, "slowest phone ever" rather than "unknown" (#77):
 * chunk mode then played every unused engine in whole pieces.
 *
 * A single-tier device (every core at one top frequency) counts at most
 * [SINGLE_TIER_CORES] of its cores (#309 M8). It has no fast tier, and
 * counting all of them rated budget phones above the 6a (a Snapdragon 450,
 * 8 × 1.8 GHz, scored 14.4 against the 6a's 10.1), so Pocket was predicted
 * real-time where it stuttered. Pocket's AR loop keeps about one core busy.
 */
internal fun computeScoreOf(clusters: List<CpuClusterDetector.Cluster>): Double? {
    val known = clusters.filter { it.maxFreqKhz >= CpuClusterDetector.MIN_REAL_FREQ_KHZ }
    if (known.isEmpty()) return null
    val minFreq = known.minOf { it.maxFreqKhz }
    val perf = known.filter { it.maxFreqKhz > minFreq }
    if (perf.isEmpty()) return minOf(known.sumOf { it.cpuCount }, SINGLE_TIER_CORES) * (minFreq / 1_000_000.0)
    return perf.sumOf { it.cpuCount * (it.maxFreqKhz / 1_000_000.0) }
}

/** The cores a single-tier device's score counts ([computeScoreOf]). */
private const val SINGLE_TIER_CORES = 2
