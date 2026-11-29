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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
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
 * TalkBack reads on both.
 */
@RunWith(RobolectricTestRunner::class)
class InstallingStepAnnouncementTest {

    private val engine = EngineCatalog.all.first()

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

    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** The pane titles of the step showing [engine] in [state]. */
    private fun paneTitlesFor(state: InstallState): List<String> {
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
                            onRetry = {},
                            onRemoveDownload = {},
                            onContinue = {},
                        )
                    }
                }
            }
            controller.get().setContentView(view)
            // A few frames: composition, layout, semantics.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            return composeRoot(view)!!.semanticsOwner
                .getAllSemanticsNodes(mergingEnabled = false)
                .mapNotNull { it.config.getOrNull(SemanticsProperties.PaneTitle) }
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
