package app.marmalade.tts.ui.reader

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.reader.ArticleBlock
import app.marmalade.tts.reader.ReaderPlaybackState
import app.marmalade.tts.reader.ReaderPlaybackStatus
import app.marmalade.tts.service.SpeakDispatcher
import app.marmalade.tts.ui.components.WorkingDots
import app.marmalade.tts.ui.openInBrowser
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.SoftShadow
import app.marmalade.tts.ui.theme.darkDepth
import app.marmalade.tts.ui.theme.depth
import app.marmalade.tts.ui.theme.lightDepth
import app.marmalade.tts.ui.theme.softShadow
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Reader screen — a shared link, rendered as native Compose text.
// -----------------------------------------------------------------------------
//   ShareIntentActivity (URL detected) ─► MainActivity ─► Routes.Reader
//                                                            │
//                                             ReaderViewModel.state
//                                                            │
//     Loading ──► working dots + the host we're contacting
//     Ready   ──► LazyColumn: title header, byline, then one row per block
//     Failed  ──► reason message + "open in browser" / "read text as-is"
//
//   Nothing here renders HTML: blocks are typed text, so there is no WebView
//   and no remote resource load. Both failure actions are user-triggered, on
//   purpose — the reader never opens a browser.
//
//   Ready also carries the transport bar ("Aa" | transport | "N of M") and
//   follows the spoken block with a smooth scroll. The scroll defers to the
//   user: a recent drag suppresses it, and TalkBack switches it off
//   (ReaderAutoScroll) — only a ToC jump moves the view then. When reading stops
//   on an error, a line above the transport bar says why.
//
//   The reading surface is painted from ReaderDisplayPrefs, NOT the app theme:
//   someone running the app in light mode still gets to read on black. Loading
//   and failure stay app-themed — there is no article to style there.
// -----------------------------------------------------------------------------

/** Horizontal margin for the reading column — a comfortable measure, not edge-to-edge. */
private val READING_MARGIN = 24.dp

/** Extra line spacing for sustained reading, applied to body-sized blocks. */
private const val BODY_LINE_HEIGHT_SP = 28

/**
 * How the reading surface is painted right now: the resolved preset colors
 * plus the user's font and size. Threaded through the article composables as
 * one value so each of them doesn't grow two parameters.
 */
internal data class ReaderSurface(
    val palette: ReaderPalette,
    val prefs: ReaderDisplayPrefs,
)

