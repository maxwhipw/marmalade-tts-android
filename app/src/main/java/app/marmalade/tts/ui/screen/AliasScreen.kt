package app.marmalade.tts.ui.screen

import android.content.res.Resources
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VoicePath
import app.marmalade.tts.data.aliasCardOrder
import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.Effect
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.components.MarmaladeSheet
import app.marmalade.tts.ui.components.RefusedSaveEffect
import app.marmalade.tts.ui.components.SpeedSlider
import app.marmalade.tts.ui.components.SteppedSliderTrack
import app.marmalade.tts.ui.components.effectDisplayName
import app.marmalade.tts.ui.components.effectDisplayOrder
import app.marmalade.tts.ui.components.languageName
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.MarmaladeStarOn
import app.marmalade.tts.ui.theme.MarmaladeStarOnDark
import app.marmalade.tts.ui.theme.MarmaladeToast
import app.marmalade.tts.ui.theme.MarmaladeToastInk
import app.marmalade.tts.ui.theme.depth
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   AliasScreen
//     │
//     ├── reads: AliasViewModel.aliases      ──► LazyColumn of alias cards
//     ├── reads: AliasViewModel.editorState  ──► AliasEditorSheet (modal)
//     ├── reads: AliasViewModel.voiceTree    ──► voice picker sheet
//     ├── reads: AppRoutingViewModel.mappings   ──► each card's routing strip
//     ├── reads: AppRoutingViewModel.sheetState ──► AppRoutingSheet (modal)
//     │
//     └── actions
//          ├── FAB → openEditor(null)             — create
//          ├── card tap → openEditor(alias)       — edit; delete lives inside
//          │                                        the editor sheet
//          ├── editor → setPrimary(name) / delete
//          └── routing strip → routing.openSheet(name)
//
//   Hosted by AppRoot: navigates back to SpeakScreen via the back arrow.
//
//   Per-app routing used to be its own screen hanging off Settings. It moved
//   here in the alias-routing redesign: the apps an alias speaks for are a
//   property of that alias, so they show on the alias card and are edited in a
//   sheet scoped to it. Two ViewModels back one screen — see AppRoutingViewModel.
// -----------------------------------------------------------------------------

/** What a tap on an alias notice (#302) does once it reaches the Aliases tab ([openAliasStep]). */
internal sealed interface OpenAliasStep {
    /** Nothing asked, or the aliases aren't read yet. */
    data object Wait : OpenAliasStep

    /** Forget the request and stay where the user is: the alias is gone, or an editor holds unsaved edits. */
    data object Drop : OpenAliasStep

    /** Open [alias] in the editor. */
    data class Open(val alias: VoiceAlias) : OpenAliasStep
}

/**
 * The tap's [aliasId] against the loaded [aliases] (#302 review F10, F13):
 * a deleted alias leaves the user on the list, and an open editor with
 * [unsavedEdits] is never replaced, so nothing typed is lost. An alias
 * notice's tap and "Choose another voice" (#312 L11) both go through it.
 */
internal fun openAliasStep(aliasId: String?, loaded: Boolean, aliases: List<VoiceAlias>, unsavedEdits: Boolean): OpenAliasStep {
    if (aliasId == null || !loaded) return OpenAliasStep.Wait
    val alias = aliases.firstOrNull { it.id == aliasId } ?: return OpenAliasStep.Drop
    return if (unsavedEdits) OpenAliasStep.Drop else OpenAliasStep.Open(alias)
}

/** Fully-rounded shape shared by this screen's chips, badges and action buttons. */
private val PillShape = RoundedCornerShape(999.dp)

