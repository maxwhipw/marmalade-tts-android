package app.marmalade.tts.service

import android.content.Context
import android.util.Log
import app.marmalade.tts.data.SettingsRepository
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
 * caller is the Narrator, which calls [onSynthCompleted] when a read
 * starts (through `KeepalivePort` in NarratorModule). System-TTS
 * requests ([MarmaladeTtsService]) never refresh the keepalive.
 *
 * Persistent-mode bootstrap (when the user toggles ON in Settings or
 * when the app launches with the toggle already ON) calls
 * [applyCurrentMode] — same code path, just driven from a different
 * trigger.
 */
@Singleton
class KeepaliveCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val engineWarmup: EngineWarmup,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
                val mode = settings.keepaliveMode.first()
                MarmaladeKeepaliveService.refresh(context, mode)
                // Persistent is the only mode that warms EVERY installed
                // engine: the user has explicitly asked for zero cold starts
                // and accepted the RAM cost. Under Smart/Off residency owns
                // what stays loaded (selected engine + recently used), so a
                // warm-all here would just re-load exactly what the last
                // sweep evicted.
                if (mode == KeepaliveMode.Persistent) {
                    engineWarmup.warmInstalledAsync()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "onSynthCompleted refresh failed: ${t.message}")
            }
        }
    }

    /**
     * Used when the persistent-mode toggle is flipped in Settings, or
     * at app startup if the persistent mode was previously enabled.
     * Same effect as [onSynthCompleted] — reads current mode + acts —
     * but named separately so the call sites read clearly.
     */
    fun applyCurrentMode() = onSynthCompleted()

    companion object {
        private const val TAG = "KeepaliveCoordinator"
    }
}