/** Re-style a theme text style for the reading surface: user font, user size. */
private fun TextStyle.forReader(prefs: ReaderDisplayPrefs): TextStyle = copy(
    fontFamily = prefs.font.fontFamily() ?: fontFamily,
    fontSize = fontSize * prefs.textScale,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    onBack: () -> Unit,
    /** The no-voice line's tap (#368): the Engines tab, where one is installed. */
    onOpenEngines: () -> Unit,
    viewModel: ReaderViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val currentBlockIndex by viewModel.currentBlockIndex.collectAsStateWithLifecycle()
    val playback by viewModel.playback.collectAsStateWithLifecycle()
    val prefs by viewModel.display.collectAsStateWithLifecycle()
    val showSpeedWarning by viewModel.showSpeedWarning.collectAsStateWithLifecycle()
    val showShortExtractionNotice by
        viewModel.showShortExtractionNotice.collectAsStateWithLifecycle()
    val playbackError by viewModel.playbackError.collectAsStateWithLifecycle()
    val readingVoice by viewModel.readingVoice.collectAsStateWithLifecycle()
    val aliases by viewModel.aliases.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Which preset an untouched preference resolves to. Read off the theme's
    // own background rather than isSystemInDarkTheme() so the app's in-app
    // light/dark override counts too.
    val appIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val ready = state as? ReaderUiState.Ready
    val surface = ReaderSurface(prefs.resolveBackground(appIsDark).palette(), prefs)
    // Only an actual article gets the preset paint; loading and failure have
    // no page to style and stay on the app theme.
    val articlePalette = if (ready != null) surface.palette else null

    // Saveable, so an open sheet survives rotation and other config changes (#118 UI-13).
    var showDisplaySheet by rememberSaveable { mutableStateOf(false) }
    var showDialSheet by rememberSaveable { mutableStateOf(false) }
    val tocDrawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var tocJump by remember { mutableStateOf<TocJump?>(null) }

    // Leaving the reader by an explicit back gesture pauses playback; switching
    // to another app does not (that path never reaches here — the FGS keeps it
    // playing). Both the top-bar arrow and system back route through this.
    val leaveReader = {
        viewModel.onBackFromReader()
        onBack()
    }
    BackHandler(onBack = leaveReader)
    // Declared after, so it wins while the contents are open.
    BackHandler(enabled = tocDrawer.isOpen) { scope.launch { tocDrawer.close() } }

    // Only articles with a real heading structure get a contents button (see
    // tocEntriesOf); everything else would open a list of nothing.
    val tocEntries = remember(ready) { tocEntriesOf(ready?.blocks.orEmpty()) }

    // In landscape a three-button navigation bar stands beside the page.
    val sideBarInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)

    ReaderTocDrawer(
        drawerState = tocDrawer,
        entries = tocEntries,
        // The heading whose section is being read — falling back to the
        // transport's index so a paused or idle article still shows where
        // it is rather than nothing.
        currentBlockIndex = currentBlockIndex ?: playback.currentIndex,
        onEntryTapped = { index ->
            // Exactly the tap-a-block action (plays even from Paused), so seeking and auto-scroll
            // have one implementation between them. The jump is recorded
            // only for when TalkBack has auto-scroll off (FollowSpokenBlock).
            viewModel.onBlockTapped(index)
            tocJump = TocJump(index)
            scope.launch { tocDrawer.close() }
        },
    ) {
        Scaffold(
            // Nested-Scaffold inset handoff — AppRoot's outer Scaffold owns the
            // status-bar insets; opt out here so the bar doesn't double-pad.
            // It leaves the navigation bar to the reader (the page's colour runs
            // behind it): beside the page here, below it in each body (#452).
            contentWindowInsets = sideBarInsets,
            containerColor = articlePalette?.background
                ?: MaterialTheme.colorScheme.background,
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Text(
                            stringResource(R.string.reader_title),
                            modifier = Modifier.semantics { heading() },
                        )
                    },
                    windowInsets = sideBarInsets,
                    navigationIcon = {
                        IconButton(onClick = leaveReader) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.reader_back),
                            )
                        }
                    },
                    actions = {
                        if (tocEntries.isNotEmpty()) {
                            IconButton(onClick = { scope.launch { tocDrawer.open() } }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_reader_toc),
                                    contentDescription = stringResource(R.string.reader_toc_open),
                                )
                            }
                        }
                    },
                    // The bar sits directly above the page, so it takes the
                    // preset too — an app-themed strip over a black page reads
                    // as a rendering bug.
                    colors = if (articlePalette == null) {
                        TopAppBarDefaults.centerAlignedTopAppBarColors()
                    } else {
                        TopAppBarDefaults.centerAlignedTopAppBarColors(
                            containerColor = articlePalette.background,
                            titleContentColor = articlePalette.text,
                            navigationIconContentColor = articlePalette.text,
                            actionIconContentColor = articlePalette.text,
                        )
                    },
                )
            },
            bottomBar = {
                if (ready != null) {
                    // The error line rides inside the raised bar, so the bar's
                    // shadow falls on the page above it and never across it.
                    Column(modifier = Modifier.raisedBar(surface.palette)) {
                        playbackError?.let { PlaybackErrorLine(it, surface.palette, onOpenEngines) }
                        TransportBar(
                            blockCount = ready.blocks.size,
                            playback = playback,
                            // Nothing can speak (#368): Play is off, as Speak's button is (#364).
                            canPlay = playbackError != ReaderPlaybackError.NoVoice,
                            readingVoice = readingVoice,
                            palette = surface.palette,
                            onOpenDisplaySettings = { showDisplaySheet = true },
                            onOpenDial = { showDialSheet = true },
                            onPlayPause = viewModel::onPlayPause,
                            onPrevious = viewModel::onPreviousBlock,
                            onNext = viewModel::onNextBlock,
                        )
                    }
                }
            },
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (val current = state) {
                    ReaderUiState.Confirm -> ConfirmBody(
                        host = viewModel.pageHost,
                        onRead = viewModel::onConfirmRead,
                        onCancel = leaveReader,
                    )
                    ReaderUiState.Loading -> LoadingBody(host = viewModel.pageHost)
                    is ReaderUiState.Failed -> FailedBody(
                        reason = current.reason,
                        onOpenInBrowser = { openInBrowser(context, viewModel.url) },
                        onReadAsIs = {
                            SpeakDispatcher.dispatch(context, viewModel.sharedText)
                            onBack()
                        }.takeIf { viewModel.canReadAsIs },
                    )
                    is ReaderUiState.Ready -> ArticleBody(
                        article = current,
                        currentBlockIndex = currentBlockIndex,
                        tocJump = tocJump,
                        surface = surface,
                        showShortExtractionNotice = showShortExtractionNotice,
                        onOpenInBrowser = { openInBrowser(context, viewModel.url) },
                        onDismissNotice = viewModel::onDismissShortExtractionNotice,
                        onBlockTapped = viewModel::onBlockTapped,
                    )
                }
            }
        }
    }

    if (showDisplaySheet) {
        ReaderTypographySheet(
            prefs = prefs,
            appIsDark = appIsDark,
            onBackgroundChange = viewModel::onBackgroundChange,
            onFontChange = viewModel::onFontChange,
            onFontSizeStep = viewModel::onFontSizeStep,
            onDismiss = { showDisplaySheet = false },
        )
    }

    if (showDialSheet) {
        ReaderDialSheet(
            aliases = aliases,
            activeAliasId = readingVoice?.aliasId,
            speed = playback.speed,
            startingSpeed = playback.startingSpeed,
            showPerfWarning = showSpeedWarning,
            onAliasPick = viewModel::onAliasPicked,
            onSpeedChange = viewModel::onSpeedChange,
            onDismiss = { showDialSheet = false },
        )
    }
}

