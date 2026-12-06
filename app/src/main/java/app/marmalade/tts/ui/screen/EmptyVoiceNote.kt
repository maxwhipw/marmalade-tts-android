package app.marmalade.tts.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import app.marmalade.tts.R
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.ui.theme.depth
import java.util.Locale

// -----------------------------------------------------------------------------
// The empty state's look (#294, lab option b, Max 2026-11-30): a tinted note
// saying why the alias can't speak, with "Pick a voice" (and on the card
// "Remove") right there; "Download" in place of "Pick a voice" when the
// voice's engine is on Engines but not on the phone (Max 2026-12-02 C); the alias card gets an edge in the note's ink, and
// the Aliases tab a dot in it (AppRoot). Text is DRAFT until Max signs it off
// (strings_empty_voice.xml).
// -----------------------------------------------------------------------------

/** The note's fill and ink: toast in light, a peach wash in dark (no orange surface in dark). */
@Immutable
data class EmptyNoteColors(val container: Color, val ink: Color)

@Composable
fun emptyNoteColors(): EmptyNoteColors {
    val scheme = MaterialTheme.colorScheme
    return if (MaterialTheme.depth.isDark) {
        EmptyNoteColors(container = scheme.tertiary.copy(alpha = 0.13f), ink = scheme.tertiary)
    } else {
        EmptyNoteColors(container = scheme.tertiaryContainer, ink = scheme.onTertiaryContainer)
    }
}

/** Why the voice can't speak, in one short line. */
@Composable
fun emptyVoiceReason(empty: EmptyVoice): String = when (empty) {
    is EmptyVoice.HiddenLanguage -> {
        val appLocale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
        val language = Locale.forLanguageTag(empty.language).getDisplayLanguage(appLocale)
            .replaceFirstChar { it.titlecase(appLocale) }
        stringResource(R.string.alias_empty_hidden_language, language)
    }
    EmptyVoice.NoVoice -> stringResource(R.string.alias_empty_no_longer_offered)
    is EmptyVoice.NotDownloaded -> {
        val name = empty.packId?.let { VoicePackCatalog.byId(it)?.displayName }
            ?: EngineCatalog.byName(empty.engine)?.displayName
            ?: ScreenReaderGrace.engineDisplayName(empty.engine)
            ?: empty.engine
        stringResource(R.string.alias_empty_not_downloaded, name)
    }
}

/**
 * The engine "Download" opens on Engines for [empty]: its engine when the
 * voice is [EmptyVoice.NotDownloaded] and Engines lists that engine
 * ([visibleEngines], [EngineCatalog.visibleTo]); otherwise null and the note
 * offers "Pick a voice" (a grace engine, which nothing offers for download).
 */
fun downloadEngineFor(empty: EmptyVoice?, visibleEngines: Set<String>): String? =
    (empty as? EmptyVoice.NotDownloaded)?.engine?.takeIf { it in visibleEngines }

/**
 * The note: [reason] and its actions. [onDownload], when set, replaces
 * "Pick a voice" with "Download" ([downloadEngineFor]). [onRemove] null leaves "Remove" out
 * (the editor, which has Delete; a downloaded engine's last alias, which can't go, #357). TalkBack
 * reads the reason with whatever holds the note (the card or the editor's
 * column) and each action as its own button; on a card, where several notes
 * may show, [aliasName] makes them "Pick a voice for Priya", "Remove Priya".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmptyVoiceNote(
    reason: String,
    onPickVoice: () -> Unit,
    modifier: Modifier = Modifier,
    onDownload: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    aliasName: String? = null,
) {
    val colors = emptyNoteColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = colors.container,
        contentColor = colors.ink,
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp)) {
            Text(
                text = reason,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 8.dp),
            )
            // The actions sit under the reason; the row is pulled back by the
            // buttons' own padding so their labels line up with it.
            FlowRow(
                modifier = Modifier.offset(x = (-8).dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (onDownload != null) {
                    NoteAction(
                        label = stringResource(R.string.alias_empty_download),
                        spoken = aliasName?.let { stringResource(R.string.alias_empty_download_for, it) },
                        ink = colors.ink,
                        onClick = onDownload,
                    )
                } else {
                    NoteAction(
                        label = stringResource(R.string.alias_empty_pick_voice),
                        spoken = aliasName?.let { stringResource(R.string.alias_empty_pick_voice_for, it) },
                        ink = colors.ink,
                        onClick = onPickVoice,
                    )
                }
                if (onRemove != null) {
                    NoteAction(
                        label = stringResource(R.string.alias_empty_remove),
                        spoken = aliasName?.let { stringResource(R.string.alias_empty_remove_alias, it) },
                        ink = colors.ink,
                        onClick = onRemove,
                    )
                }
            }
        }
    }
}

/** One of the note's text buttons; [spoken], when set, is what TalkBack reads instead of [label]. */
@Composable
private fun NoteAction(label: String, spoken: String?, ink: Color, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(contentColor = ink),
        contentPadding = PaddingValues(horizontal = 8.dp),
        modifier = if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    }
}
