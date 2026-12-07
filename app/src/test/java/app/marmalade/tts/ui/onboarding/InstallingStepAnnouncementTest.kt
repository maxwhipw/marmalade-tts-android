package app.marmalade.tts.ui.onboarding

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsActions.CustomActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Setup's download step announces itself to a screen reader (#281). On the
 * 6a, TalkBack said nothing from "Install selected" until the user explored
 * the screen: the step had no pane title, so neither its arrival nor
 * "Setup complete" was announced. A pane titled like the step is what
 * TalkBack reads on both. A row downloading has the Engines tab's Cancel
 * (#346 q15). Each row is a card like the Engines tab's (#367, Max's pick A):
 * one TalkBack stop, the language first, no file name.
 */
@RunWith(RobolectricTestRunner::class)
class InstallingStepAnnouncementTest {

    private val engine = EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!

    @Test
    fun whileDownloading_theStepIsAPaneTitledInstalling() {
        val downloading = InstallState.Downloading(bytesFetched = 1, totalBytes = 10, currentFile = "")
        assertEquals(listOf(string(R.string.onboarding_installing_engines)), paneTitlesFor(downloading))
    }

    @Test
    fun onceInstalled_thePaneTitleSaysSetupComplete() {
        assertEquals(listOf(string(R.string.onboarding_setup_complete)), paneTitlesFor(InstallState.Installed))
    }

    @Test
    fun whenEveryRowFailed_thePaneTitleSaysInstallFailed() {
        val failed = InstallState.Failed(reason = "offline")
        assertEquals(listOf(string(R.string.onboarding_install_failed)), paneTitlesFor(failed))
    }

    @Test
    fun whileDownloading_aRowHasTheEnginesTabsCancel_whichCancelsThatEngine() {
        val downloading = InstallState.Downloading(bytesFetched = 1, totalBytes = 10, currentFile = "")
        val cancelled = mutableListOf<String>()
        withStep(downloading, onCancel = { cancelled += it }) { nodes ->
            val cancel = nodes.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(string(R.string.engines_cancel_download))
            }
            // The label sits on the icon, the click on its button (one node once TalkBack merges them).
            generateSequence(cancel) { it.parent }
                .first { SemanticsActions.OnClick in it.config }
                .config[SemanticsActions.OnClick].action!!.invoke()
        }
        assertEquals(listOf(engine.name), cancelled)
    }

    @Test
    fun onceSettled_noRowOffersCancel() {
        for (state in listOf(InstallState.Installed, InstallState.Failed(reason = "offline"))) {
            withStep(state) { nodes ->
                assertTrue(
                    nodes.none {
                        it.config.getOrNull(SemanticsProperties.ContentDescription) ==
                            listOf(string(R.string.engines_cancel_download))
                    },
                )
            }
        }
    }

    // -- the cards (#367) ---------------------------------------------------------

    @Test
    fun aDownloadingCard_isOneStop_languageFirst_withCancelAsAnAction() {
        val downloading = InstallState.Downloading(bytesFetched = 48_000_000, totalBytes = 91_000_000, currentFile = "archive")
        val cancelled = mutableListOf<String>()
        withStep(downloading, onCancel = { cancelled += it }, merged = true) { nodes ->
            val card = nodes.single { CustomActions in it.config }
            val texts = card.config[SemanticsProperties.Text].map { it.text }
            assertEquals(listOf("English", "Pocket TTS"), texts.take(2))
            // The Engines tab's progress line, which TalkBack hears as its phase alone.
            assertTrue(texts.toString(), texts.any { it.startsWith("Downloading · ") })
            assertTrue(card.config[SemanticsProperties.ContentDescription].contains(string(R.string.engines_downloading_spoken)))
            assertTrue("no file name: $texts", texts.none { "archive" in it })
            val action = card.config[CustomActions].single()
            assertEquals(string(R.string.engines_cancel_download), action.label)
            action.action()
        }
        assertEquals(listOf(engine.name), cancelled)
    }

    @Test
    fun theCancelButton_isAFullSizeTouchTarget() {
        val downloading = InstallState.Downloading(bytesFetched = 1, totalBytes = 10, currentFile = "")
        withStep(downloading, merged = true) { nodes ->
            val cancel = nodes.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(string(R.string.engines_cancel_download))
            }
            val density = ApplicationProvider.getApplicationContext<Context>().resources.displayMetrics.density
            val touch = cancel.touchBoundsInRoot
            assertTrue("48 dp: $touch", touch.width >= 48 * density - 1 && touch.height >= 48 * density - 1)
        }
    }

    @Test
    fun anInstalledCard_wearsTheInstalledBadge() {
        withStep(InstallState.Installed, merged = true) { nodes ->
            val texts = nodes.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            val card = texts.dropWhile { it != "English" }
            assertEquals(listOf("English", "Pocket TTS", string(R.string.onboarding_status_installed)), card.take(3))
        }
    }

    @Test
    fun aFailedCard_saysWhy_andOffersRemoveDownloadAndRetry() {
        val failed = InstallState.Failed(reason = "offline", partialDownloadBytes = 5)
        val retried = mutableListOf<String>()
        val removed = mutableListOf<String>()
        withStep(failed, onRetry = { retried += it }, onRemoveDownload = { removed += it }, merged = true) { nodes ->
            // The error box is its own polite live region (the step's title says "Install failed" too).
            val error = nodes.single { SemanticsProperties.LiveRegion in it.config }
            assertEquals(listOf(string(R.string.engines_install_failed)), error.config[SemanticsProperties.Text].map { it.text })
            for (word in listOf(R.string.onboarding_retry, R.string.engines_remove_download)) {
                nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text } == listOf(string(word)) }
                    .config[SemanticsActions.OnClick].action!!.invoke()
            }
        }
        assertEquals(listOf(engine.name), retried)
        assertEquals(listOf(engine.name), removed)
    }

    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** The pane titles of the step showing [engine] in [state]. */
    private fun paneTitlesFor(state: InstallState): List<String> =
        withStep(state) { nodes -> nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.PaneTitle) } }

    /** Runs [check] on the semantics nodes (merged as TalkBack sees them, or not) of the step showing [engine] in [state]. */
    private fun <T> withStep(
        state: InstallState,
        onCancel: (String) -> Unit = {},
        onRetry: (String) -> Unit = {},
        onRemoveDownload: (String) -> Unit = {},
        merged: Boolean = false,
        check: (List<SemanticsNode>) -> T,
    ): T {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        // The mascot's clock is an infinite transition; under Robolectric its
        // frames never stop and ran the heap out. This policy (what Compose's
        // own test rule installs) keeps infinite animations from running.
        val scope = CoroutineScope(AndroidUiDispatcher.Main + NoInfiniteAnimations)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            val view = ComposeView(controller.get()).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MarmaladeTtsTheme {
                        InstallingStep(
                            padding = PaddingValues(),
                            installStates = mapOf(engine.name to state),
                            allEngines = listOf(engine),
                            selectedIds = setOf(engine.name),
                            onRetry = onRetry,
                            onRemoveDownload = onRemoveDownload,
                            onCancel = onCancel,
                            onContinue = {},
                        )
                    }
                }
            }
            controller.get().setContentView(view)
            // A few frames: composition, layout, semantics.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            return check(composeRoot(view)!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged))
        } finally {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private object NoInfiniteAnimations : InfiniteAnimationPolicy {
        override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R = awaitCancellation()
    }

    private fun composeRoot(view: View): ViewRootForTest? = when {
        view is ViewRootForTest -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }
}