/** Room under a card's last button for the navigation bar below it; one beside it is the Scaffold's (#452). */
@Composable
private fun Modifier.aboveNavigationBar(): Modifier =
    windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))

/**
 * A link another app handed over (#128): name the site and fetch nothing until
 * the user taps Read. Cancel leaves the reader like Back.
 */
@Composable
private fun ConfirmBody(host: String, onRead: () -> Unit, onCancel: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).aboveNavigationBar().padding(READING_MARGIN),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.semantics(mergeDescendants = true) {},
        ) {
            Text(
                text = stringResource(R.string.reader_confirm_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = host,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRead, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.reader_confirm_read))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.reader_confirm_cancel))
        }
    }
}

@Composable
private fun LoadingBody(host: String) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).aboveNavigationBar().padding(READING_MARGIN),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        WorkingDots()
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.reader_loading),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = host,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun FailedBody(
    reason: ReaderFailure,
    onOpenInBrowser: () -> Unit,
    /** Null when there is no shared text to read: no button. */
    onReadAsIs: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).aboveNavigationBar().padding(READING_MARGIN),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Loading → Failed swaps the whole body, which TalkBack doesn't
        // announce by itself; a polite live region reads the title and
        // reason out as one utterance when they appear.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
        ) {
            Text(
                text = stringResource(R.string.reader_failed_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(reason.messageRes()),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(24.dp))
        Button(onClick = onOpenInBrowser, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.reader_open_in_browser))
        }
        if (onReadAsIs != null) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onReadAsIs, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.reader_read_as_is))
            }
        }
    }
}

