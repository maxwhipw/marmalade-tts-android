package app.marmalade.tts.ui

import android.net.Uri
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.service.SpeakDispatcher
import app.marmalade.tts.ui.onboarding.OnboardingScreen
import app.marmalade.tts.ui.upgrade.UpgradeFlow
import app.marmalade.tts.ui.reader.ReaderScreen
import app.marmalade.tts.ui.reader.ReaderViewModel
import app.marmalade.tts.ui.screen.AdvancedSettingsScreen
import app.marmalade.tts.ui.screen.AliasScreen
import app.marmalade.tts.ui.screen.BenchmarkScreen
import app.marmalade.tts.ui.screen.EffectEditorScreen
import app.marmalade.tts.ui.screen.EffectEditorViewModel
import app.marmalade.tts.ui.screen.EffectsScreen
import app.marmalade.tts.ui.screen.EngineDetailScreen
import app.marmalade.tts.ui.screen.EnginesScreen
import app.marmalade.tts.ui.screen.LicenseTextScreen
import app.marmalade.tts.ui.screen.LanguagesScreen
import app.marmalade.tts.ui.screen.LicensesScreen
import app.marmalade.tts.ui.screen.PrivacyPolicyScreen
import app.marmalade.tts.ui.screen.SettingsScreen
import app.marmalade.tts.ui.screen.SpeakScreen
import app.marmalade.tts.ui.screen.VoiceChangeLine
import app.marmalade.tts.ui.screen.VoicePickerScreen
import app.marmalade.tts.ui.screen.emptyNoteColors
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.MarmaladeToast
import app.marmalade.tts.ui.theme.MarmaladeToastInk
import app.marmalade.tts.ui.theme.ThemePreset
import app.marmalade.tts.ui.theme.depth
import app.marmalade.tts.ui.theme.riseIn
import app.marmalade.tts.ui.theme.softShadow
import app.marmalade.tts.ui.whatsnew.WhatsNewDialog

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   MainActivity → AppRoot()
//                    │
//                    ├── viewModel<AppRootViewModel>() — activity-scoped (see
//                    │     v0.1.4 commit for why `hiltViewModel()` doesn't
//                    │     work at the root of a NavHost-less composition).
//                    │
//                    ├── if (upgradeFlow) ─► UpgradeFlow() (#268, over
//                    │     everything, its setup inside; Next → Aliases)
//                    │
//                    ├── if (!onboarded) ─► OnboardingScreen() (no nav bar)
//                    │
//                    └── else: Scaffold { bottomBar = NavigationBar(...) }
//                              NavHost(startDestination = Routes.Speak)
//                                tabs: Speak, Aliases, Effects, Engines, Settings
//                                details (no nav bar):
//                                ├── voices?engine={e}   → VoicePickerScreen
//                                │                         (from Speak, or
//                                │                          engine-scoped from
//                                │                          EngineDetailScreen)
//                                ├── engine/{name}       → EngineDetailScreen
//                                ├── Routes.Languages    → LanguagesScreen
//                                │                         (from Engines, #155)
//                                ├── Routes.EffectEditor → EffectEditorScreen
//                                ├── Routes.ReaderPattern → ReaderScreen
//                                │                         (shared links)
//                                ├── Licenses, license_text/{key}, Privacy
//                                │                         (from Settings)
//                                └── AdvancedSettings → Benchmark (debug)
//                              + WhatsNewDialog over Speak, once per release
//                                (AppRootViewModel.showWhatsNew)
//
//   Bottom-nav tabs use popUpTo(startDestinationId) + saveState/restoreState
//   so tab switching never grows the back stack — matches marmalade-android.
//   Detail screens are reached via navigate() and dismissed with
//   popBackStack(); the nav bar hides on them (showBottomBar). Each pop is
//   wrapped in dropUnlessResumed, so a double tap on a back arrow pops once
//   instead of popping the tab under it too and leaving an empty screen.
//
//   Per-app voice routing used to be a Routes.AppMappings detail screen off
//   Settings. It now lives on the Aliases tab, on the alias each route points
//   at — see AliasScreen / AppRoutingViewModel.
// -----------------------------------------------------------------------------