/**
 * Voice aliases / personas — the user-saved bundle screen, and the home of
 * per-app voice routing.
 *
 * Each alias is a card: name, voice summary, speed/effect chips, and a strip
 * showing which apps speak with it. The card carries no persistent edit or
 * delete icons — tapping it opens the editor sheet, and delete lives inside
 * that sheet next to the fields it destroys.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AliasScreen(
    onBack: () -> Unit,
    onNavigateToVoices: () -> Unit,
    /** An alias id whose voice picker to open on arrival (the voices-changed card on Speak, #170). */
    chooseVoiceFor: String? = null,
    onChooseVoiceForHandled: () -> Unit = {},
    /** An alias id to open in the editor on arrival (a tap on an alias notice, #302B and #302C). */
    openAlias: String? = null,
    onOpenAliasHandled: () -> Unit = {},
    /** An empty alias's "Download" (#294, Max 2026-12-02 C): Engines, showing this engine. */
    onOpenEngine: (String) -> Unit = {},
    viewModel: AliasViewModel = hiltViewModel(),
    routingViewModel: AppRoutingViewModel = hiltViewModel(),
    voiceChangeViewModel: VoiceChangeViewModel = hiltViewModel(),
) {
    val aliases by viewModel.aliases.collectAsStateWithLifecycle()
    val aliasesLoaded by viewModel.aliasesLoaded.collectAsStateWithLifecycle()
    val editorState by viewModel.editorState.collectAsStateWithLifecycle()
    val primaries by viewModel.primaries.collectAsStateWithLifecycle()
    val effects by viewModel.effects.collectAsStateWithLifecycle()
    val voiceTree by viewModel.voiceTree.collectAsStateWithLifecycle()
    val pickerState by viewModel.pickerState.collectAsStateWithLifecycle()
    val voiceLatency by viewModel.voiceLatency.collectAsStateWithLifecycle()
    val showSpeedWarning by viewModel.showSpeedWarning.collectAsStateWithLifecycle()
    val previewState by viewModel.previewState.collectAsStateWithLifecycle()
    val emptyVoices by viewModel.emptyVoices.collectAsStateWithLifecycle()
    val editorVoice by viewModel.editorVoice.collectAsStateWithLifecycle()
    val aliasLanguages by viewModel.aliasLanguages.collectAsStateWithLifecycle()
    val retiredVoiceOrigins by viewModel.retiredVoiceOrigins.collectAsStateWithLifecycle()
    val visibleEngines by viewModel.visibleEngines.collectAsStateWithLifecycle()

    val mappings by routingViewModel.mappings.collectAsStateWithLifecycle()
    val installedApps by routingViewModel.installedApps.collectAsStateWithLifecycle()
    val aliasNames by routingViewModel.aliasNames.collectAsStateWithLifecycle()
    val routingSheet by routingViewModel.sheetState.collectAsStateWithLifecycle()

    val voiceChange by voiceChangeViewModel.ui.collectAsStateWithLifecycle()
    // The card lands above the first alias after the list has laid out, and a
    // lazy list keeps its first item in place, which hid the card above the
    // top edge. Show it when the list was at its top.
    val listState = rememberLazyListState()
    LaunchedEffect(voiceChange != null) {
        if (voiceChange != null && listState.firstVisibleItemIndex <= 1) listState.scrollToItem(0)
    }

    var pendingDelete by remember { mutableStateOf<VoiceAlias?>(null) }

    // "Choose another voice" on the voices-changed card (#170): that alias's
    // editor with its voice picker open, as if the user had tapped through.
    // Through openAliasStep like an alias notice (#312 L11): an editor with
    // unsaved edits is never replaced.
    fun chooseVoice(line: VoiceChangeLine) {
        when (val step = openAliasStep(line.aliasId, loaded = true, aliases, viewModel.hasUnsavedEdits())) {
            is OpenAliasStep.Open -> {
                viewModel.openEditor(step.alias)
                viewModel.openVoicePicker()
            }
            else -> if (aliases.none { it.id == line.aliasId }) onNavigateToVoices()
        }
    }
    // The same, asked for from Speak's card; waits for the aliases to load,
    // and drops a request for an alias since deleted.
    LaunchedEffect(chooseVoiceFor, aliases, aliasesLoaded) {
        when (val step = openAliasStep(chooseVoiceFor, aliasesLoaded, aliases, viewModel.hasUnsavedEdits())) {
            OpenAliasStep.Wait -> Unit
            OpenAliasStep.Drop -> onChooseVoiceForHandled()
            is OpenAliasStep.Open -> {
                viewModel.openEditor(step.alias)
                viewModel.openVoicePicker()
                onChooseVoiceForHandled()
            }
        }
    }
    // An alias notice (#302B, #302C): that alias's editor, where its note offers "Pick a voice".
    LaunchedEffect(openAlias, aliases, aliasesLoaded) {
        when (val step = openAliasStep(openAlias, aliasesLoaded, aliases, viewModel.hasUnsavedEdits())) {
            OpenAliasStep.Wait -> Unit
            OpenAliasStep.Drop -> onOpenAliasHandled()
            is OpenAliasStep.Open -> {
                viewModel.openEditor(step.alias)
                onOpenAliasHandled()
            }
        }
    }

    val orderedAliases = remember(aliases, mappings, primaries) {
        aliasCardOrder(aliases, primaries.ids, mappings.mapTo(mutableSetOf()) { it.aliasId })
    }
    val severalLanguages = primaries.byLanguage.size > 1

    // Dismissing the voice picker returns focus to whatever held it before
    // the sheet opened — the Name field — which pops the keyboard and drops
    // a cursor in it as if you'd asked to rename the alias. You didn't; you
    // picked a voice. Drop focus instead so the editor is just sitting there.
    val focusManager = LocalFocusManager.current
    LaunchedEffect(pickerState.isOpen) {
        if (!pickerState.isOpen) focusManager.clearFocus(force = true)
    }

    // Re-probe engine install state every time the screen becomes the active
    // destination. The VM's init does an initial probe; this catches the
    // Aliases → Engines → install → back-to-Aliases flow so a
    // freshly-installed engine appears in the editor's picker without a restart.
    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    // Leaving the screen with the picker open (a tab switch) keeps the VM and
    // the open sheet for the way back, but the voice sample stops here.
    DisposableEffect(Unit) {
        onDispose { viewModel.stopPreview() }
    }

    Scaffold(
        // Nested-Scaffold inset handoff — see SpeakScreen for the full note.
        // AppRoot's outer Scaffold owns status-bar insets; opt this inner
        // Scaffold + its TopAppBar out so the bar doesn't double-pad itself.
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.alias_title)) },
                windowInsets = WindowInsets(0),
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { viewModel.openEditor(null) },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.alias_create))
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!aliasesLoaded) {
                // Still loading (#280): an empty "No aliases yet" here would flash, and TalkBack could read it.
            } else if (aliases.isEmpty()) {
                EmptyState()
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 12.dp,
                        // Clear the FAB so the last card's routing strip stays
                        // reachable when the list is scrolled to the bottom.
                        bottom = 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    voiceChange?.let { ui ->
                        item(key = VOICE_CHANGE_KEY) {
                            Box(
                                Modifier.animateItem(
                                    fadeInSpec = MarmaladeMotion.base(),
                                    placementSpec = MarmaladeMotion.slow(),
                                    fadeOutSpec = MarmaladeMotion.fast(),
                                ),
                            ) {
                                VoiceChangeCardContent(
                                    ui = ui,
                                    onChooseVoice = ::chooseVoice,
                                    onDismiss = voiceChangeViewModel::dismiss,
                                )
                            }
                        }
                    }
                    items(items = orderedAliases, key = { it.name }) { alias ->
                        AliasCard(
                            // Keyed by name, so a new alias fades in, a deleted
                            // one fades out and the rest slide into place (as
                            // does a card the ordering above moves).
                            modifier = Modifier.animateItem(
                                fadeInSpec = MarmaladeMotion.base(),
                                placementSpec = MarmaladeMotion.slow(),
                                fadeOutSpec = MarmaladeMotion.fast(),
                            ),
                            alias = alias,
                            language = aliasLanguages[alias.id],
                            primaryFor = primaryLabel(primaries.languagesOf(alias.id), severalLanguages),
                            effectName = effects.firstOrNull { it.id == alias.effectId }
                                ?.let { effectDisplayName(it.id, it.name) }
                                ?: stringResource(R.string.alias_no_effect),
                            voicePath = viewModel.voicePathFor(alias),
                            routedApps = mappings.filter { it.aliasId == alias.id },
                            onOpenEditor = { viewModel.openEditor(alias) },
                            // An alias that can't speak takes no new apps (#294): its
                            // sheet only lets the apps already routed there go.
                            onOpenRouting = {
                                routingViewModel.openSheet(alias.id, alias.name, removeOnly = alias.id in emptyVoices)
                            },
                            empty = emptyVoices[alias.id],
                            wasVoice = viewModel.wasVoiceName(alias.id, alias.voiceId, retiredVoiceOrigins),
                            onPickVoice = {
                                viewModel.openEditor(alias)
                                viewModel.openVoicePicker()
                            },
                            onDownload = downloadEngineFor(emptyVoices[alias.id], visibleEngines)
                                ?.let { engine -> { onOpenEngine(engine) } },
                            // The last alias can't be deleted (see the editor's canDelete).
                            onRemove = if (aliases.size > 1) ({ pendingDelete = alias }) else null,
                        )
                    }
                }
            }
        }
    }

    if (editorState.isOpen) {
        AliasEditorSheet(
            state = editorState,
            empty = editorVoice.empty,
            wasVoice = editorState.voiceId.takeIf { it.isNotBlank() }
                ?.let { viewModel.wasVoiceName(editorState.editingId, it, retiredVoiceOrigins) },
            voicePath = editorState.voiceId.takeIf { it.isNotBlank() }
                ?.let { viewModel.voicePathFor(it, editorState.engine) },
            effects = effects,
            // Cannot delete the last remaining alias — the app's data model
            // assumes at least one alias (with one designated primary) exists
            // once any have been created. AliasViewModel.delete also defends
            // this invariant; hiding the button is the primary UX cue.
            canDelete = !editorState.isNew && aliases.size > 1,
            primarySwitches = editorVoice.primarySwitches,
            showSpeedWarning = showSpeedWarning,
            fallbackCandidates = viewModel.fallbackCandidates(),
            languages = viewModel.cloudLanguages(),
            onLanguageChange = viewModel::onEditorLanguageChange,
            onCopyForLanguage = viewModel::copyForLanguage,
            onSetPrimary = { language, on -> viewModel.setPrimary(editorState.editingId, language, on) },
            onNameChange = viewModel::onEditorNameChange,
            onOpenVoicePicker = viewModel::openVoicePicker,
            onDownload = downloadEngineFor(editorVoice.empty, visibleEngines)?.let { engine -> { onOpenEngine(engine) } },
            onFallbackChange = viewModel::onEditorFallbackChange,
            onSpeedChange = viewModel::onEditorSpeedChange,
            onSentencePauseChange = viewModel::onEditorSentencePauseChange,
            onEffectChange = viewModel::onEditorEffectChange,
            onDelete = {
                pendingDelete = aliases.firstOrNull { it.id == editorState.editingId }
            },
            onSave = viewModel::save,
            hasUnsavedEdits = viewModel::hasUnsavedEdits,
            onDismiss = viewModel::dismissEditor,
        )
    }

    if (pickerState.isOpen) {
        VoicePickerSheet(
            state = pickerState,
            tree = voiceTree,
            selectedVoiceId = editorState.voiceId,
            latency = voiceLatency,
            onQueryChange = viewModel::onPickerQueryChange,
            onSelectSource = viewModel::selectPickerSource,
            onSelectModel = viewModel::selectPickerModel,
            onPick = viewModel::pickVoice,
            onBack = viewModel::pickerBack,
            onDismiss = viewModel::dismissVoicePicker,
            previewState = previewState,
            canPreview = viewModel::canPreview,
            onTogglePreview = { voice -> viewModel.togglePreview(voice) },
        )
    }

    if (routingSheet.isOpen) {
        AppRoutingSheet(
            state = routingSheet,
            installedApps = installedApps,
            mappings = mappings,
            aliasNames = aliasNames,
            onQueryChange = routingViewModel::onQueryChange,
            onToggle = routingViewModel::toggle,
            onSave = routingViewModel::saveRouting,
            onDismiss = routingViewModel::dismissSheet,
        )
    }

    pendingDelete?.let { alias ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.alias_delete_title, alias.name)) },
            text = { Text(stringResource(R.string.alias_delete_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.delete(alias.id)
                        pendingDelete = null
                        // The editor sheet is still open behind this dialog,
                        // editing the row we just deleted.
                        viewModel.dismissEditor()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) { Text(stringResource(R.string.alias_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.alias_cancel))
                }
            },
        )
    }
}

