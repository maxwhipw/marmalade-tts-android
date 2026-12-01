package app.marmalade.tts.service

import android.content.Context
import android.util.Log
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.engine.EngineRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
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
    /**
     * The screen-reader grace engines a kept voice is on (#266,
     * [ScreenReaderGrace.protectedEngines]); empty before the first start
     * decides. Only these grace engines are warmed: the others' files are
     * deleted at start-up, and a warm-up racing that would hold a model
     * (Kokoro's is ~150 MB) for nobody until the process dies (#306 L1).
     */
    private val keptGraceEngines: () -> Set<String> = { emptySet() },
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        engines: EngineRegistry,
        watermark: Watermark,
        residency: EngineResidency,
    ) : this(
        engines,
        watermark::warmUpAsync,
        residency::mayWarm,
        { ScreenReaderGrace.read(context.filesDir)?.let(ScreenReaderGrace::protectedEngines).orEmpty() },
    )

    // Application-lifetime scope; never cancelled (singletons live as long
    // as the process). IO because ensureModelLoaded reads model bytes off
    // disk before handing to JNI.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Fire-and-forget: load every installed engine in the background. */
    fun warmInstalledAsync() {
        scope.launch { warmInstalled() }
    }

    /** [warmInstalledAsync]'s work, on the caller's thread. */
    internal fun warmInstalled() {
        // Every on-device engine but the developer-only ones — VITS
        // included, so Persistent keepalive keeps it resident:
        // EngineResidency releases it too, and a load/release pair that
        // skipped it was asymmetric.
        var loaded = false
        val keptGrace = keptGraceEngines()
        for (engine in engines.warmable) {
            val name = engine.engineName
            if (name in ScreenReaderGrace.ENGINES && name !in keptGrace) {
                Log.d(TAG, "$name engine warm-up skipped: no kept screen-reader grace voice on it")
                continue
            }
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

    companion object {
        private const val TAG = "EngineWarmup"
    }
}