/** Route identifiers for the top-level nav graph. */
object Routes {
    const val Speak = "speak"

    /**
     * Voice picker — a detail route since v0.3.0-alpha.12 (it used to be a
     * bottom-nav tab). Reached from the Speak screen for the full list, or
     * from a specific engine via [voicesFor], which scopes the picker to
     * that engine's voices with an optional query arg.
     */
    const val Voices = "voices"

    /** Build the voices route scoped to one engine's voices. */
    fun voicesFor(engineName: String): String = "$Voices?engine=${Uri.encode(engineName)}"

    const val Engines = "engines"

    const val Settings = "settings"

    /**
     * Advanced settings (developer engines, benchmark) — a leaf detail
     * screen off Settings. Nav bar hidden while open.
     */
    const val AdvancedSettings = "advanced_settings"
    const val Aliases = "aliases"
    const val Effects = "effects"

    /**
     * Full-screen effect editor (E-F). Reached from the Effects tab's FAB
     * (blank create) or a card's Edit / Duplicate action. The effect id is
     * passed as an optional **query** arg, not a path segment, because ids
     * contain a colon (`builtin:cave`, `custom:<uuid>`) which a path segment
     * can't carry cleanly — see [effectEditorEdit] / [effectEditorDuplicate].
     * Leaf detail screen; the bottom nav bar hides while it's open.
     */
    const val EffectEditor = "effect_editor"

    /** Blank-create route. */
    fun effectEditorCreate(): String = EffectEditor

    /** Edit an existing custom effect (writes back to the same id). */
    fun effectEditorEdit(id: String): String =
        "$EffectEditor?editId=${Uri.encode(id)}"

    /** Duplicate any effect into a new one (the editor mints a fresh id on save). */
    fun effectEditorDuplicate(id: String): String =
        "$EffectEditor?dupeId=${Uri.encode(id)}"

    /** Detail screen for one engine. Use [engineDetail] to build the concrete route. */
    const val EngineDetail = "engine"

    /** Build the navigation route for [name]'s per-engine detail screen. */
    fun engineDetail(name: String): String = "$EngineDetail/$name"

    /**
     * "Languages you speak" (#155) — reached from the Engines tab's
     * "Change". Leaf detail screen; the bottom nav bar is hidden while open.
     * Setup hosts the same screen itself.
     */
    const val Languages = "languages"

    /**
     * Open-source licenses — reached from Settings → About → "Open-source
     * licenses". Leaf detail screen; the bottom nav bar is hidden while open.
     */
    const val Licenses = "licenses"

    /**
     * In-app privacy policy — reached from Settings → About → "Privacy
     * policy". Leaf detail screen; the bottom nav bar is hidden while open.
     */
    const val Privacy = "privacy"

    /** Full license text for one component. Use [licenseText] to build the route. */
    const val LicenseText = "license_text"

    /** Build the license-text route for a component [key]. */
    fun licenseText(key: String): String = "$LicenseText/${Uri.encode(key)}"

    /**
     * Reader mode — a link the user shared, fetched and rendered as article
     * text. Entered only from [app.marmalade.tts.ui.intent.ShareIntentActivity]
     * (no tab, no other entry point in v1). Leaf detail screen; the bottom nav
     * bar hides while it's open.
     *
     * Both args are **query** args: a URL is full of colons and slashes that a
     * path segment can't carry cleanly, and the shared text is free prose. Use
     * [reader] to build the concrete route.
     */
    const val Reader = "reader"

    /**
     * The reader's route template, as declared in the nav graph. Also the
     * popUpTo target when a new link replaces the article on screen.
     */
    const val ReaderPattern = "$Reader?${ReaderViewModel.ARG_URL}={${ReaderViewModel.ARG_URL}}" +
        "&${ReaderViewModel.ARG_TEXT}={${ReaderViewModel.ARG_TEXT}}" +
        "&${ReaderViewModel.ARG_FROM_ANOTHER_APP}={${ReaderViewModel.ARG_FROM_ANOTHER_APP}}"

