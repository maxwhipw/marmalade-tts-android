package app.marmalade.tts.ui.screen

import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.R
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.audio.SynthesizerException
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.di.IoDispatcher
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.ui.components.Persona
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   SpeakScreen
//     │
//     ├── text state ◄────── SpeakViewModel.text  (MutableStateFlow)
//     ├── current voice ◄─── SpeakViewModel.currentVoice
//     │                          ▲
//     │                          │ combine(id, voices) { voices.firstOrNull(...) }
//     │                          │
//     │            SettingsRepository.defaultVoiceId  +  VoiceMetaDao.getAll()
//     │
//     │   (combining the two flows means once the seed lands and getAll()
//     │    re-emits, the lookup re-runs — no stale null past initial seed)
//     │
//     ├── playback ◄──────── SpeakViewModel.playbackState
//     │                          ▲
//     │                          │
//     │                  Synthesizer.speak(text, voiceId, speed, effect)
//     │
//     ├── aliases   ◄──────── SpeakViewModel.aliases (VoiceAliasDao.getAll)
//     ├── activeAlias ◄────── SpeakViewModel.activeAlias
//     │                          ▲
//     │                          │ set by applyAlias(id); also auto-set on
//     │                          │ VM init from PrimaryAliasRepository so
//     │                          │ effects/speed configured on the primary
//     │                          │ alias fire on first Speak. Cleared when
//     │                          │ defaultVoiceId emits a value that doesn't
//     │                          │ match the voice we last applied (manual
//     │                          │ voice pick wins over auto-applied primary).
//     │
//     ├── (effect)  ◄──────── the active alias's effectId, resolved to its
//     │                       chain on every speak() (#437)
//     ├── currentSpeed  ◄──── SpeakViewModel.currentSpeed  (set by applyAlias;
//     │                       passed through to Synthesizer on speak())
//     │
//     └── actions ──► onTextChanged / speak() / cancel() / applyAlias(id)
// -----------------------------------------------------------------------------

/** [SpeakViewModel]'s one read of which voices can't speak. */
private data class VoiceState(
    val emptyIds: Set<String> = emptySet(),
    /** The current voice's id and whether it can speak; null before the first read. */
    val current: Pair<String, Boolean>? = null,
)

/** Coarse UI state for the playback area on the Speak screen. */
sealed class PlaybackState {
    /** Nothing playing. Default. */
    object Idle : PlaybackState()

    /**
     * The user tapped Speak on a voice whose engine wasn't resident, so
     * the model is being paged in before synthesis can start.
     * [engineDisplayName] is the catalog name shown to the user
     * ("Pocket TTS", "VITS Marmalade").
     *
     * Only ever set from [SpeakViewModel.speak] — the background
     * pre-load that runs on voice change is invisible by design, since
     * the user didn't ask for anything and has nothing to wait for.
     */
    data class Loading(val engineDisplayName: String) : PlaybackState()

    /** Synthesis or playback is in flight. UI shows the speaking mascot. */
    object Speaking : PlaybackState()

    /** The voice's engine isn't installed. */
    object ModelMissing : PlaybackState()

    /**
     * Anything else — synth/JNI/audiotrack error. The UI shows [messageRes];
     * the engine's own (English, technical) detail goes to logcat only.
     */
    data class Error(@StringRes val messageRes: Int) : PlaybackState()
}

/**
 * ViewModel for [SpeakScreen].
 *
 * Holds the text field state, resolves the currently selected voice from
 * `SettingsRepository`, and routes the "Speak" button through [Synthesizer].
 *
 * The text field state lives here (not in the composable) so it survives
 * configuration changes — typing a paragraph and rotating shouldn't lose
 * the draft.
 *
 * `onCleared()` cancels any in-flight playback so leaving the app or
 * navigating away (resulting in ViewModel teardown) doesn't leave audio
 * playing in the background.
 */
