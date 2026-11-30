package app.marmalade.tts.ui

import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.whatsnew.WhatsNew
import app.marmalade.tts.util.MainDispatcherRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The "What's new" pop-up as [AppRootViewModel] runs it (#41): decided once
 * at creation from the stored version and the onboarded flag, recorded on
 * dismissal. Each new ViewModel stands for an app launch.
 */
class AppRootViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // A release with notes; the resource ids are never resolved here.
    private val notes = WhatsNew.Notes(version = 10_020_000, title = 0, items = 0)

    private fun launch(settings: FakeSettings) = AppRootViewModel(settings, notes)

    @Test
    fun freshInstall_doesNotShowAndRecordsTheNotesAsSeen() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = false)

        val vm = launch(settings)

        assertFalse(vm.showWhatsNew.value)
        assertEquals(notes.version, settings.whatsNewSeenVersion.first())
    }

    @Test
    fun freshInstall_finishingOnboarding_stillNeverShows() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = false)
        launch(settings)
        settings.setOnboarded(true)

        assertFalse("next launch", launch(settings).showWhatsNew.value)
    }

    @Test
    fun userComingFrom110_seesItOnce() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = true)

        val first = launch(settings)
        assertTrue("first open after the update", first.showWhatsNew.value)
        assertNull("nothing recorded until dismissed", settings.whatsNewSeenVersion.first())

        first.dismissWhatsNew()
        assertFalse(first.showWhatsNew.value)
        assertEquals(notes.version, settings.whatsNewSeenVersion.first())

        assertFalse("second launch", launch(settings).showWhatsNew.value)
        assertFalse("third launch", launch(settings).showWhatsNew.value)
    }

    @Test
    fun notDismissed_showsAgainNextLaunch() = runTest {
        // Process death mid-dialog: not seen yet, so it comes back.
        val settings = FakeSettings(initialId = "x", initialOnboarded = true)
        launch(settings)

        assertTrue(launch(settings).showWhatsNew.value)
    }

    @Test
    fun olderNotesSeen_showsTheseNotes() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = true)
        settings.setWhatsNewSeenVersion(notes.version - 10_000)

        assertTrue(launch(settings).showWhatsNew.value)
    }

    @Test
    fun noNotes_upgraderSeesNothingAndNothingIsRecorded() = runTest {
        // #273: 1.4.0 has no notes. A 1.1.x user (onboarded, no key) and a
        // 1.2+ user who dismissed 1.2's notes both get no pop-up, and the
        // stored value stays as it was.
        val fromOld = FakeSettings(initialId = "x", initialOnboarded = true)
        val vm = AppRootViewModel(fromOld, whatsNewNotes = null)
        assertFalse(vm.showWhatsNew.value)
        assertNull(fromOld.whatsNewSeenVersion.first())

        val from12 = FakeSettings(initialId = "x", initialOnboarded = true)
        from12.setWhatsNewSeenVersion(10_020_000)
        assertFalse(AppRootViewModel(from12, whatsNewNotes = null).showWhatsNew.value)
        assertEquals(10_020_000, from12.whatsNewSeenVersion.first())
    }

    @Test
    fun noNotes_freshInstallRecordsNothing() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = false)

        val vm = AppRootViewModel(settings, whatsNewNotes = null)

        assertFalse(vm.showWhatsNew.value)
        assertNull(settings.whatsNewSeenVersion.first())
    }

    @Test
    fun theInjectedViewModel_usesThisReleasesNotes() = runTest {
        val vm = AppRootViewModel(FakeSettings(initialId = "x", initialOnboarded = true))

        assertEquals(WhatsNew.CURRENT_NOTES, vm.whatsNewNotes)
        assertFalse("1.4.0 has no notes", vm.showWhatsNew.value)
    }

    // -- the 1.4.0 upgrade flow (#268) -----------------------------------------

    @Test
    fun theUpgradeFlowOpensWhileTheIntroIsDue_andChoosingAVoiceClearsTheVoicesChangedCard() = runTest {
        val settings = FakeSettings(initialId = "x", initialOnboarded = true)
        settings.addRetiredVoiceMoves(listOf(app.marmalade.tts.data.RetiredVoiceMove("Mary", "a:mary", "a:kathleen")))
        val vm = AppRootViewModel(settings, whatsNewNotes = null, introPending = { true })
        assertTrue(vm.upgradeFlow.value)

        vm.upgradeVoiceChosen()
        assertTrue("the flow explains the upgrade's moves: no card for them", settings.retiredVoiceMoves.first().isEmpty())
        assertTrue("still on screen until Update completed", vm.upgradeFlow.value)

        vm.finishUpgradeFlow()
        assertFalse(vm.upgradeFlow.value)
    }

    @Test
    fun updateCompletedNextClearsTheVoicesChangedCardEvenWithoutAVoiceChosen() = runTest {
        // #287: "Finish setup" on the voice step reaches the end without upgradeVoiceChosen.
        val settings = FakeSettings(initialId = "x", initialOnboarded = true)
        settings.addRetiredVoiceMoves(listOf(app.marmalade.tts.data.RetiredVoiceMove("Mary", "a:mary", "a:kathleen")))
        val vm = AppRootViewModel(settings, whatsNewNotes = null, introPending = { true })

        vm.finishUpgradeFlow()

        assertFalse(vm.upgradeFlow.value)
        assertTrue("no card for the upgrade's moves", settings.retiredVoiceMoves.first().isEmpty())
    }

    @Test
    fun theUpgradeNoticeOpensTheFlowEvenWhenTheIntroIsNoLongerDue() = runTest {
        val vm = AppRootViewModel(FakeSettings(initialId = "x"), whatsNewNotes = null, introPending = { false })
        assertFalse(vm.upgradeFlow.value)
        vm.openUpgradeFlow()
        assertTrue(vm.upgradeFlow.value)
    }
}
