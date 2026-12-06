package app.marmalade.tts.ui.screen

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.InstallFailure
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackSummary
import app.marmalade.tts.install.isInFlight
import app.marmalade.tts.ui.components.EngineCardText
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.components.RecommendedLabel
import app.marmalade.tts.ui.components.LanguagesLine
import app.marmalade.tts.ui.components.ShowMoreEnginesButton
import app.marmalade.tts.ui.components.SplitLine
import app.marmalade.tts.ui.components.UnspokenLanguagesNote
import app.marmalade.tts.ui.components.engineCardTitle
import app.marmalade.tts.ui.components.engineDescription
import app.marmalade.tts.ui.components.recommendedLabel
import app.marmalade.tts.ui.formatBytes
import app.marmalade.tts.ui.rememberTouchExplorationEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   Bottom-nav "Engines" tab → EnginesScreen(onEngineSettings)
//     │
//     ├── reads EngineCatalog.all + per-engine InstallState from
//     │   EnginesViewModel.
//     │
//     ├── pack-based engines also read EnginesViewModel.packSummaries for the
//     │   card's "9 voice packs · 6 languages · 2 of 9 installed" line; the
//     │   per-pack install surface itself lives on the Configure screen
//     │   (EngineDetailScreen → Voice packs).
//     │
//     ├── per card:
//     │   (icons on the "Show more" line, #315; a state that needs a word has one)
//     │     NotInstalled → download icon → confirm dialog → vm.install(name)
//     │     Downloading,
//     │     Extracting   → progress strip + X icon (and a TalkBack custom
//     │                    action) → vm.cancelInstall(name), #131
//     │     Installed    → bin icon (confirm dialog before uninstall) + cog:
//     │                    onEngineSettings(engine) → AppRoot navigates to
//     │                    engine/<name>
//     │     Failed       → reason text + X icon (dismiss), or the bin when a
//     │                    partial archive was left on disk, + "Retry"
//     │     Corrupt      → "Reinstall"
//     │     Outdated     → cog + "Update"
//     │
//
//   Cards are the shared MarmaladeCard (card fill, hairline edge, soft
//   shadow), the same card as setup's engine step, so the two screens match
//   (Max, 2026-10-17).
// -----------------------------------------------------------------------------