@HiltViewModel
class SpeakViewModel @Inject constructor(
    private val synthesizer: SpeechPlayer,
    private val settings: SettingsRepository,
    private val voiceDao: VoiceMetaDao,
    private val aliasDao: VoiceAliasDao,
    private val primaryAliases: PrimaryAliasRepository,
    private val effectResolver: EffectResolver,
    private val voicePaths: VoicePathResolver,
    private val emptyVoiceCheck: EmptyVoiceCheck,
    private val engineAliasUpkeep: EngineAliasUpkeep,
    engineFiles: EngineFilesSignal,
    handPicked: HandPickedVoice,
    private val savedState: SavedStateHandle,
    @IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    /**
     * What the user typed. Kept in the saved state too ([MAX_SAVED_TEXT]), so
     * it is back when Android closed the app in the background (#449 8-11).
     */
    private val _text = MutableStateFlow(savedState[SAVED_TEXT] ?: "")
    val text: StateFlow<String> = _text.asStateFlow()

    private val _playbackState = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    /**
     * The voice ID we most recently applied via [applyAlias]. When the
     * observed `defaultVoiceId` diverges from this (the user manually
     * picked a different voice), [activeAlias] clears — the alias chip
     * stops looking "applied".
     *
     * `null` means "no alias has been applied since launch" — every
     * defaultVoiceId emission in that state is treated as a manual pick
     * and so doesn't clear anything (since there's nothing to clear).
     */
    @Volatile
    private var expectedAliasVoiceId: String? = null

    /**
     * The stored voice from before [applyAlias] changed it, until the change
     * comes back: that late answer isn't a manual pick (#449 8-3).
     */
    private var replacedVoiceId: String? = null

    private val _activeAlias = MutableStateFlow<String?>(null)
    val activeAlias: StateFlow<String?> = _activeAlias.asStateFlow()

    /**
     * The active alias's effect, null for none. Only its id: [speak] resolves
     * the chain each time ([EffectResolver]), as an effect edited or deleted
     * on the Effects tab changes no alias row (#437). Main-thread only, like
     * the rest of the alias snapshot.
     */
    private var currentEffectId: String? = null

    /**
     * Speed multiplier currently associated with the active alias. Defaults
     * to 1.0 (native pace); applyAlias(...) writes to it; speak() passes
     * it through to [SpeechPlayer]. Resets to 1.0 when the user picks a
     * voice manually (alias chip clears).
     *
     * v0.1 has no Speak-screen speed slider — alias application is the only
     * way to set this. The chip subtitle ("Bella · 1.0×") reads from the
     * alias row, not this StateFlow, so no UI binding is needed.
     */
    private val _currentSpeed = MutableStateFlow(1.0f)
    val currentSpeed: StateFlow<Float> = _currentSpeed.asStateFlow()

    /**
     * Phonemization language carried over from the active alias's
     * [app.marmalade.tts.data.db.VoiceAlias.phonemizationLanguage]. Null
     * = the voice's own language; no engine reads it since #235.
     * Cleared on manual voice change.
     */
    private val _currentPhonemizationLanguage = MutableStateFlow<String?>(null)
    val currentPhonemizationLanguage: StateFlow<String?> = _currentPhonemizationLanguage.asStateFlow()

    /**
     * The active alias's pause between sentences, ms (0 = Natural); cleared on
     * manual voice change. Main-thread only, like the rest of the alias snapshot.
     */
    private var currentSentencePauseMs: Int = 0

    /**
     * The voice the user has chosen as default. Composed from two flows so
     * the lookup re-runs both when the user picks a different voice AND
     * when the underlying voice catalog changes (e.g. the first-launch
     * seed lands after the VM was already constructed — see Blocker #2 in
     * the v0.1 whole-project review).
     *
     * Emits `null` only transiently — before either upstream has emitted,
     * or if the persisted ID points at a voice that isn't (yet) in the
     * catalog. Once the seed lands, `voiceDao.getAll()` re-emits and the
     * combine resolves a non-null value.
     *
     * The `onEach` side effect on `defaultVoiceId` (applied BEFORE the
     * combine so it only fires on id changes, not catalog refreshes)
     * breaks out of the alias chip selection when the user picks a voice
     * manually: if a new defaultVoiceId arrives that doesn't match what
     * applyAlias most recently set, activeAlias clears.
     */
    val currentVoice: StateFlow<VoiceMeta?> = combine(
        settings.defaultVoiceId.onEach { id ->
            // Unstick a stale ModelMissing/Error verdict from a PREVIOUS engine
            // when the selected voice changes. A failed speak() on an
            // uninstalled engine sets ModelMissing (disables Speak + shows the
            // "Tap to install <engine>" banner); switching to a different
            // (installed) engine — via an alias chip or a manual pick, both of
            // which change defaultVoiceId — must clear it, or the banner re-renders
            // with the NEW engine's name and falsely claims an installed engine is
            // missing (observed: pick uninstalled Kitten Nano, then switch to
            // installed Pocket → "Tap to install Pocket TTS" + Speak stuck disabled).
            // Mirrors onTextChanged's retry-intent reset.
            val ps = _playbackState.value
            if (ps is PlaybackState.ModelMissing || ps is PlaybackState.Error) {
                _playbackState.value = PlaybackState.Idle
            }
            val expected = expectedAliasVoiceId
            if (id == expected) {
                replacedVoiceId = null
            } else if (expected != null && id != replacedVoiceId) {
                // Manual voice change — drop everything the alias set up so
                // the next speak() doesn't smuggle stale effect/speed onto a
                // voice the user just hand-picked.
                dropAlias()
            }
        },
        voiceDao.getAll(),
    ) { id, voices ->
        voices.firstOrNull { it.id == id }
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    /** Room's alias list; null until its first answer. */
    private val storedAliases: StateFlow<List<VoiceAlias>?> = aliasDao.getAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    /**
     * Saved aliases, observed from Room. Used by the chip row on the
     * Speak screen so adding/editing/deleting an alias on the Alias
     * screen reflects here without an explicit refresh signal.
     */
    val aliases: StateFlow<List<VoiceAlias>> = storedAliases
        .map { it.orEmpty() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /** Bumped by [onScreenEntered]: an engine deleted elsewhere ticks no signal. */
    private val diskChecks = MutableStateFlow(0)

    /** When the voices' disk state is re-read: screen entry and every install. */
    private val voiceChecks = combine(diskChecks, engineFiles.changes) { a, b -> a to b }

    /**
     * What can't speak here ([EmptyVoiceCheck]), read in one pass on [io] so
     * the sheet and the row never judge from different moments:
     * [VoiceState.emptyIds], the aliases whose voice can't speak (#346 q14:
     * their rows in the sheet can't be picked, and an active one hands over
     * to the main alias), and [VoiceState.current], whether [currentVoice]
     * can (#364), keyed by its id so a verdict on the previous voice is never
     * read as this one's.
     */
    private val voiceState: StateFlow<VoiceState> =
        combine(aliases, currentVoice, voiceChecks) { rows, voice, _ ->
            VoiceState(
                emptyIds = rows.filter { emptyVoiceCheck.of(it.voiceId) != null }.mapTo(HashSet()) { it.id },
                current = voice?.let { it.id to (emptyVoiceCheck.of(it.id) == null) },
            )
        }
            .flowOn(io)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VoiceState())

    private val emptyIds: Flow<Set<String>> = voiceState.map { it.emptyIds }.distinctUntilChanged()

    /** Every saved persona, in the order the alias screen shows them. */
    val personas: StateFlow<List<Persona>> =
        combine(aliases, primaryAliases.primaries, emptyIds) { rows, primaries, empty ->
            rows.map { alias ->
                val path = voicePaths.resolve(alias.voiceId, alias.engine)
                Persona(
                    id = alias.id,
                    name = alias.name,
                    subtitle = path.summary,
                    isCloud = path.isCloud,
                    isPrimary = alias.id in primaries.ids,
                    hasVoice = alias.id !in empty,
                )
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * What the current-voice row shows.
     *
     * Null only during the first frame, before either flow has produced
     * anything. When the user has hand-picked a voice rather than applying
     * a persona there is no alias to name, so the voice stands in for one —
     * the row must always say what will be heard. A stand-in voice that
     * can't speak here (no alias, no engine: the stored default is still
     * English Pocket's Alba) has [Persona.hasVoice] false, and the screen
     * says "No voice" instead of naming it (#364, Max q14).
     */
    val currentPersona: StateFlow<Persona?> =
        combine(personas, activeAlias, currentVoice, voiceState) { list, active, voice, state ->
            list.firstOrNull { it.id == active }
                ?: voice?.let {
                    val path = voicePaths.resolve(it.id, it.engine)
                    Persona(
                        id = it.id,
                        name = it.displayName,
                        subtitle = path.collapsed,
                        isCloud = path.isCloud,
                        isPrimary = false,
                        // Unchecked yet: assume it speaks, so the row doesn't flash "No voice".
                        hasVoice = state.current?.takeIf { (id, _) -> id == it.id }?.second ?: true,
                    )
                }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        // v0.1.18: auto-apply the user's primary alias on first composition
        // so effects/speed configured on that alias actually take effect
        // when the user opens Speak. Previously the chip had to be tapped
        // manually for any alias-bound effect to fire, which made it look
        // like "voice effects don't work."
        //
        // Runs once per VM lifecycle (init). If the user manually picks a
        // different voice later, the onEach side effect on
        // `settings.defaultVoiceId` clears the alias + effect — that
        // override sticks until the next ViewModel construction.
        autoApplyPrimaryAlias()

        // alpha.10.M: re-sync the cached alias snapshot (voice/speed/
        // effect/phonemizationLanguage) when the underlying alias row
        // changes while it's still the active selection. Without this,
        // editing an alias on the Alias screen and returning to Speak
        // would run synthesis with the pre-edit values (chip says alias
        // is active but the cached StateFlows are stale).
        combine(_activeAlias, aliases) { active, rows ->
            if (active == null) null else rows.firstOrNull { it.id == active }
        }
            .onEach { fresh ->
                if (fresh != null) {
                    currentEffectId = fresh.effectId
                    _currentSpeed.value = fresh.speed
                    _currentPhonemizationLanguage.value = fresh.readingLanguage
                    currentSentencePauseMs = fresh.sentencePauseMs
                    // The edit may also have changed the alias's VOICE.
                    // Follow it (mirroring applyAlias) or the chip keeps
                    // claiming the alias while synthesis runs the pre-edit
                    // voice until the user re-taps the chip. Guarded on the
                    // catalog lookup like applyAlias's missing-voice branch,
                    // and expectedAliasVoiceId is set first so the
                    // defaultVoiceId emission isn't misread as a manual pick.
                    val expected = expectedAliasVoiceId
                    if (expected != null && fresh.voiceId != expected &&
                        voiceDao.findById(fresh.voiceId) != null
                    ) {
                        replacedVoiceId = expected
                        expectedAliasVoiceId = fresh.voiceId
                        settings.setDefaultVoiceId(fresh.voiceId)
                    }
                }
            }
            .launchIn(viewModelScope)

        // #449 8-3: a voice picked by hand, also when it's the one the alias
        // speaks with, which the stored voice doesn't show.
        handPicked.picks.drop(1)
            .onEach { dropAlias() }
            .launchIn(viewModelScope)

        // #438: the active alias was deleted on Aliases. Speak goes to the
        // alias it opens with, or drops the deleted one's settings when none
        // can speak. An engine's last alias is replaced by a fresh one (#357):
        // that is made first, or a cloud alias could step in for it.
        combine(_activeAlias, storedAliases) { active, rows -> active?.takeIf { rows != null && rows.none { it.id == active } } }
            .onEach { gone ->
                // The second: applied before the list had it.
                if (gone == null || aliasDao.findById(gone) != null) return@onEach
                engineAliasUpkeep.ensure()
                val empty = voiceState.value.emptyIds
                val next = openingAlias(empty)?.id
                if (next != null && next !in empty) applyAlias(next) else dropAlias()
            }
            .launchIn(viewModelScope)

        // #346 q14: an active alias whose voice went away (its engine deleted,
        // say), or a main alias opened with that has none, doesn't keep a
        // stale choice: Speak goes to the alias it opens with when that one
        // has a voice ([openingAlias]). With none that can, the alias is
        // dropped and the row names the voice, which Speak's install banner
        // explains.
        combine(_activeAlias, emptyIds) { active, empty -> active?.takeIf { it in empty }?.let { it to empty } }
            .onEach { stale ->
                val (id, empty) = stale ?: return@onEach
                val next = openingAlias(empty)?.id
                if (next != null && next != id && next !in empty) applyAlias(next) else dropAlias()
            }
            .launchIn(viewModelScope)

        // #364: the same for a hand-picked voice that can no longer speak (its
        // engine uninstalled): Speak goes to the alias it opens with when that
        // one can. With none that can, the row says "No voice".
        combine(_activeAlias, voiceState) { active, state ->
            state.emptyIds.takeIf { active == null && state.current?.second == false }
        }
            .onEach { empty ->
                if (empty == null) return@onEach
                openingAlias(empty)?.id?.takeIf { it !in empty }?.let(::applyAlias)
            }
            .launchIn(viewModelScope)

        // P-D: eagerly pre-load the engine that backs the current voice so a
        // subsequent Speak tap doesn't pay model-load + warmup as part of
        // TTFA. Fires whenever the selection changes (manual pick or alias
        // application). Synthesizer.preload swallows errors — ModelMissing
        // is fine here, it surfaces on the actual speak().
        currentVoice
            .onEach { voice ->
                if (voice != null) {
                    viewModelScope.launch {
                        val loaded = synthesizer.preload(voice.id)
                        // If the selected voice's engine IS present (preload
                        // succeeded), clear a stale ModelMissing left by an
                        // earlier failed speak on a now-installed engine.
                        // Only fires on voice CHANGE: the WhileSubscribed
                        // flows never actually restart (this VM's own
                        // launchIn collectors keep them permanently
                        // subscribed) and StateFlow dedups an unchanged
                        // voice — screen re-entry with the same voice goes
                        // through [onScreenEntered] instead.
                        if (loaded && _playbackState.value is PlaybackState.ModelMissing) {
                            _playbackState.value = PlaybackState.Idle
                        }
                    }
                }
            }
            .launchIn(viewModelScope)
    }

    /**
     * Called by the Speak screen every time it (re-)enters composition.
     * Re-probes the current voice's engine when the last speak() ended in
     * [PlaybackState.ModelMissing]: installing the engine from Settings →
     * Engines and navigating back doesn't change the voice, so no flow
     * re-emits — without this hook the "Tap to install" banner stayed
     * stuck (Speak disabled) until the user typed or switched voice.
     * Also re-reads which aliases have no voice (an engine deleted on the
     * Engines tab ticks no signal).
     */
    fun onScreenEntered() {
        diskChecks.value++
        if (_playbackState.value !is PlaybackState.ModelMissing) return
        val voice = currentVoice.value ?: return
        viewModelScope.launch {
            if (synthesizer.preload(voice.id) &&
                _playbackState.value is PlaybackState.ModelMissing
            ) {
                _playbackState.value = PlaybackState.Idle
            }
        }
    }

    /**
     * UI hook for the text field's onValueChange.
     *
     * Typing also unsticks a previous [PlaybackState.ModelMissing] or
     * [PlaybackState.Error] — those are "the last speak() failed" markers
     * that disable the Speak button, and a fresh edit signals the user
     * intends to retry (with hopefully the engine installed by now, or
     * a different sentence that avoids whatever error path). [Speaking]
     * is not reset — that's a mid-synthesis state where the result is
     * still in flight, so typing shouldn't yank the button out from under
     * the running coroutine.
     */
    fun onTextChanged(value: String) {
        _text.value = value
        savedState[SAVED_TEXT] = value.take(MAX_SAVED_TEXT)
        val state = _playbackState.value
        if (state is PlaybackState.ModelMissing || state is PlaybackState.Error) {
            _playbackState.value = PlaybackState.Idle
        }
    }

    /**
     * The alias Speak opens with: the main alias ([PrimaryAliases.main]), or,
     * when its voice can't speak ([empty]), the first primary whose voice can
     * (#346 q14: English's primary with its engine not downloaded shouldn't
     * stand in front of a Japanese one that speaks), else the first alias
     * whose voice can (#364: "No voice" only when no alias can speak; it also
     * covers an alias saved while Speak is open, whose primary may not be
     * settled when the alias list changes).
     */
    private suspend fun openingAlias(empty: Set<String>): VoiceAlias? {
        val primaries = primaryAliases.now()
        val main = primaries.main
        return main?.takeIf { it.id !in empty }
            ?: primaries.ordered.firstOrNull { it.id in primaries.ids && it.id !in empty }
            ?: primaries.ordered.firstOrNull { it.id !in empty }
            ?: main
    }

    /** No alias in play: the voice speaks dry, at 1.0×, with no pause. */
    private fun dropAlias() {
        _activeAlias.value = null
        currentEffectId = null
        _currentSpeed.value = 1.0f
        _currentPhonemizationLanguage.value = null
        currentSentencePauseMs = 0
        expectedAliasVoiceId = null
        replacedVoiceId = null
    }

    /**
     * Apply the phone language's primary alias ([PrimaryAliases.main]). No-op
     * if there is none, which is the case right after onboarding for users who
     * skipped the alias step. Logs (not throws) on misconfiguration so a
     * stale primary pointer never blocks the Speak screen from rendering.
     */
    private fun autoApplyPrimaryAlias() {
        viewModelScope.launch {
            val primary = primaryAliases.now().main?.id
            if (primary == null) {
                Log.d(TAG, "autoApplyPrimaryAlias: no primary set, leaving defaults")
                return@launch
            }
            applyAlias(primary)
        }
    }

    /**
     * Apply the alias with [id] (the UUID — display names are labels, not
     * identity, since the v10 re-key): switch voice, speed, and effect to
     * the alias's saved values, and mark it as the active alias for chip
     * highlighting.
     *
     * No-ops (with a warn-level log) if the alias isn't found. An engine
     * outside [EngineCatalog] logs a warning but continues.
     *
     * Voice changes go through [SettingsRepository.setDefaultVoiceId] so
     * the picker, the system-TTS callback path, and this screen all
     * agree on what's selected.
     */
    fun applyAlias(id: String) {
        viewModelScope.launch {
            val alias = aliasDao.findById(id)
            if (alias == null) {
                Log.w(TAG, "applyAlias($id): no alias with that id; ignoring")
                return@launch
            }

            // Warn only on truly unknown engines. EngineCatalog enumerates
            // every engine the app knows how to install; anything outside
            // that set is a stale alias from
            // a future build that downgraded, or junk we shouldn't trust.
            if (EngineCatalog.byName(alias.engine) == null) {
                Log.w(
                    TAG,
                    "applyAlias($id): engine '${alias.engine}' not in catalog; " +
                        "proceeding with voice/speed/effect only",
                )
            }

            val voice = voiceDao.findById(alias.voiceId)
            if (voice == null) {
                Log.w(
                    TAG,
                    "applyAlias($id): voiceId '${alias.voiceId}' not in catalog; " +
                        "skipping voice change",
                )
                // No voice change to predict, so seed `expectedAliasVoiceId`
                // with the *current* voice id. That way the next manual
                // voice change diverges and clears the chip — without this,
                // the chip would stay selected indefinitely (cosmetic in
                // v0.1's static catalog, but matters once engines become
                // dynamic and voices can disappear).
                expectedAliasVoiceId = currentVoice.value?.id
            } else {
                // Record the expected voice BEFORE persisting so the
                // upcoming defaultVoiceId emission isn't misread as a
                // manual voice pick.
                replacedVoiceId = settings.defaultVoiceId.first().takeIf { it != alias.voiceId }
                expectedAliasVoiceId = alias.voiceId
                settings.setDefaultVoiceId(alias.voiceId)
            }

            currentEffectId = alias.effectId
            _currentSpeed.value = alias.speed
            _currentPhonemizationLanguage.value = alias.readingLanguage
            currentSentencePauseMs = alias.sentencePauseMs
            _activeAlias.value = alias.id
        }
    }

    /**
     * Synthesize and play the current text with the current voice. No-op
     * when:
     *   - the text is blank / whitespace, or
     *   - playback is already in flight (state != Idle), or
     *   - no voice is currently resolved (race during initial load).
     */
    /**
     * Monotonic token for the latest speak/cancel. A superseded speak's
     * coroutine still completes (Synthesizer.speak returns success on
     * cancellation) and would otherwise write its terminal state over
     * whatever the newer action set — e.g. Stop-then-Speak: the stopped
     * coroutine's Idle flipped the button back to "Speak" mid-synthesis
     * and re-opened the [speak] guard for a second concurrent synthesis.
     * Main-thread only (UI callbacks + viewModelScope), so a plain var.
     */
    private var speakGeneration = 0L

    fun speak() {
        val currentText = _text.value
        if (currentText.isBlank()) return
        val state = _playbackState.value
        if (state is PlaybackState.Speaking || state is PlaybackState.Loading) return
        val voice = currentVoice.value ?: return
        val voiceId = voice.id
        // The button is off then; this guards a tap racing the check (#364).
        if (currentPersona.value?.hasVoice == false) return

        val effectId = currentEffectId
        val speed = _currentSpeed.value
        val language = _currentPhonemizationLanguage.value
        val sentencePauseMs = currentSentencePauseMs
        val generation = ++speakGeneration
        // A cold engine can take seconds to page in, all of it before the
        // first sample exists. Saying "Speaking…" through that is a lie the
        // user hears as a hang; naming the engine that's loading is the
        // honest version. Only on an explicit Speak tap — the background
        // pre-load on voice change stays silent.
        val warm = synthesizer.isWarm(voiceId)
        _playbackState.value =
            if (warm) PlaybackState.Speaking else PlaybackState.Loading(engineLabelFor(voice))
        viewModelScope.launch {
            try {
                if (!warm) {
                    // Returns when the model is resident (idempotent, and
                    // non-throwing). A false result means the engine isn't
                    // installed — we deliberately continue to speak()
                    // anyway so the failure surfaces as ModelMissing
                    // through the one mapping below rather than a second,
                    // divergent path.
                    synthesizer.preload(voiceId)
                    if (generation != speakGeneration) return@launch // superseded
                    _playbackState.value = PlaybackState.Speaking
                }
                val effectBlocks = effectResolver.blocksFor(effectId)
                if (generation != speakGeneration) return@launch // superseded
                val result = synthesizer.speak(currentText, voiceId, speed, effectBlocks, language, sentencePauseMs)
                if (generation != speakGeneration) return@launch // superseded
                _playbackState.value = result.fold(
                    onSuccess = { PlaybackState.Idle },
                    onFailure = { err ->
                        if (err !is SynthesizerException.ModelMissing) Log.w(TAG, "speak failed: ${err.message}", err)
                        when (err) {
                            is SynthesizerException.ModelMissing -> PlaybackState.ModelMissing
                            is SynthesizerException.SynthesisFailed ->
                                PlaybackState.Error(R.string.speak_error_synthesis_failed)
                            else -> PlaybackState.Error(R.string.speak_error_unknown)
                        }
                    },
                )
            } finally {
                // Backstop: if this coroutine dies without reaching the
                // fold above — e.g. a CancellationException escaping
                // synthesizer.preload or synthesizer.speak — the button
                // must not stay stuck on "Loading…" / "Speaking…".
                // Guarded on generation so a superseding speak/cancel's
                // state is never overwritten.
                val live = _playbackState.value
                if (generation == speakGeneration &&
                    (live is PlaybackState.Speaking || live is PlaybackState.Loading)
                ) {
                    _playbackState.value = PlaybackState.Idle
                }
            }
        }
    }

    /**
     * User-facing engine name for the [PlaybackState.Loading] label.
     * Resolved the same way the Speak screen's install call-to-action
     * resolves it (via [VoiceMeta.engine] through [EngineCatalog]) so the
     * two never name the same engine differently. Falls back to the raw
     * catalog key, which is at least truthful for an engine the catalog
     * doesn't know.
     */
    private fun engineLabelFor(voice: VoiceMeta): String =
        EngineCatalog.byName(voice.engine)?.fullName ?: voice.engine

    /** Stop any in-flight playback and return to Idle. Used by the UI's stop affordance. */
    fun cancel() {
        // Orphan the in-flight coroutine's terminal write — Idle is set
        // here and must not be re-written (or contradicted) by it.
        speakGeneration++
        synthesizer.cancel()
        _playbackState.value = PlaybackState.Idle
    }

    override fun onCleared() {
        super.onCleared()
        synthesizer.cancel()
    }

    companion object {
        private const val TAG = "SpeakViewModel"

        private const val SAVED_TEXT = "text"

        /** Saved state travels through a 1 MB transaction the whole app shares; past it Android crashes the app. */
        internal const val MAX_SAVED_TEXT = 50_000
    }
}