@Composable
private fun ArticleBody(
    article: ReaderUiState.Ready,
    currentBlockIndex: Int?,
    tocJump: TocJump?,
    surface: ReaderSurface,
    showShortExtractionNotice: Boolean,
    onOpenInBrowser: () -> Unit,
    onDismissNotice: () -> Unit,
    onBlockTapped: (Int) -> Unit,
) {
    val listState = rememberLazyListState()
    FollowSpokenBlock(
        listState = listState,
        currentBlockIndex = currentBlockIndex,
        tocJump = tocJump,
    )

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = READING_MARGIN,
            end = READING_MARGIN,
            top = 8.dp,
            bottom = 48.dp,
        ),
    ) {
        // Banner and header share one list item so the article's blocks keep
        // starting at list index 1 — FollowSpokenBlock's offset depends on it,
        // and the banner can appear or vanish mid-playback.
        item {
            Column {
                if (showShortExtractionNotice) {
                    ShortExtractionNotice(
                        surface = surface,
                        onOpenInBrowser = onOpenInBrowser,
                        onDismiss = onDismissNotice,
                    )
                }
                ArticleHeader(
                    title = article.title,
                    byline = article.byline,
                    surface = surface,
                )
            }
        }
        itemsIndexed(article.blocks) { index, block ->
            BlockRow(
                block = block,
                isCurrent = index == currentBlockIndex,
                surface = surface,
                onClick = { onBlockTapped(index) },
            )
        }
    }
}

/**
 * A table-of-contents pick. A plain class, not a data class, on purpose: every
 * pick is a new instance, so picking the same heading twice still re-fires
 * the effect keyed on it.
 */
private class TocJump(val blockIndex: Int)

/**
 * Smooth-scroll the list to the block being spoken, unless the user has just
 * been scrolling or TalkBack is on (see [ReaderAutoScroll]).
 *
 * With TalkBack on, a ToC pick is the one thing that still moves the view: it
 * is the user asking to go somewhere, not the list wandering off on its own,
 * and without it the ToC would seek audio to a section the screen never shows.
 *
 * The `+ 1` is the header item: the article's own blocks start at list index 1
 * whether or not the header has a title to draw.
 */
@Composable
private fun FollowSpokenBlock(
    listState: LazyListState,
    currentBlockIndex: Int?,
    tocJump: TocJump?,
) {
    var lastUserScrollAt by remember { mutableLongStateOf(0L) }
    val touchExplorationEnabled = rememberTouchExplorationEnabled()

    LaunchedEffect(listState) {
        // Only drags reach the list's own interaction source — a tap on a
        // block is that block's clickable, so tapping to seek never counts as
        // "the user is reading somewhere else".
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start ||
                interaction is DragInteraction.Stop ||
                interaction is DragInteraction.Cancel
            ) {
                lastUserScrollAt = SystemClock.elapsedRealtime()
            }
        }
    }

    LaunchedEffect(currentBlockIndex) {
        val index = currentBlockIndex ?: return@LaunchedEffect
        val allowed = ReaderAutoScroll.shouldAutoScroll(
            nowMillis = SystemClock.elapsedRealtime(),
            lastUserScrollMillis = lastUserScrollAt,
            userIsScrolling = listState.isScrollInProgress,
            touchExplorationEnabled = touchExplorationEnabled,
        )
        if (allowed) listState.animateScrollToItem(index + 1)
    }

    LaunchedEffect(tocJump) {
        // Sighted users already get the ToC scroll from the effect above.
        if (tocJump != null && touchExplorationEnabled) {
            listState.scrollToItem(tocJump.blockIndex + 1)
        }
    }
}

/**
 * Whether a touch-exploration service (TalkBack) is running, kept live: the
 * listener flips it when the user toggles TalkBack with the reader open.
 */
