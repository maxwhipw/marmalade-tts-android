package app.marmalade.tts.ui.screen

import android.app.Application
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.ui.spoken
import app.marmalade.tts.ui.withSemantics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #381 (Max, 2026-12-08): the voice list's rows have no gender symbol, and the gender word is capitalised
 * ("Male", "Female") where the script has case. TalkBack still reads the gender, from the subtitle.
 */
@RunWith(RobolectricTestRunner::class)
// A plain application: none of MarmaladeTtsApplication's start-up work, whose collectors outlive each test (#363).
@Config(application = Application::class)
class VoiceRowGenderTest {

    private fun voice(gender: String?) =
        VoiceMeta("${PocketVoiceCatalog.ENGINE}:sp46", PocketVoiceCatalog.ENGINE, "Toby", "en-US", 24_000, gender)

    /** Everything TalkBack reads on the row: the merged, selectable node's labels and texts. */
    private fun spokenRow(v: VoiceMeta): List<String> = withSemantics(merged = true, content = {
        VoiceRow(
            voice = v, isSelected = false, isPreviewing = false, canPreview = true, previewEnabled = true,
            subtitle = supportingText(v), badge = null, onClick = {}, onPreview = {},
        )
    }) { nodes -> nodes.single { it.config.contains(SemanticsProperties.Selected) }.spoken }

    private fun allText(v: VoiceMeta): List<String> = withSemantics(content = {
        VoiceRow(
            voice = v, isSelected = false, isPreviewing = false, canPreview = false, previewEnabled = false,
            subtitle = supportingText(v), badge = null, onClick = {}, onPreview = {},
        )
    }) { nodes -> nodes.flatMap(SemanticsNode::spoken) }

    @Test
    fun `TalkBack reads the capitalised gender on the row`() {
        val male = spokenRow(voice("male"))
        assertEquals("Toby", male.first())
        assertTrue(male.toString(), male.any { it.startsWith("Male · ") })
        assertTrue(spokenRow(voice("female")).any { it.startsWith("Female · ") })
    }

    @Test
    @Config(qualifiers = "fr")
    fun `French capitalises it too`() {
        assertTrue(spokenRow(voice("male")).any { it.startsWith("Masculine · ") })
    }

    @Test
    @Config(qualifiers = "ja")
    fun `Japanese, which has no case, is unchanged`() {
        assertTrue(spokenRow(voice("female")).any { it.startsWith("女性 · ") })
    }

    @Test
    fun `no gender symbol on the row`() {
        for (gender in listOf("male", "female", null)) {
            val texts = allText(voice(gender))
            for (glyph in listOf("👨", "👩", "👤")) {
                assertFalse("$gender: $texts", texts.any { glyph in it })
            }
        }
    }
}
