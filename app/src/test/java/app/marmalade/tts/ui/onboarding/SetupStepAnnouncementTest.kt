package app.marmalade.tts.ui.onboarding

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.ui.screen.PreviewState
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
 * Every setup step announces itself to a screen reader (#308 M7), as the
 * download step does since #281: a pane titled like the step, so TalkBack
 * reads the title when AnimatedContent swaps the step in, and the title is a
 * heading. Before, only the download step was a pane.
 */
@RunWith(RobolectricTestRunner::class)
class SetupStepAnnouncementTest {

    @Test
    fun welcome() = assertAnnounced(R.string.onboarding_welcome_title) {
        WelcomeStep(padding = PaddingValues(), onGetStarted = {})
    }

    @Test
    fun enginePick() = assertAnnounced(R.string.onboarding_engines_title) {
        EnginePickStep(
            padding = PaddingValues(),
            cards = emptyList(),
            recommendation = null,
            userLanguages = emptyList(),
            onChangeLanguages = {},
            probePending = true,
            selectedIds = emptySet(),
            onToggle = {},
            autoUpdate = false,
            onAutoUpdateChange = {},
            onInstall = {},
            onSkip = null,
        )
    }

    @Test
    fun chooseVoice() = assertAnnounced(R.string.onboarding_voice_title) {
        ChooseVoiceStep(
            padding = PaddingValues(),
            groups = null,
            selected = null,
            previewState = PreviewState.Idle,
            aliasOnEntry = false,
            onPrepare = {},
            onPick = {},
            onTogglePreview = {},
            onStopPreview = {},
            onUse = {},
            onFinish = {},
            onSkip = {},
            onBack = {},
        )
    }

    @Test
    fun background() = assertAnnounced(R.string.onboarding_background_title) {
        BackgroundUnrestrictedStep(padding = PaddingValues(), onOpenSettings = {}, onContinue = {})
    }

    @Test
    fun notifications() = assertAnnounced(R.string.onboarding_notifications_title) {
        NotificationPermissionStep(padding = PaddingValues(), onContinue = {})
    }

    @Test
    fun systemDefault() = assertAnnounced(R.string.onboarding_system_title) {
        SystemDefaultStep(padding = PaddingValues(), onOpenSystemSettings = {}, onFinish = {})
    }

    private fun assertAnnounced(titleRes: Int, content: @Composable () -> Unit) {
        val title = ApplicationProvider.getApplicationContext<Context>().getString(titleRes)
        val nodes = semanticsOf(content)
        assertEquals("pane titles", listOf(title), nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.PaneTitle) })
        val headings = nodes.filter { it.config.getOrNull(SemanticsProperties.Heading) != null }
            .map { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text } }
        assertEquals("headings", listOf(title), headings)
    }

    /** Every unmerged semantics node of [content], composed in an activity (as InstallingStepAnnouncementTest). */
    private fun semanticsOf(content: @Composable () -> Unit): List<SemanticsNode> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = CoroutineScope(AndroidUiDispatcher.Main + NoInfiniteAnimations)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            val view = ComposeView(controller.get()).apply {
                setParentCompositionContext(recomposer)
                setContent { MarmaladeTtsTheme { content() } }
            }
            controller.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            return composeRoot(view)!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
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