@Composable
private fun EmptyState() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.alias_empty_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.alias_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One alias on the list.
 *
 * The card is entirely a tap target that opens the editor — no edit pencil,
 * no trash icon, and no primary star. The star was a second way of saying
 * what the PRIMARY pill already says, and it was the only control on the
 * card that did something other than open the editor; the "Primary for"
 * switches live in the editor (#319).
 */
@Composable
private fun AliasCard(
    alias: VoiceAlias,
    /** The language it speaks (one per alias, #319): its plain chip (a primary's star is on the routing strip, #337). */
    language: String?,
    primaryFor: PrimaryLabel?,
    effectName: String,
    voicePath: VoicePath,
    routedApps: List<AppAliasMapping>,
    onOpenEditor: () -> Unit,
    onOpenRouting: () -> Unit,
    modifier: Modifier = Modifier,
    empty: EmptyVoice? = null,
    /** The voice an empty alias had, for "was …"; null leaves that out (#299). */
    wasVoice: String? = null,
    onPickVoice: () -> Unit = {},
    onDownload: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    // An alias that can't speak (#294) gets an edge in the note's ink.
    val edge = empty?.let { BorderStroke(1.5.dp, emptyNoteColors().ink) }
    val body: @Composable ColumnScope.() -> Unit = {
        AliasCardBody(alias, language, primaryFor, effectName, voicePath, routedApps, onOpenRouting, empty, wasVoice, onPickVoice, onDownload, onRemove)
    }
    // Dark mode gets the lab's card (hairline, soft shadow); light mode keeps
    // the plain Material card it had, by Max's pick in the #83 lab (G).
    if (MaterialTheme.depth.isDark) {
        MarmaladeCard(modifier = modifier.fillMaxWidth(), onClick = onOpenEditor, border = edge, content = body)
    } else {
        Card(modifier = modifier.fillMaxWidth().clickable(onClick = onOpenEditor), border = edge, content = body)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AliasCardBody(
    alias: VoiceAlias,
    language: String?,
    primaryFor: PrimaryLabel?,
    effectName: String,
    voicePath: VoicePath,
    routedApps: List<AppAliasMapping>,
    onOpenRouting: () -> Unit,
    empty: EmptyVoice?,
    wasVoice: String?,
    onPickVoice: () -> Unit,
    onDownload: (() -> Unit)?,
    onRemove: (() -> Unit)?,
) {
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        // The star used to sit in its own leading column, which left a
        // 48dp empty gutter down the left of every card and made the
        // whole row read lopsided. Inline with the name it reads as what
        // it is — a property of the alias, not a separate control column.
        Column(modifier = Modifier.padding(horizontal = 14.dp)) {
            // A primary shows as the star tile on its routing strip below
            // (#337); the PRIMARY pill that sat here is gone.
            Text(
                text = alias.name,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = when {
                    empty == null -> voicePath.summary
                    wasVoice == null -> stringResource(R.string.alias_empty_no_voice)
                    else -> stringResource(R.string.alias_empty_no_voice) + " · " +
                        stringResource(R.string.alias_empty_was, wasVoice)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (empty != null) {
                Spacer(Modifier.height(8.dp))
                EmptyVoiceNote(
                    reason = emptyVoiceReason(empty),
                    onPickVoice = onPickVoice,
                    onDownload = onDownload,
                    onRemove = onRemove,
                    aliasName = alias.name,
                )
            }
            Spacer(Modifier.height(10.dp))
            // Wraps rather than squeezing the last chip at large font sizes
            // or with a long effect name.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Whether an alias needs the network decides whether it
                // can fail, so it leads — and it's the only filled chip,
                // which is what makes it readable at a glance in a row
                // of otherwise identical outlines.
                // An alias with no voice runs nowhere, so it has no such chip (#294).
                if (empty == null) {
                    MetaChip(
                        text = stringResource(
                            if (voicePath.isCloud) {
                                R.string.alias_chip_cloud
                            } else {
                                R.string.alias_chip_on_device
                            },
                        ),
                        filled = true,
                        leadingCloud = voicePath.isCloud,
                    )
                }
                if (language != null) LanguageChip(language)
                MetaChip(text = stringResource(R.string.alias_speed_chip, alias.speed))
                MetaChip(text = effectName)
            }
        }
        // An alias that can't speak doesn't invite routing (#294): no new app
        // may be routed to a silent alias. Apps already routed there still show,
        // and their sheet only lets them go. A primary always shows its strip:
        // it holds the card's one star and "Primary for …" (#337).
        if (showsRoutingStrip(canSpeak = empty == null, hasRoutes = routedApps.isNotEmpty(), primary = primaryFor != null)) {
            Spacer(Modifier.height(10.dp))
            RoutingStrip(
                aliasName = alias.name,
                routedApps = routedApps,
                primaryFor = primaryFor,
                canSpeak = empty == null,
                onClick = onOpenRouting,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
    }
}

/**
 * "Which apps speak with this alias" — routing state, shown on the alias it
 * belongs to.
 *
 * A primary alias gets an extra line spelling out the fallback rule ("…and
 * everything you haven't routed", in its languages when there are several). That rule governs most synthesis
 * calls the app serves and had no UI anywhere before this.
 */
@Composable
private fun RoutingStrip(
    aliasName: String,
    routedApps: List<AppAliasMapping>,
    primaryFor: PrimaryLabel?,
    /** False for an alias with no voice (#294): its strip opens only to let routed apps go. */
    canSpeak: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.small
    val depth = MaterialTheme.depth
    val isPrimary = primaryFor != null
    val unrouted = primaryFor?.languages?.let { stringResource(R.string.alias_language_in_unrouted_apps, it) }
        ?: stringResource(R.string.alias_all_unrouted_apps)

    // A non-primary alias with no routes has nothing to report, so it gets an
    // invitation instead of an empty state. The primary always has something
    // to say — it reads every unrouted app (in its languages).
    if (routedApps.isEmpty() && !isPrimary) {
        // Ghost ink in dark, not a hairline: a dash broken into gaps needs a
        // little more weight than a solid edge to read at all. Light keeps
        // its original outline (#83 G).
        val outline = if (depth.isDark) depth.ghost else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable(onClick = onClick)
                .drawBehind {
                    drawRoundRect(
                        color = outline,
                        cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx()),
                        style = Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(
                                floatArrayOf(8.dp.toPx(), 6.dp.toPx()),
                            ),
                        ),
                    )
                }
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = stringResource(R.string.alias_route_apps_to, aliasName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    // Which apps are routed is otherwise conveyed by launcher icons alone —
    // nothing a screen reader can read. The names replace the icon row and
    // the "3 apps" count in a single announcement.
    val appNames = rememberAppLabels(routedApps.map { it.packageName })
    val routingSummary = routingStripSpoken(LocalContext.current.resources, appNames, primaryFor)

    // With one language, the primary's strip is a statement, not a control:
    // routing an app to it changes nothing, it already reads every app the
    // user hasn't routed elsewhere. With several, a route gives it the app's
    // unclear text too, so it opens the picker like any other alias; and so
    // does one that has routes (it kept them when it became primary), or the
    // apps could never be released.
    val tappable = routingStripTappable(isPrimary, primaryFor?.languages != null, routedApps.isNotEmpty(), canSpeak)
    //
    // Dark: the agent-cards lab's "pointer" row, a faint ink wash with a
    // hairline, so it reads as a panel set into the card rather than a second
    // card. Light keeps its original tonal panel (#83 G).
    Surface(
        shape = shape,
        color = if (depth.isDark) depth.hover else MaterialTheme.colorScheme.surfaceVariant,
        border = if (depth.isDark) BorderStroke(1.dp, depth.line) else null,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .then(if (tappable) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = routingSummary },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Cap the icon stack — past four the count carries the meaning and
            // more icons just crowd the label out of the row.
            for (mapping in routedApps.take(stripIconCount(routedApps.size, isPrimary))) {
                AppIcon(packageName = mapping.packageName, size = 30.dp)
                Spacer(Modifier.size(5.dp))
            }
            // The primary gets a synthetic "every app" tile in the same
            // slot real app icons occupy, after its routed apps' (the
            // "+ all unrouted" line beside it): a member of the same family
            // instead of a bare line of text. It is the card's one star in
            // every state (#337).
            if (isPrimary) {
                if (routedApps.isNotEmpty()) Spacer(Modifier.size(5.dp))
                AllAppsIcon(size = 30.dp)
                Spacer(Modifier.size(10.dp))
            } else if (routedApps.isNotEmpty()) {
                Spacer(Modifier.size(5.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (routedApps.isEmpty()) {
                        unrouted
                    } else {
                        pluralStringResource(
                            R.plurals.alias_app_count,
                            routedApps.size,
                            routedApps.size,
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (isPrimary && routedApps.isNotEmpty()) {
                    Text(
                        text = if (primaryFor?.languages == null) stringResource(R.string.alias_plus_all_unrouted) else "+ $unrouted",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // No chevron where there's nothing to drill into.
            if (tappable) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(
                        R.string.alias_choose_apps_for,
                        aliasName,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private const val MAX_STRIP_ICONS = 4

/**
 * Whether an alias card shows its routing strip: a primary always, since the
 * strip holds its one star and "Primary for …" (#337), even one whose voice
 * is gone; otherwise an alias that can speak, or one with apps to let go (#294).
 */
internal fun showsRoutingStrip(canSpeak: Boolean, hasRoutes: Boolean, primary: Boolean): Boolean =
    canSpeak || hasRoutes || primary

/**
 * Whether the strip opens the app picker. Routed apps can always be let go.
 * A silent alias invites no new route (#294). With one language the
 * primary's strip is a statement: it already reads every unrouted app.
 */
internal fun routingStripTappable(primary: Boolean, severalLanguages: Boolean, hasRoutes: Boolean, canSpeak: Boolean): Boolean =
    hasRoutes || (canSpeak && (!primary || severalLanguages))

/**
 * App icons on the strip: at most [MAX_STRIP_ICONS], one fewer on a primary,
 * whose star tile takes the last slot (#337 review: at the largest font, four
 * icons plus the tile wrapped "+ English in all unrouted apps" to four lines;
 * the count says how many).
 */
internal fun stripIconCount(routed: Int, primary: Boolean): Int =
    minOf(routed, if (primary) MAX_STRIP_ICONS - 1 else MAX_STRIP_ICONS)

/**
 * What TalkBack reads for the routing strip: the routed apps by name (the
 * icons say nothing to a screen reader), and on a primary "Primary for
 * <language>" first, which the language chip said until #337 took its star.
 */
internal fun routingStripSpoken(res: Resources, appNames: List<String>, primaryFor: PrimaryLabel?): String {
    val unrouted = primaryFor?.languages?.let { res.getString(R.string.alias_language_in_unrouted_apps, it) }
        ?: res.getString(R.string.alias_all_unrouted_apps)
    val summary = when {
        primaryFor?.languages != null -> res.getString(R.string.alias_routed_apps, (appNames + unrouted).joinToString(", "))
        appNames.isEmpty() -> res.getString(R.string.alias_routed_apps_unrouted_only)
        primaryFor != null -> res.getString(R.string.alias_routed_apps_with_unrouted, appNames.joinToString(", "))
        else -> res.getString(R.string.alias_routed_apps, appNames.joinToString(", "))
    }
    return if (primaryFor == null) summary else res.getString(R.string.alias_primary_for, primaryFor.names) + ", " + summary
}

/** The voices-changed card's list key: alias cards are keyed by name, and no typed name holds a NUL. */
private const val VOICE_CHANGE_KEY = "\u0000voiceChange"

/**
 * Stand-in tile for "every app" on the primary alias's routing strip.
 *
 * Deliberately the same size and shape as a real launcher icon so it reads
 * as one more entry in the icon row rather than decoration.
 */
@Composable
private fun AllAppsIcon(size: Dp) {
    // Orange with a small lift in light, as it always was; toast in dark,
    // where bright orange is off-brand, flat with a hairline like the real
    // tiles beside it (see AppIconTile).
    val dark = MaterialTheme.depth.isDark
    Surface(
        shape = RoundedCornerShape(size / 4),
        color = if (dark) MarmaladeToast else MaterialTheme.colorScheme.primary,
        shadowElevation = if (dark) 0.dp else 2.dp,
        border = if (dark) BorderStroke(1.dp, MaterialTheme.depth.line) else null,
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Filled.Star,
                contentDescription = null,
                tint = if (dark) MarmaladeToastInk else MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(size * 0.6f),
            )
        }
    }
}

/**
 * Create/edit an alias.
 *
 * A bottom sheet rather than the AlertDialog this used to be: six fields plus
 * a destructive action is more than a dialog wants to carry, and the sheet
 * gives the effect picker room to breathe.
 *
 * Delete lives here. On the list row it was a permanent hazard beside a tap
 * target; here it sits with the thing it deletes, behind a confirmation.
 *
 * Leaving with unsaved edits (swipe, scrim tap, Back) asks "Discard changes?"
 * first (#131); with none it closes silently. Swipe and scrim tap ask through
 * the sheet's `confirmValueChange`, which keeps the sheet up when it says no.
 * Back doesn't consult it (material3 1.3.1 hides the sheet, then reports the
 * dismissal), so the sheet's own Back is off and a [BackHandler] inside the
 * sheet, which lands on the sheet window's dispatcher, does the same check.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AliasEditorSheet(
    state: EditorState,
    /** Why the selected voice can't speak (#294), or null. */
    empty: EmptyVoice?,
    /** The voice the alias had, for "was …" under an empty voice (#299). */
    wasVoice: String?,
    voicePath: VoicePath?,
    effects: List<Effect>,
    canDelete: Boolean,
    primarySwitches: List<PrimarySwitch>,
    showSpeedWarning: Boolean,
    fallbackCandidates: List<VoiceAlias>,
    /** The languages a cloud alias can have (#319). */
    languages: List<String>,
    onLanguageChange: (String) -> Unit,
    /** False while the open alias has unsaved edits, unless discarding them (then it asks first). */
    onCopyForLanguage: (language: String, discard: Boolean) -> Boolean,
    onSetPrimary: (language: String, on: Boolean) -> Unit,
    onNameChange: (String) -> Unit,
    onOpenVoicePicker: () -> Unit,
    /** Set when the selected voice's engine isn't downloaded: the note's "Download". */
    onDownload: (() -> Unit)?,
    onFallbackChange: (String?) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onSentencePauseChange: (SentencePause) -> Unit,
    onEffectChange: (String?) -> Unit,
    onDelete: () -> Unit,
    /** False when the save was refused ([EditorState.error]). */
    onSave: () -> Boolean,
    hasUnsavedEdits: () -> Boolean,
    onDismiss: () -> Unit,
) {
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    // "Copy for another language" waiting on "Discard changes?" (#325 review L2).
    var copyAfterDiscard by rememberSaveable { mutableStateOf<String?>(null) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target ->
            if (target == SheetValue.Hidden && hasUnsavedEdits()) {
                confirmDiscard = true
                false
            } else {
                true
            }
        },
    )
    val scope = rememberCoroutineScope()

    MarmaladeSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler {
            if (hasUnsavedEdits()) {
                confirmDiscard = true
            } else {
                scope.launch { sheetState.hide() }.invokeOnCompletion {
                    if (!sheetState.isVisible) onDismiss()
                }
            }
        }
        var refusedSaves by remember { mutableIntStateOf(0) }
        val formScroll = rememberScrollState()
        RefusedSaveEffect(refusedSaves, formScroll, errorTextFor(state.error))
        Column(
            modifier = Modifier
                .verticalScroll(formScroll)
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (state.isNew) {
                    stringResource(R.string.alias_create)
                } else {
                    stringResource(R.string.alias_edit_title, state.originalName.orEmpty())
                },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )

            OutlinedTextField(
                value = state.name,
                onValueChange = onNameChange,
                label = { Text(stringResource(R.string.alias_name_label)) },
                singleLine = true,
                supportingText = {
                    Text(
                        text = stringResource(
                            errorTextFor(state.error) ?: R.string.alias_name_help,
                        ),
                        color = if (state.error != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                isError = state.error is SaveError.InvalidName ||
                    state.error is SaveError.NameTaken,
                modifier = Modifier.fillMaxWidth(),
            )

            // One row for both kinds of voice. The engine and voice used to
            // be separate dropdowns, which let them drift out of step and
            // forced the user to know which engine owned a voice before
            // they could pick it. Now the row opens the drill-down picker
            // and the two move together — see AliasViewModel.pickVoice.
            // A voice that can't speak (#294): the note, then the field reads "No voice".
            if (empty != null) {
                EmptyVoiceNote(reason = emptyVoiceReason(empty), onPickVoice = onOpenVoicePicker, onDownload = onDownload)
            }
            VoiceRowField(
                path = voicePath,
                empty = empty != null,
                wasVoice = wasVoice,
                isError = state.error is SaveError.MissingVoice,
                onClick = onOpenVoicePicker,
            )

            // Only cloud voices can fail for want of a network, so the
            // fallback only appears for them. Hidden entirely otherwise
            // rather than shown disabled — a permanently-greyed control on
            // every on-device alias would be noise.
            // A cloud alias speaks one language, like an on-device one (Max
            // 2026-12-03 22:00); an on-device voice's is its own.
            if (voicePath?.isCloud == true && state.language != null) {
                LanguagePicker(selected = state.language, options = languages, onPick = onLanguageChange)
            }
            if (voicePath?.isCloud == true) {
                FallbackPicker(
                    selected = state.fallbackAliasId,
                    candidates = fallbackCandidates,
                    onPick = onFallbackChange,
                )
            }

            Column {
                val speedText = stringResource(R.string.alias_speed_chip, state.speed)
                val speedLabel = stringResource(R.string.alias_speed)
                Text(
                    text = stringResource(R.string.alias_speed_label, speedText),
                    style = MaterialTheme.typography.bodyMedium,
                )
                // Shared with the reader's alias dial (#71).
                SpeedSlider(
                    value = state.speed,
                    onValueChange = onSpeedChange,
                    label = speedLabel,
                    valueText = speedText,
                )
                // Time-stretched playback can outrun the slower engines'
                // rendering — the adaptive pre-roll covers most of it, but the
                // user should know why fast speech starts later and can still
                // hesitate between sentences. Whether to warn is decided per
                // engine-on-this-device by the ViewModel (measured/predicted
                // RTF × speed), not a static threshold — see
                // AliasViewModel.showSpeedWarning. The reader sheet mirrors it.
                if (showSpeedWarning) {
                    // The ⚠️ lead is composed here, not baked into the string,
                    // which the reader's alias dial shares.
                    Text(
                        text = "⚠️ " + stringResource(R.string.alias_speed_perf_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // The pause between sentences (#96) is the app's own silence, so it
            // works for every on-device voice. Hidden for cloud voices: their
            // audio comes back a request at a time, and a pause per sentence
            // would mean a paid request per sentence.
            if (voicePath?.isCloud != true) {
                SentencePauseSlider(
                    value = state.sentencePause,
                    onChange = onSentencePauseChange,
                )
            }

            EffectPicker(
                effects = effects,
                selectedId = state.effectId,
                onPick = onEffectChange,
            )

            if (primarySwitches.isNotEmpty()) PrimarySwitches(primarySwitches, onSetPrimary)

            // The same voice for another language: a new alias, opened unsaved.
            if (!state.isNew && voicePath?.isCloud == true && state.language != null) {
                var copying by remember { mutableStateOf(false) }
                TextButton(onClick = { copying = true }) { Text(stringResource(R.string.alias_copy_for_language)) }
                if (copying) {
                    LanguageDialog(
                        title = stringResource(R.string.alias_copy_for_language),
                        options = languages - state.language,
                        onPick = {
                            copying = false
                            if (!onCopyForLanguage(it, false)) {
                                copyAfterDiscard = it
                                confirmDiscard = true
                            }
                        },
                        onDismiss = { copying = false },
                    )
                }
            }

            // Pocket speaks the language of its engine, and English Pocket
            // English, so its language field is shown disabled at English
            // rather than removed: the fact that the language is fixed is
            // itself worth showing, and a control that vanishes between
            // voices reads as a missing feature. (Kitten could also read
            // other languages through espeak, with an accent; it left in
            // #235.)
            //
            // Cloud voices have no field at all: the provider does its own
            // text processing server-side, so there is no language of ours
            // to state. VITS Marmalade likewise: each voice pack fixes its
            // own language, so an "English only" note would be wrong.
            if (state.engine in ENGLISH_ONLY_ENGINES) EnglishOnlyLanguageField()

            // No Cancel: the sheet already dismisses on swipe, scrim tap and
            // back, so it was a fourth control earning nothing.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canDelete) {
                    TextButton(
                        onClick = onDelete,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) { Text(stringResource(R.string.alias_delete)) }
                }
                Spacer(Modifier.weight(1f))
                Button(onClick = { if (!onSave()) refusedSaves++ }) { Text(stringResource(R.string.alias_save)) }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false; copyAfterDiscard = null },
            title = { Text(stringResource(R.string.alias_discard_title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        val copy = copyAfterDiscard
                        copyAfterDiscard = null
                        if (copy != null) onCopyForLanguage(copy, true) else onDismiss()
                    },
                ) { Text(stringResource(R.string.alias_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false; copyAfterDiscard = null }) {
                    Text(stringResource(R.string.alias_keep_editing))
                }
            },
        )
    }
}

/**
 * The alias editor's pause between sentences (#96): four named stops on a
 * slider styled like Speed's (Max picked the slider over chips, 2026-10-23).
 * The label and TalkBack say the stop's name; the ends are named under the
 * track. A paragraph break gets 1.5× the stop's pause
 * ([SentencePause.paragraphMs]); the label doesn't spell that out.
 */
@Composable
private fun SentencePauseSlider(
    value: SentencePause,
    onChange: (SentencePause) -> Unit,
) {
    Column {
        val valueText = stringResource(sentencePauseName(value))
        Text(
            text = stringResource(R.string.alias_sentence_pause_label, valueText),
            style = MaterialTheme.typography.bodyMedium,
        )
        val haptics = LocalHapticFeedback.current
        val name = stringResource(R.string.alias_sentence_pause)
        Slider(
            value = value.ordinal.toFloat(),
            onValueChange = {
                val stop = SentencePause.entries[it.roundToInt().coerceIn(0, SentencePause.entries.size - 1)]
                if (stop != value) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onChange(stop)
                }
            },
            valueRange = 0f..(SentencePause.entries.size - 1).toFloat(),
            // Slider's `steps` counts only the stops between the ends.
            steps = SentencePause.entries.size - 2,
            track = { SteppedSliderTrack(it) },
            modifier = Modifier.semantics {
                contentDescription = name
                stateDescription = valueText
            },
        )
        // The slider's state already speaks the stop, so TalkBack skips these.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clearAndSetSemantics {},
        ) {
            Text(
                text = stringResource(sentencePauseName(SentencePause.entries.first())),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = stringResource(sentencePauseName(SentencePause.entries.last())),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun sentencePauseName(pause: SentencePause): Int = when (pause) {
    SentencePause.NATURAL -> R.string.alias_sentence_pause_natural
    SentencePause.SHORT -> R.string.alias_sentence_pause_short
    SentencePause.MEDIUM -> R.string.alias_sentence_pause_medium
    SentencePause.LONG -> R.string.alias_sentence_pause_long
}

/**
 * The alias editor's single voice field.
 *
 * Shows the voice name with its collapsed path underneath — "Pocket TTS"
 * for an on-device voice, "Venice › ElevenLabs Turbo v2.5" for a cloud one.
 * Identical for both kinds: the editor deliberately does not branch on
 * whether a voice needs the network, which is what keeps one code path for
 * a hierarchy that is two levels deep on device and three in the cloud.
 */
@Composable
private fun VoiceRowField(
    path: VoicePath?,
    isError: Boolean,
    onClick: () -> Unit,
    /** The voice can't speak (#294): "No voice", with what it was under it. */
    empty: Boolean = false,
    /** What it was ([AliasViewModel.wasVoiceName]); null leaves the line out (#299). */
    wasVoice: String? = null,
) {
    PickerField(
        label = stringResource(R.string.alias_voice_label),
        value = when {
            empty -> stringResource(R.string.alias_empty_no_voice)
            else -> path?.voice ?: stringResource(R.string.alias_voice_placeholder)
        },
        supporting = if (empty) wasVoice?.let { stringResource(R.string.alias_empty_was, it) } else path?.collapsed,
        isPlaceholder = path == null || empty,
        isError = isError,
        errorText = stringResource(R.string.alias_voice_error),
        onClick = onClick,
    )
}

/**
 * A field that only looks like one: label, current value, chevron, and the
 * whole surface as the tap target.
 *
 * Every choice in the editor that opens its own picker uses this instead of a
 * read-only [OutlinedTextField]. A read-only text field still takes focus and
 * pops the keyboard, and only its trailing icon answers a tap — so the field
 * you obviously meant to press does nothing.
 */
@Composable
private fun PickerField(
    label: String,
    value: String,
    onClick: () -> Unit,
    supporting: String? = null,
    isPlaceholder: Boolean = false,
    isError: Boolean = false,
    errorText: String? = null,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        // The label sits outside the tappable Surface, so a screen reader
        // landing on the control would otherwise announce the value alone
        // ("Aria", not "Voice: Aria"). Name the control explicitly.
        val spoken = if (supporting != null) "$value, $supporting" else value
        // The raised step of the surface ramp with a hairline: it sits up off
        // the sheet like the lab's voice row. Only an error colours the edge.
        Surface(
            onClick = onClick,
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.depth.raised,
            border = BorderStroke(
                width = 1.dp,
                color = if (isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.depth.line2
                },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "$label: $spoken" },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (isPlaceholder) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (supporting != null) {
                        Text(
                            text = supporting,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (isError && errorText != null) {
            Text(
                text = errorText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp),
            )
        }
    }
}

/**
 * Picks an effect (built-in or custom) from the DB-backed [effects] list, or
 * "No effect" (writes null). Replaces the old fixed [EffectPreset] dropdown —
 * any of the seeded CLI presets (and future user effects) can be assigned.
 */
@Composable
private fun EffectPicker(
    effects: List<Effect>,
    selectedId: String?,
    onPick: (String?) -> Unit,
) {
    // A modal picker (not a DropdownMenu) because the built-in catalog has
    // grown past 20 entries — the dropdown's popup clipped at the bottom of
    // its container and hid items like Walkie-talkie. AlertDialog's
    // scrollable content surface handles arbitrary list length reliably.
    var showPicker by remember { mutableStateOf(false) }
    val noEffect = stringResource(R.string.alias_no_effect)
    val selectedLabel = effects.firstOrNull { it.id == selectedId }
        ?.let { effectDisplayName(it.id, it.name) } ?: noEffect
    // Built-ins by their names in the app language, as on the Effects tab.
    val resources = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val ordered = remember(effects, locale) {
        effectDisplayOrder(effects, locale, Effect::isBuiltin) { effectDisplayName(resources, it.id, it.name) }
    }
    PickerField(
        label = stringResource(R.string.alias_effect_label),
        value = selectedLabel,
        isPlaceholder = selectedId == null,
        onClick = { showPicker = true },
    )
    if (showPicker) {
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text(stringResource(R.string.alias_pick_effect)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    EffectPickerRow(noEffect) { onPick(null); showPicker = false }
                    for (effect in ordered) {
                        EffectPickerRow(effectDisplayName(effect.id, effect.name)) { onPick(effect.id); showPicker = false }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPicker = false }) {
                    Text(stringResource(R.string.alias_cancel))
                }
            },
        )
    }
}

@Composable
private fun EffectPickerRow(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
    )
}

/**
 * The language field of an English-only engine: the standard disabled
 * field (greyed, no focus, its menu icon disabled), pinned to English (US),
 * with a note saying so.
 */
@Composable
private fun EnglishOnlyLanguageField() {
    OutlinedTextField(
        value = stringResource(R.string.alias_lang_en_us),
        onValueChange = { /* read-only */ },
        readOnly = true,
        enabled = false,
        label = { Text(stringResource(R.string.alias_phonemization_language)) },
        supportingText = { Text(stringResource(R.string.alias_lang_engine_english_only)) },
        trailingIcon = {
            // The text field's `enabled` does not reach its slots, so the
            // icon is disabled in its own right.
            IconButton(onClick = {}, enabled = false) {
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = stringResource(R.string.alias_pick_phonemization_language),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Engines whose alias editor shows [EnglishOnlyLanguageField]: English Pocket and small Pocket. */
private val ENGLISH_ONLY_ENGINES: Set<String> = setOf(
    PocketVoiceCatalog.ENGINE,
    SmallPocket.ENGINE,
)

@StringRes
private fun errorTextFor(error: SaveError?): Int? = when (error) {
    SaveError.InvalidName -> R.string.alias_name_help
    SaveError.NameTaken -> R.string.alias_error_name_taken
    SaveError.MissingVoice -> R.string.alias_error_missing_voice
    null -> null
}

/**
 * Picks the alias a cloud voice falls back to when the network is gone.
 *
 * Candidates are on-device aliases only — a cloud alias can't rescue
 * another cloud alias from the same dead network. "Automatic" (nothing
 * picked): whoever speaks the text's language on the phone takes over
 * (service/SpeakerResolver, #319).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FallbackPicker(
    /** [VoiceAlias.id] of the chosen fallback, or null for none. */
    selected: String?,
    candidates: List<VoiceAlias>,
    onPick: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        if (candidates.isEmpty()) {
            Text(
                text = stringResource(R.string.alias_no_fallback_candidates),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            // [selected] is an alias id; show that alias's name. An id that
            // matches no candidate (its alias was deleted, or has since become
            // a cloud alias) counts as not picked: "Automatic".
            OutlinedTextField(
                value = candidates.firstOrNull { it.id == selected }?.name
                    ?: stringResource(R.string.alias_fallback_automatic),
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.alias_offline_fallback)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
            // Dressed like MarmaladeMenu (raised step, hairline, no tonal
            // tint), which can't stand in here: the exposed menu anchors to
            // its text field through this box's scope.
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                shape = MaterialTheme.shapes.small,
                containerColor = MaterialTheme.depth.raised,
                tonalElevation = 0.dp,
                shadowElevation = 8.dp,
                border = BorderStroke(1.dp, MaterialTheme.depth.line2),
            ) {
                for (alias in candidates) {
                    DropdownMenuItem(
                        text = { Text(alias.name) },
                        onClick = { onPick(alias.id); expanded = false },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.alias_fallback_automatic)) },
                    onClick = { onPick(null); expanded = false },
                )
            }
        }
    }
}

/** A primary alias's [languages] by name ("German, English") for the unrouted-apps line, null when every alias is in one language (#319). */
internal data class PrimaryLabel(
    val languages: String?,
    /** The languages it is primary for, by name: TalkBack's "Primary for <names>" on the routing strip (#337). */
    val names: String = languages.orEmpty(),
)

@Composable
private fun primaryLabel(languages: List<String>, several: Boolean): PrimaryLabel? {
    if (languages.isEmpty()) return null
    val locale = LocalConfiguration.current.locales[0]
    val names = languages.joinToString(", ") { languageName(it, locale) }
    return PrimaryLabel(if (several) names else null, names)
}

/**
 * The editor's "Primary for <language>" rows (#319), in place of the old
 * "Make primary" button: a rounded star toggle since #324 (Max's pick
 * 2026-12-05, primary-star-lab; the cards' routing strip keeps its pointy
 * star). It behaves as the switch did: one that can't be emptied (the last
 * on-device primary) says what to do instead when it is tapped, and TalkBack
 * hears a toggle "Primary for German", checked or not, with that hint.
 */
@Composable
private fun PrimarySwitches(switches: List<PrimarySwitch>, onSet: (language: String, on: Boolean) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val context = LocalContext.current
    val instead = stringResource(R.string.alias_primary_locked)
    Column {
        for (switch in switches) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Checkbox, onClickLabel = if (switch.locked) instead else null) {
                        if (switch.locked) Toast.makeText(context, instead, Toast.LENGTH_SHORT).show()
                        else onSet(switch.language, !switch.on)
                    }
                    .semantics { toggleableState = ToggleableState(switch.on) }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.alias_primary_for, languageName(switch.language, locale)),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    PrimaryStar(on = switch.on, modifier = Modifier.size(24.dp))
                }
            }
        }
    }
}

/**
 * The editor's rounded primary star (#324, the lab's): a 5-point star in a
 * 24-unit box, outer radius 8.2, inner 4.4, centred at (12, 12.7), drawn with
 * a 2.6 round-joined outline (the rounded tips); filled when [on].
 */
@Composable
private fun PrimaryStar(on: Boolean, modifier: Modifier = Modifier) {
    val color = when {
        !on -> MaterialTheme.depth.dim
        MaterialTheme.depth.isDark -> MarmaladeStarOnDark
        else -> MarmaladeStarOn
    }
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val star = Path().apply {
            for (k in 0 until 10) {
                val a = -PI / 2 + k * PI / 5
                val r = if (k % 2 == 0) 8.2f else 4.4f
                val x = (12f + r * cos(a).toFloat()) * unit
                val y = (12.7f + r * sin(a).toFloat()) * unit
                if (k == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
        if (on) drawPath(star, color)
        drawPath(star, color, style = Stroke(width = 2.6f * unit, join = StrokeJoin.Round))
    }
}

/** A cloud alias's "Language" row (#319): the languages the app can tell apart in a text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePicker(selected: String, options: List<String>, onPick: (String) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = languageName(selected, locale),
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.alias_language)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        // Dressed like the offline fallback's menu.
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.small,
            containerColor = MaterialTheme.depth.raised,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, MaterialTheme.depth.line2),
        ) {
            for (language in options) {
                DropdownMenuItem(
                    text = { Text(languageName(language, locale)) },
                    onClick = { onPick(language); expanded = false },
                )
            }
        }
    }
}

/** "Copy for another language": the languages to pick from. */
@Composable
private fun LanguageDialog(title: String, options: List<String>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (language in options) {
                    Text(
                        text = languageName(language, locale),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onPick(language) }
                            .heightIn(min = 48.dp)
                            .padding(vertical = 12.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.alias_cancel)) } },
    )
}

/**
 * The alias's language chip (one language per alias, #319): the plain
 * language name, a primary's too. The primary's one star is the routing
 * strip's all-apps tile (Max 2026-12-05, #337: "two stars on the same alias
 * card at the same time, I think that's too much"), and the strip announces
 * "Primary for <language>".
 */
@Composable
private fun LanguageChip(language: String) {
    MetaChip(text = languageName(language, LocalConfiguration.current.locales[0]))
}

/**
 * A compact metadata chip for the alias card.
 *
 * Hand-rolled rather than [AssistChip]: these are labels, not buttons (the
 * whole card is the tap target), and the Material chip's minimum height made
 * three of them dominate the card.
 *
 * [filled] marks the chip that says where the voice runs: toast in light
 * (the scheme's primaryContainer), a toast wash with toast text in dark. The
 * rest are quiet outlines: a hairline edge and dim text.
 */
@Composable
private fun MetaChip(
    text: String,
    filled: Boolean = false,
    /** Cloud glyph ahead of the label. Shared with the Speak screen's row. */
    leadingCloud: Boolean = false,
) {
    val depth = MaterialTheme.depth
    val dark = MaterialTheme.depth.isDark
    Surface(
        shape = PillShape,
        color = when {
            !filled -> Color.Transparent
            dark -> depth.selected
            else -> MaterialTheme.colorScheme.primaryContainer
        },
        border = when {
            filled -> null
            dark -> BorderStroke(1.dp, depth.line2)
            else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
        },
    ) {
        val ink = when {
            !filled -> depth.dim
            dark -> MarmaladeToast
            else -> MaterialTheme.colorScheme.onPrimaryContainer
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        ) {
            if (leadingCloud) {
                CloudMark(tint = ink, contentDescription = null)
                Spacer(Modifier.width(5.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (filled) FontWeight.SemiBold else FontWeight.Normal,
                color = ink,
            )
        }
    }
}
