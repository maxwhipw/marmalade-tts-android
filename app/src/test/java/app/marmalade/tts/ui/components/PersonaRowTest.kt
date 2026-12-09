package app.marmalade.tts.ui.components

import android.app.Application
import android.content.Context
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.ui.composeInActivity
import app.marmalade.tts.ui.theme.MarmaladeTtsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An alias with no voice can't be picked (#346 q14, Max 2026-12-05): its row
 * in the Speak sheet and the reader's dial says "No voice", as its alias card
 * does, and is disabled, which TalkBack reads out.
 */
@RunWith(RobolectricTestRunner::class)
// A plain application: none of MarmaladeTtsApplication's start-up work, whose background
// collectors outlive each test (#363).
@Config(application = Application::class)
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
    private fun row(p: Persona): Pair<Boolean, List<String>> =
        composeInActivity({ MarmaladeTtsTheme { PersonaRow(persona = p, active = false, onClick = {}) } }) {
            val node: SemanticsNode = root.semanticsOwner.rootSemanticsNode
                .let { root -> generateSequence(listOf(root)) { level -> level.flatMap { it.children }.ifEmpty { null } }.flatten() }
                .single { it.config.contains(SemanticsProperties.Selected) }
            node.config.contains(SemanticsProperties.Disabled) to
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map(AnnotatedString::text)
        }
}
