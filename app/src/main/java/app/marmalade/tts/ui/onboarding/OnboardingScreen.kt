package app.marmalade.tts.ui.onboarding

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.perf.LocaleRecommendation
import app.marmalade.tts.ui.components.EngineCardText
import app.marmalade.tts.ui.components.CancelDownloadButton
import app.marmalade.tts.ui.components.DownloadProgressBar
import app.marmalade.tts.ui.components.InstalledBadge
import app.marmalade.tts.ui.components.engineCardSubtitle
import app.marmalade.tts.ui.components.engineCardTitle
import app.marmalade.tts.ui.components.RecommendedLabel
import app.marmalade.tts.ui.components.LanguagesLine
import app.marmalade.tts.ui.components.ShowMoreEnginesButton
import app.marmalade.tts.ui.components.UnspokenLanguagesNote
import app.marmalade.tts.ui.screen.LanguagesScreen
import app.marmalade.tts.ui.components.recommendedLabel
import app.marmalade.tts.ui.components.JarMascot
import app.marmalade.tts.ui.components.JarMascotState
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.components.WorkingDots
import app.marmalade.tts.ui.screen.installFailureText
import app.marmalade.tts.ui.screen.progressAnnouncement
import app.marmalade.tts.install.isInFlight
import app.marmalade.tts.ui.formatBytes
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.MarmaladeToast
import app.marmalade.tts.ui.theme.depth
import app.marmalade.tts.ui.theme.riseIn
import java.util.Locale

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   AppRoot (gated on SettingsRepository.onboarded == false)
//     │
//     ▼
//   OnboardingScreen(onComplete)
//     │
//     ├── reads step / selectedEngineIds / installStates from
//     │   OnboardingViewModel
//     │
//     ├── Welcome step:   mascot + pitch + "Get started" → vm.next()
//     ├── EnginePick step: working dots until vm.probeDone, then
//     │    cards + "Install selected"                    → vm.installSelected()
//     │    (+ "Skip" → vm.skipEngineInstall(): the voice step with a voice on
//     │    disk, else on without one, #145; not for an upgrader, #287)
//     ├── Installing step: progress per engine
//     │    │
//     │    ├── all engines reached terminal state (Installed/Failed)
//     │    │      → "Continue" → vm.next() (advances to ChooseVoice; an
//     │    │      upgrader skips it, and needs one Installed, #290)
//     │    │
//     │    ├── Failed engine row offers retry → vm.retry(name), plus
//     │    │   "Remove download" → vm.removeDownload(name) while a partial
//     │    │   archive is kept for resume
//     │    │
//     │    └── a downloading row's Cancel → vm.cancelInstall(name) (#346):
//     │        the engine is unpicked; none left → back to EnginePick
//     │
//     ├── ChooseVoice step (VoiceStep.kt, #87): the installed voices with a
//     │    speaker each, one picked → "Use Alba" → vm.useVoice() (gives the
//     │    voice to the alias its engine's download made, #357) → battery
//     │    step; "Skip" → vm.continueWithoutVoice() when nothing can speak (#145)
//     │
//     ├── Battery → Notifications → System default → vm.finish() +
//     │    onComplete(vm.withoutVoice): the host opens Engines without a voice
//     │
//     └── system Back (key or gesture) → vm.back(), like the on-screen Back
//          (#148); on Welcome it leaves the app
// -----------------------------------------------------------------------------

