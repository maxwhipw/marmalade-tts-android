package app.marmalade.tts.ui.upgrade

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.marmalade.tts.R
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.isDefaultSystemTts
import app.marmalade.tts.ui.isIgnoringBatteryOptimizations
import app.marmalade.tts.ui.onboarding.OnboardingScreen
import app.marmalade.tts.ui.onboarding.OnboardingStep
import app.marmalade.tts.ui.onboarding.OnboardingViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// The 1.4.0 upgrade flow (#268, Max 2026-11-28, lab
// docs/design/upgrade-walkthrough-lab.html):
//
//   upgrade notice (FirstVoiceNotification.postUpgradeNotice) or first launch
//     │
//     ▼
//   Intro ──Continue──► setup in upgrader mode (OnboardingScreen +
//     ▲                  OnboardingViewModel.startUpgrade: engine pick →
//     └──Back (engine)── install → only the missing permission steps; no
//                          │ voice step, #290) onComplete
//                          ▼
//                        Done ("Update completed") ──Next──► the Aliases tab
//
// AppRoot shows it while AppRootViewModel.upgradeFlow. Setup reaching "Update
// completed" (only with the new engine installed, #287) clears AppUpgrade's
// intro flag (#290); until then every launch opens the intro again (Q5). Next
// clears the voices-changed card's record (the flow explains the moves).
// -----------------------------------------------------------------------------

/** The upgrade flow's constants. */
object UpgradeIntro {
    /**
     * The 1.4.0 explainer video (a link, not embedded; Max, 2026-11-29). An
     * empty value hides the link (Q6), so a release never shows a dead one.
     */
    const val VIDEO_URL = "https://youtu.be/X3KzifYn4jk"
}

private enum class Stage { Intro, Setup, Done }

/**
 * Which of setup's permission steps an upgrader still needs (#268): the
 * battery exemption not granted, notifications not allowed (Android 13+,
 * where they're a runtime permission), Marmalade not the system's
 * text-to-speech engine. The others are skipped.
 */
internal fun missingPermissionSteps(context: Context): Set<OnboardingStep> = buildSet {
    if (!isIgnoringBatteryOptimizations(context)) add(OnboardingStep.BackgroundUnrestricted)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        add(OnboardingStep.NotificationPermission)
    }
    if (!isDefaultSystemTts(context)) add(OnboardingStep.SystemDefault)
}

/**
 * The flow, end to end. [onFinished] after "Update completed" → Next (the host
 * opens the alias list). Setup changes no alias (#290): aliases keep the
 * voices the update gave them until the user edits them there.
 */
@Composable
fun UpgradeFlow(onFinished: () -> Unit) {
    val context = LocalContext.current
    var stage by rememberSaveable { mutableStateOf(Stage.Intro) }
    // Its own key: never the fresh-install wizard's ViewModel.
    val setup: OnboardingViewModel = viewModel(key = "upgrade-setup")
    // A screen-reader grace user still speaks with Kitten or Kokoro: the intro
    // tells them it keeps their voice for now.
    val grace by produceState(initialValue = false) {
        value = withContext(Dispatchers.IO) { ScreenReaderGrace.read(context.filesDir)?.isNotEmpty() == true }
    }
    fun startSetup() {
        val filesDir = context.filesDir
        // "Update completed" means done (#290): the intro stops opening by itself.
        setup.startUpgrade(missingPermissionSteps(context), onComplete = { AppUpgrade.clearIntro(filesDir) })
    }
    // Rebuilt after process death mid-setup: back into upgrader mode.
    LaunchedEffect(stage) {
        if (stage == Stage.Setup && !setup.isUpgrader) startSetup()
    }
    val upgrading by setup.upgrading.collectAsStateWithLifecycle()
    when (stage) {
        Stage.Intro -> UpgradeIntroScreen(grace = grace, onContinue = {
            startSetup()
            stage = Stage.Setup
        })
        // Nothing until upgrader mode is back (#308 L15): a ViewModel rebuilt
        // after process death opens on the fresh-install Welcome step, which
        // flashed (and TalkBack could announce) for a frame before the effect
        // above moved it to the engine step.
        Stage.Setup -> if (upgrading) {
            OnboardingScreen(
                onComplete = { stage = Stage.Done },
                viewModel = setup,
                onBackFromStart = { stage = Stage.Intro },
            )
        }
        Stage.Done -> {
            BackHandler(onBack = onFinished)
            UpgradeDoneScreen(onNext = onFinished)
        }
    }
}

/**
 * The intro (#268): Max's approved title and lines, the screen-reader note
 * for grace users, the video link once its URL is set (Q6), and Continue
 * only (Q5); all approved. The mascot is decorative.
 */
@Composable
private fun UpgradeIntroScreen(grace: Boolean, onContinue: () -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.upgrade_intro_title)
    Scaffold { padding ->
        StepColumn(padding, Modifier.semantics { paneTitle = title }) {
            Image(
                painter = painterResource(R.drawable.mascot_happy),
                contentDescription = null,
                modifier = Modifier.size(120.dp),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(12.dp))
            CenteredBody(stringResource(R.string.upgrade_intro_body))
            // The video link sits right under the paragraph (Max, 2026-11-29).
            if (UpgradeIntro.VIDEO_URL.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.upgrade_intro_video),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { openVideo(context) }
                        .padding(vertical = 14.dp),
                )
            }
            if (grace) {
                Spacer(Modifier.height(16.dp))
                MarmaladeCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.upgrade_intro_screen_reader),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboarding_continue))
            }
        }
    }
}

/** "Update completed" (#268, Max's approved text): Next opens the alias list. */
@Composable
private fun UpgradeDoneScreen(onNext: () -> Unit) {
    val title = stringResource(R.string.upgrade_done_title)
    Scaffold { padding ->
        StepColumn(padding, Modifier.semantics { paneTitle = title }) {
            Image(
                painter = painterResource(R.drawable.mascot_happy),
                contentDescription = null,
                modifier = Modifier.size(120.dp),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(12.dp))
            CenteredBody(stringResource(R.string.upgrade_done_text))
            Spacer(Modifier.height(32.dp))
            Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.upgrade_done_next))
            }
        }
    }
}

/** Centred and scrollable, like setup's single-message steps, so large text still fits. */
@Composable
private fun StepColumn(padding: PaddingValues, modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) { content() }
}

@Composable
private fun CenteredBody(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
}

private fun openVideo(context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpgradeIntro.VIDEO_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // No browser: nothing to open it with.
    }
}
