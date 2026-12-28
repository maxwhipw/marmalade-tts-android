package app.marmalade.tts.service

import android.content.Context
import android.util.Log
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FirstVoice
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * P-K — single entry point for "I just finished a synth, please keep
 * the engine warm appropriately."
 *
 * Owns reading the current [KeepaliveMode] from settings and translating
 * it into the right [MarmaladeKeepaliveService] action. The only synth
 * caller is the Narrator, which calls [onSynthCompleted] when a read's
 * first on-device engine audio arrives (through `KeepalivePort` in
 * NarratorModule): no voice, a failed render, a cloud voice or a voice
 * sample loads no engine, so it keeps nothing warm (#369). System-TTS
 * requests ([MarmaladeTtsService]) never refresh the keepalive.
 *
 * The Settings toggle calls [applyCurrentMode] (same path as a synth). A
 * process start calls [onProcessStart], which brings back Persistent only.
 */
@Singleton
class KeepaliveCoordinator internal constructor(
    private val keepaliveMode: suspend () -> KeepaliveMode,
    /** [MarmaladeKeepaliveService.refresh] in production. */
    private val refresh: (KeepaliveMode) -> Unit,
    private val warmInstalled: () -> Unit,
    /** Whether any on-device engine is installed and can speak; asked only under Persistent. */
    private val engineInstalled: suspend () -> Boolean,
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        settings: SettingsRepository,
        engineWarmup: EngineWarmup,
        installer: EngineInstaller,
    ) : this(
        keepaliveMode = { settings.keepaliveMode.first() },
        refresh = { mode -> MarmaladeKeepaliveService.refresh(context, mode) },
        warmInstalled = engineWarmup::warmInstalledAsync,
        engineInstalled = {
            // A screen-reader grace user's kept Kitten or Kokoro is in no engine catalog (#446).
            FirstVoice.usableEngines(installer).isNotEmpty() || !ScreenReaderGrace.read(context.filesDir).isNullOrEmpty()
        },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    /**
     * Called from any synth path immediately after a synth completes
     * (or starts — fine to call before too, since the service is
     * idempotent). Reads the current mode and refreshes the service.
     *
     * Smart-mode: starts/restarts the 10-min countdown.
     * Persistent-mode: starts the service if not already running (no-op
     *                  if already running).
     * Off:        stops the service if running, otherwise no-op.
     *
     * Suspending only because settings reads are suspending; the actual
     * service start is fire-and-forget on a coroutine.
     */
    fun onSynthCompleted() {
        scope.launch {
            try {
                val mode = keepaliveMode()
                refresh(mode)
                // Persistent is the only mode that warms EVERY installed
                // engine: the user has explicitly asked for zero cold starts
                // and accepted the RAM cost. Under Smart/Off residency owns
                // what stays loaded (selected engine + recently used), so a
                // warm-all here would just re-load exactly what the last
                // sweep evicted.
                if (mode == KeepaliveMode.Persistent) warmInstalled()
            } catch (t: Throwable) {
                Log.w(TAG, "onSynthCompleted refresh failed: ${t.message}")
            }
        }
    }

    /**
     * Used when the persistent-mode toggle is flipped in Settings. Same
     * effect as [onSynthCompleted] — reads current mode + acts — but named
     * separately so the call site reads clearly.
     */
    fun applyCurrentMode() = onSynthCompleted()

    /**
     * A process start ([app.marmalade.tts.MarmaladeTtsApplication]): bring
     * Persistent back after a process death (its foreground service and the
     * warm models), and nothing else (#240). A start isn't use, so Smart's
     * "recently used" countdown waits for a real synth ([onSynthCompleted]):
     * since #235 every app update starts the process (PackageReplacedReceiver),
     * and the broadcast's foreground-service allowance let it post "Engine
     * stays loaded for the next 10 minutes" after each update. With no engine
     * installed there is nothing to keep loaded, Persistent included. At the
     * update's first start the grace period hasn't decided yet; start-up calls
     * this again when it then keeps a voice (#446).
     *
     * When the process starts in the background (the system binding the TTS
     * service), the foreground-service start is refused and logged inside
     * [MarmaladeKeepaliveService.refresh]; the warm-up still runs.
     */
    fun onProcessStart() {
        scope.launch {
            try {
                val mode = keepaliveMode()
                if (mode == KeepaliveMode.Persistent && engineInstalled()) {
                    refresh(mode)
                    warmInstalled()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "onProcessStart failed: ${t.message}")
            }
        }
    }

    companion object {
        private const val TAG = "KeepaliveCoordinator"
    }
}