/**
 * First-launch wizard, one [OnboardingStep] at a time:
 *
 *  1. Welcome — explain what the app does.
 *  2. Engine picker — let the user choose which engines to download.
 *  3. Install progress — watch the bytes come down, then "Continue."
 *  4. Pick a voice — hear the installed voices, keep one as the first alias.
 *  5. Background, notifications — the battery exemption and (Android 13+)
 *     the notification permission.
 *  6. System default — pick Marmalade as the system TTS engine.
 *
 * Routing is owned by [OnboardingViewModel.step] — this composable is a
 * dumb (animated) switch over the current step value.
 *
 * On the final "Continue" tap the VM flips `SettingsRepository.onboarded`
 * to true and the supplied [onComplete] callback navigates the host out
 * of the wizard. Its argument is true when setup finished without a voice
 * (#145), so the host can open the Engines tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    onComplete: (withoutVoice: Boolean) -> Unit,
    viewModel: OnboardingViewModel = viewModel(),
    /**
     * Upgrader mode (#268), started by the host with
     * [OnboardingViewModel.startUpgrade]: Back on the engine step returns to
     * the upgrade intro through this.
     */
    onBackFromStart: (() -> Unit)? = null,
) {
    val step by viewModel.step.collectAsStateWithLifecycle()
    val engines by viewModel.engines.collectAsStateWithLifecycle()
    val selected by viewModel.selectedEngineIds.collectAsStateWithLifecycle()
    val installStates by viewModel.installStates.collectAsStateWithLifecycle()
    val voiceGroups by viewModel.voiceGroups.collectAsStateWithLifecycle()
    val selectedVoice by viewModel.selectedVoice.collectAsStateWithLifecycle()
    val previewState by viewModel.previewState.collectAsStateWithLifecycle()
    val probeDone by viewModel.probeDone.collectAsStateWithLifecycle()
    val recommendation by viewModel.recommendation.collectAsStateWithLifecycle()
    val userLanguages by viewModel.userLanguages.collectAsStateWithLifecycle()
    val autoUpdateOnWifi by viewModel.autoUpdateOnWifi.collectAsStateWithLifecycle()
    val upgradeComplete by viewModel.upgradeComplete.collectAsStateWithLifecycle()
    val setupDone by viewModel.setupDone.collectAsStateWithLifecycle()
    val offersSkip by viewModel.offersSkip.collectAsStateWithLifecycle()
    val upgrading by viewModel.upgrading.collectAsStateWithLifecycle()
    val resuming by viewModel.resuming.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // An upgrader's setup ends here (#268): the host shows "Update completed".
    LaunchedEffect(upgradeComplete) {
        if (upgradeComplete) onComplete(viewModel.withoutVoice.value)
    }
    // A screen-reader user with no on-device voice ends before the
    // system-engine step (q27), as its Finish would end setup.
    LaunchedEffect(setupDone) {
        if (setupDone) onComplete(viewModel.withoutVoice.value)
    }

    // "Languages you speak" (#155), opened from the engine step's line. Setup
    // gains no step: the screen covers the wizard until Done or Back.
    var showLanguages by rememberSaveable { mutableStateOf(false) }

    // System Back steps back through setup like the on-screen Back (#148);
    // it used to close the app from any step. Welcome has nowhere to go back
    // to, so Back leaves the app there as before.
    BackHandler(enabled = step != OnboardingStep.Welcome && !showLanguages) {
        if (step == OnboardingStep.EnginePick && onBackFromStart != null) onBackFromStart() else viewModel.back()
    }

    if (showLanguages) {
        // viewModel(), not hiltViewModel(): outside the nav graph (REPO-MAP,
        // "Hilt + saved-state-registry-owner").
        LanguagesScreen(onDone = { showLanguages = false }, ownsInsets = true, viewModel = viewModel())
        return
    }

    // Back after a process death (#390): nothing until the disk says which step
    // still makes sense, so Welcome never flashes or gets read out before it.
    if (resuming) return

    // Each step arrives with the lab's rise (8 dp up and a fade) while the
    // last one fades out (#83). Each content is keyed by its own step.
    val stepEnter = riseIn()
    Scaffold { padding ->
        AnimatedContent(
            targetState = step,
            transitionSpec = { (stepEnter togetherWith MarmaladeMotion.fadeExit).using(null) },
            label = "onboardingStep",
        ) { shown ->
            // The outgoing step stays on screen while it fades. Its buttons call
            // relative moves (vm.next()), so a quick second tap on "Get started"
            // would skip the engine picker: it takes no input while it leaves.
            val leaving = transition.targetState == EnterExitState.PostExit
            Box(if (leaving) Modifier.fillMaxSize().blockTouches() else Modifier.fillMaxSize()) {
                when (shown) {
                    OnboardingStep.Welcome -> WelcomeStep(
                        padding = padding,
                        onGetStarted = viewModel::next,
                    )
                    OnboardingStep.EnginePick -> EnginePickStep(
                        padding = padding,
                        cards = engines,
                        recommendation = recommendation,
                        userLanguages = userLanguages,
                        onChangeLanguages = { showLanguages = true },
                        probePending = !probeDone,
                        selectedIds = selected,
                        onToggle = viewModel::toggle,
                        autoUpdate = autoUpdateOnWifi,
                        onAutoUpdateChange = viewModel::setAutoUpdateOnWifi,
                        onInstall = viewModel::installSelected,
                        // Installs nothing (the selection set pre-selects the
                        // recommended engines, so installSelected() here would
                        // silently download them). Offered to a new user (#145:
                        // an offline first launch must still get into the app),
                        // never to an upgrader (#287: Back returns to the intro).
                        onSkip = if (offersSkip) viewModel::skipEngineInstall else null,
                    )
                    OnboardingStep.Installing -> InstallingStep(
                        padding = padding,
                        installStates = installStates,
                        allEngines = engines.map { it.descriptor },
                        selectedIds = selected,
                        onRetry = viewModel::retry,
                        onRemoveDownload = viewModel::removeDownload,
                        onCancel = viewModel::cancelInstall,
                        // An upgrader goes on only with the new engine (#287, #290).
                        needsAnInstall = upgrading,
                        onContinue = {
                            // Advance to the voice step: it lists what installed,
                            // or offers Skip when nothing did (#145). An upgrader
                            // has no voice step (#290): the missing permission
                            // steps, else "Update completed".
                            viewModel.next()
                        },
                    )
                    OnboardingStep.ChooseVoice -> ChooseVoiceStep(
                        padding = padding,
                        groups = voiceGroups,
                        selected = selectedVoice,
                        previewState = previewState,
                        onPrepare = viewModel::prepareVoiceStep,
                        onPick = viewModel::pickVoice,
                        onTogglePreview = { viewModel.togglePreview(it) },
                        onStopPreview = viewModel::stopPreview,
                        onUse = viewModel::useVoice,
                        onSkip = viewModel::continueWithoutVoice,
                        onBack = viewModel::back,
                    )
                    OnboardingStep.BackgroundUnrestricted -> BackgroundUnrestrictedStep(
                        padding = padding,
                        onOpenSettings = {
                            app.marmalade.tts.ui.openBatteryOptimizationRequest(context)
                        },
                        onContinue = viewModel::advancePastBackground,
                    )
                    OnboardingStep.NotificationPermission -> NotificationPermissionStep(
                        padding = padding,
                        onContinue = viewModel::advancePastNotifications,
                    )
                    OnboardingStep.SystemDefault -> SystemDefaultStep(
                        padding = padding,
                        onOpenSystemSettings = {
                            app.marmalade.tts.ui.openSystemTtsSettings(context)
                        },
                        onFinish = {
                            if (viewModel.finishSetup()) onComplete(viewModel.withoutVoice.value)
                        },
                    )
                }
            }
        }
    }
}

