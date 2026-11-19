package app.marmalade.tts.ui.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.ui.MarmaladeIcons
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.onboarding.formatBytes
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.depth
import app.marmalade.tts.ui.theme.riseIn

/**
 * The one-time "voices changed" card (#170): which of the user's voices moved
 * off a removed voice and onto what, a way to pick another, and OK, which
 * clears it for good. Rises in at the top of Speak and Aliases while the
 * moves record holds anything that still applies, and folds away on OK.
 *
 * [onChooseVoice] gets the line whose voice the user wants to change: an
 * alias line opens that alias's voice picker, the default voice's opens the
 * Voices screen. A move onto an engine (or a VITS voice pack) the phone lacks
 * adds a download block, with the size stated before anything downloads
 * (Play's rule).
 */
@Composable
fun VoiceChangeCard(
    onChooseVoice: (VoiceChangeLine) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: VoiceChangeViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    // Keeps the last content on screen while the card folds away after OK.
    val shown = remember { LastShown() }
    ui?.let { shown.ui = it }
    AnimatedVisibility(visible = ui != null, enter = riseIn(), exit = MarmaladeMotion.collapse) {
        // [modifier] inside, so its spacing folds away with the card.
        Box(modifier) {
            // Reads ui here, not only the holder, so the content follows
            // every change (download progress, a line arriving late).
            (ui ?: shown.ui)?.let { content ->
                VoiceChangeCardContent(
                    ui = content,
                    onChooseVoice = onChooseVoice,
                    onDownload = viewModel::download,
                    onDismiss = viewModel::dismiss,
                )
            }
        }
    }
}

private class LastShown { var ui: VoiceChangeUi? = null }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceChangeCardContent(
    ui: VoiceChangeUi,
    onChooseVoice: (VoiceChangeLine) -> Unit,
    onDownload: (downloadKey: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val lines = ui.notice.lines
    MarmaladeCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = MarmaladeIcons.Speak,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(titleRes(ui.notice.reasons)),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
            }
            for (body in bodyRes(ui.notice.reasons)) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            if (lines.size == 1) {
                Text(text = lineText(lines.single()), style = MaterialTheme.typography.bodyLarge)
            } else {
                // Several moves: each row carries its own way to change it.
                lines.forEachIndexed { i, line ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.depth.line)
                    LineRow(line, onChoose = { onChooseVoice(line) })
                }
            }
            for (download in ui.notice.downloads) {
                Spacer(Modifier.height(12.dp))
                DownloadBlock(
                    download = download,
                    state = ui.installStates[download.key] ?: InstallState.NotInstalled,
                    onDownload = { onDownload(download.key) },
                )
            }
            Spacer(Modifier.height(8.dp))
            // Wraps under large fonts rather than squeezing the labels.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (lines.size == 1) {
                    TextButton(onClick = { onChooseVoice(lines.single()) }) {
                        Text(stringResource(R.string.voice_change_choose))
                    }
                }
                Button(onClick = onDismiss) { Text(stringResource(R.string.voice_change_ok)) }
            }
        }
    }
}

/**
 * "Some voices were removed" whenever any voice was, for consent or with its
 * engine (#235); the language title (#206) only when that is all.
 */
internal fun titleRes(reasons: Set<VoiceChangeReason>): Int =
    if (VoiceChangeReason.LANGUAGE in reasons && reasons.size == 1) R.string.voice_change_title_language else R.string.voice_change_title

/** One body line per reason, the consent removal's first. */
internal fun bodyRes(reasons: Set<VoiceChangeReason>): List<Int> = listOfNotNull(
    R.string.voice_change_body.takeIf { VoiceChangeReason.REMOVED in reasons || reasons.isEmpty() },
    R.string.voice_change_body_engine.takeIf { VoiceChangeReason.ENGINE in reasons },
    R.string.voice_change_body_language.takeIf { VoiceChangeReason.LANGUAGE in reasons },
)

/** `"Reading" now uses Heart`, the alias name in bold; a fallback line names both voices (#171). */
@Composable
private fun lineText(line: VoiceChangeLine): AnnotatedString {
    val intended = line.intendedVoiceName
    val engine = line.intendedEngineName.orEmpty()
    val plain = when {
        line.aliasName != null && intended != null && line.intendedInPack ->
            stringResource(R.string.voice_change_alias_line_for_now_pack, line.aliasName, line.voiceName, intended)
        line.aliasName != null && intended != null ->
            stringResource(R.string.voice_change_alias_line_for_now, line.aliasName, line.voiceName, intended, engine)
        line.aliasName != null -> stringResource(R.string.voice_change_alias_line, line.aliasName, line.voiceName)
        intended != null && line.intendedInPack ->
            stringResource(R.string.voice_change_default_line_for_now_pack, line.voiceName, intended)
        intended != null -> stringResource(R.string.voice_change_default_line_for_now, line.voiceName, intended, engine)
        else -> stringResource(R.string.voice_change_default_line, line.voiceName)
    }
    val name = line.aliasName ?: return AnnotatedString(plain)
    val start = plain.indexOf(name)
    return buildAnnotatedString {
        append(plain)
        if (start >= 0) addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), start, start + name.length)
    }
}

@Composable
private fun LineRow(line: VoiceChangeLine, onChoose: () -> Unit) {
    val chooseLabel = if (line.aliasName != null) {
        stringResource(R.string.voice_change_choose_for, line.aliasName)
    } else {
        stringResource(R.string.voice_change_choose_for_default)
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = lineText(line),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        TextButton(
            onClick = onChoose,
            // "Change" alone doesn't say what changes.
            modifier = Modifier.semantics { contentDescription = chooseLabel },
        ) {
            Text(stringResource(R.string.voice_change_change), Modifier.clearAndSetSemantics {})
        }
    }
}

/**
 * The engine or pack some moved voices now need: what it is and its size, then the
 * download, its progress, or its error with the same button to retry.
 */
@Composable
private fun DownloadBlock(
    download: VoiceChangeDownload,
    state: InstallState,
    onDownload: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = if (download.speaksMeanwhile) {
                stringResource(R.string.voice_change_download_size, download.engineName, formatBytes(download.sizeBytes))
            } else {
                pluralStringResource(
                    R.plurals.voice_change_download_needed,
                    download.voiceCount,
                    download.engineName,
                    formatBytes(download.sizeBytes),
                )
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(8.dp))
        when (state) {
            is InstallState.Downloading, is InstallState.Extracting -> InstallProgress(state)
            else -> {
                if (state is InstallState.Failed) {
                    Text(
                        text = installFailureText(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Spacer(Modifier.height(4.dp))
                }
                // Outlined: OK stays the card's one filled button.
                OutlinedButton(onClick = onDownload) {
                    Text(stringResource(R.string.voice_change_download, download.engineName))
                }
            }
        }
    }
}

/** A download's or an install's progress bar and byte count; also the first-voice card's (#235). */
@Composable
internal fun InstallProgress(state: InstallState) {
    when (state) {
        is InstallState.Downloading ->
            Progress(state.bytesFetched, state.totalBytes, R.string.engines_downloading_progress)
        is InstallState.Extracting ->
            Progress(state.bytesExtracted, state.totalBytes, R.string.engines_installing_progress)
        else -> Unit
    }
}

@Composable
private fun Progress(fetched: Long, total: Long, label: Int) {
    val fraction = if (total > 0L) (fetched.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(2.dp))
    Text(
        text = stringResource(label, formatBytes(fetched), formatBytes(total)),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    )
}
