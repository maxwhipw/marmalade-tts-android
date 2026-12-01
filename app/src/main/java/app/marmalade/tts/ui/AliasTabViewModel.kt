package app.marmalade.tts.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.install.EngineFilesSignal
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

/**
 * The dot on the Aliases tab (#294, lab option b): on while any alias's voice
 * can't speak ([EmptyVoiceCheck]). Re-read whenever the aliases change, after
 * every engine or pack install ([EngineFilesSignal]), and on [refresh], which
 * [AppRoot] calls on every tab change.
 */
@HiltViewModel
class AliasTabViewModel @Inject constructor(
    aliasDao: VoiceAliasDao,
    emptyVoiceCheck: EmptyVoiceCheck,
    engineFiles: EngineFilesSignal,
) : ViewModel() {

    private val checks = MutableStateFlow(0)

    val anyAliasEmpty: StateFlow<Boolean> = combine(aliasDao.getAll(), checks, engineFiles.changes) { aliases, _, _ ->
        aliases.any { emptyVoiceCheck.of(it.voiceId) != null }
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun refresh() {
        checks.value++
    }
}
