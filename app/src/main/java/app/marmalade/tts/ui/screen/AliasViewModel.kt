package app.marmalade.tts.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.LatencyBucket
import app.marmalade.tts.data.PreviewLines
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
import app.marmalade.tts.engine.BuildTypeEngines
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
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
//     ├── primaryAliasId ◄────── AliasViewModel.primaryAliasId
//     │                                  ▲
//     │                                  │ Flow
//     │                          SettingsRepository.primaryAliasId
//     │
//     ├── previewState ◄──── AliasViewModel.previewState (picker sheet rows)
//     │                          ▲
//     │                  togglePreview(voice) → VoicePreviewer → SpeechPlayer
//     │                  (stopped when the sheet or the editor closes)
//     │
//     └── actions
//          ├── save()    → validate → VoiceAliasDao.upsert(...)
//          │                + auto-promote first alias to primary if none set.
//          ├── delete(id) → VoiceAliasDao.delete(id) + release its apps
//          │               + promote a successor.
//          └── setPrimary(id) → SettingsRepository.setPrimaryAliasId(id)
//                               (never for an alias whose voice can't speak, #294)
//
//   emptyVoices ◄── aliases × refresh() × EngineFilesSignal, each voice through
//                   EmptyVoiceCheck, on IO (the alias card's "no voice" note, #294)
//   editorVoice ◄── the editor's voice × the same triggers (its note, and
//                   whether it offers Make primary)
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
    private val voiceDao: VoiceMetaDao,
    private val settings: SettingsRepository,
    private val installer: EngineInstaller,
    private val voicePaths: VoicePathResolver,
    private val deviceProbe: DeviceProbeSource,
    latencySource: VoiceLatencySource,
    effectDao: EffectDao,
    synthesizer: SpeechPlayer,
    private val emptyVoiceCheck: EmptyVoiceCheck,
    engineFiles: EngineFilesSignal,
    private val aliasNotices: AliasNotices,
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
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap(),
        )

    /** Why [voiceId] can't speak, or null: the editor's selection, before it is saved. */
    fun emptyVoiceFor(voiceId: String): EmptyVoice? =
        voiceId.takeIf { it.isNotBlank() }?.let(emptyVoiceCheck::of)

    /** Whether [alias] may be the primary: its voice speaks (#294). */
    private fun canBePrimary(alias: VoiceAlias): Boolean = emptyVoiceCheck.of(alias.voiceId) == null

    /**
     * The currently designated primary alias's id (or null when none is
     * set). Sourced verbatim from [SettingsRepository.primaryAliasId] —
     * callers that need a "resolved" primary (i.e. fall back to null when
     * that alias has been deleted) should cross-check against
     * [aliases] before consuming.
     */
    val primaryAliasId: StateFlow<String?> = settings.primaryAliasId
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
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
            .map { EngineOption(it.name, it.displayName) } +
            BuildTypeEngines.names
                .filter { it in installed }
                .map { EngineOption(it, BuildTypeEngines.displayName(it) ?: it) }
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
     * The open editor's voice note and Make primary, read together off the
     * main thread (#294): the selected voice's [EmptyVoice] (the note) and
     * [canSetPrimary] (the saved voice speaks). Re-read when the voice, the
     * alias list, the primary or the disk changes; a keystroke in the name
     * field doesn't.
     */
    val editorVoice: StateFlow<EditorVoice> = combine(
        _editorState.map { Triple(it.voiceId, it.editingId, it.isNew) }.distinctUntilChanged(),
        aliases,
        primaryAliasId,
        diskTicks,
    ) { _, _, primary, _ ->
        val editor = _editorState.value
        EditorVoice(empty = emptyVoiceFor(editor.voiceId), canSetPrimary = canSetPrimary(editor, primary))
    }
        .flowOn(Dispatchers.IO)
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
        _editorState.value = state.copy(
            engine = voice.engine,
            voiceId = voice.id,
            // Choosing a cloud voice arms the fallback automatically. The
            // protection is worth nothing if it depends on the user knowing
            // to configure it, and "speaks in a different voice" beats
            // "says nothing" when the network drops mid-sentence.
            fallbackAliasId = when {
                !isCloud -> null
                state.fallbackAliasId != null -> state.fallbackAliasId
                else -> defaultFallbackAlias()
            },
            error = null,
        )
        stopPreview()
        _pickerState.value = VoicePickerState()
    }

    /**
     * [aliasId] is the chosen alias's [VoiceAlias.id], never its name — the
     * router resolves the pointer with `findById`, so a name stored here
     * silently disarms the fallback. Null = "Don't fall back".
     */
    fun onEditorFallbackChange(aliasId: String?) {
        _editorState.value = _editorState.value.copy(fallbackAliasId = aliasId)
    }

    /**
     * Aliases eligible as a fallback: on-device only (a cloud alias can't
     * rescue another cloud alias from a dead network) and never the alias
     * being edited.
     */
    fun fallbackCandidates(): List<VoiceAlias> {
        val editing = _editorState.value.editingId
        return aliases.value.filter {
            it.id != editing && !voicePaths.resolve(it.voiceId, it.engine).isCloud
        }
    }

    /** Id of the primary on-device alias if there is one, else of any on-device alias. */
    private fun defaultFallbackAlias(): String? {
        val candidates = fallbackCandidates()
        val primary = primaryAliasId.value
        return candidates.firstOrNull { it.id == primary }?.id
            ?: candidates.firstOrNull()?.id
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
            EditorState(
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
            )
        }
        editorBaseline = opened
        _editorState.value = opened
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
            // ignore.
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
        )

        viewModelScope.launch {
            // A rename is now a plain upsert on the same id — one UPDATE,
            // no delete-and-reinsert. Per-app routing, other aliases'
            // fallback pointers and the primary pointer all reference the
            // id, so none of them need touching and none of them can be
            // left naming a row that no longer exists.
            aliasDao.upsert(alias)

            // First-alias-becomes-primary: promote whenever nothing is set
            // yet. Covers fresh installs and the "primary was deleted, next
            // created alias inherits" recovery path. There is deliberately
            // no rename branch any more — there is nothing to retarget. Never
            // an alias whose voice can't speak (#294).
            if (settings.primaryAliasId.first() == null && canBePrimary(alias)) {
                promoteToPrimary(alias.id)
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
     *  - The last remaining alias cannot be deleted — every install with
     *    at least one alias must always have at least one. UI gates the
     *    button too; this is a defense-in-depth check.
     *  - If the deleted alias was the primary, auto-promote the oldest
     *    remaining alias whose voice speaks (createdAt ASC, matching the
     *    DAO sort). Pair with the auto-promote rule in [save] which handles
     *    the fresh-install + recovery cases. When none speaks (#294: every
     *    one left is empty) there is no primary, which system TTS and every
     *    screen handle, rather than a primary that can't speak.
     *  - The apps routed to it are released, so they fall back to the
     *    primary and can be routed again from any alias. Left behind, the
     *    routing sheet showed them owned by the deleted alias's raw id and
     *    wouldn't let them be ticked (GitHub #32).
     */
    fun delete(id: String): Boolean {
        if (aliases.value.size <= 1) return false
        viewModelScope.launch {
            val wasPrimary = settings.primaryAliasId.first() == id
            aliasDao.delete(id)
            mappingDao.releaseAppsRoutedTo(id)
            aliasNotices.fixedOrDeleted(id)
            if (wasPrimary) {
                val successor = aliases.value.firstOrNull { it.id != id && canBePrimary(it) }?.id
                // Null when every remaining alias is empty (#294): a null
                // pointer is the documented "no primary" state, so write it
                // through rather than promoting an alias that can't speak.
                if (successor != null) promoteToPrimary(successor)
                else settings.setPrimaryAliasId(null)
            }
        }
        return true
    }

    /**
     * Explicitly designate [id] as the primary alias. Refused for an alias
     * whose voice can't speak (#294, Max 2026-11-30: no "Make primary" for
     * an alias with no working voice); the editor doesn't offer it then
     * ([canSetPrimary]), and this is the defence in depth.
     */
    fun setPrimary(id: String) {
        viewModelScope.launch {
            val alias = aliasDao.findById(id)
            if (alias != null && !canBePrimary(alias)) return@launch
            promoteToPrimary(id)
        }
    }

    /**
     * Whether the editor offers "Make primary" for [editor]: a saved alias
     * that isn't the primary already and whose voice, as saved, speaks
     * (#294). Picking a working voice and saving makes it eligible.
     */
    fun canSetPrimary(editor: EditorState, primaryAliasId: String?): Boolean {
        val id = editor.editingId ?: return false
        if (editor.isNew || id == primaryAliasId) return false
        val saved = aliases.value.firstOrNull { it.id == id } ?: return false
        return canBePrimary(saved)
    }

    /**
     * Point the primary at [id] and release any apps routed to it.
     *
     * The release is not tidiness, it is the fix for a trap: the primary
     * is already the fallback for every caller without a rule of its own,
     * so per-app rows naming it change nothing — but the alias card makes
     * the primary's routing strip inert, so once promoted those rows can
     * no longer be edited and the apps are pinned to it permanently.
     * Dropping them leaves every app reachable again.
     */
    private suspend fun promoteToPrimary(id: String) {
        settings.setPrimaryAliasId(id)
        mappingDao.releaseAppsRoutedTo(id)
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

/** [AliasViewModel.editorVoice]: why the editor's voice can't speak (null: it can), and whether Make primary shows. */
data class EditorVoice(val empty: EmptyVoice? = null, val canSetPrimary: Boolean = false)

/**
 * Engine choice for the alias editor's picker — decoupled from
 * [app.marmalade.tts.install.EngineDescriptor] so engines without an installable bundle (the Cloud
 * API engine) can be offered alongside catalog engines.
 */
data class EngineOption(val name: String, val displayName: String)

