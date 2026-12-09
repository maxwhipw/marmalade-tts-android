package app.marmalade.tts.ui

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.reader.ArticleBlock
import app.marmalade.tts.ui.reader.BlockRow
import app.marmalade.tts.ui.reader.ReaderDisplayPrefs
import app.marmalade.tts.ui.reader.ReaderPalette
import app.marmalade.tts.ui.reader.ReaderSurface
import app.marmalade.tts.ui.reader.TocEntry
import app.marmalade.tts.ui.reader.TocList
import app.marmalade.tts.ui.screen.EffectCard
import app.marmalade.tts.ui.screen.EffectCardItem
import app.marmalade.tts.ui.screen.LabeledSlider
import app.marmalade.tts.ui.screen.PickerField
import app.marmalade.tts.ui.screen.UninstallConfirmDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What TalkBack is told about the controls #352 fixed (battery B5's U3-U11),
 * read from Compose semantics. The on-device readings are in the #352 report.
 */
@RunWith(RobolectricTestRunner::class)
// A plain application: none of MarmaladeTtsApplication's start-up work, whose background
// collectors outlive each test (#363).
@Config(application = Application::class)
class TalkBackPolishTest {

    // U4: a single choice is a radio group, not check boxes.
    @Test
    fun `choice chips are radio buttons in a selectable group`() = withSemantics(content = {
        MarmaladeChoiceChips(
            options = listOf("system" to "System", "light" to "Light", "dark" to "Dark"),
            selected = "light",
            onSelect = {},
        )
    }) { nodes ->
        val chips = nodes.filter { it.config.getOrNull(SemanticsProperties.Selected) != null }
        assertEquals(listOf(Role.RadioButton, Role.RadioButton, Role.RadioButton), chips.map { it.role })
        assertEquals(listOf(false, true, false), chips.map { it.config[SemanticsProperties.Selected] })
        val group = nodes.single { it.config.getOrNull(SemanticsProperties.SelectableGroup) != null }
        assertEquals(chips.map { it.id }, group.children.map { it.id })
    }

    // U11: a contents entry is not a Tab; it jumps, and only the current one is Selected.
    @Test
    fun `contents entries are not tabs`() = withSemantics(merged = true, content = {
        TocList(
            entries = listOf(TocEntry(1, "Origins", 0), TocEntry(5, "Early history", 0), TocEntry(9, "Today", 0)),
            currentBlockIndex = 6,
            onEntryTapped = {},
        )
    }) { nodes ->
        val entries = nodes.filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertEquals(listOf("Origins", "Early history", "Today"), entries.map { it.spoken.joinToString() })
        assertEquals(listOf(null, null, null), entries.map { it.role })
        assertEquals(listOf(null, true, null), entries.map { it.config.getOrNull(SemanticsProperties.Selected) })
        assertEquals("Read from here", entries.first().config[SemanticsActions.OnClick].label)
    }

    // U3: an article section title is a heading on the row TalkBack lands on.
    @Test
    fun `an article heading row is a heading, a paragraph row is not`() {
        val surface = ReaderSurface(ReaderPalette(Color.White, Color.Black, Color.Gray, Color.LightGray), ReaderDisplayPrefs())
        fun headingOf(block: ArticleBlock) = withSemantics(merged = true, content = {
            BlockRow(block = block, isCurrent = false, surface = surface, onClick = {})
        }) { nodes ->
            val row = nodes.single { it.config.getOrNull(SemanticsActions.OnClick) != null }
            row.config.getOrNull(SemanticsProperties.Heading) != null
        }
        assertTrue(headingOf(ArticleBlock.Heading(2, "Origins")))
        assertTrue(!headingOf(ArticleBlock.Paragraph("Some text.")))
    }

    // U6: the voice field says its label and value once, as a button.
    @Test
    fun `a picker field is read once`() = withSemantics(merged = true, content = {
        PickerField(label = "Voice", value = "Alba", supporting = "Pocket TTS", onClick = {})
    }) { nodes ->
        assertEquals(listOf(listOf("Voice: Alba, Pocket TTS")), nodes.map { it.spoken }.filter { it.isNotEmpty() })
        assertEquals(Role.Button, nodes.single { it.spoken.isNotEmpty() }.role)
    }

    // U6: an effect slider is one stop, not caption + value + slider.
    @Test
    fun `an effect slider is read once`() = withSemantics(merged = true, content = {
        LabeledSlider(label = "Cutoff", value = 0.5f, range = 0f..1f, valueText = "3446 Hz", onValueChange = {})
    }) { nodes ->
        val spoken = nodes.map { it.spoken }.filter { it.isNotEmpty() }
        assertEquals(listOf(listOf("Cutoff")), spoken)
        assertEquals("3446 Hz", nodes.single { it.spoken.isNotEmpty() }.config[SemanticsProperties.StateDescription])
    }

    // U10: an effect card's title, tag and chips are one stop; its buttons stay.
    @Test
    fun `an effect card is one stop plus its buttons`() = withSemantics(merged = true, content = {
        EffectCardItem(
            card = EffectCard("custom-1", "Robot", isBuiltin = false, chain = listOf(EffectBlock.Lowpass(3446f), EffectBlock.Vol(2f))),
            isPlaying = false,
            error = null,
            onPlay = {},
            onStop = {},
            onEdit = {},
            onDuplicate = {},
            onDelete = {},
        )
    }) { nodes ->
        val stops = nodes.filter { it.spoken.isNotEmpty() }
        assertEquals(5, stops.size)
        val summary = stops.first().spoken
        assertTrue("$summary", "Robot" in summary)
        assertEquals("title and two chips: $summary", 3, summary.size)
        assertEquals(
            listOf("Preview Robot", "Edit Robot", "Duplicate Robot", "Delete Robot"),
            stops.drop(1).map { it.spoken.joinToString() },
        )
    }

    // U5: the uninstall dialog names the language, like the button behind it.
    @Test
    fun `the uninstall dialog names the engine's language`() {
        val italian = EngineCatalog.byName(PocketLanguages.ITALIAN.engine)!!
        val title = withSemantics(inDialog = true, content = {
            UninstallConfirmDialog(engine = italian, onConfirm = {}, onDismiss = {})
        }) { nodes -> nodes.flatMap { it.spoken } }.first()
        assertEquals("Uninstall Italian?", title)
    }

    private val SemanticsNode.role: Role? get() = config.getOrNull(SemanticsProperties.Role)
}
