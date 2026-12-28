package app.marmalade.tts.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.ui.MarmaladeIcons
import app.marmalade.tts.data.LatencyBucket
import app.marmalade.tts.data.latencyKeyFor
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.ui.components.MarmaladeSheet
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.depth

// -----------------------------------------------------------------------------
// The drill-down voice picker
// -----------------------------------------------------------------------------
// Replaces a single dropdown that listed every installed voice alphabetically.
// With Venice configured that was 156 entries from nine unrelated models,
// including two different "Alice" (ElevenLabs and Gradium) and two different
// "Alex" (Kokoro and Inworld) with nothing to tell them apart.
//
// Three short lists instead of one long one: ~7 sources → 1-9 models →
// 5-54 voices. The middle level is SKIPPED for on-device engines, which have
// exactly one model (themselves) — rendering a one-item list would be a step
// that teaches the user nothing.
//
// Search cuts across all three levels, because when you know the voice's name
// you shouldn't have to remember which model owns it. Search results carry
// their full path as a subtitle, which is what disambiguates the two Alices.
//
// Each on-device voice row has a play/stop button (#86), the Voices screen's
// audition: its own tap target, so hearing a voice never picks it. Cloud rows
// have none — a sample would send text to a provider, at a cost, unasked.
// -----------------------------------------------------------------------------

/** The sheet's horizontal gutter, wider than the full screen's. */
private val SheetGutter = 24.dp

