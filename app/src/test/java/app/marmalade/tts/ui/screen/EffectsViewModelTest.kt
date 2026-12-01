package app.marmalade.tts.ui.screen

import app.marmalade.tts.audio.EffectBlock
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

    private fun newViewModel(player: RecordingPlayer, settings: FakeSettings = FakeSettings(initialId = "voice-x")) =
        EffectsViewModel(FakeEffectDao(initial = emptyList()), settings, player)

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
}