/**
 * Engines tab.
 *
 * One card per engine in [app.marmalade.tts.install.EngineCatalog]. Each
 * card exposes its own install/uninstall lifecycle plus a route into
 * [EngineDetailScreen] for per-engine settings (preprocessing rules etc.).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EnginesScreen(
    onEngineSettings: (EngineDescriptor) -> Unit,
    onChangeLanguages: () -> Unit,
    /**
     * An engine to show, by name: the one a notification tap offered (#300).
     * The list opens on On-device, "Show more" opens if it waits there, and
     * it is scrolled into view, again if the list reorders, until the user
     * scrolls the list, taps "Show less" or leaves it.
     */
    focusEngine: String? = null,
    /** The user has scrolled, toggled or left the list: [focusEngine] is done with. */
    onFocusShown: () -> Unit = {},
    viewModel: EnginesViewModel = hiltViewModel(),
) {
    val engines by viewModel.engines.collectAsStateWithLifecycle()
    val states by viewModel.installStates.collectAsStateWithLifecycle()
    val packSummaries by viewModel.packSummaries.collectAsStateWithLifecycle()
    val recommendation by viewModel.recommendation.collectAsStateWithLifecycle()
    val ownEngines by viewModel.ownEngines.collectAsStateWithLifecycle()
    val userLanguages by viewModel.userLanguages.collectAsStateWithLifecycle()

    var pendingInstall by remember { mutableStateOf<EngineDescriptor?>(null) }
    var pendingUninstall by remember { mutableStateOf<EngineDescriptor?>(null) }
    // The engine whose Uninstall button gets TalkBack's focus back once its
    // dialog is cancelled (#352); without it focus landed on the On-device tab.
    var refocusUninstall by remember { mutableStateOf<String?>(null) }

    // On-device / Cloud split. On-device (the default) lists the installable
    // engines; Cloud shows the cloud-voices configure surface inline
    // ([CloudApiContent]) — its one-time consent gate on first entry, then the
    // per-provider key cards. The line is a real boundary, not just tidiness:
    // on-device engines send nothing off the phone, cloud sends your text to a
    // provider per request. Saveable so the choice survives rotation / process
    // death.
    var showCloud by rememberSaveable { mutableStateOf(false) }

    // The engines recommended for the user's languages, then the ones on the
    // phone (or on their way), then the rest for their languages (#99, Max's
    // #30 design; #155). Engines for other languages wait behind "Show
    // more" for everyone (Max, 2026-11-07), with the developer engines in
    // developer mode.
    var showAll by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(focusEngine) { if (focusEngine != null) showCloud = false }

    // Verify install state once when the screen is composed — covers the
    // case where the user installed engines in onboarding and is now
    // returning to this screen to add another.
    LaunchedEffect(Unit) { viewModel.refresh() }

    Scaffold(
        // Nested-Scaffold inset handoff — see SpeakScreen for the full note.
        // AppRoot's outer Scaffold owns status-bar insets; opt this inner
        // Scaffold + its TopAppBar out so the bar doesn't double-pad itself.
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                // Top-level tab — no back arrow; the bottom bar is the way out.
                title = { Text(stringResource(R.string.engines_title), modifier = Modifier.semantics { heading() }) },
                windowInsets = WindowInsets(0),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            EngineSourceToggle(
                showCloud = showCloud,
                onSelect = { showCloud = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            if (showCloud) {
                // The Cloud tab IS the cloud-voices configure surface: the
                // consent gate on first entry (declining flips back to
                // On-device), then the per-provider key cards. No summary
                // card / "Configure" hop.
                CloudApiContent(
                    onDeclined = { showCloud = false },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else {
                // The user's own: the visit's snapshot, plus any engine with a
                // download or an error whose language was just unticked, so
                // its card (and Cancel) never drops out mid-download. A
                // listed one keeps its place instead of jumping up.
                val kept = { e: EngineDescriptor ->
                    e.name in ownEngines ||
                        (e.name !in recommendation.listed && (states[e.name] ?: InstallState.NotInstalled) != InstallState.NotInstalled)
                }
                val (first, more) = recommendation.split(engines, { it.name }, kept)
                // The phone check answers after the first frame and can move a
                // new engine above the first card; a lazy list keeps the old
                // first card in view, which hid the recommended one. Follow a
                // changed recommendation back to the top, but not on a return
                // from an engine's details, which keeps the reader's place.
                val listState = rememberLazyListState()
                // A notification's engine (#300), when the list holds it.
                val focusPlace = focusEngine?.let { enginesListPlace(it, first, more) }
                val recommended = recommendation.engines.joinToString(",")
                var shownFor by rememberSaveable { mutableStateOf<String?>(null) }
                LaunchedEffect(recommended) {
                    if (focusPlace == null && shownFor != null && shownFor != recommended) listState.scrollToItem(0)
                    shownFor = recommended
                }
                // The notification's engine: shown and scrolled to, again
                // whenever the list changes under it, until the user scrolls
                // the list (a drag or a screen reader's scroll), taps "Show
                // less", or leaves it.
                val header = if (recommendation.unspoken.isNotEmpty()) 2 else 1
                var scrollingToFocus by remember { mutableStateOf(false) }
                LaunchedEffect(focusPlace) {
                    val place = focusPlace ?: return@LaunchedEffect
                    if (place.behindShowMore) showAll = true
                    scrollingToFocus = true
                    try {
                        listState.animateScrollToItem(header + place.index)
                    } finally {
                        scrollingToFocus = false
                    }
                }
                if (focusEngine != null) {
                    LaunchedEffect(listState) {
                        snapshotFlow { listState.isScrollInProgress && !scrollingToFocus }.first { it }
                        onFocusShown()
                    }
                    DisposableEffect(Unit) { onDispose { onFocusShown() } }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "languages") {
                        LanguagesLine(userLanguages, onChangeLanguages, Modifier.animateItem())
                    }
                    if (recommendation.unspoken.isNotEmpty()) {
                        item(key = "unspoken") { UnspokenLanguagesNote(recommendation, Modifier.animateItem()) }
                    }
                    items(items = if (showAll) first + more else first, key = { it.name }) { engine ->
                        EngineCard(
                            modifier = Modifier.animateItem(),
                            engine = engine,
                            recommendedLabel = recommendedLabel(recommendation, engine.name),
                            mayBeSlow = recommendation.mayBeSlow(engine.name),
                            state = states[engine.name] ?: InstallState.NotInstalled,
                            packSummary = packSummaries[engine.name],
                            onInstallRequested = { pendingInstall = engine },
                            onUninstallRequested = { pendingUninstall = engine },
                            refocusUninstall = refocusUninstall == engine.name,
                            onUninstallRefocused = { refocusUninstall = null },
                            onRetry = { viewModel.install(engine.name) },
                            onRemoveDownload = { viewModel.removeDownload(engine.name) },
                            onCancel = { viewModel.cancelInstall(engine.name) },
                            onEngineSettings = { onEngineSettings(engine) },
                        )
                    }
                    if (more.isNotEmpty()) {
                        item(key = "show-more") {
                            ShowMoreEnginesButton(
                                expanded = showAll,
                                hidden = more.size,
                                onToggle = {
                                    showAll = !showAll
                                    if (focusEngine != null) onFocusShown()
                                },
                                modifier = Modifier
                                    .animateItem()
                                    .fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }

    pendingInstall?.let { engine ->
        InstallConfirmDialog(
            engine = engine,
            onConfirm = {
                viewModel.install(engine.name)
                pendingInstall = null
            },
            onDismiss = { pendingInstall = null },
        )
    }

    pendingUninstall?.let { engine ->
        UninstallConfirmDialog(
            engine = engine,
            onConfirm = {
                viewModel.uninstall(engine.name)
                pendingUninstall = null
            },
            onDismiss = {
                refocusUninstall = engine.name
                pendingUninstall = null
            },
        )
    }
}

/**
 * The On-device / Cloud switch above the engine list — a two-segment pill.
 * The selected segment fills with primaryContainer (the Toast peach), NOT the
 * accent orange, so the screen never floods with accent. The two segments are a selectable group so
 * TalkBack announces them as tabs.
 */
@Composable
private fun EngineSourceToggle(
    showCloud: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        SourceSegment(
            label = stringResource(R.string.engines_tab_local),
            selected = !showCloud,
            onClick = { onSelect(false) },
            modifier = Modifier.weight(1f),
        )
        SourceSegment(
            label = stringResource(R.string.engines_tab_cloud),
            selected = showCloud,
            onClick = { onSelect(true) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SourceSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .selectable(selected = selected, onClick = onClick, role = Role.Tab)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
internal fun EngineCard(
    engine: EngineDescriptor,
    /** The Recommended pill's text ([recommendedLabel]); null for no pill. */
    recommendedLabel: RecommendedLabel?,
    /** Predicted to stutter on this phone (#99): the warning pill. */
    mayBeSlow: Boolean,
    state: InstallState,
    /** Pack counts for a pack-based engine; null for every other engine. */
    packSummary: VoicePackSummary?,
    onInstallRequested: () -> Unit,
    onUninstallRequested: () -> Unit,
    onRetry: () -> Unit,
    onRemoveDownload: () -> Unit,
    onCancel: () -> Unit,
    onEngineSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Move focus back to the Uninstall button now (its dialog was cancelled). */
    refocusUninstall: Boolean = false,
    onUninstallRefocused: () -> Unit = {},
) {
    // "Show more" reveals the full description and the license: the license
    // has to stay reachable for install consent, but it's too verbose to sit in
    // the resting card (it's also on the install-confirm dialog and Settings →
    // About → Licenses). It opens in a dialog rather than expanding inline:
    // expanding reflowed the whole list and pushed the neighbouring cards around.
    var showDetails by remember(engine.name) { mutableStateOf(false) }

    // One TalkBack object per engine (Max's 2026-08-09 TalkBack pass):
    // the card's text fragments (title, engine name, tagline, sizes)
    // merge into a single swipe stop, matching the onboarding picker's toggleable cards. The
    // action buttons, "Show more", and the transient progress/error lines
    // (their own merge boundaries, so their live regions keep announcing)
    // remain separate stops. While it downloads, Cancel is also a custom
    // action on the card, so it's reachable without hunting for the button.
    val cancelLabel = stringResource(R.string.engines_cancel_download)
    MarmaladeCard(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                if (state.isInFlight) {
                    customActions = listOf(
                        CustomAccessibilityAction(cancelLabel) {
                            onCancel()
                            true
                        },
                    )
                }
            },
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp)) {
            // The action icons below communicate download state, so no status
            // chip here; only a developer engine carries a badge.
            EngineCardText(
                engine = engine,
                recommendedLabel = recommendedLabel,
                mayBeSlow = mayBeSlow,
                size = stringResource(
                    R.string.engines_size_summary,
                    formatBytes(engine.downloadSizeBytes),
                    formatBytes(engine.installedSizeBytes),
                ),
                badge = if (engine.developerOnly) ({ DeveloperBadge() }) else null,
            )
            // Pack-based engine: the size line above is the DEFAULT
            // pack's, which on its own implies the card's Install
            // button gets you every language. This line is the honest
            // version — how many packs exist, across how many
            // languages, and how many are actually on the phone. The
            // rest of them are installed from Configure → Voice packs.
            if (packSummary != null) {
                Text(
                    text = packSummaryLine(packSummary),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // In-progress strip + label. Kept identical to the v0.1.10
            // implementation — determinate while we know the byte count,
            // indeterminate during the tar.bz2 unpack.
            if (state is InstallState.Downloading) {
                Spacer(Modifier.height(8.dp))
                val fraction = if (state.totalBytes > 0L) {
                    (state.bytesFetched.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        R.string.engines_downloading_progress,
                        formatBytes(state.bytesFetched),
                        formatBytes(state.totalBytes),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.progressAnnouncement(stringResource(R.string.engines_downloading_spoken)),
                )
            }
            if (state is InstallState.Extracting) {
                Spacer(Modifier.height(8.dp))
                val fraction = if (state.totalBytes > 0L) {
                    (state.bytesExtracted.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        R.string.engines_installing_progress,
                        formatBytes(state.bytesExtracted),
                        formatBytes(state.totalBytes),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.progressAnnouncement(stringResource(R.string.engines_installing_spoken)),
                )
            }
            if (state is InstallState.Failed) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = installFailureText(state),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        // The last line: "Show more", and the actions at its right. The icon
        // buttons' own 48 dp give it its height and its inner margins, hence
        // the smaller padding here.
        SplitLine(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 4.dp),
            wrappedEnd = Alignment.End,
            start = {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { showDetails = true }
                        .padding(end = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = stringResource(R.string.engines_show_more),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            end = {
                EngineActions(
                    title = engineCardTitle(engine),
                    state = state,
                    onInstall = onInstallRequested,
                    onUninstall = onUninstallRequested,
                    refocusUninstall = refocusUninstall,
                    onUninstallRefocused = onUninstallRefocused,
                    onRetry = onRetry,
                    onRemoveDownload = onRemoveDownload,
                    onCancel = onCancel,
                    onEngineSettings = onEngineSettings,
                )
            },
        )
    }

    if (showDetails) {
        EngineDetailsDialog(engine = engine, onDismiss = { showDetails = false })
    }
}

/**
 * "Show more" contents — the engine's full description (a Pocket engine's credit
 * and voice count, #301) and its license
 * summary. A dialog rather than an inline expansion so opening it doesn't
 * reflow the list underneath. Scrollable: the license summary runs long on
 * the GPL bundles.
 */
@Composable
private fun EngineDetailsDialog(
    engine: EngineDescriptor,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(engine.displayName) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = engineDescription(engine),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(engine.licenseSummaryRes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.engine_details_close))
            }
        },
    )
}

/**
 * Compact "Developer" tag shown on legacy sherpa engine cards. Tertiary
 * color so it's visually distinct from the primary-colored install state
 * chip — a quiet "this isn't a normal engine" marker.
 */
@Composable
private fun DeveloperBadge() {
    AssistChip(
        onClick = { /* informational only */ },
        enabled = false,
        label = { Text(stringResource(R.string.engines_developer_badge)) },
        colors = AssistChipDefaults.assistChipColors(
            labelColor = MaterialTheme.colorScheme.tertiary,
        ),
    )
}

/**
 * An engine card's actions, in the plain icon style Max picked (#315): the
 * download, the Settings tab's cog and Effects' bin. TalkBack hears what each
 * does to [title] ("Install Italian"). The states the lab didn't draw keep
 * their word (Update, Retry, Reinstall): no icon says those by itself.
 */
@Composable
private fun EngineActions(
    title: String,
    state: InstallState,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
    refocusUninstall: Boolean,
    onUninstallRefocused: () -> Unit,
    onRetry: () -> Unit,
    onRemoveDownload: () -> Unit,
    onCancel: () -> Unit,
    onEngineSettings: () -> Unit,
) {
    val main = MaterialTheme.colorScheme.primary
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state) {
            InstallState.NotInstalled ->
                ActionIcon(
                    ImageVector.vectorResource(R.drawable.ic_download),
                    stringResource(R.string.engines_install_named, title),
                    main,
                    onInstall,
                )
            // Cancelling deletes the partial download and the card returns to
            // the download icon (#131).
            is InstallState.Downloading, is InstallState.Extracting ->
                ActionIcon(Icons.Filled.Close, stringResource(R.string.engines_cancel_download), quiet, onCancel)
            InstallState.Installed -> {
                // Compose won't move TalkBack's focus itself, but TalkBack
                // follows input focus. A clickable only takes input focus in
                // non-touch mode, so the button is focusable while TalkBack runs;
                // its own interaction source draws no focus ring.
                val uninstallFocus = remember { FocusRequester() }
                val screenReader = rememberTouchExplorationEnabled()
                LaunchedEffect(refocusUninstall) {
                    if (refocusUninstall) {
                        // Let the dialog's window go first, or focus stays in it.
                        delay(REFOCUS_DELAY_MS)
                        runCatching { uninstallFocus.requestFocus() }
                        onUninstallRefocused()
                    }
                }
                ActionIcon(
                    Icons.Filled.Delete,
                    stringResource(R.string.engines_uninstall_named, title),
                    quiet,
                    onUninstall,
                    Modifier.focusRequester(uninstallFocus).focusable(enabled = screenReader),
                )
                ActionIcon(Icons.Filled.Settings, stringResource(R.string.engines_configure_named, title), main, onEngineSettings)
            }
            is InstallState.Failed -> {
                // The error stays until the user acts on it (#144). With no
                // partial download to remove, Dismiss runs the same clean-up.
                if (state.partialDownloadBytes > 0L) {
                    ActionIcon(Icons.Filled.Delete, stringResource(R.string.engines_remove_download), quiet, onRemoveDownload)
                } else {
                    ActionIcon(Icons.Filled.Close, stringResource(R.string.engines_dismiss_error), quiet, onRemoveDownload)
                }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.engines_retry)) }
            }
            InstallState.Corrupt ->
                ActionWord(R.string.engines_reinstall, stringResource(R.string.engines_reinstall_named, title), onRetry)
            is InstallState.Outdated -> {
                // The current install usually still works (not a Pocket
                // download from before v35, #241: Outdated.usable); the user
                // can keep using it while the new bundle downloads, so its
                // settings stay reachable.
                ActionIcon(Icons.Filled.Settings, stringResource(R.string.engines_configure_named, title), main, onEngineSettings)
                ActionWord(R.string.engines_update, stringResource(R.string.engines_update_named, title), onInstall)
            }
        }
    }
}

@Composable
private fun ActionIcon(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier) { Icon(icon, contentDescription = label, tint = tint) }
}

private const val REFOCUS_DELAY_MS = 300L

@Composable
private fun ActionWord(@StringRes word: Int, label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = label },
    ) { Text(stringResource(word)) }
}

/** Clears a failed pack row's error when there's no download to remove (#144). */
@Composable
fun DismissErrorButton(onClick: () -> Unit) {
    val label = stringResource(R.string.engines_dismiss_error)
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = label },
    ) { Text(stringResource(R.string.engines_dismiss)) }
}

