package app.marmalade.tts.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.install.isUsableOnDisk
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
 *
 * Not shown in 2.0.0 ([SHOWN]): the screens read [shown].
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

    /** What Speak and Aliases show: [ui] while the card is shown at all ([SHOWN]), else nothing. */
    val shown: StateFlow<VoiceChangeUi?> = if (SHOWN) ui else MutableStateFlow(null)

    /** OK: the user has seen it. */
    fun dismiss() {
        viewModelScope.launch { settings.clearRetiredVoiceMoves() }
    }

    // The card offers no download (#270, Max 2026-11-27): the Engines tab
    // does. A download started there reaches the card through the
    // installer's state flow ([targetStates]); a voice waiting on it moves on
    // to its intended voice as it finishes (the installer's
    // EngineFilesChanged hook runs promoteRetiredVoiceFallbacks), and its line
    // follows the record.

    companion object {
        /**
         * The card is shown at all. False in 2.0.0 (#359): Max hasn't seen it
         * in a lab yet (2026-11-29, #286 Q4; its redesign is #289), no card for
         * upgraders (2026-11-28 Q3), and no release ships UI he hasn't
         * approved (2026-12-05). The record is still kept and [ui] still
         * computed, so turning it on is this one line.
         */
        const val SHOWN = false
    }
}
