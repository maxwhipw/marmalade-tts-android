package app.marmalade.tts.ui.components

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * An alias with no voice can't be picked (#346 q14, Max 2026-12-05): its row
 * in the Speak sheet and the reader's dial says "No voice", as its alias card
 * does, and is disabled, which TalkBack reads out.
 */
@RunWith(RobolectricTestRunner::class)
class PersonaRowTest {

    private val persona = Persona(id = "id-gone", name = "Gone", subtitle = "Pocket TTS · Alba", isCloud = false, isPrimary = false)

    @Test
    fun aRowWithNoVoice_saysNoVoice_andIsDisabled() {
        val (disabled, texts) = row(persona.copy(hasVoice = false))
        assertTrue("TalkBack reads it as disabled", disabled)
        assertEquals(listOf("Gone", string(R.string.alias_empty_no_voice)), texts)
    }

    @Test
    fun aRowWithAVoice_isEnabled_andShowsItsVoice() {
        val (disabled, texts) = row(persona)
        assertFalse(disabled)
        assertEquals(listOf("Gone", "Pocket TTS · Alba"), texts)
    }

    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** What TalkBack gets from [p]'s row (the merged, selectable node): whether it is disabled, and its texts. */
    private fun row(p: Persona): Pair<Boolean, List<String>> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val view = ComposeView(controller.get()).apply {
                setContent { MarmaladeTtsTheme { PersonaRow(persona = p, active = false, onClick = {}) } }
            }
            controller.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val node: SemanticsNode = composeRoot(view)!!.semanticsOwner.rootSemanticsNode
                .let { root -> generateSequence(listOf(root)) { level -> level.flatMap { it.children }.ifEmpty { null } }.flatten() }
                .single { it.config.contains(SemanticsProperties.Selected) }
            return node.config.contains(SemanticsProperties.Disabled) to
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map(AnnotatedString::text)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun composeRoot(view: View): ViewRootForTest? = when {
        view is ViewRootForTest -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }
}
