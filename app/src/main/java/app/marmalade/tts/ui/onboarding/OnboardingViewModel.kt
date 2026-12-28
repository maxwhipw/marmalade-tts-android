package app.marmalade.tts.ui.onboarding

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.EngineAliasRepository
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.pickableVoices
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.data.probeInstalledVoiceAssets
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallCancelledException
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.lang.UserLanguageRepository
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.perf.EngineFit
import app.marmalade.tts.perf.LanguageRecommender
import app.marmalade.tts.perf.LocaleRecommendation
import app.marmalade.tts.perf.SpeedGuess
import app.marmalade.tts.ui.screen.PreviewState
import app.marmalade.tts.ui.screen.VoicePreviewer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   OnboardingScreen
//     │
//     ├── step           ◄────── OnboardingViewModel.step (StateFlow<OnboardingStep>)
//     ├── probeDone      ◄────── OnboardingViewModel.probeDone (spinner until true)
//     ├── engines        ◄────── OnboardingViewModel.engines
//     │                              ▲
//     │                              │ EngineCatalog.visibleTo(false),
//     │                              │ Recommended first, then the rest for
//     │                              │ the user's languages; other
//     │                              │ languages behind Show more,
//     │                              │ by LanguageRecommender.recommend(the
//     │                              │     user's languages,
//     │                              │     DeviceProbeSource.probe())
//     ├── userLanguages  ◄────── UserLanguageRepository.languages: the
//     │                          "Languages you speak" line; a change
//     │                          re-lists and ticks a new language's pick
//     ├── selectedIds    ◄────── OnboardingViewModel.selectedEngineIds
//     ├── installStates  ◄────── OnboardingViewModel.installStates (per engine)
//     ├── aliasCreated   ◄────── OnboardingViewModel.aliasCreated
//     │                              ▲
//     │                              │ Flow
//     │                       VoiceAliasDao.getAll().map { it.isNotEmpty() }
//     ├── voiceGroups    ◄────── OnboardingViewModel.voiceGroups (voice step)
//     │                              ▲
//     │                              │ firstVoiceGroups(pickable voices, …):
//     │                              │ probeInstalledVoiceAssets, run by
//     │                              │ prepareVoiceStep on entering the step
//     ├── selectedVoice  ◄────── the user's pick, else the default voice
//     ├── previewState   ◄────── VoicePreviewer (the row speakers)
//     │
//     └── actions ──► next() / back() / toggle(name) / installSelected()
//                  retry(name) / removeDownload(name) / cancelInstall(name)
//                  pickVoice(id) / togglePreview(voice) / useVoice() / finish()
//
//   installSelected()
//     │
//     ├── selectedEngineIds.value.forEach { name ->
//     │     ├── installStates.update { it + (name -> Downloading(0,…)) }
//     │     ├── installer.install(name) { progress -> updateState(name, progress) }
//     │     └── installStates.update { it + (name -> Installed | Failed) }  (latest run only, #150)
//     │
//     ├── cancelInstall(name) (#346): installer.cancelInstall, the engine
//     │     unpicked; none left → EnginePick
//     │
//     └── (UI calls next() once all-done to advance to ChooseVoice; an
//          upgrader goes on to the missing permission steps instead, and
//          only once an engine installed: installingCanContinue, #290)
//
//   useVoice()
//     │
//     ├── engineAliases.pick(voice): the alias the download made for that
//     │     engine (#357) takes the voice and its name, while nobody has
//     │     touched it; else a new alias (a user's own stays, #365 M1)
//     ├── primaryAliases.make(id, its language)
//     └── step = BackgroundUnrestricted
//
//   skipEngineInstall()  (a new user only, #145; never an upgrader, #287)
//     │
//     ├── a voice on disk ──► ChooseVoice
//     └── none ──► continueWithoutVoice() ──► BackgroundUnrestricted
//                  (also the voice step's Skip when nothing can speak)
//
//   goPast() into SystemDefault with a screen reader on (q27)
//     │
//     ├── an on-device voice can speak ──► SystemDefault
//     └── none ──► finish() + setupDone (an upgrader: completeUpgrade)
//
//   finish()
//     │
//     ├── refuses while aliasCreated == false, unless withoutVoice (no-op)
//     └── settings.setOnboarded(true)
//
//   Android kills the app in the background, the user comes back (#390)
//     │
//     SavedStateHandle ──► SavedSetup ──► resume(): the download rows from the
//                          disk, then resumedStep(); resuming until then
// -----------------------------------------------------------------------------

private const val TAG = "Onboarding"

/**
 * Longest the engine step hides its cards behind the phone check, counted
 * from onboarding's start (the check overlaps the Welcome step; issue #76).
 * The check is the CPU score (a few sysfs reads) plus any Kitten RTF a
 * 1.3.x install stored: nothing benchmarks since #235. The cap was sized
 * for Kitten's benchmark (its model load and ~2 s of Kitten audio, about
 * 2 s at the slowest probe still worth a verdict), whose own 30 s cap was
 * too long to stare at a spinner.
 */
internal const val PROBE_WAIT_MS = 20_000L

/** The permission steps after the voice step (an upgrader's downloads, #290), in order; an upgrader sees only the missing ones (#268). */
private val PERMISSION_STEPS = listOf(
    OnboardingStep.BackgroundUnrestricted,
    OnboardingStep.NotificationPermission,
    OnboardingStep.SystemDefault,
)

/** The onboarding flow's steps, in order. */
enum class OnboardingStep {
    /** Welcome screen — mascot + pitch + "Get started" CTA. */
    Welcome,

    /** Engine picker — list cards, multi-select, "Install selected" CTA. */
    EnginePick,

    /**
     * Per-engine progress + "Continue" once everything has either
     * completed or terminally failed.
     */
    Installing,

    /**
     * Pick a voice (#87, Max's concept A): the installed voices grouped by
     * engine, each with a sample button, one already picked. Each download
     * already made its engine's alias (#357, [EngineAliasRepository]);
     * "Use <voice>" gives it the voice (and its name) and makes it its
     * language's primary. Speed and effects are left for the Aliases tab.
     */
    ChooseVoice,

    /**
     * P-J — prompt the user to exempt Marmalade from Android's battery
     * optimisations so the foreground synth service isn't paused mid-
     * utterance when the screen sleeps. Skippable — users who decline
     * still get a working app, they just may see synthesis cut off
     * when the screen turns off during long inputs.
     */
    BackgroundUnrestricted,

    /**
     * Ask for the POST_NOTIFICATIONS runtime permission (Android 13+).
     * The "Keep engine loaded" Smart/Always modes (Smart is the default)
     * run a foreground service that posts a small "staying warm"
     * notification; without this grant Android silently suppresses it.
     * Auto-skipped on Android 12 and below, where the permission is
     * granted at install time. Skippable — declining just hides the
     * keepalive/playback notices, the engine still stays warm.
     */
    NotificationPermission,

