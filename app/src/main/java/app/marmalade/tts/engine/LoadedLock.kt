package app.marmalade.tts.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs [block] holding this synth lock, with the engine loaded. [load] is the
 * engine's ensure-loaded step (it must not take this lock) and [isLoaded] its
 * publish-last marker, read again under the lock.
 *
 * A synthesis can pass the loaded check, then queue on the lock behind a
 * `release()` (an uninstall, an update's swap): it then finds the engine
 * unloaded and loads it again, rather than reading the state the release
 * cleared (#142: PocketDev hit a null `bundle!!`, Pocket deleted a voice's
 * prepared embedding). The reload sees whatever is on disk at that moment,
 * as a synthesis that started then would: after an uninstall's delete it
 * fails with [EngineNotInstalledException]; in the middle of an update's swap
 * it can fail to load, or load the old copy until the next release.
 */
internal suspend inline fun <T> Mutex.withLockLoaded(
    load: () -> Unit,
    isLoaded: () -> Boolean,
    block: () -> T,
): T {
    while (true) {
        load()
        withLock { if (isLoaded()) return block() }
    }
}