    /**
     * Build the reader route for [url]. [sharedText] is the original share
     * payload, carried along so the failure screen can fall back to speaking
     * what the user actually shared.
     */
    fun reader(url: String, sharedText: String, fromAnotherApp: Boolean): String =
        "$Reader?${ReaderViewModel.ARG_URL}=${Uri.encode(url)}" +
            "&${ReaderViewModel.ARG_TEXT}=${Uri.encode(sharedText)}" +
            "&${ReaderViewModel.ARG_FROM_ANOTHER_APP}=$fromAnotherApp"

    /**
     * Debug-only benchmark surface — measures per-engine synth timings
     * across the installed engines. Reachable from Settings → Advanced only
     * in `BuildConfig.DEBUG` builds; the composable + route still exist in
     * release builds (dead code, ~5 KB) but no surface routes to it.
     */
    const val Benchmark = "benchmark"
}

/** Tabs that show in the bottom NavigationBar. Order = display order. */
private data class NavTab(
    val route: String,
    @StringRes val label: Int,
    val filledIcon: ImageVector,
    val outlinedIcon: ImageVector,
)

// Voices left the bottom bar in v0.3.0-alpha.12 — it's a detail route now,
// reached from the Speak screen (top-bar icon / voice chip) or per-engine
// from EngineDetailScreen. Engines took its slot back (and its old Build
// wrench, which Effects had borrowed while Engines lived under Settings).
private val NAV_TABS = listOf(
    // Speak and Effects use in-tree vectors (see MarmaladeIcons): a
    // play triangle read as "play a file" rather than "speak", and a
    // star read as "favourites". Same vector selected or not — the
    // NavigationBar pill already carries the selection.
    NavTab(Routes.Speak, R.string.speak_nav_speak, MarmaladeIcons.Speak, MarmaladeIcons.Speak),
    NavTab(Routes.Aliases, R.string.speak_nav_aliases, Icons.Filled.Person, Icons.Filled.Person),
    NavTab(
        Routes.Effects,
        R.string.speak_nav_effects,
        MarmaladeIcons.Effects,
        MarmaladeIcons.Effects,
    ),
    NavTab(Routes.Engines, R.string.speak_nav_engines, Icons.Filled.Build, Icons.Filled.Build),
    NavTab(
        Routes.Settings,
        R.string.speak_nav_settings,
        Icons.Filled.Settings,
        Icons.Filled.Settings,
    ),
)

/** True for a bottom-bar tab; every other route is a detail page. */
private fun isTabRoute(route: String?): Boolean = NAV_TABS.any { it.route == route }

/**
 * Whether [preset] renders the Marmalade palette: the preset itself, or
 * System before Android 12, which has no Material You and falls back to it
 * (the same rule as the wordmark colour in MarmaladeTtsTheme). There the
 * selected tab's pill is toast with its ink in both modes (brand v0): the
 * scheme's own indicator role (secondaryContainer) is the cream page colour
 * in light mode, so the pill vanished.
 */
private fun usesMarmaladePalette(preset: ThemePreset): Boolean =
    preset == ThemePreset.MARMALADE ||
        (preset == ThemePreset.SYSTEM && Build.VERSION.SDK_INT < Build.VERSION_CODES.S)

/**
 * A link the user shared, waiting to be opened in reader mode.
 * [sharedText] is the whole share payload; [url] is the link found inside it.
 */
data class ReaderRequest(
    val url: String,
    val sharedText: String,
    /** Not from our own share trampoline or notification (#128): ask before fetching. */
    val fromAnotherApp: Boolean = true,
) {
    companion object {
        /** Far above any real link; browsers and servers commonly stop near 8 000. */
        const val MAX_URL_LENGTH = 16_384

        /**
         * A request from intent extras, or null when there is no usable one.
         *
         * MainActivity is exported, so these extras can come from any app.
         * Only an http(s) [url] is accepted — the fetcher can't read anything
         * else, and "Open in browser" on a `file://` link would throw — and
         * [sharedText] is capped like every other way text reaches the speak
         * service. A [url] over [MAX_URL_LENGTH] is refused: it is saved in
         * the activity's state and the reader's route, and a huge one would
         * overflow the saved-state limit and crash the app when it stops.
         */
        fun of(url: String?, sharedText: String?, fromAnotherApp: Boolean = true): ReaderRequest? {
            if (url == null || url.length > MAX_URL_LENGTH) return null
            val scheme = url.substringBefore("://", missingDelimiterValue = "")
            if (!scheme.equals("http", ignoreCase = true) &&
                !scheme.equals("https", ignoreCase = true)
            ) {
                return null
            }
            return ReaderRequest(
                url = url,
                sharedText = sharedText.orEmpty().take(SpeakDispatcher.MAX_TEXT_LENGTH),
                fromAnotherApp = fromAnotherApp,
            )
        }
    }
}

