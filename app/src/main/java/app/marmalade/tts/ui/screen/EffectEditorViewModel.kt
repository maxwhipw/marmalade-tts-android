package app.marmalade.tts.ui.screen

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.R
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectBlockJson
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.Effect
import app.marmalade.tts.data.db.EffectDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.ui.components.effectDisplayName
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
//   EffectEditorViewModel
//     │
//     ├── reads nav args from SavedStateHandle:
//     │     editId  → load that custom effect, write back to the SAME id (edit)
//     │     dupeId  → load that effect's blocks, mint a NEW id, name "<n> copy"
//     │               (localized, with a built-in's localized name)
//     │     (neither) → blank create
//     │
//     └── state: EffectEditorState(name, blocks, isEdit, …) ──► EffectEditorScreen
//
//   Save encodes [blocks] via EffectBlockJson and upserts a custom (isBuiltin=
//   false) Effect. Preview speaks the default voice's own preview line
//   ([effectPreviewLine]) through the in-progress chain, with the same
//   SpeechPlayer the Speak screen uses.
// -----------------------------------------------------------------------------

/**
 * What an effect preview speaks, editor and Effects tab alike: the default
 * voice's own preview line ([PreviewLines.lineFor]), in the language the
 * voice speaks, never a fixed English sentence or the UI language's (#312
 * M10: since 1.4.0 each voice speaks only its own language).
 */
internal suspend fun effectPreviewLine(voiceDao: VoiceMetaDao, voiceId: String): String =
    voiceDao.findById(voiceId)?.let(PreviewLines::lineFor) ?: PreviewLines.lines.getValue("en").plain

/** Coarse state for the editor's Preview button. */
sealed interface EffectPreviewState {
    object Idle : EffectPreviewState
    object Playing : EffectPreviewState

    /**
     * [messageRes] names the failure; [detail] carries the engine's own message
     * when there is one, which has no resource to come from.
     */
    data class Error(
        @StringRes val messageRes: Int,
        val detail: String? = null,
    ) : EffectPreviewState
}

/**
 * Editor draft. [blocks] is the live chain being assembled; [isEdit] is true
 * only when we loaded an existing custom effect to overwrite (so the screen
 * titles "Edit" vs "New effect" and Save writes back to the same id).
 *
 * [loaded] gates the first frame: the screen shows a spinner until the initial
 * DB read (edit / duplicate source) resolves, so we never flash an empty editor
 * over a chain that's about to populate.
 */
data class EffectEditorState(
    val name: String = "",
    val blocks: List<EffectBlock> = emptyList(),
    val isEdit: Boolean = false,
    val nameError: Boolean = false,
    val loaded: Boolean = false,
    val preview: EffectPreviewState = EffectPreviewState.Idle,
)