/** Swallows every touch before the content under it sees one. */
private fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
}

// -- step 1 -----------------------------------------------------------------

@Composable
internal fun WelcomeStep(
    padding: PaddingValues,
    onGetStarted: () -> Unit,
) {
    val title = stringResource(R.string.onboarding_welcome_title)
    // Centred, and scrollable when it doesn't fit (landscape, large text),
    // so "Get started" is never pushed off screen.
    BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp)
                .semantics { paneTitle = title },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = painterResource(id = R.drawable.mascot_happy),
                // Decorative everywhere — the mascot is never a TalkBack stop
                // (Max, 2026-08-09). The welcome copy below carries the meaning.
                contentDescription = null,
                modifier = Modifier.size(160.dp),
            )
            Spacer(Modifier.height(24.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.onboarding_welcome_body),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(32.dp))
            Button(
                onClick = onGetStarted,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.onboarding_get_started))
            }
        }
    }
}

// -- step 2 -----------------------------------------------------------------

/**
 * "Update automatically on Wi-Fi" (#270, Max 2026-11-28; the short wording,
 * #367): the Settings switch, also offered here under the engines, off by
 * default. It only ever updates what is already downloaded, never on mobile data.
 */
@Composable
private fun AutoUpdateRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.onboarding_auto_update),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun EnginePickStep(
    padding: PaddingValues,
    cards: List<EngineCardState>,
    recommendation: LocaleRecommendation?,
    userLanguages: List<Locale>,
    onChangeLanguages: () -> Unit,
    probePending: Boolean,
    selectedIds: Set<String>,
    onToggle: (String) -> Unit,
    autoUpdate: Boolean,
    onAutoUpdateChange: (Boolean) -> Unit,
    onInstall: () -> Unit,
    /** Null: no Skip (an upgrader, #287). */
    onSkip: (() -> Unit)?,
) {
    val title = stringResource(R.string.onboarding_engines_title)
    // The heading and intro scroll with the list rather than sitting above
    // it, so in landscape or with large text the actions below stay on
    // screen.
    val header: @Composable () -> Unit = {
        Column {
            Spacer(Modifier.height(16.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.onboarding_engines_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(horizontal = 16.dp)
            .semantics { paneTitle = title },
    ) {
        // While the phone check runs, no cards: they would re-sort and
        // re-tick under the user's finger when it answers (issue #76, Max
        // 2026-10-13). The VM bounds the wait, so this can't spin forever.
        if (probePending) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                header()
                Spacer(Modifier.height(32.dp))
                // Working dots, not a spinning ring (#83). They keep the
                // indicator's "in progress" semantics; the text says what.
                WorkingDots()
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.onboarding_checking_device),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            val listState = rememberLazyListState()
            // The list opens at the top, Recommended card first. If a late
            // verdict re-sorts it while visible, LazyColumn would keep the
            // old first card in view and leave the new one above it, so
            // follow the order back to the top.
            val order = cards.map { it.descriptor.name }
            LaunchedEffect(order) { listState.scrollToItem(0) }
            // The engines for the user's languages and those already on the
            // phone, recommended first (#99, Max's #30 design); the other
            // languages' engines wait behind "Show more" (#155).
            var showAll by rememberSaveable { mutableStateOf(false) }
            val (first, more) = cards.partition { !it.isMore }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                item(key = "header") {
                    Column {
                        header()
                        LanguagesLine(
                            userLanguages,
                            onChangeLanguages,
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp),
                        )
                        UnspokenLanguagesNote(
                            recommendation,
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp),
                        )
                    }
                }
                items(items = if (showAll || more.isEmpty()) cards else first, key = { it.descriptor.name }) { card ->
                    // A late verdict moves the Recommended card to the top
                    // (#63); animateItem slides it there instead of the
                    // list snapping.
                    Column(Modifier.animateItem()) {
                        EngineCard(
                            engine = card.descriptor,
                            isSelected = selectedIds.contains(card.descriptor.name),
                            mayBeSlow = card.mayBeSlow,
                            recommendedLabel = if (card.showsRecommended) {
                                recommendation?.let { recommendedLabel(it, card.descriptor.name) }
                                    ?: RecommendedLabel(stringResource(R.string.onboarding_recommended))
                            } else {
                                null
                            },
                            onToggle = { onToggle(card.descriptor.name) },
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
                if (more.isNotEmpty()) {
                    item(key = "show-more") {
                        ShowMoreEnginesButton(
                            expanded = showAll,
                            hidden = more.size,
                            onToggle = { showAll = !showAll },
                            modifier = Modifier
                                .animateItem()
                                .fillMaxWidth(),
                        )
                    }
                }
            }
        }

        if (!probePending) {
            AutoUpdateRow(
                checked = autoUpdate,
                onCheckedChange = onAutoUpdateChange,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // No on-screen Back: like the other steps, the system back gesture
        // steps back (#148, #156).
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onSkip != null) {
                TextButton(onClick = onSkip) { Text(stringResource(R.string.onboarding_skip)) }
                Spacer(Modifier.size(8.dp))
            }
            // Off while checking: the verdict still has to tick the
            // recommended engine, and Install now would fetch only part
            // of what the list will show. Skip stays on: it fetches
            // nothing, so there is no selection to get wrong.
            Button(
                onClick = onInstall,
                enabled = !probePending && selectedIds.isNotEmpty(),
            ) {
                Text(stringResource(R.string.onboarding_install_selected))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Setup's engine card: a checkbox and the Engines tab's [EngineCardText], with
 * the download size (#315). The license lives on the Engines-tab card
 * (behind "Show more") and in Settings → About → Licenses.
 *
 * [recommendedLabel] is the Recommended pill's text ([recommendedLabel]),
 * null for an engine not recommended; [mayBeSlow] adds the warning pill
 * ([EngineCardState.mayBeSlow]).
 */
@Composable
private fun EngineCard(
    engine: EngineDescriptor,
    isSelected: Boolean,
    mayBeSlow: Boolean,
    recommendedLabel: RecommendedLabel?,
    onToggle: () -> Unit,
) {
    // Every card is the shared MarmaladeCard: card fill, hairline edge, soft
    // shadow (#83). The checkbox carries the state; a ticked card only warms
    // a little, animated. In dark mode that is the faint shared wash on
    // stone, never a filled slab (it used to be a brown secondaryContainer
    // card); in light mode a faint toast wash (full toast was "too orange",
    // Max in the #83 lab, reversing 2026-10-13's "Stronger tint"; he picked
    // the faint wash over a toast edge or the checkbox alone).
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    // The toggle sits on the card's outer modifier, outside the card's
    // clip, so its ripple is drawn on the content inside instead, where it
    // follows the rounded corners.
    val interaction = remember { MutableInteractionSource() }
    MarmaladeCard(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = isSelected,
                interactionSource = interaction,
                indication = null,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            ),
        selected = isSelected,
        selectedFill = if (isDark) null else MarmaladeToast.copy(alpha = LIGHT_TICK_WASH).compositeOver(MaterialTheme.depth.card),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .indication(interaction, ripple())
                .padding(14.dp),
            // Top-aligned like the Engines tab cards.
            verticalAlignment = Alignment.Top,
        ) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = null,
            )
            Spacer(Modifier.size(8.dp))
            EngineCardText(
                engine = engine,
                recommendedLabel = recommendedLabel,
                mayBeSlow = mayBeSlow,
                size = stringResource(R.string.onboarding_download_size, formatBytes(engine.downloadSizeBytes)),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** How strongly a ticked engine card, or a picked voice row, warms in light mode (#83 M). */
internal const val LIGHT_TICK_WASH = 0.35f

// -- step 3 -----------------------------------------------------------------

/**
 * The download step. A pane titled like the step (#281): TalkBack announces
 * it on arrival and again when the title settles ("Setup complete", "Install
 * failed"). Without it a screen-reader user heard nothing from Install
 * selected until they explored the screen, however long the downloads took.
 */
@Composable
internal fun InstallingStep(
    padding: PaddingValues,
    installStates: Map<String, InstallState>,
    allEngines: List<EngineDescriptor>,
    selectedIds: Set<String>,
    onRetry: (String) -> Unit,
    onRemoveDownload: (String) -> Unit,
    /** A downloading row's Cancel (#346 q15). */
    onCancel: (String) -> Unit,
    onContinue: () -> Unit,
    /**
     * An upgrader (#290): Continue needs one row Installed
     * ([installingCanContinue]), and the title says "Download complete".
     */
    needsAnInstall: Boolean = false,
) {
    val rowsToShow = allEngines.filter { it.name in selectedIds }
    val rowStates = rowsToShow.map { installStates[it.name] }
    val allDone = rowStates.all { it is InstallState.Installed || it is InstallState.Failed }

    val title = stringResource(installingTitleRes(rowStates, upgrader = needsAnInstall))
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(horizontal = 16.dp)
            .semantics { paneTitle = title },
    ) {
        Spacer(Modifier.height(16.dp))
        // Live mascot: listening pose (lid open, waves drifting in) while
        // downloads are in flight, settling to idle once everything's done.
        JarMascot(
            state = if (allDone) JarMascotState.IDLE else JarMascotState.LISTENING,
            size = 96.dp,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.fillMaxWidth().semantics { heading() },
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))

        if (rowsToShow.isEmpty()) {
            // User picked zero engines. Show a friendly note.
            Text(
                text = stringResource(R.string.onboarding_no_engines_selected),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LazyColumn(modifier = Modifier
                .fillMaxWidth()
                .weight(1f)) {
                items(items = rowsToShow, key = { it.name }) { engine ->
                    InstallRow(
                        engine = engine,
                        state = installStates[engine.name] ?: InstallState.NotInstalled,
                        onRetry = { onRetry(engine.name) },
                        onRemoveDownload = { onRemoveDownload(engine.name) },
                        onCancel = { onCancel(engine.name) },
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onContinue,
            enabled = installingCanContinue(rowStates, needsAnInstall),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.onboarding_continue))
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * One engine's download, as a card like the Engines tab's (#367, Max's pick
 * A): the language first with the engine's name under it, Cancel at the top
 * right while it downloads, the tab's bar and size line, then an Installed
 * badge, or the failure in an error box with Remove download and Retry.
 * TalkBack hears one stop per card, as on the tab: its text merges, the
 * progress line announces only its phase, and Cancel is a custom action on
 * the card as well as the next stop.
 */
@Composable
private fun InstallRow(
    engine: EngineDescriptor,
    state: InstallState,
    onRetry: () -> Unit,
    onRemoveDownload: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp)) {
            Row(
                modifier = Modifier.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = engineCardTitle(engine),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = engineCardSubtitle(engine),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when (state) {
                    // Cancel deletes the partial download and unpicks the
                    // engine (OnboardingViewModel.cancelInstall, #346 q15).
                    is InstallState.Downloading, is InstallState.Extracting ->
                        CancelDownloadButton(onClick = onCancel, modifier = Modifier.offset(x = 8.dp))
                    InstallState.Installed -> InstalledBadge()
                    else -> Unit
                }
            }
            when (state) {
                is InstallState.Downloading -> {
                    val fraction = animatedFraction(state.bytesFetched, state.totalBytes, "downloadProgress")
                    Spacer(Modifier.height(12.dp))
                    DownloadProgressBar(fraction = fraction?.let { f -> { f } })
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.engines_downloading_progress,
                            formatBytes(state.bytesFetched),
                            if (state.totalBytes > 0L) {
                                formatBytes(state.totalBytes)
                            } else {
                                stringResource(R.string.onboarding_download_size_unknown)
                            },
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.progressAnnouncement(stringResource(R.string.engines_downloading_spoken)),
                    )
                }
                is InstallState.Extracting -> {
                    val fraction = animatedFraction(state.bytesExtracted, state.totalBytes, "extractProgress")
                    Spacer(Modifier.height(12.dp))
                    DownloadProgressBar(fraction = fraction?.let { f -> { f } })
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.onboarding_status_finishing_up),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.progressAnnouncement(stringResource(R.string.onboarding_status_finishing_up)),
                    )
                }
                is InstallState.Failed -> {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            ImageVector.vectorResource(R.drawable.ic_failed_mark),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = installFailureText(state),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    // Same pairing as the Engines tab: a kept partial archive can
                    // be deleted rather than left holding space the user can't
                    // otherwise reclaim.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.partialDownloadBytes > 0L) {
                            TextButton(onClick = onRemoveDownload) {
                                Text(stringResource(R.string.engines_remove_download))
                            }
                            Spacer(Modifier.weight(1f))
                        }
                        OutlinedButton(onClick = onRetry) {
                            Text(stringResource(R.string.onboarding_retry))
                        }
                    }
                }
                InstallState.Installed -> Unit
                // Waiting its turn, or a state setup doesn't start from: the word alone.
                else -> {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(statusLabelRes(state)),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * [done] of [total] as 0..1, gliding between progress reports instead of
 * jumping (#83); null while the total is unknown (an indeterminate bar).
 */
@Composable
private fun animatedFraction(done: Long, total: Long, label: String): Float? {
    val target = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val fraction by animateFloatAsState(targetValue = target, animationSpec = MarmaladeMotion.slow(), label = label)
    return if (total > 0L) fraction else null
}

/**
 * The progress step's title for its rows' [states]: installing until every
 * row has settled, then "Setup complete", or "Install failed" when every one
 * failed (#148: that used to say "Setup complete" too). An [upgrader] sees
 * "Download complete" in place of "Setup complete" (#290, Max 2026-11-29):
 * their setup goes on to the permission steps and "Update completed".
 */
@StringRes
internal fun installingTitleRes(states: List<InstallState?>, upgrader: Boolean = false): Int = when {
    !states.all { it is InstallState.Installed || it is InstallState.Failed } ->
        R.string.onboarding_installing_engines
    states.isNotEmpty() && states.all { it is InstallState.Failed } -> R.string.onboarding_install_failed
    upgrader -> R.string.onboarding_download_complete
    else -> R.string.onboarding_setup_complete
}

// -- step 4: ChooseVoiceStep, in VoiceStep.kt -------------------------------

// -- helpers ----------------------------------------------------------------

@StringRes
private fun statusLabelRes(state: InstallState): Int = when (state) {
    InstallState.NotInstalled -> R.string.onboarding_status_pending
    is InstallState.Downloading -> R.string.onboarding_status_downloading
    is InstallState.Extracting -> R.string.onboarding_status_finishing_up
    InstallState.Installed -> R.string.onboarding_status_installed
    is InstallState.Failed -> R.string.onboarding_status_failed
    InstallState.Corrupt -> R.string.onboarding_status_corrupt
    is InstallState.Outdated -> R.string.onboarding_status_outdated
}


/**
 * P-J — onboarding step that asks the user to exempt Marmalade from
 * Android's battery optimisations. Without the exemption Android may
 * pause our foreground synth service mid-utterance when the screen
 * sleeps or the device enters Doze.
 *
 * Live-checks [isIgnoringBatteryOptimizations] on every recomposition
 * + every lifecycle resume so the screen self-updates after the user
 * returns from the system dialog. If already granted, the explanation
 * is replaced with a confirmation and the only affordance becomes
 * "Continue".
 */
@Composable
internal fun BackgroundUnrestrictedStep(
    padding: PaddingValues,
    onOpenSettings: () -> Unit,
    onContinue: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isAllowed by remember {
        mutableStateOf(app.marmalade.tts.ui.isIgnoringBatteryOptimizations(context))
    }
    // Refresh the live state every time the user comes back from the
    // settings dialog (Lifecycle.Event.ON_RESUME on this screen).
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isAllowed = app.marmalade.tts.ui.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val title = if (isAllowed) {
        stringResource(R.string.onboarding_background_title_allowed)
    } else {
        stringResource(R.string.onboarding_background_title)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
            .semantics { paneTitle = title },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.mascot_happy),
            contentDescription = null,
            modifier = Modifier.size(96.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (isAllowed) {
                stringResource(R.string.onboarding_background_body_allowed)
            } else {
                stringResource(R.string.onboarding_background_body)
            },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        if (isAllowed) {
            Button(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_continue)) }
        } else {
            Button(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_background_allow)) }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_skip_for_now)) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.onboarding_background_footnote),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Notification-permission step (Android 13+). Requests POST_NOTIFICATIONS
 * at runtime so the "Keep engine loaded" foreground-service notification
 * (Smart keep-warm is the default) and the speaking notification can
 * actually appear — without the grant Android silently suppresses them.
 *
 * Auto-skips on Android 12 and below, where the permission is granted at
 * install time. Granting auto-advances; declining is allowed (just hides
 * those notices — the engine still stays warm).
 */
@Composable
internal fun NotificationPermissionStep(
    padding: PaddingValues,
    onContinue: () -> Unit,
) {
    val context = LocalContext.current

    // Pre-13 has no runtime notification permission — nothing to ask.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        LaunchedEffect(Unit) { onContinue() }
        return
    }

    fun isGranted(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED

    var granted by remember { mutableStateOf(isGranted()) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { result ->
        granted = result
        // Smooth path: a grant advances immediately; a denial leaves the
        // user on this step with the Skip affordance.
        if (result) onContinue()
    }
    // Granted in Android's settings, where the footnote points: re-read it on
    // coming back, as the battery and system-voice steps do (#446).
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) granted = isGranted()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val title = if (granted) {
        stringResource(R.string.onboarding_notifications_title_granted)
    } else {
        stringResource(R.string.onboarding_notifications_title)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
            .semantics { paneTitle = title },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.mascot_happy),
            contentDescription = null,
            modifier = Modifier.size(96.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (granted) {
                stringResource(R.string.onboarding_notifications_body_granted)
            } else {
                stringResource(R.string.onboarding_notifications_body)
            },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        if (granted) {
            Button(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_continue)) }
        } else {
            Button(
                onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_notifications_allow)) }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_skip_for_now)) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.onboarding_notifications_footnote),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Final onboarding step: prompts the user to pick Marmalade as their
 * system TTS engine. The app being installed isn't enough — until the
 * OS-level default is set to ours, no external app's TTS request
 * routes through us.
 *
 * Live-checks [isDefaultSystemTts] on every lifecycle resume so the
 * screen self-updates after the user returns from the system TTS page.
 * Once we're the default, the prompt flips to an "All done" confirmation
 * and the only affordance becomes "Finish".
 */
@Composable
internal fun SystemDefaultStep(
    padding: PaddingValues,
    onOpenSystemSettings: () -> Unit,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isDefault by remember {
        mutableStateOf(app.marmalade.tts.ui.isDefaultSystemTts(context))
    }
    // Refresh the live state every time the user comes back from the
    // system TTS settings page (Lifecycle.Event.ON_RESUME on this screen).
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isDefault = app.marmalade.tts.ui.isDefaultSystemTts(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val title = if (isDefault) {
        stringResource(R.string.onboarding_system_title_done)
    } else {
        stringResource(R.string.onboarding_system_title)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(24.dp)
            .verticalScroll(rememberScrollState())
            .semantics { paneTitle = title },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.mascot_happy),
            contentDescription = null,
            modifier = Modifier.size(96.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (isDefault) {
                stringResource(R.string.onboarding_system_body_done)
            } else {
                stringResource(R.string.onboarding_system_body)
            },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        if (isDefault) {
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onFinish,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_finish)) }
        } else {
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.onboarding_system_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onOpenSystemSettings,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_system_open_settings)) }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onFinish,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_system_finish_later)) }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.onboarding_system_footnote),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
