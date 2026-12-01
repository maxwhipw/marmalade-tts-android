package app.marmalade.tts.install

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ticks after every engine or pack install ([EngineFilesChanged]), so a
 * screen showing what the disk can speak re-reads it then (#294: an alias's
 * "no voice" note and the Aliases tab's dot clear when a download finishes
 * while the user is on Aliases).
 */
@Singleton
class EngineFilesSignal @Inject constructor() {
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    fun changed() {
        _changes.value++
    }
}
