package app.marmalade.tts.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.ui.theme.ThemePreset
import app.marmalade.tts.ui.whatsnew.WhatsNew
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Routing-level ViewModel — surfaces the onboarded flag that [AppRoot] uses
 * to choose between the onboarding wizard and the main screen graph, plus
 * the user's theme preset so [MainActivity] can apply it before any
 * composable renders.
 *
 * The onboarded flag is written by [app.marmalade.tts.ui.onboarding.OnboardingViewModel];
 * the theme preset is written by SettingsViewModel.
 *
 * Also owns the once-per-release "What's new" pop-up (#41): decided once
 * per process at creation ([WhatsNew.decide]), so a fresh install is marked
 * seen before onboarding flips the flag that would make it look like an
 * update. Activity-scoped, so rotation keeps the decision; after process
 * death an undismissed pop-up simply shows again. A release without notes
 * ([WhatsNew.CURRENT_NOTES] `null`, #273) shows and records nothing.
 *
 * And whether the 1.4.0 upgrade flow is on screen (#268, [upgradeFlow]).
 */
@HiltViewModel
class AppRootViewModel internal constructor(
    private val settings: SettingsRepository,
    /** This release's notes; tests pass their own. */
    val whatsNewNotes: WhatsNew.Notes?,
    /** [AppUpgrade.introPending], read once at creation; tests pass their own. */
    introPending: () -> Boolean = { false },
) : ViewModel() {
    @Inject constructor(settings: SettingsRepository, @ApplicationContext context: Context) :
        this(settings, WhatsNew.CURRENT_NOTES, { AppUpgrade.introPending(context.filesDir) })

    internal constructor(settings: SettingsRepository) : this(settings, WhatsNew.CURRENT_NOTES)

    private val _upgradeFlow = MutableStateFlow(introPending())

    /**
     * The 1.4.0 upgrade flow is on screen (#268): the intro, setup in
     * upgrader mode, then "Update completed". On at creation while the intro
     * is due (an upgrade from before 1.4.0 whose setup hasn't reached "Update
     * completed" yet: every launch until then, Q5), and when the upgrade
     * notice is tapped ([openUpgradeFlow]). Activity-scoped: once open it
     * stays until [finishUpgradeFlow], though reaching "Update completed"
     * clears the due flag just before (#290).
     */
    val upgradeFlow: StateFlow<Boolean> = _upgradeFlow.asStateFlow()

    /** The upgrade notice was tapped. */
    fun openUpgradeFlow() {
        _upgradeFlow.value = true
    }

    /**
     * The upgrader chose a voice. The flow explains the 1.4.0 upgrade's
     * voice moves itself, so the voices-changed card's record of them is
     * cleared and the card never shows for them (Max, 2026-11-28); it stays
     * for later releases' retirements. Until a voice is chosen the intro
     * comes back on every launch, over everything, so the card can't show
     * before this either.
     */
    fun upgradeVoiceChosen() {
        viewModelScope.launch { settings.clearRetiredVoiceMoves() }
    }

    /**
     * "Update completed" → Next. Clears the voices-changed card's record too,
     * as [upgradeVoiceChosen] does (#287, Max 2026-11-29): a safety net, so
     * the card can't show to an upgrader who reached the end without choosing
     * a voice ("Finish setup" on the voice step).
     */
    fun finishUpgradeFlow() {
        _upgradeFlow.value = false
        viewModelScope.launch { settings.clearRetiredVoiceMoves() }
    }

    val onboarded: Flow<Boolean> = settings.onboarded
    val themePreset: Flow<ThemePreset> = settings.themePreset.map { ThemePreset.fromString(it) }
    /** "system" / "light" / "dark" — see [resolveThemeIsDark] for the contract. */
    val themeMode: Flow<String> = settings.themeMode

    private val _showWhatsNew = MutableStateFlow(false)

    /** True while the "What's new" pop-up is owed and not yet dismissed. */
    val showWhatsNew: StateFlow<Boolean> = _showWhatsNew.asStateFlow()

    init {
        viewModelScope.launch {
            val decision = WhatsNew.decide(
                seenVersion = settings.whatsNewSeenVersion.first(),
                onboarded = settings.onboarded.first(),
                notesVersion = whatsNewNotes?.version,
            )
            when (decision) {
                WhatsNew.Decision.Show -> _showWhatsNew.value = true
                WhatsNew.Decision.MarkSeen -> markWhatsNewSeen()
                WhatsNew.Decision.None -> Unit
            }
        }
    }

    /** "Got it", back or a tap outside: these notes are never shown unasked again. */
    fun dismissWhatsNew() {
        _showWhatsNew.value = false
        viewModelScope.launch { markWhatsNewSeen() }
    }

    private suspend fun markWhatsNewSeen() {
        whatsNewNotes?.let { settings.setWhatsNewSeenVersion(it.version) }
    }
}
