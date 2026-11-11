package app.marmalade.tts.service

import android.util.Log
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.engine.EngineRegistry
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Eagerly loads every installed engine so the first synth request after
 * process start doesn't pay model-mmap + phonemizer-init on the user's
 * critical path (~300–500 ms for the ORT session alone).
 *
 * Two triggers share this:
 *  - [MarmaladeTtsService.onLoadLanguage] — the framework's documented
 *    warm-up hook, fires when a client binds the system-TTS engine.
 *  - [KeepaliveCoordinator] — whenever keepalive is Smart/Persistent.
 *    Pre-fix the keepalive service only held the *process* alive; a fresh
 *    process in persistent mode still cold-loaded the model on the first
 *    request, which is exactly the latency the toggle promises to remove.
 *
 * Engines whose bundle isn't on disk throw `EngineNotInstalledException`
 * from `ensureModelLoaded()`; that's expected and skipped. Every engine's
 * load is idempotent + internally locked, so concurrent triggers are safe.
 */
@Singleton
class EngineWarmup internal constructor(
    private val engines: EngineRegistry,
    /** Loads the watermark generator (#163): every on-device synthesis needs it. */
    private val warmWatermark: () -> Unit = {},
    /** False for an engine residency released under memory pressure (#181): warming it would only loop. */
    private val mayWarm: (String) -> Boolean = { true },
) {
    @Inject constructor(engines: EngineRegistry, watermark: Watermark, residency: EngineResidency) :
        this(engines, watermark::warmUpAsync, residency::mayWarm)

    // Application-lifetime scope; never cancelled (singletons live as long
    // as the process). IO because ensureModelLoaded reads model bytes off
    // disk before handing to JNI.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Fire-and-forget: load every installed engine in the background. */
    fun warmInstalledAsync() {
        scope.launch {
            // Every on-device engine but the developer-only ones — VITS
            // included, so Persistent keepalive keeps it resident:
            // EngineResidency releases it too, and a load/release pair that
            // skipped it was asymmetric.
            var loaded = false
            for (engine in engines.warmable) {
                val name = engine.engineName
                if (!mayWarm(name)) {
                    Log.d(TAG, "$name engine warm-up skipped: released under memory pressure")
                    continue
                }
                try {
                    engine.ensureModelLoaded()
                    loaded = true
                    Log.d(TAG, "$name engine warm-up complete")
                } catch (ex: Exception) {
                    // Not-installed is the common case; real failures will
                    // resurface with context on the first explicit synth.
                    Log.d(TAG, "$name engine warm-up skipped: ${ex.message}")
                }
            }
            // Only with an engine to mark: a fresh install has none yet.
            if (loaded) warmWatermark()
        }
    }

    companion object {
        private const val TAG = "EngineWarmup"
    }
}