@Composable
private fun rememberTouchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    }
    var enabled by remember(manager) { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener {
            enabled = it
        }
        manager.addTouchExplorationStateChangeListener(listener)
        // Catch a toggle that landed between the first read and registering.
        enabled = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * Advisory strip above the article when very little text came out of the page
 * (see `ReaderViewModel.SHORT_EXTRACTION_CHARS`).
 *
 * Not a gate: whatever was extracted is rendered below it and is already being
 * read. It exists because the alternative — silently reading three paragraphs
 * of a long page — leaves the user with no way to tell that anything is
 * missing. Dismissing it is meant to be cheap, so it dismisses for good.
 */
@Composable
private fun ShortExtractionNotice(
    surface: ReaderSurface,
    onOpenInBrowser: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = surface.palette.highlight,
        contentColor = surface.palette.text,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.reader_short_extraction),
                style = MaterialTheme.typography.bodyMedium.forReader(surface.prefs),
                color = surface.palette.text,
            )
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.reader_short_extraction_dismiss),
                        color = surface.palette.muted,
                    )
                }
                TextButton(onClick = onOpenInBrowser) {
                    Text(
                        text = stringResource(R.string.reader_open_in_browser),
                        color = surface.palette.text,
                    )
                }
            }
        }
    }
}

@Composable
private fun ArticleHeader(title: String?, byline: String?, surface: ReaderSurface) {
    if (title == null && byline == null) return
    Column(modifier = Modifier.padding(bottom = 12.dp)) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium.forReader(surface.prefs),
                fontWeight = FontWeight.Bold,
                color = surface.palette.text,
                modifier = Modifier.semantics { heading() },
            )
        }
        if (byline != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = byline,
                style = MaterialTheme.typography.labelLarge.forReader(surface.prefs),
                color = surface.palette.muted,
            )
        }
    }
}

/**
 * Why reading stopped, pinned above the transport bar. The service posts no
 * error notification for the reader's own requests, so without this a failed
 * read would simply go quiet. A polite live region, so TalkBack users hear it
 * too. Play clears it (the controller drops the error when playback restarts).
 * With no voice at all (#368) it is Speak's install link instead (#364): shown
 * before any try, and its tap opens Engines ([onOpenEngines]).
 */
@Composable
private fun PlaybackErrorLine(error: ReaderPlaybackError, palette: ReaderPalette, onOpenEngines: () -> Unit) {
    val message = when (error) {
        is ReaderPlaybackError.EngineNotInstalled ->
            stringResource(R.string.service_synth_error_engine_not_installed, error.engineLabel)
        ReaderPlaybackError.NoVoice -> stringResource(R.string.speak_install_cta_generic)
        ReaderPlaybackError.Failed -> stringResource(R.string.speak_error_synthesis_failed)
        ReaderPlaybackError.StartRefused -> stringResource(R.string.reader_error_background_start)
    }
    val tap = if (error == ReaderPlaybackError.NoVoice) {
        Modifier.clickable(role = Role.Button, onClick = onOpenEngines)
    } else {
        Modifier
    }
    Surface(color = palette.highlight, contentColor = palette.text) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(tap)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = palette.text,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.text,
            )
        }
    }
}

/**
 * Three zones: "Aa" + the alias dial (the two per-reading settings) |
 * transport | "N of M".
 *
 * The transport is centred rather than parked on one end — it's the control
 * the thumb goes for, and the readout is read, not pressed. Both flanks take
 * equal weight so the centre stays centred whatever the readout grows to.
 * (#67's dial named the alias and pushed the transport right of centre; the
 * dial is an icon since #81, so the flanks are equal again.)
 *
 * Backward is not a seek — audio is synthesised one block at a time, so there
 * is nothing to scrub. It restarts the current block, or steps back a block if
 * the current one only just started (see [app.marmalade.tts.reader.ReaderPlaybackController.previous]).
 */
