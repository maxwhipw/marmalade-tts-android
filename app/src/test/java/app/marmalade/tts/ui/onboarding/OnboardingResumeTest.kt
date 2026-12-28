package app.marmalade.tts.ui.onboarding

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.SavedStateHandle
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.RecordingPlayer
import app.marmalade.tts.ui.screen.fakeEngineAliases
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import app.marmalade.tts.util.MainDispatcherRule
import app.marmalade.tts.util.cancelAndJoinScope
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Setup goes on where it was after Android killed the app in the background
 * (#390); it used to open at Welcome again. [restart] is that death: a new
 * ViewModel, with only the saved state (through a Parcel, as the system keeps
 * it), the settings and the aliases carried over, and the disk as given.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OnboardingResumeTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
    private val aliasDao = FakeAliasDao()
    private var handle = SavedStateHandle()
    private var screenReader = false

    private fun start(installer: EngineInstaller, languages: List<Locale> = listOf(Locale.US)): OnboardingViewModel {
        val voiceDao = FakeDao(voices = PocketVoiceCatalog.voices)
        return OnboardingViewModel(
            installer, settings, aliasDao, voiceDao, FakeDeviceProbe(DeviceProbe(null, null)), RecordingPlayer(),
            userLanguageFlow = flowOf(languages),
            primaryAliases = fakePrimaryAliases(settings, aliasDao),
            engineAliases = fakeEngineAliases(aliasDao, voiceDao, languages = languages),
            screenReaderOn = { screenReader },
            savedState = handle,
        )
    }

    private fun restart(installer: EngineInstaller, languages: List<Locale> = listOf(Locale.US)): OnboardingViewModel {
        val parcel = Parcel.obtain()
        parcel.writeBundle(handle.savedStateProvider().saveState())
        parcel.setDataPosition(0)
        val saved: Bundle? = parcel.readBundle(javaClass.classLoader)
        parcel.recycle()
        handle = SavedStateHandle.createHandle(saved, null)
        return start(installer, languages)
    }

    /** English Pocket downloaded, up to the voice step. */
    private suspend fun OnboardingViewModel.toTheVoiceStep() {
        next()
        installSelected()
        next()
        prepareVoiceStep()
        selectedVoice.first { it != null }
    }

    private suspend fun OnboardingViewModel.resumed() = also { vm -> vm.resuming.first { !it } }

    @Test
    fun aFirstStartOpensOnWelcomeAndWaitsForNothing() = runTest {
        val vm = start(NOTHING_ON_DISK)

        assertFalse(vm.resuming.value)
        assertEquals(OnboardingStep.Welcome, vm.step.value)
    }

    @Test
    fun theEngineStepComesBackWithTheUsersTicks() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            toggle(POCKET)
            toggle(POCKET_DE)
        }

        val vm = restart(NOTHING_ON_DISK).resumed()

        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertTrue(vm.probeDone.value)
        assertEquals("the recommended engine they unticked stays unticked", setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun aLanguageChangedMeanwhileMovesTheTicksOnTheEngineStep() = runTest {
        start(NOTHING_ON_DISK).next()

        val vm = restart(NOTHING_ON_DISK, languages = listOf(Locale.GERMANY)).resumed()

        assertEquals(setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun aLanguageChangedAfterTheDownloadsAddsNoRowThatNeverStarts() = runTest {
        start(POCKET_ON_DISK).run {
            next()
            installSelected()
        }

        val vm = restart(POCKET_ON_DISK, languages = listOf(Locale.GERMANY)).resumed()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun aDownloadTheDeathCutOffOffersRetryAndDoesNotStartByItself() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            installSelected()
        }

        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = restart(installer).resumed()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertTrue(vm.installStates.value.getValue(POCKET) is InstallState.Failed)
        assertTrue("nothing downloads without a tap", installer.installCalls.isEmpty())

        vm.retry(POCKET)

        assertEquals(listOf(POCKET), installer.installCalls)
        assertEquals(InstallState.Installed, vm.installStates.value[POCKET])
    }

    @Test
    fun aDownloadThatFinishedShowsInstalled() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            installSelected()
        }

        val vm = restart(POCKET_ON_DISK).resumed()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertEquals(mapOf(POCKET to InstallState.Installed), vm.installStates.value)
    }

    @Test
    fun aDownloadStillRunningShowsItsProgressAndHowItEnds() = runTest {
        // "Don't keep activities", or Android short of memory: the screen and its
        // ViewModel go, the process and its download don't.
        start(NOTHING_ON_DISK).run {
            next()
            installSelected()
        }
        val fetching = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val files = createTempDirectory("onboarding-resume-").toFile()
        val installer = object : EngineInstaller(
            filesDir = { files },
            engineHandle = { },
            httpFetcher = { _ ->
                fetching.countDown()
                gate.await()
                throw java.io.IOException("net dropped")
            },
        ) {
            override fun usableSpaceBytes(dir: File): Long = Long.MAX_VALUE
        }
        try {
            val install = CoroutineScope(Dispatchers.IO).async { runCatching { installer.install(POCKET, null) {} } }
            assertTrue(fetching.await(10, TimeUnit.SECONDS))

            val vm = restart(installer).resumed()

            assertEquals(OnboardingStep.Installing, vm.step.value)
            vm.installStates.first { it[POCKET] is InstallState.Downloading }
            gate.countDown()
            install.await()
            vm.installStates.first { it[POCKET] is InstallState.Failed }
            vm.cancelAndJoinScope()
        } finally {
            gate.countDown()
            files.deleteRecursively()
        }
    }

    @Test
    fun anUpdateTheDeathCutOffOffersRetry() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            installSelected()
        }
        val outdated = DiskInstaller(engines = emptySet(), packs = emptySet(), outdated = setOf(POCKET))

        val vm = restart(outdated).resumed()

        assertTrue(vm.installStates.value.getValue(POCKET) is InstallState.Failed)
    }

    @Test
    fun aLanguageChangedAfterTheDownloadsMovesTheTicksBackOnTheEngineStep() = runTest {
        start(POCKET_ON_DISK).run {
            next()
            installSelected()
        }
        // Killed again before going Back: the change isn't forgotten.
        restart(NOTHING_ON_DISK, languages = listOf(Locale.GERMANY)).resumed()

        val vm = restart(NOTHING_ON_DISK, languages = listOf(Locale.GERMANY)).resumed()
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
        vm.back()

        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertEquals("nothing ticked that the list hides", setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun theVoiceStepComesBackWithThePickedVoice() = runTest {
        val picked = PocketVoiceCatalog.voices.last { it.id != PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID }.id
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            pickVoice(picked)
        }

        val vm = restart(POCKET_ON_DISK).resumed()
        vm.prepareVoiceStep() // the step does, as it opens

        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)
        assertEquals(picked, vm.selectedVoice.first { it != null }?.id)
        vm.back()
        assertEquals("back to the downloads", OnboardingStep.Installing, vm.step.value)
        assertEquals("whose Continue works", InstallState.Installed, vm.installStates.value[POCKET])
    }

    @Test
    fun aPermissionStepComesBackAndSetupFinishes() = runTest {
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            useVoice()
            advancePastBackground()
            advancePastNotifications()
            assertEquals(OnboardingStep.SystemDefault, step.value)
        }

        val vm = restart(POCKET_ON_DISK).resumed()

        assertEquals(OnboardingStep.SystemDefault, vm.step.value)
        assertTrue(vm.finish())
        assertEquals(true, settings.onboarded.first())
        assertEquals("one alias, made before the death", 1, aliasDao.getAll().first().size)
    }

    @Test
    fun aVoiceGoneMeanwhileLeadsBackToTheVoiceStepWhichSaysSo() = runTest {
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            useVoice()
        }

        val vm = restart(NOTHING_ON_DISK).resumed()
        vm.prepareVoiceStep()

        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)
        assertTrue(vm.voiceGroups.first { it != null }!!.isEmpty())
    }

    @Test
    fun setupWithoutAVoiceGoesOnWithoutOne() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            skipEngineInstall()
            assertEquals(OnboardingStep.BackgroundUnrestricted, step.value)
        }

        val vm = restart(NOTHING_ON_DISK).resumed()

        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        assertTrue(vm.withoutVoice.value)
        vm.back()
        assertEquals("where they skipped from", OnboardingStep.EnginePick, vm.step.value)
        assertFalse(vm.withoutVoice.value)
    }

    @Test
    fun aScreenReaderTurnedOnMeanwhileStillGetsNoSystemEngineStepWithoutAVoice() = runTest {
        start(NOTHING_ON_DISK).run {
            next()
            skipEngineInstall()
            advancePastBackground()
            advancePastNotifications()
            assertEquals(OnboardingStep.SystemDefault, step.value)
        }
        screenReader = true

        val vm = restart(NOTHING_ON_DISK).resumed()

        assertEquals(OnboardingStep.NotificationPermission, vm.step.value)
        assertFalse("setup doesn't end by itself", vm.setupDone.value)
        vm.advancePastNotifications()
        assertTrue(vm.setupDone.first { it })
    }

    @Test
    fun aScreenReaderUserWithAVoiceStaysOnTheSystemEngineStep() = runTest {
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            useVoice()
            advancePastBackground()
            advancePastNotifications()
        }
        screenReader = true

        assertEquals(OnboardingStep.SystemDefault, restart(POCKET_ON_DISK).resumed().step.value)
    }

    @Test
    fun killedAgainWhileTheDiskIsCheckedKeepsTheStep() = runTest {
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            useVoice()
        }
        val waiting = restart(SlowDiskInstaller(CompletableDeferred()))
        assertTrue("nothing drawn yet", waiting.resuming.value)

        assertEquals(OnboardingStep.BackgroundUnrestricted, restart(POCKET_ON_DISK).resumed().step.value)
    }

    @Test
    fun aSecondDeathStillGoesOn() = runTest {
        start(POCKET_ON_DISK).toTheVoiceStep()
        restart(POCKET_ON_DISK).resumed()

        assertEquals(OnboardingStep.ChooseVoice, restart(POCKET_ON_DISK).resumed().step.value)
    }

    @Test
    fun afterSetupIsDoneThereIsNothingToGoOnWith() = runTest {
        // Settings reset later (SettingsCorruptionHandler): setup starts over.
        start(POCKET_ON_DISK).run {
            toTheVoiceStep()
            useVoice()
            assertTrue(finish())
        }

        val vm = restart(POCKET_ON_DISK)

        assertFalse(vm.resuming.value)
        assertEquals(OnboardingStep.Welcome, vm.step.value)
    }

    @Test
    fun anUpgraderComesBackToTheirStepOnceUpgraderModeIsBack() = runTest {
        start(POCKET_ON_DISK).run {
            startUpgrade(setOf(OnboardingStep.SystemDefault), onComplete = {})
            installSelected()
            next()
            assertEquals(OnboardingStep.SystemDefault, step.value)
        }

        restart(POCKET_ON_DISK) // killed again before the flow is drawn
        val vm = restart(POCKET_ON_DISK)
        assertFalse("nothing drawn before startUpgrade", vm.upgrading.value)
        var completed = 0
        vm.startUpgrade(setOf(OnboardingStep.SystemDefault), onComplete = { completed++ }, resume = true)
        vm.upgrading.first { it }

        assertEquals(OnboardingStep.SystemDefault, vm.step.value)
        vm.finishSetup()
        assertTrue(vm.upgradeComplete.first { it })
        assertEquals(1, completed)
    }

    @Test
    fun anUpgraderWhoseEngineIsGoneGoesBackToTheDownloads() = runTest {
        start(POCKET_ON_DISK).run {
            startUpgrade(setOf(OnboardingStep.SystemDefault), onComplete = {})
            installSelected()
            next()
        }

        val vm = restart(NOTHING_ON_DISK)
        vm.startUpgrade(setOf(OnboardingStep.SystemDefault), onComplete = {}, resume = true)
        vm.upgrading.first { it }

        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertTrue(vm.installStates.value.getValue(POCKET) is InstallState.Failed)
        vm.next()
        assertEquals("no way on without the engine (#287)", OnboardingStep.Installing, vm.step.value)
    }

    @Test
    fun anUpgraderBackAtTheIntroStartsAtTheEngineStep() = runTest {
        start(POCKET_ON_DISK).run {
            startUpgrade(emptySet(), onComplete = {})
            installSelected()
        }

        val vm = restart(POCKET_ON_DISK)
        vm.startUpgrade(emptySet(), onComplete = {})

        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertTrue(vm.upgrading.value)
    }

    @Test
    fun aStepThisVersionDoesNotHaveIsNoSavedSetup() {
        val bundle = SavedSetup(
            step = OnboardingStep.ChooseVoice, upgrader = false, selected = setOf(POCKET), toggled = emptySet(),
            recommended = null, voiceStepFrom = OnboardingStep.Installing, withoutVoiceFrom = null, pickedVoiceId = null,
        ).toBundle()
        bundle.putString("step", "AStepOfAnotherVersion")

        assertNull(SavedSetup.from(bundle))
    }

    private companion object {
        const val POCKET = PocketVoiceCatalog.ENGINE
        val POCKET_DE = PocketLanguages.GERMAN.engine

        val POCKET_ON_DISK: EngineInstaller get() = DiskInstaller(engines = setOf(POCKET), packs = emptySet())

        /** Installs "succeed" but leave nothing on disk: a download still running when the app died. */
        val NOTHING_ON_DISK: EngineInstaller get() = RecordingInstaller(behaviour = { Result.success(Unit) })
    }
}
