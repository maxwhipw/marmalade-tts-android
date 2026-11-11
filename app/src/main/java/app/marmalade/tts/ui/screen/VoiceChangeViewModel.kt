package app.marmalade.tts.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.isInFlight
import app.marmalade.tts.install.isUsableOnDisk
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The card's content and, per engine it offers, that engine's install state. */
data class VoiceChangeUi(
    val notice: VoiceChangeNotice,
    val installStates: Map<String, InstallState>,
)

/**
 * Backs the one-time "voices changed" card (#170) on Speak and Aliases: one
 * instance per screen, both reading the same record, so OK on either clears
 * it for both.
 *
 * The record is never cleared behind the user's back. Start-up writes it
 * before it moves the aliases (`migrateRetiredVoices`), so a screen that
 * reads in between sees moves no alias uses yet; clearing then would lose
 * them. A move the user has since undone just drops off the card.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class VoiceChangeViewModel @Inject constructor(
    private val settings: SettingsRepository,
    aliasDao: VoiceAliasDao,
    voiceDao: VoiceMetaDao,
    private val installer: EngineInstaller,
) : ViewModel() {

    /** The install state of each engine a recorded move landed on, or is to move on to (#171). */
    private val targetEngineStates: Flow<Map<String, InstallState>> = settings.retiredVoiceMoves
        .flatMapLatest { moves ->
            val engines = moves.flatMap { listOfNotNull(it.to, it.intended) }.map { it.substringBefore(':') }.distinct()
            if (engines.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(engines.map { installer.state(it) }) { states -> engines.zip(states).toMap() }
            }
        }

    /** Null while there is nothing to tell. */
    val ui: StateFlow<VoiceChangeUi?> = combine(
        settings.retiredVoiceMoves,
        aliasDao.getAll(),
        settings.defaultVoiceId,
        voiceDao.getAll(),
        targetEngineStates,
    ) { moves, aliases, defaultVoice, voices, states ->
        voiceChangeNotice(
            moves = moves,
            aliases = aliases,
            defaultVoiceId = defaultVoice,
            voiceName = { id -> voices.firstOrNull { it.id == id }?.spokenName },
            installed = { engine -> states[engine]?.isUsableOnDisk == true },
        )?.let { VoiceChangeUi(it, states) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** OK: the user has seen it. */
    fun dismiss() {
        viewModelScope.launch { settings.clearRetiredVoiceMoves() }
    }

    /**
     * Download [engine] for the voices that moved onto it, or wait on it.
     * Progress, failure and the end reach the card through the installer's
     * state flow, which the Engines screen shares; the install's own result
     * adds nothing. A voice waiting on [engine] moves on to its intended voice
     * as the install finishes (the installer's EngineFilesChanged hook runs
     * promoteRetiredVoiceFallbacks), and its line follows the record.
     */
    fun download(engine: String) {
        // A second tap before the installer reports the download would queue
        // another install, which starts the download over.
        if (installer.state(engine).value.isInFlight || !starting.add(engine)) return
        viewModelScope.launch {
            try {
                installer.install(engine) {}
            } finally {
                starting.remove(engine)
            }
        }
    }

    /** Engines [download] has started and not yet finished. Main thread only. */
    private val starting = mutableSetOf<String>()
}