@Composable
private fun TransportBar(
    blockCount: Int,
    playback: ReaderPlaybackState,
    canPlay: Boolean,
    readingVoice: ReadingVoice?,
    palette: ReaderPalette,
    onOpenDisplaySettings: () -> Unit,
    onOpenDial: () -> Unit,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val isPlaying = playback.status == ReaderPlaybackStatus.Playing
    // The paper's raised step (see [raisedBar]); the hairline and shadow that
    // lift it off the article come from the Column it sits in.
    Surface(color = palette.raised(), contentColor = palette.text) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val displayLabel = stringResource(R.string.reader_display_open)
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // An IconButton, not a TextButton: 48 dp, the same as the dial
                // beside it.
                IconButton(
                    onClick = onOpenDisplaySettings,
                    modifier = Modifier.semantics { contentDescription = displayLabel },
                ) {
                    Text(
                        text = stringResource(R.string.reader_display_sample),
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.text,
                    )
                }
                AliasDial(
                    voice = readingVoice,
                    speed = playback.speed,
                    palette = palette,
                    onClick = onOpenDial,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPrevious) {
                    Icon(
                        painter = painterResource(R.drawable.ic_reader_skip_previous),
                        contentDescription = stringResource(R.string.reader_previous_block),
                        tint = palette.text,
                    )
                }
                val playPauseLabel =
                    stringResource(if (isPlaying) R.string.reader_pause else R.string.reader_play)
                FilledIconButton(
                    onClick = onPlayPause,
                    enabled = canPlay,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = palette.text,
                        contentColor = palette.background,
                        // Off on the paper, not the app theme (the bar is the paper's, see raisedBar).
                        disabledContainerColor = palette.text.copy(alpha = DISABLED_ALPHA),
                        disabledContentColor = palette.background,
                    ),
                    // The label sits on the button, not the glyphs: mid-fade both
                    // glyphs are composed, and TalkBack must not hear both.
                    modifier = Modifier.semantics { contentDescription = playPauseLabel },
                ) {
                    Crossfade(
                        targetState = isPlaying,
                        animationSpec = MarmaladeMotion.fast(),
                        label = "playPause",
                    ) { playing ->
                        if (playing) {
                            Icon(
                                painter = painterResource(R.drawable.ic_reader_pause),
                                contentDescription = null,
                            )
                        } else {
                            Icon(imageVector = Icons.Filled.PlayArrow, contentDescription = null)
                        }
                    }
                }
                IconButton(onClick = onNext) {
                    Icon(
                        painter = painterResource(R.drawable.ic_reader_skip_next),
                        contentDescription = stringResource(R.string.reader_next_block),
                        tint = palette.text,
                    )
                }
            }
            Text(
                text = stringResource(
                    R.string.reader_progress,
                    playback.currentIndex + 1,
                    blockCount,
                ),
                style = MaterialTheme.typography.labelLarge,
                color = palette.muted,
                textAlign = TextAlign.End,
                // The left cluster's inset is the row's 12dp plus the button's
                // own content padding; the readout is bare text, so it needs
                // the difference added back or it sits on the screen edge.
                modifier = Modifier.weight(1f).padding(end = 4.dp),
            )
        }
    }
}

/**
 * The alias dial (#67; an icon since #81, Max's pick "I1"): who reads the
 * article and how fast, one control that opens [ReaderDialSheet]. A speaking
 * person, with the speed on a badge whenever it isn't 1× ([speedBadgeShown]).
 *
 * A plain bar button like Aa and previous/next: no fill, an unbounded ripple,
 * 48 dp. Not an [IconButton], which clips its content to its 40 dp state layer
 * and would cut the badge off. The badge sits a little right of Material's
 * spot so it doesn't cover the icon's sound waves.
 *
 * TalkBack hears what the #67 dial's text said: the alias name (or "Reading
 * speed" with no alias yet) and the speed, then "Change voice" as the action.
 * The badge is cleared so the speed isn't read twice.
 */
