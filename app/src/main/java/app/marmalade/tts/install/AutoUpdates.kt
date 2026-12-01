package app.marmalade.tts.install

import android.util.Log
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
 * unmetered network that isn't mobile data and reaches the internet
 * ([NetworkMeter]). Otherwise an
 * update is only offered (the Update button of [InstallState.Outdated]),
 * never fetched. Nothing that isn't installed is ever downloaded here: a
 * first download always takes the user's tap.
 *
 * [run] lives for the process (the application scope). Whenever both
 * conditions hold it updates each [InstallState.Outdated] target in turn; when
 * either stops holding (the switch goes off, Wi-Fi drops to mobile data) the
 * running update is cancelled ([EngineInstaller.stopUpdate]); unlike a user's
 * Cancel, that keeps its partial download, so the next unmetered spell
 * resumes it (#313). A target is tried once
 * per process for each catalog version, so a failed update (a 404, a full
 * disk) isn't retried in a loop; its Failed state shows on the Engines tab
 * as any failed download does. A cancelled one is tried again when the
 * network comes back. So is one whose download failed after the app left the
 * screen ([AppVisibility], #313 M7b), which is most likely Android freezing
 * the process rather than a fault: it shows no error card and resumes from
 * its partial download.
 *
 * Each target is checked again right before its turn ([stillOutdated]): one
 * the user removed, updated or started downloading meanwhile is skipped, so
 * this never downloads what isn't installed. If the user taps Update on the
 * very target this is fetching, their install queues behind this one. When
 * this one finishes, theirs finds the target current and returns at once
 * instead of downloading it again (#307 M1). A cancel here (Wi-Fi lost) stops
 * this update alone ([EngineInstaller.stopUpdate]), so their tap then goes
 * ahead as any tap does.
 */
@Singleton
class AutoUpdates internal constructor(
    private val installer: EngineInstaller,
    private val enabled: Flow<Boolean>,
    private val unmetered: Flow<Boolean>,
    private val installScope: CoroutineScope,
    private val visibility: AppVisibility = AppVisibility.ALWAYS_VISIBLE,
) {
    @Inject
    constructor(installer: EngineInstaller, settings: SettingsRepository, network: NetworkMeter, visibility: AppVisibility) :
        this(installer, settings.autoUpdateOnWifi, network.unmetered, CoroutineScope(SupervisorJob() + Dispatchers.IO), visibility)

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
        // Never a hidden language's (#264, #307): no list offers it, so nothing fetches it either.
        val engines = EngineCatalog.all.filter { !it.isPackBased && !HiddenLanguages.hidesEngine(it.name) }.mapNotNull { engine ->
            (installer.verify(engine.name) as? InstallState.Outdated)?.let { Target(engine.name, false, it.expectedSha256) }
        }
        val packs = VoicePackCatalog.all.filter { !HiddenLanguages.hidesPack(it.id) }.mapNotNull { pack ->
            (installer.verifyPack(pack.id) as? InstallState.Outdated)?.let { Target(pack.id, true, it.expectedSha256) }
        }
        return engines + packs
    }

    private suspend fun updateAll() {
        val targets = try {
            outdated()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn't list the outdated downloads", e)
            return
        }
        for (target in targets) {
            if (target in tried || !stillOutdated(target)) continue
            try {
                update(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never crash the process (the application scope's handler only logs root failures).
                tried += target
                Log.w(TAG, "update of ${target.name} failed", e)
            }
        }
    }

    /**
     * [target] is still installed and still outdated against the same catalog
     * download: not removed, updated or being downloaded since [outdated] listed
     * it ([EngineInstaller.verify] reports a running install's live state).
     */
    private suspend fun stillOutdated(target: Target): Boolean {
        val state = if (target.isPack) installer.verifyPack(target.name) else installer.verify(target.name)
        return state is InstallState.Outdated && state.expectedSha256 == target.expectedSha256
    }

    private suspend fun update(target: Target) {
        Log.i(TAG, "updating ${target.name} on an unmetered network")
        // In a scope of its own: a cancelled await returns at once, while the
        // download's blocking read would hold up a cancelled child until it
        // finished, on whatever network the phone has moved to. A stop that
        // comes before the install takes its cancel ticket still counts: the
        // ticket reads the stop itself.
        val mark = visibility.mark()
        val stop = InstallStop(backgrounded = { visibility.backgroundedSince(mark) })
        val install = installScope.async(start = CoroutineStart.UNDISPATCHED) {
            installer.update(target.name, target.isPack, stop)
        }
        val result = try {
            install.await()
        } catch (e: CancellationException) {
            // Left the unmetered network, or the switch went off, mid-update.
            withContext(NonCancellable) {
                installer.stopUpdate(stop)
                // Wait for its clean-up (the cancel aborts the connection), so
                // a quick return to Wi-Fi finds the target outdated again, not
                // still downloading.
                install.join()
            }
            Log.i(TAG, "update of ${target.name} stopped: not allowed any more")
            throw e
        }
        // A cancel (above, or the user's) isn't a try, nor is a download the
        // background cut off (InstallInterruptedException): the next unmetered spell takes it again.
        if (result.exceptionOrNull() !is InstallCancelledException) tried += target
        Log.i(TAG, "update of ${target.name}: ${if (result.isSuccess) "done" else result.exceptionOrNull()?.message}")
    }

    private companion object {
        const val TAG = "AutoUpdates"
    }
}