    /**
     * Final step — explains that the user has to manually pick
     * Marmalade in system Settings → Languages → Text-to-speech, and
     * provides a button that launches the TTS settings intent. The app
     * being installed isn't enough; until the OS-level default engine
     * is set to ours, none of the system-TTS path actually routes here.
     * Not shown to a screen-reader user without an on-device voice (q27,
     * [OnboardingViewModel.setupDone]): setup ends before it.
     */
    SystemDefault,
}

/**
 * UI model for one engine card shown on the EnginePick step. Snapshots the
 * descriptor's display fields next to the user's selection state so the
 * composable doesn't have to thread two collections through.
 *
 * @property fit This device's predicted fit for the engine, or null while
 *   the capability probe is still running or when it gave no verdict — the
 *   card then falls back to the catalog's static
 *   [EngineDescriptor.isRecommended] flag.
 * @property mayBeSlow Predicted to stutter here. Usually [fit] says so; a
 *   recommended engine can be slow too, when it is the only one that speaks
 *   one of the user's languages (#99).
 * @property isMore Listed behind "Show more": an engine for none of the
 *   user's languages and not on the phone (#155).
 */
data class EngineCardState(
    val descriptor: EngineDescriptor,
    val isSelected: Boolean,
    val fit: EngineFit? = null,
    val mayBeSlow: Boolean = fit == EngineFit.MAY_BE_SLOW,
    val isMore: Boolean = false,
) {
    /** The card wears the Recommended pill: this device's verdict, else the catalog's flag. */
    val showsRecommended: Boolean
        get() = if (fit == null) descriptor.isRecommended else fit == EngineFit.RECOMMENDED
}

/**
 * ViewModel for the onboarding flow, and for the 2.0.0 upgrade's setup in
 * upgrader mode ([startUpgrade], #268).
 *
 * Holds:
 *  - the current step ([OnboardingStep]: Welcome, EnginePick, Installing,
 *    ChooseVoice, then the battery, notification and system-voice steps),
 *  - the phone check's recommendation and the engine cards it orders,
 *  - the set of engine names the user has ticked,
 *  - the live install state per engine (driven by [EngineInstaller]),
 *  - the voice step's list, pick and sample preview.
 *
 * It outlives rotation, not a process death: [SavedSetup] carries what setup
 * needs to go on from there (#390).
 *
 * Why not split into one VM per step: the steps share state (selected
 * engines, install progress) and the lifecycle of the install operation
 * outlives the EnginePick step. Keeping them in one VM avoids re-creating
 * state when the user taps "Install selected" and transitions to the
 * progress step.
 */
