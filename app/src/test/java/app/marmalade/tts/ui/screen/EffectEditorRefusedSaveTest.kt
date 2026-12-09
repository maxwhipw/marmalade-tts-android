package app.marmalade.tts.ui.screen

import android.app.Application
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.ui.ComposeHost
import app.marmalade.tts.ui.composeInActivity
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import app.marmalade.tts.util.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #318: a refused Save shows its error, scrolled away or not, and says it. The screen itself, without Compose's test library. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h700dp")
class EffectEditorRefusedSaveTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)

    @Test
    fun `a save without a name scrolls to the name's error and says it, each time`() {
        shadowOf(accessibility).setEnabled(true)
        val vm = EffectEditorViewModel(
            FakeEffectDao(), FakeSettings(initialId = "voice-x"), RecordingPlayer(), FakeDao(emptyList()), SavedStateHandle(), context,
        )
        repeat(8) { vm.addBlock(EffectBlock.Reverb(reverberance = 50f)) }
        composeInActivity({ MarmaladeTtsTheme { EffectEditorScreen(onBack = { error("saved") }, viewModel = vm) } }) {
            settle(SETTLE)
            refuseTwice()
        }
    }

    private fun ComposeHost.refuseTwice() {
        val error = context.getString(R.string.effects_name_error)
        root.node { SemanticsActions.ScrollBy in it.config }.config[SemanticsActions.ScrollBy].action!!(0f, 5_000f)
        settle(SETTLE)
        assertTrue("scrolled down", root.scrolledBy() > 0f)

        save()

        assertEquals("scrolled to the top", 0f, root.scrolledBy(), 0f)
        // Robolectric never draws, so nothing lays out the new text by itself.
        root.measureAndLayoutForTest()
        val shown = root.node { it.textIs(error) }
        val height = root.semanticsOwner.unmergedRootSemanticsNode.size.height
        val top = shown.positionInRoot.y
        assertTrue("error at $top, ${shown.size} on a screen $height high", top >= 0f && shown.size.height > 0 && top + shown.size.height <= height)
        assertEquals(1, announcements().count { it == error })

        // The same mistake again changes nothing on screen, and is said again.
        save()
        assertEquals(2, announcements().count { it == error })
    }

    /** Activates Save: the click is on the button around the text. */
    private fun ComposeHost.save() {
        root.node { node -> SemanticsActions.OnClick in node.config && node.children.any { it.textIs(context.getString(R.string.effects_save)) } }
            .config[SemanticsActions.OnClick].action!!()
        settle(SETTLE)
    }

    @Suppress("DEPRECATION")
    private fun announcements() = shadowOf(accessibility).sentAccessibilityEvents
        .filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }
        .map { it.text.joinToString() }

    private fun ViewRootForTest.node(wanted: (SemanticsNode) -> Boolean): SemanticsNode {
        fun find(node: SemanticsNode): SemanticsNode? = if (wanted(node)) node else node.children.firstNotNullOfOrNull(::find)
        return checkNotNull(find(semanticsOwner.unmergedRootSemanticsNode))
    }

    private fun SemanticsNode.textIs(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true

    private fun ViewRootForTest.scrolledBy(): Float =
        node { SemanticsProperties.VerticalScrollAxisRange in it.config }.config[SemanticsProperties.VerticalScrollAxisRange].value()

    private companion object {
        /** Two seconds of frames: the scroll to the error animates. */
        const val SETTLE = 125
    }
}