@HiltViewModel
class EffectEditorViewModel @Inject constructor(
    private val effectDao: EffectDao,
    private val settings: SettingsRepository,
    private val synthesizer: app.marmalade.tts.audio.SpeechPlayer,
    private val voiceDao: VoiceMetaDao,
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val editId: String? = savedStateHandle[ARG_EDIT_ID]
    private val dupeId: String? = savedStateHandle[ARG_DUPE_ID]

    /** The id we'll save under: the edited effect's id, or a freshly minted one. */
    private var saveId: String = newCustomId()

    /**
     * Original creation timestamp when editing. Preserved through [save]
     * — the Effects list sorts by createdAt, so stamping "now" on every
     * edit silently moved the effect to the bottom. Null = new effect
     * (save() stamps now). Mirrors AliasViewModel.save().
     */
    private var originalCreatedAt: Long? = null

    private val _state = MutableStateFlow(EffectEditorState())
    val state: StateFlow<EffectEditorState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            when {
                editId != null -> {
                    val existing = effectDao.findById(editId)
                    if (existing != null) {
                        saveId = existing.id
                        originalCreatedAt = existing.createdAt
                        _state.value = EffectEditorState(
                            name = existing.name,
                            blocks = decode(existing.blocksJson),
                            isEdit = true,
                            loaded = true,
                        )
                    } else {
                        // Stale id (deleted out from under us) — fall back to a
                        // blank create rather than getting stuck on the spinner.
                        _state.value = EffectEditorState(loaded = true)
                    }
                }
                dupeId != null -> {
                    val source = effectDao.findById(dupeId)
                    _state.value = EffectEditorState(
                        name = source?.let {
                            appContext.getString(
                                R.string.effects_copy_name,
                                effectDisplayName(appContext.resources, it.id, it.name),
                            )
                        } ?: "",
                        blocks = source?.let { decode(it.blocksJson) } ?: emptyList(),
                        isEdit = false,
                        loaded = true,
                    )
                }
                else -> _state.value = EffectEditorState(loaded = true)
            }
        }
    }

    fun onNameChange(value: String) {
        _state.value = _state.value.copy(name = value, nameError = false)
    }

    fun addBlock(block: EffectBlock) {
        _state.value = _state.value.copy(blocks = _state.value.blocks + block)
    }

    fun removeBlock(index: Int) {
        val blocks = _state.value.blocks
        if (index !in blocks.indices) return
        _state.value = _state.value.copy(blocks = blocks.toMutableList().apply { removeAt(index) })
    }

    /** Replace the block at [index] (the per-block sliders call this on change). */
    fun updateBlock(index: Int, block: EffectBlock) {
        val blocks = _state.value.blocks
        if (index !in blocks.indices) return
        _state.value = _state.value.copy(blocks = blocks.toMutableList().apply { this[index] = block })
    }

    fun moveUp(index: Int) = swap(index, index - 1)
    fun moveDown(index: Int) = swap(index, index + 1)

    private fun swap(a: Int, b: Int) {
        val blocks = _state.value.blocks
        if (a !in blocks.indices || b !in blocks.indices) return
        _state.value = _state.value.copy(
            blocks = blocks.toMutableList().apply { this[a] = blocks[b]; this[b] = blocks[a] },
        )
    }

    /**
     * Monotonic token for the latest preview/stop. A stopped preview's
     * coroutine still completes (Synthesizer.speak returns success on
     * cancellation) and must not overwrite the state a newer action set.
     * Main-thread only (UI callbacks + viewModelScope), so a plain var.
     */
    private var previewGeneration = 0L

    /**
     * Speak the default voice's preview line ([effectPreviewLine]) through
     * the in-progress chain. The "Playing" state clears when
     * [SpeechPlayer.speak] returns (it suspends until playback drains).
     */
    fun preview() {
        if (_state.value.preview is EffectPreviewState.Playing) return
        val generation = ++previewGeneration
        _state.value = _state.value.copy(preview = EffectPreviewState.Playing)
        viewModelScope.launch {
            val voiceId = settings.defaultVoiceId.first()
            if (voiceId.isBlank()) {
                if (generation != previewGeneration) return@launch
                _state.value = _state.value.copy(
                    preview = EffectPreviewState.Error(
                        R.string.effects_preview_pick_default_voice,
                    ),
                )
                return@launch
            }
            val text = effectPreviewLine(voiceDao, voiceId)
            val result =
                synthesizer.speak(text, voiceId, 1.0f, _state.value.blocks, null)
            if (generation != previewGeneration) return@launch // superseded
            _state.value = _state.value.copy(
                preview = result.fold(
                    onSuccess = { EffectPreviewState.Idle },
                    onFailure = {
                        EffectPreviewState.Error(R.string.effects_preview_failed, it.message)
                    },
                ),
            )
        }
    }

    fun stopPreview() {
        // Orphan the in-flight coroutine's terminal write (see previewGeneration).
        previewGeneration++
        synthesizer.cancel()
        _state.value = _state.value.copy(preview = EffectPreviewState.Idle)
    }

    /**
     * Validate + persist. Blank name is the only hard error (the chain may be
     * empty — that's a valid "dry" effect). Calls [onSaved] after the upsert so
     * the screen can pop back. Custom effects always save with isBuiltin=false.
     * False when the save was refused.
     */
    fun save(onSaved: () -> Unit): Boolean {
        val name = _state.value.name.trim()
        if (name.isBlank()) {
            _state.value = _state.value.copy(nameError = true)
            return false
        }
        viewModelScope.launch {
            effectDao.upsert(
                Effect(
                    id = saveId,
                    name = name,
                    isBuiltin = false,
                    blocksJson = EffectBlockJson.encode(_state.value.blocks),
                    createdAt = originalCreatedAt ?: System.currentTimeMillis(),
                ),
            )
            onSaved()
        }
        return true
    }

    override fun onCleared() {
        super.onCleared()
        // Only this screen's own preview: the player is a singleton, and an
        // unguarded cancel stopped a Speak read still playing (#312 M6).
        if (_state.value.preview is EffectPreviewState.Playing) synthesizer.cancel()
    }

    private fun decode(json: String): List<EffectBlock> =
        runCatching { EffectBlockJson.decode(json) }.getOrDefault(emptyList())

    private fun newCustomId(): String = "custom:${UUID.randomUUID()}"

    companion object {
        const val ARG_EDIT_ID = "editId"
        const val ARG_DUPE_ID = "dupeId"
    }
}
