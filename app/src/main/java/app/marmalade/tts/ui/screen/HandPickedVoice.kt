package app.marmalade.tts.ui.screen

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ticks each time the user picks a voice on the Voices screen, so Speak drops
 * the alias it had applied (#449 8-3). The stored voice alone can't tell:
 * picking the voice the alias already speaks with changes nothing there.
 */
@Singleton
class HandPickedVoice @Inject constructor() {
    private val _picks = MutableStateFlow(0)
    val picks: StateFlow<Int> = _picks.asStateFlow()

    fun picked() {
        _picks.value++
    }
}