@Composable
private fun AliasDial(
    voice: ReadingVoice?,
    speed: Float,
    palette: ReaderPalette,
    onClick: () -> Unit,
) {
    val speedText = stringResource(R.string.reader_speed_value, formatSpeed(speed))
    val name = voice?.name ?: stringResource(R.string.reader_speed_open)
    Box(
        modifier = Modifier
            .clickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = 20.dp),
                onClickLabel = stringResource(R.string.speak_change_voice),
                role = Role.Button,
                onClick = onClick,
            )
            // One description, name then speed, as the #67 dial's two text
            // lines were read; the icon and badge add nothing to it.
            .semantics { contentDescription = "$name, $speedText" }
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        BadgedBox(
            badge = {
                if (speedBadgeShown(speed)) {
                    Badge(
                        modifier = Modifier
                            .offset(x = 11.dp, y = (-2).dp)
                            .clearAndSetSemantics {},
                        containerColor = palette.text,
                        contentColor = palette.background,
                    ) {
                        Text(speedText)
                    }
                }
            },
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_reader_voice),
                contentDescription = null,
                tint = palette.text,
            )
        }
    }
}

/** Material's disabled emphasis, for the Play button with no voice (#368). */
private const val DISABLED_ALPHA = 0.38f

/** How far ink lifts a dark paper's raised step: the lab's raised bar, in the paper's colours. */
private const val DARK_PAPER_LIFT = 0.06f

private fun ReaderPalette.isDark(): Boolean = background.luminance() < 0.5f

/**
 * The paper's raised step, for the transport bar. The bar sits on the page,
 * whose preset can disagree with the app theme (a light app reading on black),
 * so it is built from the paper, not from MaterialTheme.depth: a dark paper
 * lifts a step with its own ink, as the dark ramp's raised surface does; a
 * light one stays the page colour and lets the shadow lift it, as light
 * mode's near-white raised step does.
 */
private fun ReaderPalette.raised(): Color =
    if (isDark()) text.copy(alpha = DARK_PAPER_LIFT).compositeOver(background) else background

/**
 * The lab's raised bar around the reader's bottom unit: a soft shadow cast up
 * onto the article and a hairline along the top. Both follow the paper, not
 * the app: the hairline is the paper's ink at the theme's line strength, the
 * shadow the dark or light ramp's bar shadow by the paper's brightness (a
 * black shadow on a white page would read as a smudge).
 */
