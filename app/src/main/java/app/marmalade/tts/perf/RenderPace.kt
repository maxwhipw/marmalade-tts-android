package app.marmalade.tts.perf

import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.service.TopAppHold
import kotlinx.coroutines.flow.first

/**
 * The render speed an engine decides chunk mode on (#54,
 * [app.marmalade.tts.engine.RenderMode]): the same RTF the speed-up warning
 * reads ([SpeedPerfWarning.shouldWarn], through [of]), so the app plays whole
 * pieces exactly where it warns.
 *
 *  0. for system TTS, what it measured itself ([SettingsRepository.systemTtsRtf],
 *     #404), against its own [SYSTEM_TTS_LIMIT], else
 *  1. the app's measured warm RTF for the engine ([SettingsRepository.engineRtf],
 *     fed by in-app reads), else
 *  2. [EngineRecommender.predictedRtf] from the probe's stored Kitten
 *     RTF (or, without one, the CPU score), on the cores in-app reading
 *     gets here ([DeviceProbe.readerOnFastCores]), else
 *  3. null.
 *
 * Step 2 runs whatever [SpeedGuess] says (#145): chunk mode is playback, not
 * a warning, and without the prediction an unused engine on a slow phone
 * would stream, and stutter inside sentences, up to the static 1.35×. The
 * prediction knows the phone's CPU, not the ABI it runs or the load on it
 * (#403), so system TTS measures: from its second request on, step 0 decides.
 *
 * Never runs the probe's benchmark: an engine asking must not start another.
 */
object RenderPace {

    /**
     * [limit]: the played RTF ([rtf] × speed) past which the engine plays whole
     * pieces. [firstPieceStreams]: a request's first piece streams even then,
     * when more follow ([app.marmalade.tts.engine.RequestPace.pieceMode]).
     */
    data class Estimate(
        val rtf: Double,
        val source: String,
        val limit: Double = SpeedPerfWarning.EFFECTIVE_RTF_THRESHOLD,
        val firstPieceStreams: Boolean = false,
    )

    /**
     * The line for [SettingsRepository.systemTtsRtf]. That measure leaves out a
     * piece's start, so playback runs dry only near 1.0, less some room for
     * uneven slices. In 39 streamed takes on the Pixel 6a (watermark off, 32-
     * and 64-bit, idle and loaded; #403, #404) none stalled inside a piece
     * up to 0.85, and 4 of the 6 from 0.87 to 1.03 did. With the 0.6 line a
     * 32-bit install that kept up (0.61–0.68) waited 0.3 s between sentences.
     */
    const val SYSTEM_TTS_LIMIT: Double = 0.8

    /** Tier-1 CPU score, read once per process (a few sysfs files). */
    private val computeScore: Double? by lazy { computeScoreOf(CpuClusterDetector.readClusters()) }

    /** The measured RTF when there is one, else the prediction: the one rule for both readers. */
    fun of(measuredRtf: Double?, predictedRtf: Double?): Estimate? =
        measuredRtf?.takeIf { it > 0.0 }?.let { Estimate(it, "measured") }
            ?: predictedRtf?.takeIf { it > 0.0 }?.let { Estimate(it, "predicted") }

    /** System TTS's own measured [rtf]: its own line, and a long request's first piece streams (#404). */
    fun ofSystem(rtf: Double): Estimate = Estimate(rtf, "system", SYSTEM_TTS_LIMIT, firstPieceStreams = true)

    /** The estimate for a request to [engineName], from system TTS ([systemTts]) or the app itself. */
    suspend fun estimate(settings: SettingsRepository, engineName: String, systemTts: Boolean = false): Estimate? {
        if (systemTts) {
            settings.systemTtsRtf.first()[engineName]?.takeIf { it > 0.0 }?.let { return ofSystem(it) }
        }
        settings.engineRtf.first()[engineName]?.takeIf { it > 0.0 }?.let { return of(it, null) }
        val stored = settings.kittenRtfMeasurement.first()
            ?.takeIf { it.measuredAtMillis >= DeviceCapability.MEASURED_SINCE_MILLIS }
        val probe = DeviceProbe(
            measuredKittenRtf = stored?.rtf,
            computeScore = computeScore,
            readerOnFastCores = TopAppHold.supported,
        )
        return of(null, EngineRecommender.predictedRtf(engineName, probe))
    }
}