/** What the voice rows need for their play/stop button. */
private class RowPreview(
    val state: PreviewState,
    val canPreview: (VoiceMeta) -> Boolean,
    val onToggle: (VoiceMeta) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoicePickerSheet(
    state: VoicePickerState,
    tree: List<VoiceSource>,
    selectedVoiceId: String,
    latency: Map<String, LatencyBucket>,
    onQueryChange: (String) -> Unit,
    onSelectSource: (String) -> Unit,
    onSelectModel: (String) -> Unit,
    onPick: (VoiceMeta) -> Unit,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
    previewState: PreviewState,
    canPreview: (VoiceMeta) -> Boolean,
    onTogglePreview: (VoiceMeta) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val preview = RowPreview(previewState, canPreview, onTogglePreview)
    val source = tree.firstOrNull { it.name == state.source }
    val model = source?.models?.firstOrNull { it.name == state.model }

    MarmaladeSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.source != null || state.searching) {
                IconButton(onClick = onBack) {
                    Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.voices_back),
                )
                }
            } else {
                Spacer(Modifier.size(16.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.voices_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                // Breadcrumb. Always says where you are, so the two "Alice"
                // are never ambiguous.
                val crumb = when {
                    state.searching -> stringResource(R.string.voices_crumb_searching)
                    model != null && source != null && source.models.size > 1 ->
                        stringResource(R.string.voices_crumb_path, source.name, model.name)
                    source != null -> source.name
                    else -> stringResource(R.string.voices_crumb_all_sources)
                }
                Text(
                    text = crumb,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        // The placeholder vanishes on first keystroke, so it can't serve as
        // the field's accessible name. Name it explicitly instead.
        val searchLabel = stringResource(R.string.voices_search_placeholder)
        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            placeholder = { Text(searchLabel) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .semantics { contentDescription = searchLabel },
        )
        Spacer(Modifier.height(8.dp))

        Box(modifier = Modifier.heightIn(min = 220.dp, max = 460.dp)) {
            VoiceDrillLevels(state) { shown ->
                // Resolved from [shown], not the header's source/model: a list
                // fading out keeps drawing its own level.
                val shownSource = tree.firstOrNull { it.name == shown.source }
                val shownModel = shownSource?.models?.firstOrNull { it.name == shown.model }
                when {
                    shown.searching ->
                        SearchResults(tree, shown.query, selectedVoiceId, latency, preview, onPick)
                    // Nothing can speak yet (setup skipped, #145): say where voices come from.
                    tree.isEmpty() -> Empty(stringResource(R.string.voices_no_engines_installed))
                    shownModel != null ->
                        VoiceList(shownModel.voices, selectedVoiceId, preview, onPick)
                    shownSource != null -> VoiceModelList(shownSource, latency, SheetGutter, onSelectModel)
                    else -> VoiceSourceList(tree, latency, SheetGutter, onSelectSource)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun Empty(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
    )
}

@Composable
private fun VoiceList(
    voices: List<VoiceMeta>,
    selectedVoiceId: String,
    preview: RowPreview,
    onPick: (VoiceMeta) -> Unit,
) {
    if (voices.isEmpty()) {
        Empty(stringResource(R.string.voices_empty_model))
        return
    }
    // Same language sections as the full-screen picker — the two surfaces
    // browse the same tree and must not diverge.
    val sections = remember(voices) { groupVoicesByLanguage(voices) }
    LazyColumn {
        for (section in sections) {
            if (sections.size > 1) {
                item(key = "lang-${section.languageCode}") {
                    VoiceLanguageHeader(section.languageCode, SheetGutter)
                }
            }
            items(items = section.voices, key = { it.id }) { voice ->
                VoiceRow(voice, voice.id == selectedVoiceId, subtitle = null, preview, onPick)
            }
        }
    }
}

/**
 * Flat cross-level results. Each row carries its full path so a name that
 * exists under several models stays distinguishable.
 */
@Composable
private fun SearchResults(
    tree: List<VoiceSource>,
    query: String,
    selectedVoiceId: String,
    latency: Map<String, LatencyBucket>,
    preview: RowPreview,
    onPick: (VoiceMeta) -> Unit,
) {
    val hits = remember(tree, query) { searchVoiceTree(tree, query) }
    if (hits.isEmpty()) {
        Empty(stringResource(R.string.voices_empty_no_match, query))
        return
    }
    LazyColumn {
        items(items = hits, key = { it.voice.id }) { (voice, path) ->
            VoiceRow(
                voice = voice,
                selected = voice.id == selectedVoiceId,
                subtitle = path,
                preview = preview,
                // Search is the one place the leaf rows come from different
                // models, so it's the one place a per-voice badge says
                // something the row above it didn't already.
                badge = latency[latencyKeyFor(voice.id, voice.engine)],
                onPick = onPick,
                // Hits glide into place as the query narrows them.
                modifier = Modifier.animateItem(
                    fadeInSpec = MarmaladeMotion.base(),
                    placementSpec = MarmaladeMotion.base(),
                    fadeOutSpec = MarmaladeMotion.fast(),
                ),
            )
        }
    }
}

@Composable
private fun VoiceRow(
    voice: VoiceMeta,
    selected: Boolean,
    subtitle: String?,
    preview: RowPreview,
    onPick: (VoiceMeta) -> Unit,
    modifier: Modifier = Modifier,
    badge: LatencyBucket? = null,
) {
    val canPreview = preview.canPreview(voice)
    Row(
        modifier = modifier
            .fillMaxWidth()
            // A choice of one, as in setup's voice step: TalkBack reads
            // "selected" on the picked voice, the tick stays silent.
            .selectable(selected = selected, role = Role.RadioButton) { onPick(voice) }
            // The play button brings its own 48 dp target and inner padding,
            // so the row's end padding shrinks to keep its icon on the gutter.
            .padding(start = 24.dp, end = if (canPreview) 12.dp else 24.dp)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = voice.displayName, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            VoiceCreditLine(voice)
        }
        VoiceLatencyChip(badge)
        if (selected) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (canPreview) {
            val state = preview.state
            val playing = (state as? PreviewState.Playing)?.voiceId == voice.id
            // Separate tap target from the row: hearing a voice never picks it.
            // Disabled for an engine whose last preview found its model
            // missing, as on the Voices screen.
            val enabled = (state as? PreviewState.ModelMissing)?.engineName != voice.engine
            IconButton(onClick = { preview.onToggle(voice) }, enabled = enabled) {
                Icon(
                    // A speaker, not a play arrow (Max, #83 lab round 2): it plays a sample.
                    imageVector = if (playing) StopIcon else MarmaladeIcons.Speak,
                    // spokenName keeps TalkBack from announcing a flag emoji.
                    contentDescription = if (playing) {
                        stringResource(R.string.effects_stop_card, voice.spokenName)
                    } else {
                        stringResource(R.string.voices_preview, voice.spokenName)
                    },
                    tint = when {
                        playing -> MaterialTheme.colorScheme.primary
                        enabled -> MaterialTheme.depth.faint
                        else -> MaterialTheme.depth.ghost
                    },
                )
            }
        }
    }
}
