package app.marmalade.tts.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.marmalade.tts.R
import app.marmalade.tts.ui.MarmaladeIcons
import app.marmalade.tts.ui.screen.CloudMark
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.depth

/**
 * One row of a persona (alias) list, pre-resolved for display.
 *
 * The rows show exactly these three facts and nothing else, so the
 * resolution happens once in the ViewModel rather than per-recomposition in
 * the composable — [app.marmalade.tts.data.VoicePathResolver] consults the
 * cloud provider directory, which is not work to do inside a list item.
 */
data class Persona(
    /** Alias UUID; a raw voice id when the row stands in for a hand-picked voice. */
    val id: String,
    val name: String,
    /** "Kokoro · Adam" — model then voice. */
    val subtitle: String,
    /** Needs the network. Drives the cloud glyph; on-device gets none. */
    val isCloud: Boolean,
    val isPrimary: Boolean,
    /**
     * False when its voice can't speak here (an empty alias, #294): the row
     * says "No voice" and can't be picked (#346 q14, Max 2026-12-05).
     */
    val hasVoice: Boolean = true,
)

/**
 * Persona picker. Every saved persona with the same three facts the Speak
 * screen's voice row shows, plus the escape hatches: hand-pick a voice, or
 * make a new persona. "New persona" lives here rather than as a permanent chip
 * on the main screen, where it competed with the personas themselves. The
 * reader lists the same rows in its alias dial (#67, ReaderDialSheet).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PersonaSheet(
    personas: List<Persona>,
    activeId: String?,
    onPick: (String) -> Unit,
    onPickVoice: () -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Opens all the way: at the half-open stop the escape hatches below the
    // alias list ("New alias") start below the fold (#366), as in the
    // reader's alias sheet.
    MarmaladeSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Text(
            text = stringResource(R.string.speak_sheet_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .padding(start = 24.dp, end = 24.dp, bottom = 4.dp)
                .semantics { heading() },
        )
        LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
            items(personas, key = { it.id }) { persona ->
                PersonaRow(
                    persona = persona,
                    active = persona.id == activeId,
                    onClick = {
                        onPick(persona.id)
                        onDismiss()
                    },
                )
            }
        }
        HorizontalDivider(
            color = MaterialTheme.depth.line,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        MarmaladeListItem(
            headlineContent = { Text(stringResource(R.string.speak_pick_voice_directly)) },
            leadingContent = {
                Icon(MarmaladeIcons.Speak, contentDescription = null)
            },
            colors = SheetRowColors,
            modifier = Modifier.sheetRow(MaterialTheme.shapes.small, Color.Transparent) {
                onPickVoice()
                onDismiss()
            },
        )
        MarmaladeListItem(
            headlineContent = { Text(stringResource(R.string.speak_new_persona)) },
            leadingContent = {
                Icon(Icons.Filled.Add, contentDescription = null)
            },
            colors = SheetRowColors,
            modifier = Modifier.sheetRow(MaterialTheme.shapes.small, Color.Transparent) {
                onCreate()
                onDismiss()
            },
        )
        Spacer(Modifier.height(12.dp))
    }
}

/**
 * A row inside a sheet: inset from the sheet's edge on a rounded shape, so
 * its wash and ripple read as a tile, not a stripe. The ListItem's own fill
 * is cleared ([SheetRowColors]) so the sheet's surface shows through.
 * A non-null [selected] makes it one choice of a list, which TalkBack reads
 * as "selected" when it is the active one. [enabled] false dims it and
 * takes the tap away; TalkBack reads it as disabled.
 */
private fun Modifier.sheetRow(
    shape: Shape,
    wash: Color,
    selected: Boolean? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = this
    .padding(horizontal = 8.dp)
    .clip(shape)
    .background(wash)
    .then(
        if (selected == null) {
            Modifier.clickable(enabled = enabled, onClick = onClick)
        } else {
            Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        },
    )
    .alpha(if (enabled) 1f else DISABLED_ALPHA)

/** Material's disabled content alpha. */
private const val DISABLED_ALPHA = 0.38f

private val SheetRowColors
    @Composable get() = ListItemDefaults.colors(containerColor = Color.Transparent)

/**
 * One persona: its name (and "Primary"), model · voice, the cloud glyph, a
 * check when [active]. The active row also carries the toast wash. One
 * without a voice ([Persona.hasVoice]) says "No voice", as its alias card
 * does, and is disabled.
 */
@Composable
fun PersonaRow(persona: Persona, active: Boolean, onClick: () -> Unit) {
    val selected = MaterialTheme.depth.selected
    val wash by animateColorAsState(
        // Fade the wash's own alpha: animating to Color.Transparent (black
        // at 0) would pass through a muddy grey.
        targetValue = if (active) selected else selected.copy(alpha = 0f),
        animationSpec = MarmaladeMotion.fast(),
        label = "personaWash",
    )
    MarmaladeListItem(
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Gives way first, so a long name at a large font size can't
                // push "Primary" out of the row.
                Text(persona.name, modifier = Modifier.weight(1f, fill = false))
                if (persona.isPrimary) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.speak_persona_primary),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (persona.hasVoice) persona.subtitle else stringResource(R.string.alias_empty_no_voice),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (persona.isCloud) {
                    Spacer(Modifier.width(5.dp))
                    CloudMark()
                }
            }
        },
        trailingContent = {
            if (active) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    // The row's selected state already says it.
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        colors = SheetRowColors,
        modifier = Modifier.sheetRow(
            MaterialTheme.shapes.small,
            wash,
            selected = active,
            enabled = persona.hasVoice,
            onClick = onClick,
        ),
    )
}