/**
 * A progress line's semantics: a polite live region that says only [phase]
 * ("Downloading", "Installing"), so TalkBack announces it once as the phase
 * starts, not on every byte-count update (about a hundred per download). The
 * progress bar beside it carries the percentage.
 */
fun Modifier.progressAnnouncement(phase: String): Modifier = semantics {
    contentDescription = phase
    liveRegion = LiveRegionMode.Polite
}

/**
 * The text explaining [state] to the user: the localized message for a known
 * [InstallFailure] (a missing release asset, a full disk, no connection), else
 * "Install failed" (the installer's own reason is English and technical; it
 * logs it). Shared by the engine cards, the pack rows and setup so the same
 * failure reads the same everywhere.
 */
@Composable
fun installFailureText(state: InstallState.Failed): String = stringResource(installFailureRes(state.failure))

/** [installFailureText]'s string for [failure]. */
@StringRes
internal fun installFailureRes(failure: InstallFailure?): Int = when (failure) {
    InstallFailure.NOT_AVAILABLE -> R.string.install_error_not_available
    InstallFailure.NO_SPACE -> R.string.install_error_no_space
    InstallFailure.CONNECTION -> R.string.install_error_connection
    null -> R.string.engines_install_failed
}

@Composable
private fun InstallConfirmDialog(
    engine: EngineDescriptor,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.engines_install_confirm_title, engineCardTitle(engine))) },
        text = {
            Column {
                Text(engineDescription(engine))
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.engines_install_download_size, formatBytes(engine.downloadSizeBytes)),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(engine.licenseSummaryRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text(stringResource(R.string.engines_install)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.engines_cancel)) }
        },
    )
}

@Composable
internal fun UninstallConfirmDialog(
    engine: EngineDescriptor,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        // Named like the button that opens it ("Uninstall English"), #352: two
        // languages' engines can share a display name.
        title = { Text(stringResource(R.string.engines_uninstall_confirm_title, engineCardTitle(engine))) },
        text = {
            Text(stringResource(R.string.engines_uninstall_confirm_body))
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                ),
            ) { Text(stringResource(R.string.engines_uninstall)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.engines_cancel)) }
        },
    )
}

/**
 * Where [name] sits on the Engines list (#300): its [index] among the cards
 * once "Show more" is open, and whether it waits behind it
 * ([behindShowMore]). Null when the list doesn't hold it.
 */
internal data class EnginesListPlace(val index: Int, val behindShowMore: Boolean)

internal fun enginesListPlace(
    name: String,
    first: List<EngineDescriptor>,
    more: List<EngineDescriptor>,
): EnginesListPlace? {
    val index = (first + more).indexOfFirst { it.name == name }
    return if (index < 0) null else EnginesListPlace(index, behindShowMore = index >= first.size)
}
