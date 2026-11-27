package app.marmalade.tts.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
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
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The card's content and, per download it offers ([VoiceChangeDownload.key]), its install state. */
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

    /**
     * The install state of what each recorded move landed on, or is to move on
     * to (#171), by [voiceChangeDownloadKey]: an engine, or a VITS voice's pack.
     */
    private val targetStates: Flow<Map<String, InstallState>> = settings.retiredVoiceMoves
        .flatMapLatest { moves ->
            val keys = moves.flatMap { listOfNotNull(it.to, it.intended) }.map(::voiceChangeDownloadKey).distinct()
            if (keys.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(keys.map(::stateOf)) { states -> keys.zip(states).toMap() }
            }
        }

    /**
     * [key]'s install state. A pack's flow starts NotInstalled until someone
     * probes it, so this one probes first.
     */
    private fun stateOf(key: String): Flow<InstallState> =
        if (VoicePackCatalog.byId(key) != null) {
            installer.packState(key).onStart { installer.verifyPack(key) }
        } else {
            installer.state(key)
        }

    /** Null while there is nothing to tell. */
    val ui: StateFlow<VoiceChangeUi?> = combine(
        settings.retiredVoiceMoves,
        aliasDao.getAll(),
        settings.defaultVoiceId,
        voiceDao.getAll(),
        targetStates,
    ) { moves, aliases, defaultVoice, voices, states ->
        voiceChangeNotice(
            recorded = moves,
            aliases = aliases,
            defaultVoiceId = defaultVoice,
            voiceName = { id -> voices.firstOrNull { it.id == id }?.spokenName },
            installed = { key -> states[key]?.isUsableOnDisk == true },
        )?.let { VoiceChangeUi(it, states) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** OK: the user has seen it. */
    fun dismiss() {
        viewModelScope.launch { settings.clearRetiredVoiceMoves() }
    }

    /**
     * Download [key] ([VoiceChangeDownload.key]: an engine, or a voice pack)
     * for the voices that moved onto it, or wait on it. Progress, failure and
     * the end reach the card through the installer's state flow, which the
     * Engines screen shares; the install's own result adds nothing. A voice
     * waiting on [key] moves on to its intended voice as the install finishes
     * (the installer's EngineFilesChanged hook runs
     * promoteRetiredVoiceFallbacks, after a pack's install too), and its line
     * follows the record.
     */
    fun download(key: String) {
        val isPack = VoicePackCatalog.byId(key) != null
        val state = if (isPack) installer.packState(key) else installer.state(key)
        // A second tap before the installer reports the download would queue
        // another install, which starts the download over.
        if (state.value.isInFlight || !starting.add(key)) return
        viewModelScope.launch {
            try {
                if (isPack) installer.installPack(key) {} else installer.install(key) {}
            } finally {
                starting.remove(key)
            }
        }
    }

    /** Downloads [download] has started and not yet finished. Main thread only. */
    private val starting = mutableSetOf<String>()
}
