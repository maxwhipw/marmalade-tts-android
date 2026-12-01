package app.marmalade.tts.ui.screen

import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.data.PreviewLines
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.util.MainDispatcherRule
import app.marmalade.tts.util.clearAsIfScreenLeft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The Effects tab's card previews (#312 M6). */
@OptIn(ExperimentalCoroutinesApi::class)
class EffectsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val card = EffectCard("custom:a", "Cave-ish", isBuiltin = false, chain = listOf(EffectBlock.Reverb(40f)))

    private fun newViewModel(
        player: RecordingPlayer,
        settings: FakeSettings = FakeSettings(initialId = "voice-x"),
        voices: List<VoiceMeta> = emptyList(),
    ) = EffectsViewModel(FakeEffectDao(initial = emptyList()), settings, player, FakeDao(voices))

    @Test
    fun `leaving the tab stops a card's own preview`() = runTest {
        val player = RecordingPlayer().apply { holdUntilCancel = true }
        val vm = newViewModel(player)
        vm.preview(card)
        val before = player.cancelCount

        vm.clearAsIfScreenLeft()

        assertEquals(before + 1, player.cancelCount)
    }

    @Test
    fun `leaving the tab leaves someone else's read playing`() = runTest {
        val player = RecordingPlayer()
        val vm = newViewModel(player)

        vm.clearAsIfScreenLeft()

        assertEquals(0, player.cancelCount)
    }

    // #312 M10: the preview speaks the default voice's own language.
    @Test
    fun `a card preview speaks the default voice's own preview line`() = runTest {
        val kana = VoiceMeta("pocket-tts-ja:kana", "pocket-tts-ja", "Kana", "ja", 24_000, "female")
        val player = RecordingPlayer()
        val vm = newViewModel(player, FakeSettings(initialId = kana.id), voices = listOf(kana))

        vm.preview(card)

        assertEquals(PreviewLines.lineFor(kana), player.calls.single().text)
        assertEquals("はじめまして。よろしくお願いします。", player.calls.single().text)
    }

    @Test
    fun `a default voice with no row falls back to the plain English line`() = runTest {
        val player = RecordingPlayer()
        val vm = newViewModel(player)

        vm.preview(card)

        assertEquals("Hello, nice to meet you.", player.calls.single().text)
    }
}
