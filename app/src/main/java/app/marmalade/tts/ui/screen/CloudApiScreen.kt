package app.marmalade.tts.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.data.cloud.CloudProvider
import app.marmalade.tts.net.BearerAuth
import app.marmalade.tts.ui.components.MarmaladeCard

// -----------------------------------------------------------------------------
// Cloud voices — configure surface
// -----------------------------------------------------------------------------
//   Rendered inline as the Engines tab's "Cloud" view (EnginesScreen), not a
//   separate screen — selecting the Cloud tab shows this directly, so there's
//   no "Configure" hop.
//
//   disclaimerAccepted == false → CloudDisclaimerGate, and nothing else
//     renders. "I agree" is the only way past it; declining backs out to the
//     On-device view (via [onDeclined]). No key field is reachable behind it
//     by any route, so acceptance always precedes the first byte leaving the
//     device.
//
//   otherwise → engines_cloud_intro + one ProviderCard per
//     CloudApiViewModel.providers entry: key status + synced voice/model
//     counts, "Set key"/"Change key" → key dialog → vm.setKey(...),
//     "Refresh voices" (keyed discovering providers) → vm.refreshVoices,
//     and an "update the app" warning when a keyed provider is
//     CloudProvider.movedOffSite.
//     The provider list refreshes from the engines repo on open
//     (CloudApiViewModel.init) — adding a provider is a JSON change.
// -----------------------------------------------------------------------------

/**
 * Cloud voices configure surface: the one-time consent gate, then per-provider
 * API keys and voice discovery. Rendered inline in the Engines tab's Cloud
 * view; [onDeclined] fires when the user declines the gate so the caller can
 * return to the On-device view. [modifier] should size it within the caller's
 * layout (the content scrolls itself).
 */
@Composable
fun CloudApiContent(
    onDeclined: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: CloudApiViewModel = hiltViewModel(),
) {
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val keyedIds by viewModel.keyedIds.collectAsStateWithLifecycle()
    val voiceCounts by viewModel.voiceCounts.collectAsStateWithLifecycle()
    val busyIds by viewModel.busyIds.collectAsStateWithLifecycle()
    val errors by viewModel.errors.collectAsStateWithLifecycle()
    val disclaimerAccepted by viewModel.disclaimerAccepted.collectAsStateWithLifecycle()

    // By id, so the dialog survives rotation and other config changes (#118 UI-13).
    var keyDialogForId by rememberSaveable { mutableStateOf<String?>(null) }

    when (disclaimerAccepted) {
        // Still reading DataStore — render nothing rather than guess.
        null -> Unit

        false -> CloudDisclaimerGate(
            onAgree = viewModel::acceptDisclaimer,
            onDecline = onDeclined,
            modifier = modifier,
        )

        true -> LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "intro") {
                Text(
                    text = stringResource(R.string.engines_cloud_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            items(items = providers, key = { it.id }) { provider ->
                ProviderCard(
                    provider = provider,
                    keyed = provider.id in keyedIds,
                    voiceCount = voiceCounts?.let { it[provider.id] ?: 0 },
                    busy = provider.id in busyIds,
                    error = errors[provider.id],
                    onSetKey = { keyDialogForId = provider.id },
                    onRefreshVoices = { viewModel.refreshVoices(provider) },
                )
            }
        }
    }

    providers.firstOrNull { it.id == keyDialogForId }?.let { provider ->
        ProviderKeyDialog(
            provider = provider,
            keySet = provider.id in keyedIds,
            draft = viewModel.keyDraft,
            onDraftChange = { viewModel.keyDraft = it },
            onSave = { viewModel.setKey(provider, it) },
            onDismiss = {
                viewModel.clearKeyDraft()
                keyDialogForId = null
            },
        )
    }
}

/**
 * One-time consent gate in front of the cloud configure surface.
 *
 * Shown until `SettingsRepository.cloudDisclaimerAccepted` is true, then
 * never again — the same wording lives in PRIVACY.md, which is where a
 * user goes to re-read it. Agreement is a deliberate button press rather
 * than an inferred one: entering a key is arguably consent by conduct,
 * but "arguably" is not what you want load-bearing when the consequence
 * is a stranger's text reaching a third party.
 *
 * Declining backs out of the screen instead of leaving a dead end. There
 * is no "don't show again" — the choice is agree or leave.
 */
@Composable
private fun CloudDisclaimerGate(
    onAgree: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    Column(modifier = modifier) {
        Box(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Text(
                    text = stringResource(R.string.engines_cloud_disclaimer_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(16.dp))

                DisclaimerPoint(
                    title = stringResource(R.string.engines_cloud_disclaimer_leaves_title),
                    body = stringResource(R.string.engines_cloud_disclaimer_leaves_body),
                )
                DisclaimerPoint(
                    title = stringResource(R.string.engines_cloud_disclaimer_rules_title),
                    body = stringResource(R.string.engines_cloud_disclaimer_rules_body),
                )
                DisclaimerPoint(
                    title = stringResource(R.string.engines_cloud_disclaimer_affiliation_title),
                    body = stringResource(R.string.engines_cloud_disclaimer_affiliation_body),
                )
                DisclaimerPoint(
                    title = stringResource(R.string.engines_cloud_disclaimer_other_apps_title),
                    body = stringResource(R.string.engines_cloud_disclaimer_other_apps_body),
                )
                DisclaimerPoint(
                    title = stringResource(R.string.engines_cloud_disclaimer_billing_title),
                    body = stringResource(R.string.engines_cloud_disclaimer_billing_body),
                )

                Text(
                    text = stringResource(R.string.engines_cloud_disclaimer_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Scroll affordance: on tall-text/small-screen combinations the
            // gate overflows with no visual hint that more points follow.
            // A fade into the background at the clipped edge reads as
            // "continues below"; it disappears once the end is reached.
            if (scrollState.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(48.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    MaterialTheme.colorScheme.background,
                                ),
                            ),
                        ),
                )
            }
        }

        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Button(
                onClick = onAgree,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.engines_cloud_disclaimer_agree)) }
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = onDecline,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.engines_cloud_disclaimer_decline)) }
        }
    }
}

