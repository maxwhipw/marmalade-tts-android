package app.marmalade.tts.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.LatencyBucket
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.RetiredVoiceOrigin
import app.marmalade.tts.data.VoiceLatencySource
import app.marmalade.tts.data.VoicePath
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.pickableVoices
import app.marmalade.tts.data.probeInstalledVoiceAssets
import app.marmalade.tts.data.voiceTheAliasHad
import app.marmalade.tts.data.db.Effect
import app.marmalade.tts.data.db.EffectDao
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.di.IoDispatcher
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.perf.EngineRecommender
import app.marmalade.tts.perf.SpeedPerfWarning
import app.marmalade.tts.service.AliasNotices
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   AliasScreen
//     │
//     ├── aliases   ◄────── AliasViewModel.aliases
//     │                          ▲
//     │                          │ Flow
//     │                  VoiceAliasDao.getAll()
//     │
//     ├── editor    ◄────── AliasViewModel.editorState
//     │                          ▲
//     │                          │ MutableStateFlow
//     │                          │
//     │            openEditor(existing?) / dismissEditor()
//     │            onEditor{Name,Engine,Voice,Speed,Effect}Change(...)
//     │
//     ├── engines   ◄────── AliasViewModel.engines (EngineCatalog, dev-filtered)
//     ├── primaries ◄──── AliasViewModel.primaries (PrimaryAliasRepository:
//     │                   each language's primary alias, #319)
//     │
//     ├── previewState ◄──── AliasViewModel.previewState (picker sheet rows)
//     │                          ▲
//     │                  togglePreview(voice) → VoicePreviewer → SpeechPlayer
//     │                  (stopped when the sheet or the editor closes)
//     │
//     └── actions
//          ├── save()     → validate → VoiceAliasDao.upsert(...)
//          ├── delete(id) → VoiceAliasDao.delete(id) + release its apps
//          │                (both settle the primaries around the change)
//          └── setPrimary(id, language, on) → PrimaryAliasRepository
//                               (never for an alias whose voice can't speak, #294)
//
//   emptyVoices ◄── aliases × refresh() × EngineFilesSignal, each voice through
//                   EmptyVoiceCheck, on IO (the alias card's "no voice" note, #294)
//   editorVoice ◄── the editor's voice × the same triggers (its note, and
//                   its "Primary for" switches)
// -----------------------------------------------------------------------------

/** Why an attempted save was rejected. UI shows this inline under the name field. */
sealed class SaveError {
    /** Name fails the `^[a-z][a-z0-9_-]*$` regex (blank, has spaces, etc). */
    object InvalidName : SaveError()

    /**
     * Editing-mode is creating a new alias whose name collides with an
     * existing one. Editing an existing alias never triggers this.
     */
    object NameTaken : SaveError()

    /** The selected voice ID is missing or not present in the catalog for the engine. */
    object MissingVoice : SaveError()
}

/**
 * Working state of the alias editor dialog/sheet.
 *
 * `isNew` distinguishes "creating a fresh alias" from "editing one that
 * already exists" — only the former is blocked by name collisions.
 *
 * `error` is the most recent rejection (cleared on the next field edit
 * so the user gets immediate feedback when they fix the offending field).
 */
data class EditorState(
    val isOpen: Boolean = false,
    val isNew: Boolean = true,
    /**
     * Id of the alias being edited, null when creating. Distinct from
     * [originalName], which is only kept so the uniqueness check can
     * exempt the row from colliding with itself.
     */
    val editingId: String? = null,
    val originalName: String? = null,
    val name: String = "",
    val engine: String = "",
    val voiceId: String = "",
    val speed: Float = 1.0f,
    /** Selected effect's [Effect.id], or null for "No effect" (dry). */
    val effectId: String? = null,
    /**
     * Alias to speak with when a cloud voice can't be reached. Only
     * surfaced in the editor for cloud voices; see [VoiceAlias.fallbackAliasId].
     */
    val fallbackAliasId: String? = null,
    /**
     * The pause between sentences, one of the [SentencePause] stops. Not
     * offered for cloud voices; see [VoiceAlias.sentencePauseMs].
     */
    val sentencePause: SentencePause = SentencePause.NATURAL,
    /** A cloud alias's one language (#319, Max 2026-12-03 22:00); null for an on-device voice, whose language is its own. */
    val language: String? = null,
    /**
     * Save makes the alias its language's primary: a new cloud alias, or one
     * moved to another language, whose language has no primary starts with
     * it on (Max 2026-12-03; kept as the default, Max 2026-12-04 on #325 L6).
     * A saved alias's switch applies at once instead.
     */
    val primaryOnSave: Boolean = false,
    val error: SaveError? = null,
)

/**
 * ViewModel for [AliasScreen].
 *
 * Owns the list of saved aliases (read from Room as a Flow) and the
 * working state of the create/edit dialog. Validation lives here — see
 * [VoiceAlias.isValidName] for the syntactic rule and [save] for the
 * uniqueness check.
 *
 * No injection of [SpeakViewModel] — the speak screen's `applyAlias`
 * does its own lookup. Keeping the two ViewModels independent lets the
 * picker sheet's voice preview live here without coupling to the Speak
 * screen's playback state.
 */