/**
 * A tap on the first-voice or engine-missing notification (#270): open the
 * Engines tab, with [engine] (an [app.marmalade.tts.install.EngineDescriptor]
 * name) shown when the notification offered one (#300).
 */
data class OpenEnginesRequest(val engine: String?)

/**
 * Top-level navigation root. Gates on onboarding state, then renders the
 * main app shell — a Scaffold with a bottom NavigationBar and a NavHost.
 *
 * Onboarding sits outside the nav graph as a pre-flight gate so the wizard
 * is never reachable via back navigation once dismissed.
 *
 * [readerRequest] is set when MainActivity was launched (or re-entered) by a
 * shared link or the reader's notification; [onReaderRequestConsumed] clears
 * it once handled. Recreations never re-raise it — MainActivity takes a
 * request only from a fresh launch or onNewIntent, not from a configuration
 * change, a process-death restore or a Recents relaunch. A request that
 * arrives before onboarding finishes stays pending (MainActivity saves it
 * across recreation) — the navigation happens on the first composition that
 * has a nav graph. [openEnginesRequest] (a tap on the first-voice
 * notification, #270) opens the Engines tab the same way, showing the
 * engine it offered (#300); [onOpenEnginesConsumed] clears it.
 */
@Composable
fun AppRoot(
    viewModel: AppRootViewModel = viewModel(),
    readerRequest: ReaderRequest? = null,
    onReaderRequestConsumed: () -> Unit = {},
    openEnginesRequest: OpenEnginesRequest? = null,
    onOpenEnginesConsumed: () -> Unit = {},
    /** The 2.0.0 upgrade notice was tapped (#268); [onUpgradeIntroRequestConsumed] clears it. */
    upgradeIntroRequested: Boolean = false,
    onUpgradeIntroRequestConsumed: () -> Unit = {},
    /** An alias notice was tapped (#302B, #302C): open this alias id in the editor; [onOpenAliasConsumed] clears it. */
    openAliasRequest: String? = null,
    onOpenAliasConsumed: () -> Unit = {},
) {
    val onboarded by viewModel.onboarded.collectAsStateWithLifecycle(initialValue = null)
    val upgradeFlow by viewModel.upgradeFlow.collectAsStateWithLifecycle()

    LaunchedEffect(upgradeIntroRequested) {
        if (!upgradeIntroRequested) return@LaunchedEffect
        viewModel.openUpgradeFlow()
        onUpgradeIntroRequestConsumed()
    }

    val onboardedNow = onboarded ?: return

    // Setup finished without a voice (#145): open on Engines, where one is installed.
    var openEngines by rememberSaveable { mutableStateOf(false) }
    // The upgrade flow's "Update completed" → Next (#268): open on the alias list.
    var openAliases by rememberSaveable { mutableStateOf(false) }
    // The engine a notification tap offered, until Engines has shown it (#300).
    var enginesFocus by rememberSaveable { mutableStateOf<String?>(null) }
    if (upgradeFlow) {
        // Over everything, onboarding included: its setup runs inside (upgrader mode).
        UpgradeFlow(onFinished = {
            openAliases = true
            viewModel.finishUpgradeFlow()
        })
        return
    }
    if (!onboardedNow) {
        // The Flow recomposes once onboarded flips.
        OnboardingScreen(onComplete = { withoutVoice -> openEngines = withoutVoice })
        return
    }

    val navController = rememberNavController()

    LaunchedEffect(openEngines) {
        if (!openEngines) return@LaunchedEffect
        navController.navigateToTab(Routes.Engines)
        openEngines = false
    }

    // A tap on the first-voice notification itself (#270): the engine it
    // offers is on Engines, shown even when it waits behind "Show more" (#300).
    LaunchedEffect(openEnginesRequest) {
        val request = openEnginesRequest ?: return@LaunchedEffect
        enginesFocus = request.engine
        navController.navigateToTab(Routes.Engines)
        onOpenEnginesConsumed()
    }

    // A tap on an alias notice (#302B, #302C): that alias's editor on the Aliases tab.
    LaunchedEffect(openAliasRequest) {
        val aliasId = openAliasRequest ?: return@LaunchedEffect
        navController.navigateToTab(Routes.Aliases)
        navController.getBackStackEntry(Routes.Aliases).savedStateHandle[OPEN_ALIAS] = aliasId
        onOpenAliasConsumed()
    }

    LaunchedEffect(openAliases) {
        if (!openAliases) return@LaunchedEffect
        navController.navigateToTab(Routes.Aliases)
        openAliases = false
    }

    LaunchedEffect(readerRequest) {
        val request = readerRequest ?: return@LaunchedEffect
        val top = navController.currentBackStackEntry
        val showingThisArticle = top?.destination?.route == Routes.ReaderPattern &&
            top.arguments?.getString(ReaderViewModel.ARG_URL) == request.url
        // Tapping the playback notification usually reopens the article that
        // is already on screen: leave that entry alone. Anything else gets a
        // fresh entry — NOT launchSingleTop, which would reuse the old entry
        // and its ViewModel, so a second link shared over an open reader would
        // keep showing the first article. popUpTo drops any older reader so
        // back never walks through a stack of them.
        if (!showingThisArticle) {
            navController.navigate(Routes.reader(request.url, request.sharedText, request.fromAnotherApp)) {
                popUpTo(Routes.ReaderPattern) { inclusive = true }
            }
        }
        onReaderRequestConsumed()
    }

    val currentRoute = navController.currentBackStackEntryAsState().value
        ?.destination?.route

    // Bottom bar hides on detail destinations: the voice picker, the
    // cloud-API config page, and the per-engine detail page (whose route
    // is "engine/<name>", so a startsWith check is the cheapest way to
    // match the whole family). Aliases used to be a detail route too;
    // promoted to a top-level tab in v0.1.18. Engines went the other way —
    // detail in v0.3.0-alpha.11, back to a tab in alpha.12, swapping
    // places with Voices.
    val showBottomBar = currentRoute != Routes.Benchmark &&
        // Matches both the bare route and the ?engine= scoped template.
        currentRoute?.startsWith(Routes.Voices) != true &&
        currentRoute?.startsWith("${Routes.EngineDetail}/") != true &&
        currentRoute != Routes.Licenses &&
        currentRoute != Routes.Languages &&
        currentRoute != Routes.Privacy &&
        currentRoute != Routes.AdvancedSettings &&
        currentRoute?.startsWith("${Routes.LicenseText}/") != true &&
        // The editor's route template carries query args
        // ("effect_editor?editId={editId}&dupeId={dupeId}"), so match the
        // family by prefix rather than exact string.
        currentRoute?.startsWith(Routes.EffectEditor) != true &&
        // Same reason: the reader's route template carries ?url=&text=.
        currentRoute?.startsWith(Routes.Reader) != true

    // The reader owns its bottom edge: its transport bar draws into the
    // navigation-bar area with its own navigationBarsPadding(). Keeping the
    // default insets here would stack a second nav-inset strip under that
    // bar (the "dead space below the player" bug). Every other route keeps
    // the default so scrollable detail pages don't slide under the gesture
    // area — they rely on this Scaffold's bottom padding.
    val readerOwnsBottomInset = currentRoute?.startsWith(Routes.Reader) == true

    // The once-per-release "What's new" pop-up (#41) waits for the Speak
    // screen: a launch straight into the reader from a shared link gets it
    // the next time Speak is on screen, not over the article.
    val showWhatsNew by viewModel.showWhatsNew.collectAsStateWithLifecycle()
    val whatsNewNotes = viewModel.whatsNewNotes
    if (showWhatsNew && whatsNewNotes != null && currentRoute == Routes.Speak) {
        WhatsNewDialog(notes = whatsNewNotes, onDismiss = viewModel::dismissWhatsNew)
    }

    val themePreset by viewModel.themePreset.collectAsStateWithLifecycle(
        initialValue = ThemePreset.MARMALADE,
    )
    val depth = MaterialTheme.depth
    // The dot on the Aliases tab while an alias's voice can't speak (#294),
    // re-checked on every tab change (an engine installed on Engines, say).
    val aliasTab: AliasTabViewModel = viewModel()
    val anyAliasEmpty by aliasTab.anyAliasEmpty.collectAsStateWithLifecycle()
    LaunchedEffect(currentRoute) { aliasTab.refresh() }
    // A detail page rises 8 dp into place as it fades in (#83); built here
    // because riseIn() reads the density, which the NavHost's transition
    // lambdas can't.
    val detailEnter = riseIn()

    Scaffold(
        contentWindowInsets = if (readerOwnsBottomInset) {
            ScaffoldDefaults.contentWindowInsets
                .exclude(WindowInsets.navigationBars)
        } else {
            ScaffoldDefaults.contentWindowInsets
        },
        bottomBar = {
            AnimatedVisibility(
                visible = showBottomBar,
                enter = slideInVertically(
                    animationSpec = tween(MarmaladeMotion.SLOW_MS, easing = MarmaladeMotion.Ease),
                    initialOffsetY = { it },
                ) + MarmaladeMotion.fadeEnter,
                exit = slideOutVertically(
                    animationSpec = tween(MarmaladeMotion.BASE_MS, easing = MarmaladeMotion.Ease),
                    targetOffsetY = { it },
                ) + MarmaladeMotion.fadeExit,
            ) {
                // The bar sits on the page with a hairline above it and the
                // soft bar shadow, not Material's tonal lift.
                Column(Modifier.softShadow(depth.barShadow, RectangleShape)) {
                    HorizontalDivider(color = depth.line)
                    NavigationBar(tonalElevation = 0.dp) {
                        val backStackEntry = navController.currentBackStackEntryAsState().value
                        val itemColors = if (usesMarmaladePalette(themePreset)) {
                            NavigationBarItemDefaults.colors(
                                indicatorColor = MarmaladeToast,
                                selectedIconColor = MarmaladeToastInk,
                                // The label sits under the pill, on the bar.
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            NavigationBarItemDefaults.colors()
                        }
                        NAV_TABS.forEach { tab ->
                            val selected = backStackEntry?.destination?.hierarchy?.any {
                                it.route == tab.route
                            } == true
                            val label = stringResource(tab.label)
                            val dot = tab.route == Routes.Aliases && anyAliasEmpty
                            // The label is what TalkBack reads for the item (the
                            // bar clears the icon's description), so the dot's
                            // meaning rides on it.
                            val spokenLabel = if (dot) "$label, ${stringResource(R.string.alias_tab_needs_voice)}" else label
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navController.navigateToTab(tab.route) },
                                icon = {
                                    // On the selected tab the dot sits on the
                                    // indicator pill, so it takes the selected
                                    // icon's ink (the note's peach vanishes on
                                    // dark mode's toast pill); elsewhere the note's.
                                    val dotColor = when {
                                        !selected -> emptyNoteColors().ink
                                        usesMarmaladePalette(themePreset) -> MarmaladeToastInk
                                        else -> MaterialTheme.colorScheme.onSecondaryContainer
                                    }
                                    BadgedBox(
                                        badge = {
                                            if (dot) Badge(containerColor = dotColor)
                                        },
                                    ) {
                                        Icon(
                                            imageVector = if (selected) tab.filledIcon else tab.outlinedIcon,
                                            contentDescription = label,
                                        )
                                    }
                                },
                                // As the shared library's MarmaladeNavigationBarLabel
                                // (marmalade-ui 99ca502, which STT uses): one line,
                                // ellipsized, bold when selected.
                                label = {
                                    Text(
                                        text = label,
                                        fontWeight = if (selected) FontWeight.Bold else null,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.semantics { contentDescription = spokenLabel },
                                    )
                                },
                                colors = itemColors,
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.Speak,
            modifier = Modifier.padding(innerPadding),
            // Tabs crossfade; a detail page opening rises in. Going back only
            // fades, so nothing ever slides sideways or rises on the way out.
            enterTransition = {
                if (isTabRoute(targetState.destination.route)) MarmaladeMotion.fadeEnter else detailEnter
            },
            exitTransition = { MarmaladeMotion.fadeExit },
            popEnterTransition = { MarmaladeMotion.fadeEnter },
            popExitTransition = { MarmaladeMotion.fadeExit },
        ) {
            composable(Routes.Speak) {
                // "Update completed" → Next opens Aliases (#280): Speak, the
                // start destination, composes first, then the navigation
                // below lands. This entry draws nothing until it does, so
                // Speak never flashes (or gets read out) on the way. Plain
                // remember: coming back to Speak later composes it afresh.
                val handingOffToAliases = remember { openAliases }
                if (!handingOffToAliases) {
                    SpeakScreen(
                        // Voices is a detail route (off the bottom nav), so
                        // navigate() into it and let back pop to Speak.
                        onNavigateToVoices = { navController.navigate(Routes.Voices) },
                        onNavigateToEngines = { navController.navigateToTab(Routes.Engines) },
                        onNavigateToAliases = { navController.navigateToTab(Routes.Aliases) },
                        onChooseVoiceInstead = { line -> navController.chooseAnotherVoice(line) },
                    )
                }
            }
            composable(
                route = "${Routes.Voices}?engine={engine}",
                arguments = listOf(
                    navArgument("engine") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) {
                VoicePickerScreen(
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    onVoiceSelected = dropUnlessResumed { navController.popBackStack() },
                )
            }
            composable(Routes.Engines) {
                EnginesScreen(
                    onEngineSettings = { engine ->
                        navController.navigate(Routes.engineDetail(engine.name))
                    },
                    onChangeLanguages = { navController.navigate(Routes.Languages) },
                    focusEngine = enginesFocus,
                    onFocusShown = { enginesFocus = null },
                )
            }
            composable(Routes.Languages) {
                LanguagesScreen(onDone = dropUnlessResumed { navController.popBackStack() })
            }
            composable(Routes.Settings) {
                SettingsScreen(
                    onNavigateToLicenses = { navController.navigate(Routes.Licenses) },
                    onNavigateToPrivacy = { navController.navigate(Routes.Privacy) },
                    // Advanced holds only the developer toggle and the debug
                    // benchmark; the Play release build has neither (#157).
                    onNavigateToAdvanced = if (BuildConfig.DEBUG || EngineCatalog.developerModeRevealsAnything()) {
                        { navController.navigate(Routes.AdvancedSettings) }
                    } else {
                        null
                    },
                )
            }
            composable(Routes.AdvancedSettings) {
                AdvancedSettingsScreen(
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    onNavigateToBenchmark = if (BuildConfig.DEBUG) {
                        { navController.navigate(Routes.Benchmark) }
                    } else {
                        null
                    },
                )
            }
            composable(Routes.Aliases) { entry ->
                // v0.1.18 promoted Aliases to a top-level tab. onBack goes
                // back to Speak (the canonical "home" tab) rather than
                // popping the back stack — there's no detail-route ancestor
                // anymore.
                val chooseVoiceFor by entry.savedStateHandle
                    .getStateFlow<String?>(CHOOSE_VOICE_FOR, null)
                    .collectAsStateWithLifecycle()
                val openAlias by entry.savedStateHandle
                    .getStateFlow<String?>(OPEN_ALIAS, null)
                    .collectAsStateWithLifecycle()
                AliasScreen(
                    onBack = { navController.navigateToTab(Routes.Speak) },
                    onNavigateToVoices = { navController.navigate(Routes.Voices) },
                    chooseVoiceFor = chooseVoiceFor,
                    onChooseVoiceForHandled = { entry.savedStateHandle[CHOOSE_VOICE_FOR] = null },
                    openAlias = openAlias,
                    onOpenAliasHandled = { entry.savedStateHandle[OPEN_ALIAS] = null },
                    onOpenEngine = { engine ->
                        enginesFocus = engine
                        navController.navigateToTab(Routes.Engines)
                    },
                )
            }
            composable(Routes.Effects) {
                EffectsScreen(
                    onBack = { navController.navigateToTab(Routes.Speak) },
                    onCreate = { navController.navigate(Routes.effectEditorCreate()) },
                    onEdit = { id -> navController.navigate(Routes.effectEditorEdit(id)) },
                    onDuplicate = { id -> navController.navigate(Routes.effectEditorDuplicate(id)) },
                )
            }
            composable(
                route = "${Routes.EffectEditor}?editId={editId}&dupeId={dupeId}",
                arguments = listOf(
                    navArgument(EffectEditorViewModel.ARG_EDIT_ID) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(EffectEditorViewModel.ARG_DUPE_ID) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) {
                EffectEditorScreen(onBack = dropUnlessResumed { navController.popBackStack() })
            }
            composable(
                route = Routes.ReaderPattern,
                arguments = listOf(
                    navArgument(ReaderViewModel.ARG_URL) { type = NavType.StringType },
                    navArgument(ReaderViewModel.ARG_TEXT) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                    navArgument(ReaderViewModel.ARG_FROM_ANOTHER_APP) {
                        type = NavType.BoolType
                        defaultValue = true
                    },
                ),
            ) {
                ReaderScreen(
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    // Off the reader first: it sits in the tab it was opened over, and
                    // when that is Engines, restoring Engines' stack would bring it back.
                    onOpenEngines = dropUnlessResumed {
                        navController.popBackStack()
                        navController.navigateToTab(Routes.Engines)
                    },
                )
            }
            composable(Routes.Benchmark) {
                BenchmarkScreen(onBack = dropUnlessResumed { navController.popBackStack() })
            }
            composable(Routes.Licenses) {
                LicensesScreen(
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    onViewComponentText = { key -> navController.navigate(Routes.licenseText(key)) },
                )
            }
            composable(Routes.Privacy) {
                PrivacyPolicyScreen(onBack = dropUnlessResumed { navController.popBackStack() })
            }
            composable(
                route = "${Routes.LicenseText}/{key}",
                arguments = listOf(navArgument("key") { type = NavType.StringType }),
            ) { entry ->
                val key = entry.arguments?.getString("key") ?: return@composable
                LicenseTextScreen(componentKey = key, onBack = dropUnlessResumed { navController.popBackStack() })
            }
            composable(
                route = "${Routes.EngineDetail}/{name}",
                arguments = listOf(navArgument("name") { type = NavType.StringType }),
            ) { entry ->
                val name = entry.arguments?.getString("name") ?: return@composable
                EngineDetailScreen(
                    engineName = name,
                    onBack = dropUnlessResumed { navController.popBackStack() },
                    onShowVoices = { navController.navigate(Routes.voicesFor(name)) },
                )
            }
        }
    }
}

/**
 * "Choose another voice" on the voices-changed card (#170): an alias's voice
 * picker on the Aliases tab, which reads [CHOOSE_VOICE_FOR] from its entry,
 * or the Voices screen for the default voice.
 */
private fun NavHostController.chooseAnotherVoice(line: VoiceChangeLine) {
    val aliasId = line.aliasId ?: return navigate(Routes.Voices)
    navigateToTab(Routes.Aliases)
    getBackStackEntry(Routes.Aliases).savedStateHandle[CHOOSE_VOICE_FOR] = aliasId
}

private const val CHOOSE_VOICE_FOR = "chooseVoiceFor"

/** The alias the Aliases tab opens in the editor: a tap on an alias notice (#302B, #302C). */
private const val OPEN_ALIAS = "openAlias"

/**
 * Bottom-nav-style navigation: drop everything above the start destination,
 * single-instance the target, restore prior state if any. Matches the
 * marmalade-android `MarmaladeNavHost` pattern.
 */
private fun NavHostController.navigateToTab(route: String) {
    navigate(route) {
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
