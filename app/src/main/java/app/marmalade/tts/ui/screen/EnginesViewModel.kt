package app.marmalade.tts.ui.screen

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.R
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallCancelledException
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.install.VoicePackSummary
import app.marmalade.tts.install.isInFlight
import app.marmalade.tts.install.voicePackSummary
import app.marmalade.tts.lang.LanguageChoices
import app.marmalade.tts.lang.UserLanguageRepository
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.perf.LanguageRecommender
import app.marmalade.tts.perf.LocaleRecommendation
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   EnginesScreen
//     │
//     ├── engines       ◄────── EngineCatalog.all (static StateFlow)
//     ├── installStates ◄────── EnginesViewModel.installStates (per engine)
//     ├── recommendation ◄───── LanguageRecommender.recommend(the user's
//     │                         languages, DeviceProbeSource.probe()): the
//     │                         recommended engines first, then the user's
//     │                         own, then the rest for their languages; none
//     │                         for other languages (#99, #155)
//     ├── userLanguages ◄────── UserLanguageRepository.languages (the
//     │                         "Languages you speak" line)
//     ├── developerMode ◄────── SettingsRepository.showDeveloperEngines:
//     │                         every engine, the others behind "Show more"
//     ├── packSummaries ◄────── EnginesViewModel.packSummaries
//     │                         (pack-based engines: installer.packState per
//     │                          pack, live, + verifyPack probes →
//     │                          voicePackSummary)
//     │
//     └── actions
//          ├── install(name)   → installer.install(name, ::onProgress)
//          ├── uninstall(name) → installer.uninstall(name)
//          ├── cancelInstall(name)  → installer.cancelInstall(name)
//          ├── removeDownload(name) → installer.discardDownload(name)
//          └── refresh()       → installer.verify(name) for every engine
// -----------------------------------------------------------------------------

/**
 * ViewModel for [EnginesScreen].
 *
 * Wraps [EngineInstaller] for the catalog UI. Tracks per-engine install
 * state in a single [MutableStateFlow] of `Map<engineName, InstallState>`
 * so the screen can render the whole list reactively.
 *
 * Unlike [app.marmalade.tts.ui.onboarding.OnboardingViewModel], this
 * screen lives outside the install-wizard flow — install events come from
 * the user tapping per-row buttons, not a single "Install selected"
 * action. The state-update path is otherwise identical.
 */
