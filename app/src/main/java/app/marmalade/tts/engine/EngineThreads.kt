package app.marmalade.tts.engine

import android.util.Log
import app.marmalade.tts.perf.CpuClusterDetector
import java.io.File

/**
 * The ONNX-Runtime intra-op thread count an engine loads with: always
 * [CpuClusterDetector]'s pick (#157). There is no user setting: on-device
 * tests showed more threads are rarely faster (efficiency cores drag every
 * parallel step down to their pace), and a manual value only let people make
 * the app slower without noticing.
 *
 * Debug builds alone take an override for our own benchmarks: the `threads`
 * key in [EngineDevKnobs]. Its release twin never answers, so play, fdroid and
 * the `-PsmokeRelease` rc always use auto.
 */
object EngineThreads {

    const val KNOB = "threads"

    /** Resolves and logs (under the engine's [tag]) the count for one engine load. */
    fun forLoad(filesDir: File, tag: String): Int {
        val override = override(EngineDevKnobs.get(filesDir, KNOB))
        val threads = override ?: CpuClusterDetector.detectPerfCoreCount()
        Log.i(tag, "intra-op threads $threads (${if (override != null) "debug knob" else "auto"})")
        return threads
    }

    /** A usable knob value, or null for auto (absent, not a number, or below 1). */
    internal fun override(knob: String?): Int? = knob?.toIntOrNull()?.takeIf { it > 0 }
}