@HiltViewModel
class OnboardingViewModel internal constructor(
    private val installer: EngineInstaller,
    private val settings: SettingsRepository,
    private val aliasDao: VoiceAliasDao,
    private val voiceDao: VoiceMetaDao,
    private val deviceProbe: DeviceProbeSource,
    private val player: SpeechPlayer,
    /** [SpeedGuess]; tests of the guessing path turn it on. */
    private val speedGuesses: Boolean = SpeedGuess.ENABLED,
    /**
     * The notification step asks (Android 13+). Below that it moves straight
     * on, so Back from the last step skips it rather than bouncing off it.
     */
    private val asksNotifications: Boolean = true,
    /** The user's languages, first first ([UserLanguageRepository.languages]); tests hand in their own. */
    private val userLanguageFlow: Flow<List<Locale>>,
    private val primaryAliases: PrimaryAliasRepository,
    /** Each downloaded engine's alias, which the voice step edits (#357). */
    private val engineAliases: EngineAliasRepository,
    /** A screen reader is on ([ScreenReaderGrace.screenReaderOn]), asked when the system-engine step would show (q27). */
    private val screenReaderOn: () -> Boolean = { false },
    /** Carries [SavedSetup] over a process death (#390). */
    savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {

    @Inject constructor(
        installer: EngineInstaller,
        settings: SettingsRepository,
        aliasDao: VoiceAliasDao,
        voiceDao: VoiceMetaDao,
        deviceProbe: DeviceProbeSource,
        player: SpeechPlayer,
        languages: UserLanguageRepository,
        primaryAliases: PrimaryAliasRepository,
        engineAliases: EngineAliasRepository,
        @ApplicationContext context: Context,
        savedState: SavedStateHandle,
    ) : this(
        installer, settings, aliasDao, voiceDao, deviceProbe, player,
        asksNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
        userLanguageFlow = languages.languages,
        primaryAliases = primaryAliases,
        engineAliases = engineAliases,
        screenReaderOn = { ScreenReaderGrace.screenReaderOn(context) },
        savedState = savedState,
    )

    /** Where setup was when Android killed the app (#390); null on an ordinary start. */
    private val saved: SavedSetup? = savedState.get<Bundle>(SavedSetup.KEY)?.let(SavedSetup::from)

    /** [saved] until setup has gone on from it ([resume]). */
    private var unresumed: SavedSetup? = saved

    /**
     * [resume] is checking the disk: the screen draws nothing meanwhile, so
     * Welcome neither flashes nor gets read out before the step the user was
     * on. An upgrader's screen waits for [upgrading] instead.
     */
    private val _resuming = MutableStateFlow(saved != null && !saved.upgrader)
    val resuming: StateFlow<Boolean> = _resuming.asStateFlow()

    /** Setup is done ([endSetup]): nothing left to go on with after a process death. */
    private var setupOver = false

    /**
     * Where the Room subscriptions only setup needs run ([aliasCreated],
     * [voiceGroups], [selectedVoice]), ended once setup is done
     * ([endSetup]). Both OnboardingViewModels are scoped to the
     * activity (outside the nav graph), so in [viewModelScope] they ran on
     * for as long as the app stayed open (#308).
     */
    private val setupJob = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val setupScope = CoroutineScope(viewModelScope.coroutineContext + setupJob)

    /** Setup is done: its Room subscriptions stop (their last values stay), and there is no step to resume. */
    private fun endSetup() {
        setupOver = true
        setupJob.cancel()
    }

    /**
     * The user's languages (#155), read before the first recommendation
     * ([init]) and followed after it; the "Languages you speak" line shows them.
     */
    private val _userLanguages = MutableStateFlow<List<Locale>>(emptyList())
    val userLanguages: StateFlow<List<Locale>> = _userLanguages.asStateFlow()

    /** The phone check's answer once it is in, for re-recommending when the languages change. */
    private var probed: DeviceProbe? = null

    private val _step = MutableStateFlow(OnboardingStep.Welcome)
    val step: StateFlow<OnboardingStep> = _step.asStateFlow()

    /**
     * Nothing until the phone check finishes; then every engine it
     * recommends, one per user language (issue #63 follow-up, Max
     * 2026-10-12; #99), also when the check ran past [PROBE_WAIT_MS] and
     * recommends by language alone. The APK carries no voice (#112), so
     * setup downloads the language's engine like any other. A user who
     * already ticked or unticked something keeps their own selection
     * ([selectionTouched]).
     */
    private val _selectedEngineIds = MutableStateFlow(saved?.selected.orEmpty())
    val selectedEngineIds: StateFlow<Set<String>> = _selectedEngineIds.asStateFlow()

    /** The cards the user ticked or unticked themselves: a language change leaves them alone (#155). */
    private val toggledByUser = saved?.toggled.orEmpty().toMutableSet()

    /** The user has toggled a card, so the probe's verdict no longer ticks one. */
    private val selectionTouched: Boolean get() = toggledByUser.isNotEmpty()

    /** The recommended engines the ticks were last made by; null before the first recommendation. */
    private var ticksFrom: List<String>? = saved?.recommended

    /**
     * Per-engine install state, keyed by engine name. Only present for
     * engines that have been at least once nominated for install in this
     * session — the Installing step iterates over this map.
     */
    private val _installStates = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val installStates: StateFlow<Map<String, InstallState>> = _installStates.asStateFlow()

    /**
     * What to recommend for the user's languages on this phone (#99), or
     * null while the phone check runs. A check with no speed verdict (no
     * signal, a failed probe, or [PROBE_WAIT_MS] passing first) still
     * recommends by language ([LocaleRecommendation.speed] is then null).
     */
    private val _recommendation = MutableStateFlow<LocaleRecommendation?>(null)
    val recommendation: StateFlow<LocaleRecommendation?> = _recommendation.asStateFlow()

    /**
     * The phone check has finished: a verdict, no verdict, a failure, or
     * [PROBE_WAIT_MS] elapsing. Until then the engine step shows a spinner
     * instead of cards and can't install (issue #76), so the user never acts
     * on a list that is about to re-sort and re-tick.
     */
    private val _probeDone = MutableStateFlow(false)
    val probeDone: StateFlow<Boolean> = _probeDone.asStateFlow()

    /**
     * The cards rendered on the EnginePick step. Production engines only —
     * developer-only engines (e.g. the Pocket clean-reference build) are
     * never offered to new users in onboarding; they're an opt-in via
     * Settings afterward.
     *
     * Labels come from [_recommendation]; while it is null the catalog's
     * static `isRecommended` flag stands in. The screen shows these only
     * once [probeDone] (issue #76, Max 2026-10-13: no cards until the check
     * finishes). The recommended cards come first (issue #63, Max
     * 2026-10-12: "Recommended engine should be boosted to the top"), one
     * per user language (#99), then the engines already on the phone, then
     * the rest for the user's languages in the catalog's order. Engines for
     * other languages wait behind "Show more" (#155,
     * [EngineCardState.isMore]).
     */
    val engines: StateFlow<List<EngineCardState>> =
        combine(_recommendation, _selectedEngineIds, ::cardsFor)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = cardsFor(null, _selectedEngineIds.value),
            )

    private fun cardsFor(
        recommendation: LocaleRecommendation?,
        selected: Set<String>,
    ): List<EngineCardState> {
        val catalog = EngineCatalog.visibleTo(showDeveloper = false)
        if (recommendation == null) {
            return catalog.map { d -> EngineCardState(d, selected.contains(d.name)) }
                .sortedByDescending { it.showsRecommended } // stable: the rest keep catalog order
        }
        val (first, more) = split(recommendation, catalog)
        return (first + more).map { d ->
            EngineCardState(
                descriptor = d,
                isSelected = selected.contains(d.name),
                fit = recommendation.fitOf(d.name),
                mayBeSlow = recommendation.mayBeSlow(d.name),
                isMore = d in more,
            )
        }
    }

    /** [cardsFor]'s two lists: the installed engines stay listed whatever their language (#155). */
    private fun split(recommendation: LocaleRecommendation, catalog: List<EngineDescriptor>) =
        recommendation.split(catalog, { it.name }, { installer.state(it.name).value != InstallState.NotInstalled })

    // Kick the capability probe off as soon as onboarding starts, so the
    // benchmark overlaps the Welcome step's reading time and the EnginePick
    // step usually has its answer by the time the user gets there. Declared
    // after [_recommendation] and [_probeDone] because the launch body
    // assigns them and viewModelScope dispatches eagerly on an unconfined
    // test dispatcher.
    init {
        viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            _userLanguages.value = userLanguageFlow.first()
            val check = async { checkPhone() }
            val inTime = withTimeoutOrNull(PROBE_WAIT_MS) { check.join() } != null
            if (inTime) {
                probed = check.await()
                val recommendation = recommendFor(probed)
                // Tick before publishing the verdict, and publish it before
                // [probeDone], so the cards appear sorted, labelled and
                // ticked in one frame. Every recommended engine is ticked:
                // one per user language (#99).
                tickPicks(recommendation)
                _recommendation.value = recommendation
                _probeDone.value = true
                Log.i(TAG, "Phone check done in ${SystemClock.elapsedRealtime() - started} ms: " +
                    recommendation.picks.joinToString { "${it.language.toLanguageTag()}=${it.engine}" + if (it.native) "" else " (fallback)" } +
                    if (recommendation.speed == null) ", no speed verdict" else "")
            } else {
                // Too slow: show and tick the list by language alone now. A
                // late verdict still relabels and re-sorts it (the screen
                // scrolls back to the top), but no longer ticks anything: the
                // user may be about to tap Install.
                val byLanguage = recommendFor(null)
                tickPicks(byLanguage)
                _recommendation.value = byLanguage
                _probeDone.value = true
                Log.i(TAG, "Phone check passed ${PROBE_WAIT_MS} ms; recommending by language alone")
                probed = check.await()
                _recommendation.value = recommendFor(probed)
            }
        }
        // "Languages you speak" changed (#155).
        viewModelScope.launch {
            userLanguageFlow.collect { languages ->
                if (languages == _userLanguages.value) return@collect
                _userLanguages.value = languages
                val old = _recommendation.value ?: return@collect // still checking: it reads the new list
                val updated = recommendFor(probed)
                reselect(old.engines, updated)
                _recommendation.value = updated
            }
        }
    }

    /**
     * Tick the first recommendation's engines, unless the user already toggled
     * a card. After a process death (#390) the ticks were made before it and
     * came back with [saved]: only a change of languages since then moves
     * them, and past the engine step not until the user is back on it, or the
     * progress step would gain a row that never starts.
     */
    private fun tickPicks(recommendation: LocaleRecommendation) {
        val before = ticksFrom
        if (saved == null || before == null) {
            if (!selectionTouched) _selectedEngineIds.update { it + recommendation.engines }
            ticksFrom = recommendation.engines
        } else if (saved.step == OnboardingStep.Welcome || saved.step == OnboardingStep.EnginePick) {
            reselect(before, recommendation)
        } else {
            viewModelScope.launch {
                _step.first { it == OnboardingStep.EnginePick }
                reselect(before, _recommendation.value ?: recommendation)
            }
        }
    }

    /**
     * The user's languages changed the recommended engines from [before]:
     * tick the picks of a language just added, untick the picks of one removed
     * (unless the user ticked them), and untick what moved behind "Show more"
     * unless the user ticked it there, so Install never fetches an engine the
     * user can't see.
     */
    private fun reselect(before: Collection<String>, updated: LocaleRecommendation) {
        val direct = split(updated, EngineCatalog.visibleTo(showDeveloper = false)).first.mapTo(HashSet()) { it.name }
        val added = updated.engines - before.toSet()
        val dropped = (before - updated.engines.toSet()).filter { it !in toggledByUser }
        _selectedEngineIds.update { selected -> (selected - dropped.toSet() + added).filterTo(HashSet()) { it in direct || it in toggledByUser } }
        ticksFrom = updated.engines
    }

    private fun recommendFor(probe: DeviceProbe?): LocaleRecommendation = LanguageRecommender.recommend(
        _userLanguages.value,
        probe,
        EngineCatalog.visibleTo(showDeveloper = false),
        guesses = speedGuesses,
    )

    /**
     * The probe's answer, or null when it fails. Without [speedGuesses]
     * nothing would read it, so it doesn't run (#145).
     */
    private suspend fun checkPhone(): DeviceProbe? = if (!speedGuesses) null else try {
        deviceProbe.probe()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Phone check failed; showing the static list", e)
        null
    }

    /** Toggle the selection state of [engineName] in the picker. */
    fun toggle(engineName: String) {
        toggledByUser += engineName
        _selectedEngineIds.update { current ->
            if (current.contains(engineName)) current - engineName else current + engineName
        }
    }

    /** Move forward through the steps. The terminal step is [OnboardingStep.SystemDefault]. */
    fun next() {
        _step.value = when (_step.value) {
            OnboardingStep.Welcome -> OnboardingStep.EnginePick
            OnboardingStep.EnginePick -> OnboardingStep.Installing
            OnboardingStep.Installing -> {
                if (upgrader) {
                    // No voice step for an upgrader (#290, Max 2026-11-29): on to
                    // the permission steps still missing, else "Update completed",
                    // and only with the new engine installed (#287).
                    val rows = _selectedEngineIds.value.map { _installStates.value[it] }
                    if (installingCanContinue(rows, needsAnInstall = true)) goPast(OnboardingStep.Installing)
                    return
                }
                voiceStepFrom = OnboardingStep.Installing
                OnboardingStep.ChooseVoice
            }
            OnboardingStep.ChooseVoice,
            OnboardingStep.BackgroundUnrestricted,
            OnboardingStep.NotificationPermission,
            -> return goPast(_step.value)
            OnboardingStep.SystemDefault -> OnboardingStep.SystemDefault
        }
    }

    // -- upgrader mode (#268) ---------------------------------------------------

    /**
     * Setup for someone upgrading from 1.3.x or earlier (#268, Max 2026-11-28): the
     * upgrade intro stands in for Welcome, so setup opens on the engine step;
     * there is no voice step (#290, Max 2026-11-29: aliases keep the voices
     * the update gave them, and the user edits them on the Aliases list
     * afterwards); the battery, notification and system-voice steps show only
     * when that one is still missing ([upgradeMissing]); and the end is
     * [upgradeComplete] rather than the system-voice step's Finish. The new
     * engine's install can't be skipped (#287, Max 2026-11-29): no Skip on
     * the engine step ([offersSkip]), and the downloads lead on only once one
     * installed ([installingCanContinue]). Back to the intro, or leaving the
     * app, is the way out; the intro reopens on the next launch.
     */
    private val upgraderMode = MutableStateFlow(false)
    private val upgrader: Boolean get() = upgraderMode.value

    /** In upgrader mode ([startUpgrade]); a ViewModel rebuilt after process death isn't, until started again. */
    val isUpgrader: Boolean get() = upgrader

    /** [isUpgrader], for the screen: the progress step's Continue needs an engine installed (#290). */
    val upgrading: StateFlow<Boolean> = upgraderMode.asStateFlow()

    /**
     * Setup offers to go on without installing anything: Skip on the engine
     * step, and on the voice step when nothing can speak (#145, so an offline
     * first launch still gets into the app). Never in upgrader mode (#287).
     */
    val offersSkip: StateFlow<Boolean> = upgraderMode.map { !it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The permission steps an upgrader still needs, from [startUpgrade]. */
    private var upgradeMissing: Set<OnboardingStep> = emptySet()

    /** Called as an upgrader's setup ends ([upgradeComplete]): the intro stops opening by itself (#290). */
    private var onUpgradeComplete: () -> Unit = {}

    /** An upgrader's setup is done: the host shows "Update completed". */
    private val _upgradeComplete = MutableStateFlow(false)
    val upgradeComplete: StateFlow<Boolean> = _upgradeComplete.asStateFlow()

    /**
     * Enter upgrader mode at the engine step. [missing]: which of
     * [OnboardingStep.BackgroundUnrestricted], [OnboardingStep.NotificationPermission]
     * and [OnboardingStep.SystemDefault] the phone still lacks; the others are
     * skipped. [onComplete] runs as setup ends, just before [upgradeComplete]
     * (the host clears the intro's due flag there). Again on a second entry
     * (the notification tapped later): back to the engine step. [resume]: the
     * app was killed mid-setup (#390), so back to the step it was on ([resume]).
     */
    fun startUpgrade(missing: Set<OnboardingStep>, onComplete: () -> Unit, resume: Boolean = false) {
        upgradeMissing = missing intersect PERMISSION_STEPS.toSet()
        onUpgradeComplete = onComplete
        completingUpgrade = false
        _upgradeComplete.value = false
        _withoutVoice.value = false
        setupOver = false
        // Last in both: UpgradeFlow shows setup once [upgrading], which must find
        // its step already there, never Welcome (#308 L15).
        val from = unresumed
        if (resume && from != null) {
            viewModelScope.launch {
                resume(from)
                upgraderMode.value = true
            }
        } else {
            unresumed = null
            _step.value = OnboardingStep.EnginePick
            upgraderMode.value = true
        }
    }

    /**
     * The permission step after [step] (the voice step, or an upgrader's
     * downloads, comes before them all), or null when setup is done: every
     * one for a new user (the system-voice step's Finish ends it), only the
     * missing ones for an upgrader.
     */
    private fun permissionStepAfter(step: OnboardingStep): OnboardingStep? {
        val rest = PERMISSION_STEPS.drop(PERMISSION_STEPS.indexOf(step) + 1)
        return if (upgrader) rest.firstOrNull { it in upgradeMissing } else rest.firstOrNull()
    }

    /**
     * The permission step Back returns to from [step]: the previous one shown
     * (an upgrader's missing ones; below Android 13 the notification step
     * moves straight on, so never that one), else null for the step before
     * them ([backBeforePermissions]).
     */
    private fun permissionStepBefore(step: OnboardingStep): OnboardingStep? =
        PERMISSION_STEPS.take(PERMISSION_STEPS.indexOf(step)).lastOrNull {
            (!upgrader || it in upgradeMissing) && (it != OnboardingStep.NotificationPermission || asksNotifications)
        }

    /**
     * Move on from [step] to the next permission step, or end an upgrader's
     * setup. The system-engine step waits for [showsSystemEngineStep] when a
     * screen reader is on (q27).
     */
    private fun goPast(step: OnboardingStep) {
        val next = permissionStepAfter(step)
        when {
            next == OnboardingStep.SystemDefault && screenReaderOn() -> systemEngineStepOrEnd()
            next != null -> _step.value = next
            upgrader -> completeUpgrade()
        }
    }

    /**
     * Max, 2026-12-06 (q27): a screen-reader user sees the system-engine step
     * only with an on-device voice that can speak ([onDeviceVoiceInstalled]).
     * Marmalade as the system engine with nothing to speak with leaves their
     * screen reader silent, with no way back without sighted help (battery
     * B5, U1). Without one, setup ends here as the step's Finish would end it
     * ([setupDone]; an upgrader's [upgradeComplete]). Without a screen reader
     * the step always shows (q3, 2026-12-05: a cloud voice may come right
     * after setup), and so it is asked as the step would show, not earlier.
     */
    private fun systemEngineStepOrEnd() {
        // A double tap on the step before would decide twice.
        if (decidingSystemEngineStep) return
        decidingSystemEngineStep = true
        val from = _step.value
        viewModelScope.launch {
            try {
                val voice = onDeviceVoiceInstalled()
                // The user may have gone Back while the disk was checked.
                if (_step.value != from) return@launch
                Log.i(TAG, "system-engine step: screen reader on, on-device voice=$voice")
                when {
                    voice -> _step.value = OnboardingStep.SystemDefault
                    upgrader -> completeUpgrade()
                    finish() -> _setupDone.value = true
                    // finish() refuses (no alias, not withoutVoice): can't happen on
                    // these paths, but the step keeps setup reachable if it did.
                    else -> _step.value = OnboardingStep.SystemDefault
                }
            } finally {
                decidingSystemEngineStep = false
            }
        }
    }

    /** [systemEngineStepOrEnd] is checking the disk. Main-thread only. */
    private var decidingSystemEngineStep = false

    /**
     * A downloaded voice that can speak: one the voice step would list
     * ([pickableVoices] over the disk). Cloud voices don't count (q27: an
     * offline voice), and the probe leaves the cloud engine out.
     */
    private suspend fun onDeviceVoiceInstalled(): Boolean =
        voiceDao.getAll().first()
            .pickableVoices(probeInstalledVoiceAssets(installer, anyCloudKeySet = false), showDeveloper = false)
            .isNotEmpty()

    /**
     * A new user's setup ended without the system-engine step (q27): the host
     * leaves setup as after that step's Finish ([finishSetup] true).
     */
    private val _setupDone = MutableStateFlow(false)
    val setupDone: StateFlow<Boolean> = _setupDone.asStateFlow()

    /**
     * The system-voice step's Finish: true when the host should leave setup
     * now ([finish] flipped onboarded). An upgrader's setup ends through
     * [upgradeComplete] instead, so the host shows "Update completed".
     */
    fun finishSetup(): Boolean {
        if (!upgrader) return finish()
        completeUpgrade()
        return false
    }

    /**
     * The upgrader is through: onboarded (they were, unless 1.3.x setup was
     * left unfinished), the primary self-healed like [finish]. Unlike
     * [finish], no alias is required: an upgrader may have had none. Reached
     * only past the downloads, so with the new engine installed (#287, #290).
     *
     * The voices-changed card's record goes here too, with the intro flag
     * ([onUpgradeComplete]): the flow explains the 2.0.0 upgrade's moves, so
     * the card never shows for them (Max, 2026-11-28), even if the app is
     * closed on "Update completed" before its Next (which clears it as well,
     * #287), when the intro is no longer due to bring the flow back.
     */
    private fun completeUpgrade() {
        // Once: a second Continue tap on the downloads would run it again.
        if (completingUpgrade) return
        completingUpgrade = true
        viewModelScope.launch {
            primaryAliases.settle()
            settings.setOnboarded(true)
            settings.clearRetiredVoiceMoves()
            onUpgradeComplete()
            _upgradeComplete.value = true
            // An upgrader has no voice step and needs no alias: a later entry
            // (startUpgrade again) needs none of them either.
            endSetup()
        }
    }

    /** [completeUpgrade] has run since [startUpgrade]. Main-thread only. */
    private var completingUpgrade = false

    /**
     * Move back: the on-screen Back buttons and system Back (#148) alike. The
     * Welcome step is the back-stop — no-op when already there (system Back
     * leaves the app there instead). The progress step has no Back button and
     * stays put while anything downloads: going back would leave the
     * downloads running behind a picker that could start them again.
     */
    fun back() {
        stopPreview()
        _step.value = when (_step.value) {
            OnboardingStep.Welcome -> OnboardingStep.Welcome
            OnboardingStep.EnginePick -> OnboardingStep.Welcome
            OnboardingStep.Installing -> if (_selectedEngineIds.value.any { _installStates.value[it]?.inFlight == true }) {
                OnboardingStep.Installing
            } else {
                OnboardingStep.EnginePick
            }
            OnboardingStep.ChooseVoice -> voiceStepFrom
            OnboardingStep.BackgroundUnrestricted,
            OnboardingStep.NotificationPermission,
            OnboardingStep.SystemDefault,
            -> permissionStepBefore(_step.value) ?: backBeforePermissions()
        }
    }

    /**
     * Back from the first permission step: an upgrader's downloads (they have
     * no voice step, #290); to where the user skipped from (they may download
     * after all); else the voice step.
     */
    private fun backBeforePermissions(): OnboardingStep = when {
        upgrader -> OnboardingStep.Installing
        _withoutVoice.value -> {
            _withoutVoice.value = false
            leftWithoutVoiceFrom
        }
        else -> OnboardingStep.ChooseVoice
    }

    /**
     * The step the voice step was reached from, for Back: the downloads, or
     * the engine picker when Skip found a voice already on disk (its progress
     * step would list rows that never start, with Continue off).
     */
    private var voiceStepFrom = saved?.voiceStepFrom ?: OnboardingStep.Installing

    private val InstallState.inFlight: Boolean
        get() = this is InstallState.Downloading || this is InstallState.Extracting

    /**
     * Kick off installs for every currently-selected engine.
     *
     * - Each engine's install runs in its own coroutine on
     *   `viewModelScope`, so failures isolated to one engine don't block
     *   the others.
     * - State updates flow through the per-engine StateFlow plus our local
     *   [_installStates] map (the UI reads the latter so it can render the
     *   full list at once).
     *
     * If no engines are selected, this is a no-op — the user reaches the
     * "Continue" affordance immediately on the next step. Also a no-op until
     * [probeDone]: the selection isn't final before the verdict.
     */
    fun installSelected() {
        // The verdict still has to tick the recommended engine (issue #76).
        // The screen disables the button until then; this holds if it doesn't.
        if (!_probeDone.value) return
        _step.value = OnboardingStep.Installing
        val toInstall = _selectedEngineIds.value.toList()
        if (toInstall.isEmpty()) return

        for (name in toInstall) startInstall(name)
    }

    /**
     * Setup goes on with no voice (#145, Max 2026-11-04): the user skipped
     * the downloads with nothing on disk (offline at first launch, or
     * bringing settings and models over from another phone first), or every
     * download failed. [finish] then completes without an alias, and the app
     * opens on the Engines tab.
     */
    private val _withoutVoice = MutableStateFlow(saved?.withoutVoiceFrom != null)
    val withoutVoice: StateFlow<Boolean> = _withoutVoice.asStateFlow()

    /** Where [continueWithoutVoice] left from, for Back on the battery step. */
    private var leftWithoutVoiceFrom = saved?.withoutVoiceFrom ?: OnboardingStep.ChooseVoice

    /**
     * Automatic updates on Wi-Fi (#270, Max 2026-11-28: offered on the engine
     * step as well as in Settings): the same setting, off by default.
     */
    val autoUpdateOnWifi: StateFlow<Boolean> = settings.autoUpdateOnWifi
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setAutoUpdateOnWifi(on: Boolean) {
        viewModelScope.launch { settings.setAutoUpdateOnWifi(on) }
    }

    /**
     * Skip engine installation entirely: download nothing (regardless of
     * what's pre-selected). Offered to a new user (#145). With a voice already on
     * disk (setup run again) the voice step lists it; with none, setup goes on without a voice
     * ([continueWithoutVoice]). Engines can always be installed later from
     * the Engines tab. Not for an upgrader ([offersSkip], #287).
     */
    fun skipEngineInstall() {
        if (upgrader) return
        // One disk check at a time: a double tap would otherwise run two.
        if (skipping) return
        skipping = true
        viewModelScope.launch {
            try {
                val onDisk = probeInstalledVoiceAssets(installer, anyCloudKeySet = false).engines.isNotEmpty()
                // The user may have moved on (Back, Install) while the disk was checked.
                if (_step.value != OnboardingStep.EnginePick) return@launch
                if (onDisk) {
                    voiceStepFrom = OnboardingStep.EnginePick
                    _step.value = OnboardingStep.ChooseVoice
                } else {
                    continueWithoutVoice()
                }
            } finally {
                skipping = false
            }
        }
    }

    /** A [skipEngineInstall] disk check is running. Main-thread only. */
    private var skipping = false

    /**
     * Go on to the battery step with no voice ([withoutVoice]): from the
     * engine step's Skip, or the voice step's when nothing can speak. Not for
     * an upgrader ([offersSkip], #287).
     */
    fun continueWithoutVoice() {
        if (upgrader) return
        // Already past (a second tap while the step leaves): keep where it left from.
        if (_step.value in PERMISSION_STEPS || _upgradeComplete.value) return
        stopPreview()
        leftWithoutVoiceFrom = _step.value
        _withoutVoice.value = true
        goPast(_step.value)
    }

    /**
     * Cancel on a row of the progress step (#346 q15, Max 2026-12-05): the
     * Engines tab's cancel ([EngineInstaller.cancelInstall], which deletes the
     * partial download), and the engine leaves the selection as if it had
     * never been picked. With no row left the step goes back to the engine
     * picker, to pick again or Skip.
     */
    fun cancelInstall(engineName: String) {
        // Ends the run here and now: a run still checking the disk never
        // starts its download (the installer only sees a cancel made after
        // its install began), and a running one writes no more rows.
        installRuns[engineName] = (installRuns[engineName] ?: 0) + 1
        viewModelScope.launch {
            installer.cancelInstall(engineName)
            _selectedEngineIds.update { it - engineName }
            if (_step.value == OnboardingStep.Installing && _selectedEngineIds.value.isEmpty()) {
                _step.value = OnboardingStep.EnginePick
            }
        }
    }

    /**
     * Retry an install that failed on the progress screen. Reuses the
     * existing [installSelected] machinery but for a single engine.
     */
    fun retry(engineName: String) = startInstall(engineName)

    /**
     * Each engine's latest install run (#150). The installer publishes Failed
     * before `install` returns, so Retry can start a new run while the failed
     * one is still finishing; only the latest run writes the row, or the old
     * Failed would land over the retry's download. Main-thread only.
     */
    private val installRuns = mutableMapOf<String, Int>()

    private fun startInstall(engineName: String) {
        val run = (installRuns[engineName] ?: 0) + 1
        installRuns[engineName] = run
        updateInstallState(engineName, InstallState.Downloading(0L, 0L, ""))
        viewModelScope.launch { runInstall(engineName, run) }
    }

    /** Show the install of [engineName] that is already running, until it settles or the user retries or cancels. */
    private fun follow(engineName: String) {
        val run = (installRuns[engineName] ?: 0) + 1
        installRuns[engineName] = run
        viewModelScope.launch {
            installer.state(engineName).transformWhile { emit(it); it.inFlight }
                .collect { if (installRuns[engineName] == run) updateInstallState(engineName, it) }
        }
    }

    /**
     * Drive the installer and mirror every state transition (Downloading,
     * Extracting, Installed/Failed) into [_installStates] so the
     * onboarding progress UI never freezes mid-install. The `onProgress`
     * callback that `installer.install` accepts only fires for Downloading
     * updates — subscribing to the installer's state flow is the only way
     * the Extracting phase reaches the UI.
     *
     * The `result.fold` block at the end is kept as a defensive fallback
     * for the (rare) case where the state-flow collector gets cancelled
     * before the final emission lands.
     */
    private suspend fun runInstall(engineName: String, run: Int) {
        fun show(state: InstallState) {
            if (installRuns[engineName] == run) updateInstallState(engineName, state)
        }
        // Skip the download if the engine is already installed (setup run
        // again).
        if (installer.verify(engineName) is InstallState.Installed) {
            show(InstallState.Installed)
            return
        }
        // Cancelled while the disk was checked (#346 q15).
        if (installRuns[engineName] != run) return
        // Not the value it holds now: that's from before this install (a
        // retried row's old Failed stays in the installer until a new install
        // replaces it, #144), and would put Retry back under the user's finger.
        // UNDISPATCHED subscribes before `install` starts, so the dropped value
        // is that old one. A plain launch can be queued behind this coroutine
        // (it is when the dispatcher runs unconfined, as in tests) and then
        // drop the install's own first state instead (#178).
        val stateJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            installer.state(engineName).drop(1).collect { s -> show(s) }
        }
        // For the language it was recommended for: a pack-based engine then
        // fetches that language's pack (Chinese gets chaowen, #173).
        val language = _recommendation.value?.installLanguageOf(engineName)
        val result = installer.install(engineName, language) { /* state flow handles updates */ }
        show(installOutcome(result, installer.state(engineName).value))
        stateJob.cancel()
    }

    /**
     * "Remove download" on a failed row: delete the partial archive the failed
     * install kept for resume. The row stays Failed (Retry still offered, and
     * Continue stays enabled) — only the leftover-bytes count drops to zero,
     * which hides the button.
     */
    fun removeDownload(engineName: String) {
        viewModelScope.launch {
            installer.discardDownload(engineName).onSuccess {
                _installStates.update { current ->
                    val failed = current[engineName] as? InstallState.Failed
                        ?: return@update current
                    current + (engineName to failed.copy(partialDownloadBytes = 0L))
                }
            }
        }
    }

    // -- ChooseVoice step state (#87) -------------------------------------------

    /**
     * True once at least one alias exists in the DB. Checked inside [finish],
     * so the gate can't be bypassed by a stale UI snapshot.
     */
    val aliasCreated: StateFlow<Boolean> = aliasDao.getAll()
        .map { it.isNotEmpty() }
        .stateIn(
            scope = setupScope,
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    /**
     * What is on disk, probed by [prepareVoiceStep] when the voice step opens
     * (every install has settled by then); null until that first probe, so
     * the step doesn't flash its empty state. Room is seeded with every
     * catalog voice and [VoiceMeta.isInstalled] is never flipped in
     * production, so this is the only honest "can it speak" signal, the same
     * one the alias editor uses.
     */
    private val _installedAssets = MutableStateFlow<InstalledVoiceAssets?>(null)

    /**
     * The voice step's list: voices that will actually synthesize (on disk,
     * a VITS voice with its own pack; released only, matching the engine
     * cards), grouped and ordered by [firstVoiceGroups]. Null until
     * [prepareVoiceStep] has probed the disk; empty when nothing can speak.
     */
    val voiceGroups: StateFlow<List<VoiceGroup>?> =
        combine(voiceDao.getAll(), _installedAssets, _recommendation) { all, assets, recommendation ->
            assets ?: return@combine null
            val downloaded = recommendation?.engines.orEmpty()
                .filter { it in assets.engines }
            firstVoiceGroups(
                voices = all.pickableVoices(assets, showDeveloper = false),
                engineOrder = downloaded + preferredEngine(assets, recommendation) +
                    EngineCatalog.visibleTo(showDeveloper = false).map { it.name },
                languages = _userLanguages.value,
                recommendedEngines = recommendation?.engines?.toSet()
                    ?: EngineCatalog.all.filter { it.isRecommended }.map { it.name }.toSet(),
            )
        }.stateIn(
            scope = setupScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    /** The voice the user tapped, or null to take the step's default. */
    private val _pickedVoiceId = MutableStateFlow(saved?.pickedVoiceId)

    /**
     * The voice "Use …" will save: the user's pick while it is still listed,
     * else the default voice ([defaultVoice]). Null only with nothing to pick.
     */
    val selectedVoice: StateFlow<VoiceMeta?> =
        combine(_pickedVoiceId, voiceGroups) { picked, groups ->
            val listed = groups.orEmpty().flatMap { it.voices }
            listed.firstOrNull { it.id == picked } ?: groups.orEmpty().defaultVoice()
        }.stateIn(
            scope = setupScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    /**
     * Probe the disk for [voiceGroups]. Called by the voice step each time it
     * opens (again after Back to the downloads and Continue, keeping the
     * user's pick while it is still listed).
     */
    fun prepareVoiceStep() {
        viewModelScope.launch {
            // Cloud stays out: onboarding offers catalog engines only, and a
            // new user has no provider key anyway.
            _installedAssets.value =
                probeInstalledVoiceAssets(installer, anyCloudKeySet = false)
        }
    }

    /** Tapping a row picks its voice. It doesn't stop a sample that is playing. */
    fun pickVoice(voiceId: String) {
        _pickedVoiceId.value = voiceId
    }

    private val previewer = VoicePreviewer(player, viewModelScope)
    val previewState: StateFlow<PreviewState> = previewer.state

    /**
     * Play/stop a row's sample (#86's previewer: one at a time, through
     * MarmaladeSynthService). Every voice here is on-device, so no cloud
     * guard is needed. Hearing a voice never picks it.
     */
    fun togglePreview(voice: VoiceMeta, phrase: String = PreviewLines.lineFor(voice)) {
        previewer.toggle(voice, phrase)
    }

    fun stopPreview() {
        previewer.stop()
    }

    /** Guards [useVoice] against a double tap saving two aliases. */
    private var savingVoice = false

    /**
     * Give the selected voice to its engine's alias and make that its
     * language's primary. The download made the alias (#357), named after
     * the engine's first voice; it takes this voice and its name while
     * nobody has touched it, and an alias the user made or changed stays as
     * it is, with a new one made beside it ([EngineAliasRepository.pick],
     * #365 M1). Back, then Use again, edits the same alias.
     *
     * Then the battery step, on every path. Before #87, "Use defaults"
     * skipped it and "Save and continue" didn't; with one path left, everyone
     * gets the (skippable) battery ask, because long reads with the screen
     * off are what it protects. The notification ask follows it, as before.
     */
    fun useVoice() {
        val voice = selectedVoice.value ?: return
        if (savingVoice) return
        savingVoice = true
        stopPreview()
        viewModelScope.launch {
            try {
                val alias = engineAliases.pick(voice)
                // Primary of its own language; another language's stays (#319).
                primaryAliases.make(alias.id, primaryAliases.languageOf(alias))
                _withoutVoice.value = false
                goPast(OnboardingStep.ChooseVoice)
            } finally {
                savingVoice = false
            }
        }
    }

    /**
     * P-J — advance from the BackgroundUnrestricted step to the
     * NotificationPermission step. Called by both "Continue" (after grant)
     * and "Skip" — the onboarding flow doesn't fail if the user declines,
     * just leaves a less-reliable run.
     */
    fun advancePastBackground() {
        if (_step.value == OnboardingStep.BackgroundUnrestricted) goPast(OnboardingStep.BackgroundUnrestricted)
    }

    /**
     * Advance from the NotificationPermission step to SystemDefault.
     * Driven by "Allow" (after grant), "Skip", and the auto-skip on
     * Android 12 and below. Declining never blocks onboarding.
     */
    fun advancePastNotifications() {
        if (_step.value == OnboardingStep.NotificationPermission) goPast(OnboardingStep.NotificationPermission)
    }

    /**
     * Mark onboarding complete and move out of the wizard.
     *
     * Gated on [aliasCreated]: refuses to flip the onboarded flag if no
     * alias has been saved yet, unless setup goes on [withoutVoice] (#145):
     * then there is nothing to make an alias of, and no primary is set
     * (every screen copes with none). Also self-heals the primary pointer — if
     * an alias exists but no primary is set (existing user, sideloaded
     * DB, etc.), the first alias whose voice speaks is auto-promoted to
     * primary before flipping onboarded ([PrimaryAliasRepository.settle]).
     *
     * @return true if onboarded was flipped, false if blocked by the
     *   "must create at least one alias" gate.
     */
    fun finish(): Boolean {
        if (!aliasCreated.value && !_withoutVoice.value) return false
        viewModelScope.launch {
            // Self-heal: if there's no primary set but at least one alias
            // exists, auto-promote the first one that speaks.
            primaryAliases.settle()
            settings.setOnboarded(true)
            endSetup()
        }
        return true
    }

    /**
     * The engine the voice step leads with after the installed recommended
     * downloads, unless another installed engine speaks the user's language
     * and this one doesn't ([firstVoiceGroups]): the downloadable engine
     * this device's speed check picked for English (issue #19: Pocket on
     * most phones), then the first installed. "Installed" is what
     * [prepareVoiceStep] found on disk.
     */
    private fun preferredEngine(
        assets: InstalledVoiceAssets,
        recommendation: LocaleRecommendation?,
    ): String {
        val installedEngines = EngineCatalog.visibleTo(showDeveloper = false)
            .map { it.name }
            .filter { it in assets.engines }
        val recommended = recommendation?.speed?.recommended
        return installedEngines.firstOrNull { it == recommended }
            ?: installedEngines.firstOrNull()
            ?: PocketVoiceCatalog.ENGINE
    }

    // -- going on after a process death (#390) ------------------------------------

    // Last in the class: [resume] reads the properties above, and
    // viewModelScope runs it straight away up to its first suspension.
    init {
        savedState.setSavedStateProvider(SavedSetup.KEY) { snapshot()?.toBundle() ?: Bundle() }
        if (saved != null && !saved.upgrader) {
            viewModelScope.launch {
                resume(saved)
                _resuming.value = false
            }
        }
    }

    /** What to save as the app leaves the screen; null once setup is done. */
    private fun snapshot(): SavedSetup? = if (setupOver) null else unresumed ?: SavedSetup(
        step = _step.value,
        upgrader = upgrader,
        selected = _selectedEngineIds.value,
        toggled = toggledByUser.toSet(),
        recommended = ticksFrom,
        voiceStepFrom = voiceStepFrom,
        withoutVoiceFrom = leftWithoutVoiceFrom.takeIf { _withoutVoice.value },
        pickedVoiceId = _pickedVoiceId.value,
    )

    /**
     * Go on where [from] left off, by what is on disk now: a download the
     * death cut off shows as failed, whose Retry picks up its partial file.
     * It never starts again by itself: nothing downloads without a tap. One
     * still running (Android dropped the screen but kept the process) shows
     * its progress.
     */
    private suspend fun resume(from: SavedSetup) {
        if (from.step != OnboardingStep.Welcome && from.step != OnboardingStep.EnginePick) {
            for (name in from.selected) {
                val state = installer.verify(name)
                when {
                    state.inFlight -> follow(name)
                    state is InstallState.Installed -> updateInstallState(name, state)
                    // Outdated too: its update was cut off, and Retry takes it.
                    else -> updateInstallState(name, installer.state(name).value as? InstallState.Failed ?: InstallState.Failed(reason = ""))
                }
            }
        }
        _step.value = resumedStep(from)
        unresumed = null
    }

    /**
     * [from]'s step while it still makes sense. The permission steps come
     * after a voice was installed: if none can speak any more, back to the
     * step before them, which says so. Unless setup went on [withoutVoice]:
     * then only a screen reader turned on meanwhile matters, whose user
     * doesn't get the system-engine step (q27, [systemEngineStepOrEnd]); the
     * step before it ends setup when they move on.
     */
    private suspend fun resumedStep(from: SavedSetup): OnboardingStep = when {
        from.step !in PERMISSION_STEPS || onDeviceVoiceInstalled() -> from.step
        from.upgrader -> OnboardingStep.Installing
        from.withoutVoiceFrom == null -> OnboardingStep.ChooseVoice
        from.step == OnboardingStep.SystemDefault && screenReaderOn() -> permissionStepBefore(from.step) ?: from.step
        else -> from.step
    }

    override fun onCleared() {
        super.onCleared()
        stopPreview()
    }

    private fun updateInstallState(engineName: String, state: InstallState) {
        _installStates.update { current -> current + (engineName to state) }
    }
}

/**
 * The row state an install [result] settles on. A failure prefers the
 * installer's own [InstallState.Failed] ([live], published before `install`
 * returns) because it carries the failure kind the screen localizes and the
 * partial-download size behind "Remove download"; the exception is the
 * fallback. A blank reason makes the screen use its generic failure string.
 * A cancelled install (#131) settles on [live], the disk state.
 */
internal fun installOutcome(result: Result<Unit>, live: InstallState): InstallState =
    result.fold(
        onSuccess = { InstallState.Installed },
        onFailure = { err ->
            when {
                err is InstallCancelledException -> live
                live is InstallState.Failed -> live
                else -> InstallState.Failed.from(err, "")
            }
        },
    )

/**
 * The progress step's Continue is on: every row settled (Installed or Failed),
 * or none was selected. An upgrader ([needsAnInstall], #290) also needs one
 * row Installed: their setup goes on from here to "Update completed", which
 * comes only with the new engine (#287); with every download failed, Retry or
 * Back.
 */
internal fun installingCanContinue(rows: List<InstallState?>, needsAnInstall: Boolean): Boolean {
    val settled = rows.all { it is InstallState.Installed || it is InstallState.Failed }
    return settled && (!needsAnInstall || rows.any { it is InstallState.Installed })
}