@HiltViewModel
class AliasViewModel @Inject constructor(
    private val aliasDao: VoiceAliasDao,
    private val mappingDao: AppAliasMappingDao,
    private val primaryAliases: PrimaryAliasRepository,
    private val voiceDao: VoiceMetaDao,
    private val settings: SettingsRepository,
    private val installer: EngineInstaller,
    private val voicePaths: VoicePathResolver,
    private val deviceProbe: DeviceProbeSource,
    latencySource: VoiceLatencySource,
    effectDao: EffectDao,
    synthesizer: SpeechPlayer,
    private val emptyVoiceCheck: EmptyVoiceCheck,
    private val engineAliasUpkeep: EngineAliasUpkeep,
    engineFiles: EngineFilesSignal,
    private val aliasNotices: AliasNotices,
    @IoDispatcher io: CoroutineDispatcher,
) : ViewModel() {

    /**
     * How long each model makes you wait, keyed by
     * [app.marmalade.tts.data.latencyKeyFor]. Feeds the picker's speed
     * badge; a model with no seed and too few measurements is simply
     * absent, and the picker shows nothing rather than a guess.
     */
    val voiceLatency: StateFlow<Map<String, LatencyBucket>> = latencySource.buckets()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap(),
        )

    /**
     * Where [alias]'s voice sits in the source › model › voice hierarchy.
     *
     * Resolved on demand rather than cached: it reads the in-memory provider
     * descriptor, and an alias list is a handful of rows.
     */
    fun voicePathFor(alias: VoiceAlias): VoicePath =
        voicePaths.resolve(alias.voiceId, alias.engine)

    /** Same, for the editor's in-progress selection (not yet an alias). */
    fun voicePathFor(voiceId: String, engine: String): VoicePath =
        voicePaths.resolve(voiceId, engine)

    /**
     * The voice each alias had before start-up moved it onto one this
     * install couldn't speak (#299), for [wasVoiceName]; null until read.
     */
    val retiredVoiceOrigins: StateFlow<Map<String, RetiredVoiceOrigin>?> = settings.retiredVoiceOrigins
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    /**
     * The voice an empty alias's "was" line names (#299): the one alias
     * [aliasId] had ([voiceTheAliasHad]), not a replacement start-up moved
     * it onto that it never heard. Null, and the line left out, while
     * [origins] hasn't been read yet (it would name the replacement for a
     * moment) and when the build has no name for the voice
     * ([VoicePath.nameKnown]) rather than show an id.
     */
    fun wasVoiceName(aliasId: String?, voiceId: String, origins: Map<String, RetiredVoiceOrigin>?): String? {
        if (origins == null) return null
        val had = voiceTheAliasHad(aliasId, voiceId, origins)
        return voicePaths.resolve(had, had.substringBefore(':')).takeIf { it.nameKnown }?.voice
    }

    /**
     * All effects (built-in + custom), for the editor's effect picker. The
     * picker writes the chosen [Effect.id] into the alias's `effectId`; the
     * synth path resolves it to a chain. A null selection = "No effect" (dry).
     */
    val effects: StateFlow<List<Effect>> = effectDao.getAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /**
     * Clock indirection for tests. The Hilt-injected constructor uses
     * the default (wall clock); tests construct directly with a stub.
     * Kept out of the `@Inject` constructor so Hilt doesn't need a
     * binding for `() -> Long`.
     */
    internal var now: () -> Long = { System.currentTimeMillis() }

    /** Room's alias list; null until its first answer. */
    private val storedAliases: StateFlow<List<VoiceAlias>?> = aliasDao.getAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    val aliases: StateFlow<List<VoiceAlias>> = storedAliases
        .map { it.orEmpty() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    /**
     * Room has answered at least once, so an empty [aliases] really means
     * none (#280): until then the screen shows neither the list nor its
     * "No aliases yet" state, which otherwise flashed on every first open.
     */
    val aliasesLoaded: StateFlow<Boolean> = storedAliases
        .map { it != null }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Bumped by [refresh], so [emptyVoices] re-reads the disk after an install elsewhere. */
    private val diskChecks = MutableStateFlow(0)

    /** When to re-read the disk: [refresh] (screen entry) and every engine or pack install. */
    private val diskTicks = combine(diskChecks, engineFiles.changes) { a, b -> a to b }

    /**
     * Each alias whose voice can't speak, by alias id, and why (#294,
     * [app.marmalade.tts.data.emptyVoiceOf]); an alias that speaks is absent.
     * The card and the editor mark these, and none can be made primary.
     */
    val emptyVoices: StateFlow<Map<String, EmptyVoice>> = combine(aliases, diskTicks) { all, _ ->
        all.mapNotNull { alias -> emptyVoiceCheck.of(alias.voiceId)?.let { alias.id to it } }.toMap()
    }
        .flowOn(io)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap(),
        )

    /**
     * Each alias that is its downloaded engine's last, with the engine's name
     * (#357): deleting it makes a fresh one in its place, which the delete
     * confirmation says (Max 2026-12-06).
     */
    val lastOnEngine: StateFlow<Map<String, String>> = combine(aliases, diskTicks) { all, _ -> engineAliasUpkeep.lastOnEngine(all) }
        .flowOn(io)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap(),
        )

    /** The engines Engines lists ([EngineCatalog.visibleTo]): where an empty alias's "Download" can go. */
    val visibleEngines: StateFlow<Set<String>> = settings.showDeveloperEngines
        .map { showDeveloper -> EngineCatalog.visibleTo(showDeveloper).mapTo(HashSet()) { it.name } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = EngineCatalog.visibleTo(showDeveloper = false).mapTo(HashSet()) { it.name },
        )

    /** Why [voiceId] can't speak, or null: the editor's selection, before it is saved. */
    fun emptyVoiceFor(voiceId: String): EmptyVoice? =
        voiceId.takeIf { it.isNotBlank() }?.let(emptyVoiceCheck::of)

    /** Whether [alias] may be the primary: its voice speaks (#294). */
    private fun canBePrimary(alias: VoiceAlias): Boolean = emptyVoiceCheck.of(alias.voiceId) == null

    /** Each language's primary alias (#319): the cards' pills and order. */
    val primaries: StateFlow<PrimaryAliases> = primaryAliases.primaries
        .flowOn(io)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = PrimaryAliases.NONE,
        )

    /**
     * Each alias's one language (#319), by alias id: the cards' language
     * chips. The language its switch offers ([PrimaryAliasRepository.offeredLanguage]),
     * so a grace user's Siwis alias that is English's primary reads "English"
     * as its switch does (#325 review L7).
     */
    val aliasLanguages: StateFlow<Map<String, String>> = combine(aliases, primaries) { all, now ->
        all.associate { it.id to primaryAliases.offeredLanguage(it, now) }
    }
        .flowOn(io)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap(),
        )

    /**
     * Engines whose on-disk layout currently passes [EngineInstaller.verify].
     * Seeded by [refresh] (init + when the screen becomes active). Same
     * source of truth the voice picker uses — [VoiceMeta.isInstalled] is
     * never flipped in production, so disk verification is the only honest
     * "can the user actually pick this" signal.
     */
    private val _installedAssets = MutableStateFlow(InstalledVoiceAssets())
    private val _installedEngines = _installedAssets.map { it.engines }

    /**
     * Engines offered in the alias editor's engine picker: installed engines
     * only, further filtered by the "show developer engines" setting. We hide
     * uninstalled engines so the user can't create an alias pointing at an
     * engine they can't run — the bug that produced a stuck "Tap to install"
     * banner with no obvious cause. An alias already saved against a
     * now-hidden engine (uninstalled or dev-only) still works (routing via
     * [EngineCatalog.byName] is unfiltered, and [EngineDropdown] falls back to
     * the raw name); it just won't appear as a fresh pick.
     */
    val engines: StateFlow<List<EngineOption>> = combine(
        settings.showDeveloperEngines,
        _installedEngines,
    ) { showDeveloper, installed ->
        val options = EngineCatalog.visibleTo(showDeveloper)
            .filter { it.name in installed }
            .map { EngineOption(it.name, it.displayName) }
        // Cloud API engine lives outside EngineCatalog (no bundle);
        // offer it when its key is configured, after the local engines.
        if (CloudApiVoiceCatalog.ENGINE in installed) {
            options + EngineOption(CloudApiVoiceCatalog.ENGINE, CloudApiVoiceCatalog.DISPLAY_NAME)
        } else {
            options
        }
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    /**
     * The open editor's voice note and its "Primary for" switches, read
     * together off the main thread (#294): the selected voice's [EmptyVoice]
     * (the note) and [primarySwitches]. Re-read when the voice, the alias
     * list, the primaries or the disk changes; a keystroke in the name field
     * doesn't.
     */
    val editorVoice: StateFlow<EditorVoice> = combine(
        _editorState.map { listOf(it.voiceId, it.editingId, it.isNew, it.language, it.primaryOnSave) }.distinctUntilChanged(),
        aliases,
        primaries,
        diskTicks,
    ) { _, _, primaries, _ ->
        val editor = _editorState.value
        EditorVoice(empty = emptyVoiceFor(editor.voiceId), primarySwitches = primarySwitches(editor, primaries))
    }
        .flowOn(io)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = EditorVoice(),
        )

    /** The editor as [openEditor] filled it in; [hasUnsavedEdits] compares against it. */
    private var editorBaseline: EditorState? = null

    /**
     * True when the open editor differs from how it opened (#131): leaving it
     * then asks "Discard changes?". Edits that were undone don't count, and
     * neither does a save error.
     */
    fun hasUnsavedEdits(): Boolean {
        val state = _editorState.value
        return state.isOpen && state.copy(error = null) != editorBaseline
    }

    /**
     * This device's synthesis-capability probe, resolved once. Feeds the
     * cold-start RTF prediction the speed-up warning uses before measured
     * RTFs accrue, while SpeedGuess is on; null while it's still running or
     * if it carried no signal.
     */
    private val _deviceProbe = MutableStateFlow<DeviceProbe?>(null)

    /**
     * Whether the editor should show the speed-up performance warning for the
     * currently-selected engine at the slider's speed. Resolves the engine's
     * measured RTF, then (only while SpeedGuess is on, #145) its probe
     * prediction, then the static fallback — see [SpeedPerfWarning].
     */
    val showSpeedWarning: StateFlow<Boolean> = combine(
        _editorState,
        _deviceProbe,
        settings.engineRtf,
    ) { state, probe, rtfByEngine ->
        val measured = rtfByEngine[state.engine]
        val predicted = probe?.let { EngineRecommender.predictedRtf(state.engine, it) }
        SpeedPerfWarning.shouldWarn(measured, predicted, state.speed)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    // -- Voice picker ---------------------------------------------------------
    //
    // The tree, the level-skipping and the search live in VoiceTree.kt, shared
    // with the full-screen picker so the two surfaces browse identically.

    /**
     * Installed voices grouped into the drill-down tree.
     *
     * Filtered through [pickableVoices] — the full-screen picker's rules: a
     * pack-based engine's voices need their own pack on disk, not just their
     * engine, and a developer-only engine's or unreleased pack's voices show
     * only in developer mode.
     */
    val voiceTree: StateFlow<List<VoiceSource>> = combine(
        voiceDao.getAll(),
        _installedAssets,
        settings.showDeveloperEngines,
    ) { voices, assets, showDeveloper ->
        buildVoiceTree(voices.pickableVoices(assets, showDeveloper), voicePaths)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    private val _pickerState = MutableStateFlow(VoicePickerState())
    val pickerState: StateFlow<VoicePickerState> = _pickerState.asStateFlow()

    /**
     * Open the picker at the top level — the list of installed engines/sources
     * — rather than inside the current voice's engine. Switching engine is the
     * common reason to open the picker, so the top level is the useful landing
     * spot; the current voice still shows its check when the user drills into
     * its engine (the sheet is passed [pickerState]'s selected voice id).
     */
    fun openVoicePicker() {
        _pickerState.value = VoicePickerState(isOpen = true)
    }

    fun dismissVoicePicker() {
        stopPreview()
        _pickerState.value = VoicePickerState()
    }

    fun onPickerQueryChange(query: String) {
        _pickerState.value = _pickerState.value.copy(query = query)
    }

    fun selectPickerSource(source: String) {
        _pickerState.value = _pickerState.value.selectSourceIn(voiceTree.value, source)
    }

    fun selectPickerModel(model: String) {
        _pickerState.value = _pickerState.value.copy(model = model)
    }

    /** Step back one level; at the top level, closes the picker. */
    fun pickerBack() {
        val back = _pickerState.value.back(voiceTree.value)
        if (!back.isOpen) stopPreview()
        _pickerState.value = back
    }

    // -- Voice preview (#86) ----------------------------------------------------
    //
    // The Voices screen's audition (VoicePreviewer), on the picker sheet's
    // rows. It plays while the sheet is open and stops when the sheet or the
    // editor closes.

    private val previewer = VoicePreviewer(synthesizer, viewModelScope)
    val previewState: StateFlow<PreviewState> = previewer.state

    /**
     * Whether [voice]'s row offers a preview. Never for a cloud voice: the
     * sample would send text to a provider, and cost money, without the user
     * asking for either.
     */
    fun canPreview(voice: VoiceMeta): Boolean =
        !voicePaths.resolve(voice.id, voice.engine).isCloud

    /** Play [voice] saying [phrase], or stop it if it is the one playing. */
    fun togglePreview(voice: VoiceMeta, phrase: String = PreviewLines.lineFor(voice)) {
        if (canPreview(voice)) previewer.toggle(voice, phrase)
    }

    fun stopPreview() {
        previewer.stop()
    }

    override fun onCleared() {
        super.onCleared()
        stopPreview()
    }

    /**
     * Commit a voice choice. Sets the editor's engine *and* voiceId together
     * — they must move as a pair, which is exactly what the old two-dropdown
     * editor couldn't guarantee.
     */
    fun pickVoice(voice: VoiceMeta) {
        val state = _editorState.value
        val isCloud = voicePaths.resolve(voice.id, voice.engine).isCloud
        // A cloud alias keeps its language; a new one starts on its voice's, else the phone's.
        val language = if (isCloud) state.language ?: CloudApiVoiceCatalog.languageOf(voice.id) ?: primaries.value.home else null
        _editorState.value = withLanguage(
            state.copy(
                engine = voice.engine,
                voiceId = voice.id,
                // A cloud voice starts on "Automatic" (#319): whoever speaks the
                // text's language on the phone takes over.
                fallbackAliasId = state.fallbackAliasId.takeIf { isCloud },
                error = null,
            ),
            language,
        )
        stopPreview()
        _pickerState.value = VoicePickerState()
    }

    /** The languages a cloud alias can have ([PrimaryAliasRepository.cloudLanguages]). */
    fun cloudLanguages(): List<String> = primaryAliases.cloudLanguages()

    /** The editor's "Language" row (cloud aliases). */
    fun onEditorLanguageChange(language: String) {
        _editorState.value = withLanguage(_editorState.value, language)
    }

    /**
     * [state] in [language]: a fallback that doesn't speak it goes back to
     * "Automatic", and Save makes the alias primary when the language has
     * none. An alias that stays in its saved language starts from what it is
     * (#325 review M3: a primary given another voice shows its switch on).
     */
    private fun withLanguage(state: EditorState, language: String?): EditorState {
        if (language == null) return state.copy(language = null, primaryOnSave = false)
        val saved = aliases.value.firstOrNull { it.id == state.editingId }
        val moved = saved == null || !PrimaryAliases.isCloud(saved) || primaryAliases.languageOf(saved) != language
        // A kept fallback stays while the language does (review L3: another voice keeps it).
        val keep = state.fallbackAliasId.takeIf { state.language == language }
        val fallback = state.fallbackAliasId?.takeIf { id -> fallbackCandidates(language, keep = keep).any { it.id == id } }
        val primary = primaries.value.byLanguage[language]
        return state.copy(
            language = language,
            fallbackAliasId = fallback,
            primaryOnSave = if (moved) primary == null || primary.id == state.editingId else primary?.id == state.editingId,
        )
    }

    /** Whether [state]'s "Primary for" switch is a pending one, applied by Save ([primarySwitches]). */
    private fun pendingSwitch(state: EditorState): Boolean {
        val language = state.language ?: return false
        val saved = aliases.value.firstOrNull { it.id == state.editingId } ?: return true
        return saved.voiceId != state.voiceId || primaryAliases.languageOf(saved) != language
    }

    /**
     * "Copy for another language": an unsaved new alias in [language] with
     * the open one's voice, speed, effect and pause, named "Nova · German";
     * Save keeps it. False, and nothing changed, while the open alias has
     * unsaved edits, unless [discard]: the screen asks "Discard changes?"
     * first (#325 review L2).
     */
    fun copyForLanguage(language: String, discard: Boolean = false): Boolean {
        if (!discard && hasUnsavedEdits()) return false
        val state = _editorState.value
        val name = primaryAliases.uniqueCopyName(state.name.trim(), language, aliases.value.mapTo(HashSet()) { it.name })
        stopPreview()
        val copy = withLanguage(
            EditorState(
                isOpen = true,
                isNew = true,
                name = name,
                engine = state.engine,
                voiceId = state.voiceId,
                speed = state.speed,
                effectId = state.effectId,
                sentencePause = state.sentencePause,
            ),
            language,
        )
        // Against an empty editor: leaving the copy asks before it's lost.
        editorBaseline = EditorState(isOpen = true)
        _editorState.value = copy
        return true
    }

    /**
     * [aliasId] is the chosen alias's [VoiceAlias.id], never its name. Null =
     * "Automatic": the stand-in rules pick (service/SpeakerResolver, row b on).
     */
    fun onEditorFallbackChange(aliasId: String?) {
        _editorState.value = _editorState.value.copy(fallbackAliasId = aliasId)
    }

    /**
     * Aliases eligible as a fallback: on-device only (a cloud alias can't
     * rescue another cloud alias from a dead network, and a cloud voice is
     * never a fallback, Max 2026-12-03), in the alias's language (kept as the
     * default, Max 2026-12-04 on #325 L6), never the alias being edited, and
     * never one whose voice can't speak ([emptyVoices], #346 q14). Plus [keep], the fallback the alias has now,
     * even of another language (an update's original keeps its own): the
     * picker never says "Automatic" while another alias is used (#325
     * review L3).
     */
    fun fallbackCandidates(
        language: String? = _editorState.value.language,
        keep: String? = _editorState.value.fallbackAliasId,
    ): List<VoiceAlias> {
        val editing = _editorState.value.editingId
        val noVoice = emptyVoices.value
        return aliases.value.filter {
            it.id != editing && !voicePaths.resolve(it.voiceId, it.engine).isCloud &&
                (it.id == keep || it.id !in noVoice) &&
                (language == null || it.id == keep || primaryAliases.languageOf(it) == language)
        }
    }

    /**
     * [VoiceAlias.fallbackAliasId] of [existing], upgraded to an id if an
     * older build stored the fallback alias's name there. Opening the editor
     * is where such a row gets rewritten, so a save converts it rather than
     * carrying the name forward. A value matching neither is kept verbatim —
     * it is not ours to discard, and the router already treats it as "no
     * fallback".
     */
    private fun fallbackIdOf(existing: VoiceAlias): String? {
        val stored = existing.fallbackAliasId ?: return null
        val all = aliases.value
        if (all.any { it.id == stored }) return stored
        return all.firstOrNull { it.name == stored }?.id ?: stored
    }

    init {
        refresh()
        // Probe once for the speed-up warning's cold-start RTF prediction. Off
        // the critical path — the warning falls back to the static rule until
        // it lands.
        viewModelScope.launch { _deviceProbe.value = deviceProbe.probe() }
        // While an alias is open in the editor, its row as it changes underneath (#362).
        viewModelScope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            _editorState.map { it.editingId }.distinctUntilChanged()
                .flatMapLatest { id ->
                    if (id == null) emptyFlow() else aliases.mapNotNull { all -> all.firstOrNull { it.id == id } }.distinctUntilChanged()
                }
                .collect(::followRow)
        }
    }

    /**
     * Re-probe each catalog engine's on-disk install state and update
     * [_installedEngines], so the engine picker only offers engines the user
     * can actually run. Mirrors [VoicePickerViewModel.refresh] — the screen
     * calls this when it becomes active so installing an engine elsewhere and
     * returning surfaces it without an app restart.
     */
    fun refresh() {
        diskChecks.value++
        viewModelScope.launch {
            // Cloud API engine: any configured provider key == installed (no bundle).
            _installedAssets.value = probeInstalledVoiceAssets(
                installer = installer,
                anyCloudKeySet = settings.anyCloudApiKeySet.firstOrNull() == true,
            )
        }
    }

    /**
     * Open the editor.
     *
     * @param existing  null  ⇒ create-new mode. Defaults to the first
     *                        engine in the catalog so the user only has
     *                        to pick a voice + name to save.
     *                  non-null ⇒ edit mode — fields prefilled, name is
     *                            still editable but uniqueness check
     *                            ignores its own old row.
     */
    fun openEditor(existing: VoiceAlias? = null) {
        val opened = if (existing == null) {
            val defaultEngine = engines.value.firstOrNull()?.name.orEmpty()
            EditorState(
                isOpen = true,
                isNew = true,
                engine = defaultEngine,
            )
        } else {
            editorStateFor(existing)
        }
        editorBaseline = opened
        _editorState.value = opened
    }

    /** The editor opened on saved alias [existing]. */
    private fun editorStateFor(existing: VoiceAlias) = EditorState(
        isOpen = true,
        isNew = false,
        editingId = existing.id,
        originalName = existing.name,
        name = existing.name,
        engine = existing.engine,
        voiceId = existing.voiceId,
        speed = existing.speed,
        effectId = existing.effectId,
        // Carried over so saving any other edit doesn't silently
        // disarm a cloud alias's offline fallback.
        fallbackAliasId = fallbackIdOf(existing),
        sentencePause = SentencePause.fromMs(existing.sentencePauseMs),
        language = existing.takeIf(PrimaryAliases::isCloud)?.let(primaryAliases::languageOf),
    )

    /**
     * The open editor follows its alias's [row] when it changes underneath
     * (#362: start-up or an engine install moved a screen-reader grace user's
     * alias off Siwis while it was open). Each field the user hasn't touched
     * since it opened takes the row's new value, the voice and its engine and
     * language as one, so Save can't write the old voice back; one they edited
     * keeps their edit and still counts as unsaved ([hasUnsavedEdits]).
     */
    private fun followRow(row: VoiceAlias) {
        val state = _editorState.value
        val baseline = editorBaseline ?: return
        if (!state.isOpen || state.editingId != row.id || baseline.editingId != row.id) return
        val fresh = editorStateFor(row)
        if (fresh == baseline) return
        fun <T> follow(field: (EditorState) -> T): T = if (field(state) == field(baseline)) field(fresh) else field(state)
        val voice = follow { Triple(it.engine, it.voiceId, it.language) }
        _editorState.value = state.copy(
            originalName = fresh.originalName,
            name = follow { it.name },
            engine = voice.first,
            voiceId = voice.second,
            language = voice.third,
            speed = follow { it.speed },
            effectId = follow { it.effectId },
            fallbackAliasId = follow { it.fallbackAliasId },
            sentencePause = follow { it.sentencePause },
        )
        editorBaseline = fresh
    }

    /** Close the editor without saving — discards any unsaved field edits. */
    fun dismissEditor() {
        stopPreview()
        _editorState.value = EditorState()
    }

    fun onEditorNameChange(value: String) {
        val current = _editorState.value
        _editorState.value = current.copy(
            name = value,
            error = clearIfRelatedTo(current.error, NameField),
        )
    }

    fun onEditorEngineChange(value: String) {
        // Switching engine clears the voice selection — picking a Pocket
        // voice and then flipping the engine to VITS would otherwise
        // silently keep the now-invalid voice ID.
        val current = _editorState.value
        _editorState.value = current.copy(engine = value, voiceId = "", error = null)
    }

    fun onEditorVoiceChange(voiceId: String) {
        val current = _editorState.value
        _editorState.value = current.copy(
            voiceId = voiceId,
            error = clearIfRelatedTo(current.error, VoiceField),
        )
    }

    fun onEditorSpeedChange(speed: Float) {
        val clamped = speed.coerceIn(VoiceAlias.MIN_SPEED, VoiceAlias.MAX_SPEED)
        val current = _editorState.value
        _editorState.value = current.copy(speed = clamped)
    }

    fun onEditorSentencePauseChange(pause: SentencePause) {
        _editorState.value = _editorState.value.copy(sentencePause = pause)
    }

    /** Pass null to clear the effect (= "No effect" — dry). */
    fun onEditorEffectChange(effectId: String?) {
        val current = _editorState.value
        _editorState.value = current.copy(effectId = effectId)
    }

    /**
     * Persist the editor's current state. Returns true on success so the
     * caller can dismiss the sheet; on failure the editor stays open with
     * `state.error` populated.
     */
    fun save(): Boolean {
        // The row as it is now, in case the editor hasn't caught up with a move yet (#362).
        _editorState.value.editingId?.let { id -> aliases.value.firstOrNull { it.id == id } }?.let(::followRow)
        val state = _editorState.value
        val name = state.name.trim()

        if (!VoiceAlias.isValidName(name)) {
            _editorState.value = state.copy(error = SaveError.InvalidName)
            return false
        }
        if (state.voiceId.isBlank()) {
            _editorState.value = state.copy(error = SaveError.MissingVoice)
            return false
        }
        // Collision check — only applies to new aliases, or to edits that
        // changed the name to something already taken by another row.
        val collidesWithExisting = aliases.value.any { existing ->
            existing.name == name && existing.name != state.originalName
        }
        if (collidesWithExisting) {
            _editorState.value = state.copy(error = SaveError.NameTaken)
            return false
        }

        val existing = state.editingId?.let { id -> aliases.value.firstOrNull { it.id == id } }
        val createdAt = existing?.createdAt ?: now()

        val alias = VoiceAlias(
            // An edit keeps its id, which is the entire point: a rename is
            // now an UPDATE of one column, and everything pointing at this
            // alias keeps pointing at it.
            id = existing?.id ?: VoiceAlias.newId(),
            name = name,
            engine = state.engine,
            voiceId = state.voiceId,
            speed = state.speed,
            // effectId (chosen in the picker) is the source of truth the synth
            // path reads. effectPreset is the retired legacy column — kept
            // non-null ("NONE") only to satisfy the schema; nothing reads it.
            effectPreset = "NONE",
            createdAt = createdAt,
            // No engine acts on a phonemization language any more: Kitten,
            // the one that read auto-detect, left in #235 (and Kokoro, which
            // read the others, in #209). Whatever an older alias carried is
            // normalized away on save rather than kept for later reads to
            // ignore. A cloud alias's language goes in its place, below.
            phonemizationLanguage = null,
            effectId = state.effectId,
            // Only cloud voices can fail for lack of a network, so only they
            // carry a fallback. Persisting one on an on-device alias would be
            // dead data that later reads have to remember to ignore.
            fallbackAliasId = state.fallbackAliasId
                ?.takeIf { voicePaths.resolve(state.voiceId, state.engine).isCloud },
            // expressiveness: left null. Nothing reads it since #232 (each
            // Pocket voice is locked to one temperature), so an older alias's
            // value is normalized away on save, as phonemizationLanguage is.
            // Cloud voices don't take a pause between sentences (one paid
            // request per sentence); the editor hides it for them, and saves
            // Natural rather than persisting dead data.
            sentencePauseMs = state.sentencePause.sentenceMs
                .takeIf { SentencePause.appliesTo(state.engine) } ?: 0,
        ).let { alias ->
            if (!voicePaths.resolve(state.voiceId, state.engine).isCloud) return@let alias
            alias.withLanguage(state.language ?: CloudApiVoiceCatalog.languageOf(state.voiceId) ?: primaries.value.home)
        }

        val pending = pendingSwitch(state)
        viewModelScope.launch {
            // A rename is now a plain upsert on the same id — one UPDATE,
            // no delete-and-reinsert. Per-app routing, other aliases'
            // fallback pointers and the primary pointers all reference the
            // id, so none of them need touching and none of them can be
            // left naming a row that no longer exists. The settle before it
            // pins who is primary now, so this save can't displace anyone.
            primaryAliases.settle()
            aliasDao.upsert(alias)
            // An alias moved to another engine's voice, or a cloud one, leaves
            // its old engine none: that engine gets a fresh one (#357).
            engineAliasUpkeep.ensure()

            // A language's first alias is written down as its primary, and an
            // alias moved to another language's voice hands its place on.
            primaryAliases.settle()
            // A cloud alias becomes a primary only by the user's own save, and
            // a pending switch saved off leaves it none (#325 review M2: an
            // on-device primary moved to a cloud voice kept its pointer).
            val language = alias.cloudLanguage
            if (language != null && pending) {
                if (state.primaryOnSave && canBePrimary(alias)) {
                    primaryAliases.make(alias.id, language)
                } else if (primaryAliases.now().byLanguage[language]?.id == alias.id) {
                    primaryAliases.release(language)
                }
            }
            // Saved with a voice that speaks: its "has no voice" or
            // "spoke instead" notice is out of date (#302 review F10).
            if (emptyVoiceCheck.of(alias.voiceId) == null) aliasNotices.fixedOrDeleted(alias.id)
        }
        _editorState.value = EditorState()
        return true
    }

    /**
     * Remove the alias with [id]. No-op if it doesn't exist.
     *
     * Invariants enforced here:
     *  - Any alias can go (#357, Max 2026-12-06: none is locked). A
     *    downloaded engine left with no alias gets a fresh one at once
     *    ([EngineAliasUpkeep.ensure]), named after its first voice, 1.0×;
     *    the confirmation says so first ([lastOnEngine]).
     *  - If the deleted alias was a language's primary, the next alias in the
     *    list that speaks the language and works takes its place
     *    ([PrimaryAliases.of]).
     *  - The apps routed to it are released, so they fall back to the
     *    primary and can be routed again from any alias. Left behind, the
     *    routing sheet showed them owned by the deleted alias's raw id and
     *    wouldn't let them be ticked (GitHub #32).
     */
    fun delete(id: String) {
        viewModelScope.launch {
            primaryAliases.settle()
            aliasDao.delete(id)
            mappingDao.releaseAppsRoutedTo(id)
            aliasNotices.fixedOrDeleted(id)
            engineAliasUpkeep.ensure()
            primaryAliases.settle()
        }
    }

    /**
     * The editor's "Primary for [language]" switch: on makes [id] that
     * language's primary, off makes a cloud alias step down
     * ([PrimaryAliasRepository.release]). It applies at once while the rest
     * of the editor waits for Save, as "Make primary" did. The apps routed to
     * the alias stay routed to it: being a primary is per language, a route
     * is for the whole app. Refused for an alias whose voice can't speak
     * (#294, Max 2026-11-30); the editor doesn't show the switch then
     * ([primarySwitches]).
     */
    fun setPrimary(id: String?, language: String, on: Boolean) {
        if (id == null || editorVoice.value.primarySwitches.any { it.pending }) {
            // Not saved yet, or moved to another language: Save applies it.
            _editorState.value = _editorState.value.copy(primaryOnSave = on)
            return
        }
        viewModelScope.launch {
            if (!on) {
                primaryAliases.release(language)
                return@launch
            }
            val alias = aliasDao.findById(id) ?: return@launch
            if (canBePrimary(alias)) primaryAliases.make(id, language)
        }
    }

    /**
     * The "Primary for <language>" switch [editor] shows (one language per
     * alias, Max 2026-12-03). A new cloud alias, or one moved to another
     * language, gets a pending one that Save applies ([EditorState.primaryOnSave]).
     * None for an on-device alias that isn't saved yet, a voice changed and
     * not saved, or a voice that can't speak (#294).
     */
    private suspend fun primarySwitches(editor: EditorState, primaries: PrimaryAliases): List<PrimarySwitch> {
        val saved = aliases.value.firstOrNull { it.id == editor.editingId }
        val language = editor.language
        val voiceChanged = saved == null || saved.voiceId != editor.voiceId
        if (language != null && (voiceChanged || primaryAliases.languageOf(saved!!) != language)) {
            if (emptyVoiceFor(editor.voiceId) != null) return emptyList()
            // Locked on where Save couldn't turn it off: it is the primary and
            // nothing else on the phone could speak (review N3).
            val locked = saved != null && primaries.byLanguage[language]?.id == saved.id &&
                !primaryAliases.canTurnOff(saved.copy(voiceId = editor.voiceId, engine = editor.engine))
            return listOf(PrimarySwitch(language, editor.primaryOnSave || locked, locked = locked, pending = true))
        }
        if (saved == null || editor.isNew || voiceChanged || !canBePrimary(saved)) return emptyList()
        val own = primaryAliases.offeredLanguage(saved, primaries)
        val on = primaries.byLanguage[own]?.id == saved.id
        return listOf(PrimarySwitch(own, on, locked = on && !primaryAliases.canTurnOff(saved)))
    }

    // -- internals -------------------------------------------------------------

    // Field tags so a successful name edit clears a "name invalid" error
    // but not a "voice missing" error, and vice versa. Keeps the UI from
    // jumping if the user fixes one of two simultaneous problems.
    private object NameField
    private object VoiceField

    private fun clearIfRelatedTo(error: SaveError?, field: Any): SaveError? = when {
        error == null -> null
        field === NameField && (error is SaveError.InvalidName || error is SaveError.NameTaken) -> null
        field === VoiceField && error is SaveError.MissingVoice -> null
        else -> error
    }
}

/** [AliasViewModel.editorVoice]: why the editor's voice can't speak (null: it can), and its "Primary for" switches. */
data class EditorVoice(val empty: EmptyVoice? = null, val primarySwitches: List<PrimarySwitch> = emptyList())

/**
 * One "Primary for <language>" switch; [locked]: it is on and can't be turned
 * off ([PrimaryAliasRepository.canTurnOff]); [pending]: Save applies it.
 */
data class PrimarySwitch(val language: String, val on: Boolean, val locked: Boolean = false, val pending: Boolean = false)

/**
 * Engine choice for the alias editor's picker — decoupled from
 * [app.marmalade.tts.install.EngineDescriptor] so engines without an installable bundle (the Cloud
 * API engine) can be offered alongside catalog engines.
 */
data class EngineOption(val name: String, val displayName: String)