@Composable
private fun Modifier.raisedBar(palette: ReaderPalette): Modifier {
    val scheme = MaterialTheme.colorScheme
    val paperIsDark = palette.isDark()
    val shadow: SoftShadow? = remember(scheme, paperIsDark) {
        (if (paperIsDark) darkDepth(scheme) else lightDepth(scheme)).barShadow
    }
    val hairline = palette.text.copy(alpha = MaterialTheme.depth.line.alpha)
    return softShadow(shadow, RectangleShape).drawWithContent {
        drawContent()
        val y = 0.5.dp.toPx()
        drawLine(hairline, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
    }
}

/**
 * Whether the alias dial shows its speed badge: only when the badge wouldn't
 * read "1×". At 1× the bar stays a plain icon; the sheet still shows the speed.
 */
internal fun speedBadgeShown(speed: Float): Boolean = formatSpeed(speed) != formatSpeed(1f)

/**
 * One article block. The highlight background is the whole point of the row
 * wrapper: playback marks its current block by index, and the row it lands on
 * has to read as "this is what you're hearing" without moving the text. The
 * highlight is visual only, so `selected` carries the same fact to TalkBack,
 * and the click label says what a double-tap does. A heading block's row is
 * the heading for TalkBack: the clickable row merges its text, and only the
 * row's own `heading()` reaches the merged node (#352).
 */
@Composable
internal fun BlockRow(
    block: ArticleBlock,
    isCurrent: Boolean,
    surface: ReaderSurface,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    // Cross-fade rather than snap: the highlight moves on every block
    // boundary, and a hard swap of a full-width background reads as a flicker.
    // It fades out to the highlight at zero alpha, not Color.Transparent
    // (transparent black), so the wash leaving a block doesn't dim on its way.
    val background by animateColorAsState(
        targetValue = if (isCurrent) {
            surface.palette.highlight
        } else {
            surface.palette.highlight.copy(alpha = 0f)
        },
        animationSpec = MarmaladeMotion.base(),
        label = "blockHighlight",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(background, shape)
            .clickable(
                onClickLabel = stringResource(R.string.reader_read_from_here),
                onClick = onClick,
            )
            .semantics {
                selected = isCurrent
                if (block is ArticleBlock.Heading) heading()
            }
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        when (block) {
            is ArticleBlock.Heading -> HeadingText(block, surface)
            is ArticleBlock.Paragraph -> BodyText(block.text, surface)
            is ArticleBlock.ListItem -> ListItemText(block.text, surface)
            is ArticleBlock.Quote -> QuoteText(block.text, surface)
        }
    }
}

/**
 * h1–h6 map onto decreasing type. h1 inside the body is rare (the headline is
 * already the screen's header) but real, so it gets its own step rather than
 * colliding with h2.
 */
@Composable
private fun HeadingText(heading: ArticleBlock.Heading, surface: ReaderSurface) {
    val style = when (heading.level) {
        1 -> MaterialTheme.typography.headlineSmall
        2 -> MaterialTheme.typography.titleLarge
        3 -> MaterialTheme.typography.titleMedium
        else -> MaterialTheme.typography.titleSmall
    }
    Text(
        text = heading.text,
        style = style.forReader(surface.prefs),
        fontWeight = FontWeight.SemiBold,
        color = surface.palette.text,
        // The heading semantics are on BlockRow, which merges this text.
        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
    )
}

@Composable
private fun BodyText(
    text: String,
    surface: ReaderSurface,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge.forReader(surface.prefs),
        lineHeight = BODY_LINE_HEIGHT_SP.sp * surface.prefs.textScale,
        color = surface.palette.text,
        modifier = modifier.padding(vertical = 6.dp),
    )
}

@Composable
private fun ListItemText(text: String, surface: ReaderSurface) {
    Row(modifier = Modifier.padding(vertical = 2.dp)) {
        Text(
            text = "•",
            style = MaterialTheme.typography.bodyLarge.forReader(surface.prefs),
            lineHeight = BODY_LINE_HEIGHT_SP.sp * surface.prefs.textScale,
            color = surface.palette.text,
            modifier = Modifier.padding(vertical = 6.dp),
        )
        Spacer(Modifier.width(12.dp))
        BodyText(text, surface)
    }
}

/** Inset with a leading accent bar — the conventional "this is quoted" cue. */
@Composable
private fun QuoteText(text: String, surface: ReaderSurface) {
    // IntrinsicSize.Min lets the bar match the quote's own height without a
    // hardcoded guess at how many lines the quote runs to.
    Row(modifier = Modifier.height(IntrinsicSize.Min).padding(vertical = 6.dp)) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(surface.palette.muted, RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge.forReader(surface.prefs),
            fontStyle = FontStyle.Italic,
            lineHeight = BODY_LINE_HEIGHT_SP.sp * surface.prefs.textScale,
            color = surface.palette.muted,
        )
    }
}

/** Message for each failure category. */
private fun ReaderFailure.messageRes(): Int = when (this) {
    ReaderFailure.Network -> R.string.reader_failed_network
    ReaderFailure.Http -> R.string.reader_failed_http
    ReaderFailure.TooLarge -> R.string.reader_failed_too_large
    ReaderFailure.NotHtml -> R.string.reader_failed_not_html
    ReaderFailure.ExtractionFailed -> R.string.reader_failed_extraction
    ReaderFailure.NotPublic -> R.string.reader_failed_not_public
}

