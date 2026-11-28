package app.marmalade.tts.install

import android.util.Log
import app.marmalade.tts.data.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/**
 * Automatic updates of the engines and voice packs already on the phone
 * (#270, Max 2026-11-27): off by default, and only while the user has turned
 * them on ([SettingsRepository.autoUpdateOnWifi]) AND the phone is on an
 * unmetered network that isn't mobile data ([NetworkMeter]). Otherwise an
 * update is only offered (the Update button of [InstallState.Outdated]),
 * never fetched. Nothing that isn't installed is ever downloaded here: a
 * first download always takes the user's tap.
 *
 * [run] lives for the process (the application scope). Whenever both
 * conditions hold it updates each [InstallState.Outdated] target in turn; when
 * either stops holding (the switch goes off, Wi-Fi drops to mobile data) the
 * running update is cancelled ([EngineInstaller.cancelInstall]), and its
 * partial download is cleaned up like a user's Cancel. A target is tried once
 * per process for each catalog version, so a failed update (a 404, a full
 * disk) isn't retried in a loop; its Failed state shows on the Engines tab
 * as any failed download does. A cancelled one is tried again when the
 * network comes back.
 *
 * A target already downloading when its turn comes (the user tapped Update)
 * is skipped. If the user taps Update on the very target this is fetching,
 * their install queues behind this one, and a cancel here (Wi-Fi lost) stops
 * both: the installer's cancel covers every install of a target already asked
 * for. Their tap then shows the installer's state, not an error.
 */
@Singleton
class AutoUpdates internal constructor(
    private val installer: EngineInstaller,
    private val enabled: Flow<Boolean>,
    private val unmetered: Flow<Boolean>,
    private val installScope: CoroutineScope,
) {
    @Inject
    constructor(installer: EngineInstaller, settings: SettingsRepository, network: NetworkMeter) :
        this(installer, settings.autoUpdateOnWifi, network.unmetered, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** What an update replaces: an engine's bundle, or a voice pack. */
    internal data class Target(val name: String, val isPack: Boolean, val expectedSha256: String)

    /** Targets tried this process, by their catalog sha: one try per version. */
    private val tried = mutableSetOf<Target>()

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() {
        combine(enabled, unmetered) { on, free -> on && free }
            .distinctUntilChanged()
            .collectLatest { allowed -> if (allowed) updateAll() }
    }

    /** The installed engines and packs whose download the catalog has replaced. */
    internal suspend fun outdated(): List<Target> {
        val engines = EngineCatalog.all.filter { !it.isPackBased }.mapNotNull { engine ->
            (installer.verify(engine.name) as? InstallState.Outdated)?.let { Target(engine.name, false, it.expectedSha256) }
        }
        val packs = VoicePackCatalog.all.mapNotNull { pack ->
            (installer.verifyPack(pack.id) as? InstallState.Outdated)?.let { Target(pack.id, true, it.expectedSha256) }
        }
        return engines + packs
    }

    private suspend fun updateAll() {
        for (target in outdated()) {
            if (target in tried || stateOf(target).value.isInFlight) continue
            update(target)
        }
    }

    private fun stateOf(target: Target) =
        if (target.isPack) installer.packState(target.name) else installer.state(target.name)

    private suspend fun update(target: Target) {
        Log.i(TAG, "updating ${target.name} on an unmetered network")
        // In a scope of its own: a cancelled await returns at once, while the
        // download's blocking read would hold up a cancelled child until it
        // finished, on whatever network the phone has moved to.
        val install = installScope.async {
            if (target.isPack) installer.installPack(target.name) {} else installer.install(target.name) {}
        }
        val result = try {
            install.await()
        } catch (e: CancellationException) {
            // Left the unmetered network, or the switch went off, mid-update.
            withContext(NonCancellable) {
                if (target.isPack) installer.cancelPackInstall(target.name) else installer.cancelInstall(target.name)
            }
            Log.i(TAG, "update of ${target.name} stopped: not allowed any more")
            throw e
        }
        // A cancel (above, or the user's) isn't a try: the next unmetered spell takes it again.
        if (result.exceptionOrNull() !is InstallCancelledException) tried += target
        Log.i(TAG, "update of ${target.name}: ${if (result.isSuccess) "done" else result.exceptionOrNull()?.message}")
    }

    private companion object {
        const val TAG = "AutoUpdates"
    }
}