@Composable
private fun DisclaimerPoint(title: String, body: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(20.dp))
}

/** What a provider card says under its name. */
internal enum class CloudCardLine { KeyHint, Syncing, Voices }

/**
 * "Syncing" only while something is ([busy]) or the saved voices are still
 * being read ([voiceCount] null). With none and nothing running, the last
 * sync failed or found none, and the line says 0 voices (#318): it used to
 * say "syncing" for ever.
 */
internal fun cloudCardLine(keyed: Boolean, voiceCount: Int?, busy: Boolean): CloudCardLine = when {
    !keyed -> CloudCardLine.KeyHint
    voiceCount == null || (voiceCount == 0 && busy) -> CloudCardLine.Syncing
    else -> CloudCardLine.Voices
}

@Composable
private fun ProviderCard(
    provider: CloudProvider,
    keyed: Boolean,
    /** Null while the saved voices are still being read. */
    voiceCount: Int?,
    busy: Boolean,
    error: String?,
    onSetKey: () -> Unit,
    onRefreshVoices: () -> Unit,
) {
    MarmaladeCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = provider.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                if (busy) {
                    CircularProgressIndicator(
                        // .size() — see EngineDetailScreen for why not .height().
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            val modelSummary = provider.models.joinToString { it.displayName }
            Text(
                text = when (cloudCardLine(keyed, voiceCount, busy)) {
                    CloudCardLine.Voices -> pluralStringResource(
                        R.plurals.engines_cloud_voice_summary,
                        voiceCount ?: 0,
                        voiceCount ?: 0,
                        modelSummary,
                    )
                    CloudCardLine.Syncing -> stringResource(R.string.engines_cloud_syncing)
                    CloudCardLine.KeyHint -> stringResource(R.string.engines_cloud_key_hint, provider.keyHint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // The downloaded provider list tried to move this provider's
            // endpoint to another site and was refused (the pinned URL — the
            // bundled one, or the one its key was saved for — is still in
            // use). Only a user with a saved key needs to act.
            if (keyed && provider.movedOffSite) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.engines_cloud_provider_moved, provider.displayName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (keyed && provider.discoverVoices) {
                    OutlinedButton(onClick = onRefreshVoices, enabled = !busy) {
                        Text(stringResource(R.string.engines_cloud_refresh_voices))
                    }
                    Spacer(Modifier.width(8.dp))
                }
                Button(onClick = onSetKey) {
                    Text(
                        stringResource(
                            if (keyed) {
                                R.string.engines_cloud_change_key
                            } else {
                                R.string.engines_cloud_set_key
                            },
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Per-provider key dialog. The stored key is never displayed back; the
 * field always starts empty ("Remove key" is the explicit way out).
 *
 * The field is a password field (#117): masked unless "Show key" is ticked,
 * which also keeps TalkBack from reading it aloud, and a password keyboard
 * with autocorrect off, so the keyboard neither suggests nor learns the key.
 *
 * The [draft] lives in [CloudApiViewModel.keyDraft], not in this composable:
 * it survives a rotation but stays out of the saved-instance-state Bundle.
 */
@Composable
private fun ProviderKeyDialog(
    provider: CloudProvider,
    keySet: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var shown by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.engines_cloud_key_dialog_title, provider.displayName)) },
        text = {
            // AlertDialog doesn't scroll its text; at a large font the end was cut off (#449 8-13).
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(
                        R.string.engines_cloud_key_dialog_body,
                        provider.keyHint,
                        provider.displayName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    singleLine = true,
                    label = {
                        Text(
                            stringResource(
                                if (keySet) {
                                    R.string.engines_cloud_key_label_replace
                                } else {
                                    R.string.engines_cloud_key_label
                                },
                            ),
                        )
                    },
                    visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                // Clear of the field, so a tap meant for one doesn't land on the other.
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(value = shown, role = Role.Checkbox, onValueChange = { shown = it }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The row is the tap target; the Checkbox only shows the state.
                    Checkbox(checked = shown, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.engines_cloud_key_show), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                // What would be saved: a paste of only invisible characters is no key (#423).
                enabled = BearerAuth.cleanKey(draft).isNotEmpty(),
                onClick = {
                    onSave(draft)
                    onDismiss()
                },
            ) { Text(stringResource(R.string.engines_cloud_save)) }
        },
        dismissButton = {
            Row {
                if (keySet) {
                    TextButton(
                        onClick = {
                            onSave("")
                            onDismiss()
                        },
                    ) { Text(stringResource(R.string.engines_cloud_remove_key)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.engines_cancel)) }
            }
        },
    )
}