@HiltViewModel
class EnginesViewModel @Inject constructor(
    private val installer: EngineInstaller,
    private val settings: SettingsRepository,
    private val deviceProbe: DeviceProbeSource,
    @ApplicationContext private val appContext: Context,
    private val languages: UserLanguageRepository,
    private val aliasDao: VoiceAliasDao,
) : ViewModel() {

    /**
     * The user's languages (#155), for the "Languages you speak" line and
     * the recommendation. Phone languages only until the stored edits load.
     */
    private val _userLanguages = MutableStateFlow(UserLanguages.of(languages.signals(), LanguageChoices()))
    val userLanguages: StateFlow<List<Locale>> = _userLanguages.asStateFlow()

    /**
     * What to recommend and list for the user's languages (#99, #155), the
     * same rule as setup. By language alone until the phone check answers
     * (instant once setup has measured the phone; the check is persisted),
     * then by speed too. Recomputed on each [refresh], so a language added
     * in Android's settings shows when the user comes back, and whenever
     * "Languages you speak" changes.
     */
    private val _recommendation = MutableStateFlow(recommendFor(probed = null))
    val recommendation: StateFlow<LocaleRecommendation> = _recommendation.asStateFlow()

    private var probe: DeviceProbe? = null

    private fun recommendFor(probed: DeviceProbe?): LocaleRecommendation =
        LanguageRecommender.recommend(_userLanguages.value, probed, EngineCatalog.visibleTo(showDeveloper = false))

    /** Developer mode lists every engine, those for other languages behind "Show more" (#155). */
    val developerMode: StateFlow<Boolean> = settings.showDeveloperEngines
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BuildConfig.DEBUG)

    init {
        viewModelScope.launch {
            languages.languages.collect {
                _userLanguages.value = it
                _recommendation.value = recommendFor(probe)
            }
        }
    }

    /**
     * Catalog engines to render, filtered by the "show developer engines"
     * setting — the legacy sherpa engines drop out when it's off. Reactive
     * so toggling the setting refreshes the list without a screen reload.
     */
    val engines: StateFlow<List<EngineDescriptor>> = settings.showDeveloperEngines
        .map { EngineCatalog.visibleTo(it) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = EngineCatalog.visibleTo(BuildConfig.DEBUG),
        )

    private val _installStates = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val installStates: StateFlow<Map<String, InstallState>> = _installStates.asStateFlow()

    /**
     * The engines on the phone (or on their way), plus the active one (the
     * primary alias's), as of the screen's last [refresh]: they stay listed
     * after the recommended ones whatever their language (#99, #155). Taken
     * once per visit, not live, so a card doesn't jump under the user's
     * finger as an install starts or ends.
     */
    private val _ownEngines = MutableStateFlow<Set<String>>(
        EngineCatalog.all.filter { installer.state(it.name).value != InstallState.NotInstalled }.mapTo(HashSet()) { it.name },
    )
    val ownEngines: StateFlow<Set<String>> = _ownEngines.asStateFlow()

    init {
        // Mirror the installer's live state for every engine for as long as
        // this VM lives, so a download started elsewhere (onboarding, the
        // engine page) or by a previous instance of this VM still shows its
        // progress here instead of a plain Install button.
        for (engine in EngineCatalog.all) {
            viewModelScope.launch {
                installer.state(engine.name).collect { s ->
                    _installStates.update { it + (engine.name to s) }
                }
            }
        }
    }

    /**
     * Per-engine, per-pack install state, keyed engine → packId → state. Only
     * pack-based engines appear. Seeded with each such engine at an empty map
     * so the counts draw on first frame; [refresh] fills the per-pack states in
     * after probing the disk, and the installer's live pack states keep them
     * current.
     */
    private val _packStates = MutableStateFlow(
        EngineCatalog.all
            .filter { it.isPackBased }
            .associate { it.name to emptyMap<String, InstallState>() },
    )

    init {
        // Mirror every pack's live state too, so the card's count follows an
        // engine uninstall (which resets its packs), and a pack installed or
        // removed on the engine page, without waiting for the next [refresh]
        // (#141). Only states that say what's on disk: while a pack's update
        // downloads, or after it failed, its old files still speak.
        for (engine in EngineCatalog.all.filter { it.isPackBased }) {
            for (pack in VoicePackCatalog.forEngine(engine.name)) {
                viewModelScope.launch {
                    installer.packState(pack.id).collect { s ->
                        if (s.isInFlight || s is InstallState.Failed) return@collect
                        _packStates.update { current ->
                            current + (engine.name to (current[engine.name].orEmpty() + (pack.id to s)))
                        }
                    }
                }
            }
        }
    }

    /**
     * Per-engine voice-pack counts for the card's aggregate line, keyed by
     * engine name. Only pack-based engines appear; the card renders nothing for
     * the others.
     *
     * Derived reactively from [_packStates] and the "show developer engines"
     * setting so the counts reflect exactly the packs the current mode exposes:
     * the released set for ordinary users, the whole staged catalog in
     * developer mode on F-Droid (see [VoicePackCatalog.showsUnreleased]).
     * Toggling the setting refreshes the line without a reload, matching
     * [engines].
     */
    val packSummaries: StateFlow<Map<String, VoicePackSummary>> = combine(
        _packStates,
        settings.showDeveloperEngines,
    ) { states, showDeveloper ->
        states.mapValues { (engineName, packStates) ->
            voicePackSummary(engineName, packStates, VoicePackCatalog.showsUnreleased(showDeveloper))
        }
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = EngineCatalog.all
                .filter { it.isPackBased }
                .associate {
                    it.name to voicePackSummary(
                        it.name,
                        emptyMap(),
                        VoicePackCatalog.showsUnreleased(BuildConfig.DEBUG),
                    )
                },
        )

    /**
     * Probe each catalog engine to populate the install-state map. Called
     * once on screen composition (via `LaunchedEffect`) and again any
     * time the user returns to this screen.
     *
     * A pack-based engine is probed twice over: once as an engine (does it have
     * any usable pack at all, which is what its Install/Configure button
     * reflects) and once per pack, so the card can say how many of the
     * available packs are actually on the phone.
     *
     * Returns the disk-probe job, so a caller can tell when every probe has
     * landed.
     */
    fun refresh(): Job {
        _recommendation.value = recommendFor(probe)
        viewModelScope.launch {
            // Android's languages may have changed while the user was away.
            _userLanguages.value = languages.languages.first()
            _recommendation.value = recommendFor(probe)
        }
        viewModelScope.launch {
            if (probe == null) {
                probe = runCatching { deviceProbe.probe() }.getOrNull()
                _recommendation.value = recommendFor(probe)
            }
        }
        return viewModelScope.launch {
            for (engine in EngineCatalog.all) {
                val state = installer.verify(engine.name)
                // An in-flight result is a snapshot of a running install the
                // init collector already mirrors; written late, it could land
                // after the install finished and park the card on a spinner.
                // A card showing Failed keeps it until the user acts (#144):
                // the probe reports the disk, and the init collector carries
                // any change the installer makes.
                if (!state.isInFlight) {
                    _installStates.update { current ->
                        if (current[engine.name] is InstallState.Failed) current else current + (engine.name to state)
                    }
                }
                if (!engine.isPackBased) continue
                // Probe every catalog pack, released or not: developer mode
                // needs the staged packs' states too, and voicePackSummary
                // filters to the released set when it isn't on.
                for (pack in VoicePackCatalog.forEngine(engine.name)) {
                    val packState = installer.verifyPack(pack.id)
                    // In flight: the old files' state stands until it lands.
                    if (packState.isInFlight) continue
                    _packStates.update { current ->
                        current + (engine.name to (current[engine.name].orEmpty() + (pack.id to packState)))
                    }
                }
            }
            val active = settings.primaryAliasId.first()?.let { aliasDao.findById(it)?.engine }
            _ownEngines.value = _installStates.value.filterValues { it != InstallState.NotInstalled }.keys + listOfNotNull(active)
        }
    }

    /**
     * Each engine's latest [install] (#150). The installer publishes Failed
     * before `install` returns, so Retry can start a new install while the
     * failed one is still finishing; only the latest writes its result, or the
     * old Failed would land over the retry's download. Main-thread only.
     */
    private val installRuns = mutableMapOf<String, Int>()

    /**
     * Start an install for [engineName]. Every transition (Downloading →
     * Extracting → Installed) reaches the UI map through the [init]
     * collector on the installer's state flow — the `onProgress` callback
     * that `installer.install` accepts only fires for Downloading updates,
     * and relying on it alone left the Extracting phase invisible (the 5–15
     * second tarball unpack looked like a frozen UI). The terminal state from
     * `result.fold` is a fallback for an installer whose flow didn't move —
     * on failure the installer's own Failed wins, since it carries the
     * failure kind and the partial-download size the card's actions key off,
     * and after a Cancel the installer's state (what's on disk) is the answer.
     */
    fun install(engineName: String) {
        val run = (installRuns[engineName] ?: 0) + 1
        installRuns[engineName] = run
        _installStates.update { it + (engineName to InstallState.Downloading(0L, 0L, "")) }
        viewModelScope.launch {
            val result = installer.install(engineName) { /* state flow handles updates */ }
            // A Retry has started a newer install (#150): this result is stale.
            if (installRuns[engineName] != run) return@launch
            _installStates.update {
                it + (engineName to result.fold(
                    onSuccess = { InstallState.Installed },
                    onFailure = { err ->
                        val live = installer.state(engineName).value
                        when {
                            err is InstallCancelledException -> live
                            live is InstallState.Failed -> live
                            else -> InstallState.Failed.from(
                                err,
                                appContext.getString(R.string.engines_install_failed),
                            )
                        }
                    },
                ))
            }
        }
    }

    /**
     * Cancel on a downloading card (#131). The installer deletes the partial
     * download and settles the engine on its disk state; [install]'s result
     * handler carries that to the card.
     */
    fun cancelInstall(engineName: String) {
        viewModelScope.launch { installer.cancelInstall(engineName) }
    }

    /**
     * "Remove download" on a failed card: delete the partial archive the
     * failed install kept for resume. The installer re-probes, and the card
     * goes to whatever it finds (Install again, or the old version when an
     * update failed). Also the card's Dismiss when no partial was kept
     * (#144): the same clean-up and re-probe clears the error. Written here
     * as well as by the [init] collector, because a failed uninstall's error
     * lives only in this map and the installer's state may not change.
     */
    fun removeDownload(engineName: String) {
        viewModelScope.launch {
            installer.discardDownload(engineName)
            _installStates.update { it + (engineName to installer.state(engineName).value) }
        }
    }

    /**
     * Remove the installed engine bundle. The optimistic UI update flips
     * to NotInstalled immediately and the asynchronous uninstall job
     * keeps it there (or restores to the previous state on the rare
     * uninstall-failed path).
     */
    fun uninstall(engineName: String) {
        viewModelScope.launch {
            val result = installer.uninstall(engineName)
            _installStates.update {
                it + (engineName to result.fold(
                    onSuccess = { InstallState.NotInstalled },
                    onFailure = { err ->
                        InstallState.Failed(
                            err.message ?: appContext.getString(R.string.engines_uninstall_failed),
                        )
                    },
                ))
            }
        }
    }
}
