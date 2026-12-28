package app.marmalade.tts.ui.onboarding

import app.marmalade.tts.audio.EffectPreset
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallCancelledException
import app.marmalade.tts.install.InstallException
import app.marmalade.tts.install.InstallFailure
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.perf.EngineFit
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.PreviewState
import app.marmalade.tts.ui.screen.RecordingPlayer
import app.marmalade.tts.util.MainDispatcherRule
import app.marmalade.tts.util.cancelAndJoinScope
import app.marmalade.tts.ui.screen.fakeEngineAliases
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Locale

/**
 * State-machine coverage for [OnboardingViewModel].
 *
 * The interesting behaviour to pin:
 *
 *  1. step transitions follow Welcome → EnginePick → Installing.
 *  2. toggle() flips the per-engine selection.
 *  3. installSelected() routes through the installer and lands the
 *     terminal state (Installed / Failed) into installStates.
 *  4. finish() sets the onboarded flag — so the host can move on.
 *  5. an install error doesn't poison subsequent retries on other engines.
 *
 * The installer is faked with a recording double rather than the real
 * EngineInstaller, which would need an HTTP fixture. The HTTP path is
 * tested separately in [app.marmalade.tts.install.EngineInstallerTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun stepProgressesThroughWelcomeToEnginePickToInstallingToChooseVoice() = runTest {
        val vm = newViewModel()
        assertEquals(OnboardingStep.Welcome, vm.step.value)

        vm.next()
        assertEquals(OnboardingStep.EnginePick, vm.step.value)

        vm.next()
        assertEquals(OnboardingStep.Installing, vm.step.value)

        vm.next()
        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)

        vm.back()
        assertEquals(OnboardingStep.Installing, vm.step.value)

        vm.back()
        assertEquals(OnboardingStep.EnginePick, vm.step.value)

        vm.back()
        assertEquals(OnboardingStep.Welcome, vm.step.value)

        // Back from Welcome is a no-op (back-stop).
        vm.back()
        assertEquals(OnboardingStep.Welcome, vm.step.value)
    }

    @Test
    fun toggleFlipsSelection() = runTest {
        val vm = newViewModel()
        assertFalse(vm.selectedEngineIds.value.contains(POCKET_DE))

        vm.toggle(POCKET_DE)
        assertTrue(vm.selectedEngineIds.value.contains(POCKET_DE))

        vm.toggle(POCKET_DE)
        assertFalse(vm.selectedEngineIds.value.contains(POCKET_DE))
    }

    @Test
    fun installSelectedDrivesInstallerAndLandsInstalledState() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer)

        vm.installSelected()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        // Only the recommended engine (English Pocket, with no speed verdict) is ticked.
        assertEquals(listOf(POCKET), installer.installCalls)
        assertEquals(InstallState.Installed, vm.installStates.value[POCKET])
    }

    @Test
    fun skipEngineInstallDownloadsNothing() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer)
        vm.toggle(POCKET_DE)

        vm.skipEngineInstall()

        assertTrue("no installs expected", installer.installCalls.isEmpty())
    }

    @Test
    fun installFailureLandsFailedStateButLeavesStepIntact() = runTest {
        val installer = RecordingInstaller(behaviour = {
            Result.failure(java.io.IOException("net dropped"))
        })
        val vm = newViewModel(installer = installer)

        vm.installSelected()

        val state = vm.installStates.value[POCKET]
        assertTrue("expected Failed, got $state", state is InstallState.Failed)
        assertEquals("net dropped", (state as InstallState.Failed).reason)
    }

    @Test
    fun installFailureKeepsTheFailureKindForTheLocalizedMessage() = runTest {
        // L9: the row used to rebuild Failed from the exception message alone,
        // dropping the kind the screen maps to a translated sentence.
        val installer = RecordingInstaller(behaviour = {
            Result.failure(InstallException(InstallFailure.NOT_AVAILABLE, "not published"))
        })
        val vm = newViewModel(installer = installer)

        vm.installSelected()

        val state = vm.installStates.value[POCKET] as InstallState.Failed
        assertEquals(InstallFailure.NOT_AVAILABLE, state.failure)
    }

    @Test
    fun installOutcomePrefersTheInstallersOwnFailedState() {
        // The installer publishes its Failed (kind + kept partial bytes) before
        // install() returns; that is what "Remove download" keys off.
        val live = InstallState.Failed(
            reason = "connection reset",
            failure = null,
            partialDownloadBytes = 1024L,
        )
        val err = java.io.IOException("connection reset")

        assertEquals(live, installOutcome(Result.failure(err), live))
        // No live Failed (a fake, or a collector that missed it) → built from
        // the exception, kind preserved, blank reason when it has no message.
        assertEquals(
            InstallState.Failed("full", InstallFailure.NO_SPACE),
            installOutcome(
                Result.failure(InstallException(InstallFailure.NO_SPACE, "full")),
                InstallState.NotInstalled,
            ),
        )
        assertEquals(
            InstallState.Failed(""),
            installOutcome(Result.failure(RuntimeException()), InstallState.NotInstalled),
        )
        assertEquals(InstallState.Installed, installOutcome(Result.success(Unit), live))
        // A cancel (#131) isn't a failure: the row shows the disk state.
        assertEquals(
            InstallState.NotInstalled,
            installOutcome(Result.failure(InstallCancelledException()), InstallState.NotInstalled),
        )
    }

    @Test
    fun removeDownloadDiscardsThePartialButLeavesTheRowFailed() = runTest {
        val installer = RecordingInstaller(behaviour = {
            Result.failure(java.io.IOException("net dropped"))
        })
        val vm = newViewModel(installer = installer)
        vm.installSelected()

        vm.removeDownload(POCKET)

        assertEquals(listOf(POCKET), installer.discardCalls)
        // Still Failed, so Retry stays offered and Continue stays enabled —
        // flipping to NotInstalled would strand the Installing step.
        val state = vm.installStates.value[POCKET] as InstallState.Failed
        assertEquals(0L, state.partialDownloadBytes)
        assertEquals("net dropped", state.reason)
    }

    @Test
    fun retrySendsAnotherInstallRequest() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer)
        vm.installSelected()
        assertEquals(1, installer.installCalls.size)

        // Retry the same engine the recommended default lands on
        // (English Pocket), so the running count grows by exactly one.
        vm.retry(POCKET)
        assertEquals(2, installer.installCalls.size)
        assertEquals(InstallState.Installed, vm.installStates.value[POCKET])
    }

    /**
     * #144: the installer keeps a failed download's Failed until a new install
     * replaces it, so Retry's collector must not replay it: the row would show
     * the old error and a live Retry while the new download queues.
     *
     * #150: the failed install's own result must not land either. The
     * installer publishes Failed before `install` returns, so Retry can start
     * while the first run is still finishing; that run's late result wrote the
     * old Failed over the retry. The first install's return is held until the
     * retry is downloading, which made this fail every time on the old code.
     */
    @Test
    fun retryDoesNotShowTheOldFailureAgain() = runTest {
        val gate = java.util.concurrent.CountDownLatch(1)
        val firstReturn = CompletableDeferred<Unit>()
        var attempt = 0
        var installs = 0
        val filesRoot = kotlin.io.path.createTempDirectory("onboarding-retry-").toFile()
        val installer = object : EngineInstaller(
            filesDir = { filesRoot },
            engineHandle = { },
            httpFetcher = { _ ->
                if (++attempt > 1) gate.await()
                throw java.io.IOException("net dropped")
            },
        ) {
            override fun usableSpaceBytes(dir: java.io.File): Long = Long.MAX_VALUE

            override suspend fun install(
                engineName: String,
                language: String?,
                onProgress: (InstallState.Downloading) -> Unit,
            ): Result<Unit> {
                val first = ++installs == 1
                val result = super.install(engineName, language, onProgress)
                if (first) firstReturn.await()
                return result
            }
        }
        try {
            val vm = newViewModel(installer = installer)
            vm.installSelected()
            vm.installStates.first { it[POCKET] is InstallState.Failed }
            val seen = mutableListOf<InstallState?>()
            backgroundScope.launch(Dispatchers.Unconfined) {
                vm.installStates.collect { seen += it[POCKET] }
            }

            vm.retry(POCKET)
            // The installer's own Downloading, mirrored onto the row: the retry is under way.
            vm.installStates.first { (it[POCKET] as? InstallState.Downloading)?.totalBytes?.let { n -> n > 0 } == true }
            // The first install returns only now.
            firstReturn.complete(Unit)
            advanceUntilIdle()

            assertTrue("the old failure came back during the retry: $seen", seen.drop(1).none { it is InstallState.Failed })

            // Let the retry finish before the test (and its Main) goes away.
            gate.countDown()
            vm.cancelAndJoinScope()
        } finally {
            gate.countDown()
            filesRoot.deleteRecursively()
        }
    }

    /**
     * #178: the row's state collector drops the installer's value from before
     * the install, so it must subscribe before `install` runs. Started with a
     * plain launch it was queued behind the install (the test Main runs
     * unconfined, on the installer's IO thread) and could drop the install's
     * own first state, leaving the row on its placeholder: the flake in
     * [retryDoesNotShowTheOldFailureAgain]. Here `install` holds its thread
     * until the download is under way, which made that happen every time.
     */
    @Test
    fun anInstallersFirstStateReachesTheRowHoweverFastItLands() = runTest {
        val downloading = java.util.concurrent.CountDownLatch(1)
        val gate = java.util.concurrent.CountDownLatch(1)
        val filesRoot = kotlin.io.path.createTempDirectory("onboarding-first-state-").toFile()
        val installer = object : EngineInstaller(
            filesDir = { filesRoot },
            engineHandle = { },
            // Called once the installer has published its Downloading.
            httpFetcher = { _ ->
                downloading.countDown()
                gate.await()
                throw java.io.IOException("net dropped")
            },
        ) {
            var run: Deferred<Result<Unit>>? = null

            override fun usableSpaceBytes(dir: java.io.File): Long = Long.MAX_VALUE

            override suspend fun install(
                engineName: String,
                language: String?,
                onProgress: (InstallState.Downloading) -> Unit,
            ): Result<Unit> {
                val run = CoroutineScope(Dispatchers.IO).async { realInstall(engineName, language, onProgress) }
                this.run = run
                // A plain block: runBlocking would run the queued collector first.
                downloading.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return run.await()
            }

            suspend fun realInstall(engineName: String, language: String?, onProgress: (InstallState.Downloading) -> Unit) =
                super.install(engineName, language, onProgress)
        }
        try {
            val vm = newViewModel(installer = installer)
            vm.retry(POCKET)
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(10_000) {
                    vm.installStates.first { (it[POCKET] as? InstallState.Downloading)?.totalBytes?.let { n -> n > 0 } == true }
                }
            }
            val row = vm.installStates.value[POCKET]
            assertTrue("the row stayed on its placeholder: $row", (row as? InstallState.Downloading)?.totalBytes?.let { it > 0 } == true)

            // Let the install finish before the test (and its Main) goes away.
            gate.countDown()
            installer.run?.await()
            vm.cancelAndJoinScope()
        } finally {
            gate.countDown()
            filesRoot.deleteRecursively()
        }
    }

    @Test
    fun autoUpdateSwitch_isOffByDefaultAndTurnsTheSettingOn() = runTest {
        // #270: the engine step offers the Settings switch, off by default.
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val vm = newViewModel(settings = settings)
        assertEquals(false, vm.autoUpdateOnWifi.value)
        vm.setAutoUpdateOnWifi(true)
        assertEquals(true, vm.autoUpdateOnWifi.first { it })
        assertEquals(true, settings.autoUpdate.value)
    }

    @Test
    fun finishWithoutAliasIsBlocked() = runTest {
        // No aliases in the DB → finish() must refuse to flip onboarded.
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = false,
        )
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(settings = settings, aliasDao = aliasDao)
        vm.aliasCreated.first { !it }

        val flipped = vm.finish()

        assertFalse("finish() should refuse when no alias exists", flipped)
        assertEquals(false, settings.onboarded.first())
    }

    @Test
    fun finishSelfHealsThePrimaryToTheFirstAliasThatSpeaks_neverOneThatCannot() = runTest {
        // #294: a 1.3.x alias on a Kokoro Hindi voice (hidden in 2.0.0) can't speak, so it is never the primary.
        val hindi = alias("priya").copy(voiceId = "kokoro-direct-v1_0:hf_alpha", engine = "kokoro-direct-v1_0")
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val vm = newViewModel(
            settings = settings,
            aliasDao = FakeAliasDao(initial = listOf(hindi, alias("alba"))),
            emptyVoiceCheck = { if (it == hindi.voiceId) EmptyVoice.HiddenLanguage("hi") else null },
        )
        vm.aliasCreated.first { it }

        assertTrue(vm.finish())

        assertEquals(mapOf("en" to "id-alba"), settings.pointers.value.byLanguage)
    }

    @Test
    fun finishWithOnlyAliasesThatCannotSpeak_leavesNoPrimary() = runTest {
        val hindi = alias("priya").copy(voiceId = "kokoro-direct-v1_0:hf_alpha", engine = "kokoro-direct-v1_0")
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val vm = newViewModel(
            settings = settings,
            aliasDao = FakeAliasDao(initial = listOf(hindi)),
            emptyVoiceCheck = { EmptyVoice.HiddenLanguage("hi") },
        )
        vm.aliasCreated.first { it }

        assertTrue(vm.finish())

        assertEquals(true, settings.onboarded.first())
        assertEquals(emptyMap<String, String>(), settings.pointers.value.byLanguage.orEmpty())
    }

    @Test
    fun finishWithExistingAliasFlipsOnboardedAndAutoAssignsPrimary() = runTest {
        // Existing-alias edge case (sideloaded data): finish() should
        // flip onboarded *and* auto-promote the existing alias to primary
        // when no primary is set yet.
        val existing = VoiceAlias(
            name = "narrator",
            id = "id-test",
            engine = POCKET,
            voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            speed = 1.0f,
            effectPreset = EffectPreset.NONE.name,
            createdAt = 0L,
        )
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = false,
        )
        val aliasDao = FakeAliasDao(initial = listOf(existing))
        val vm = newViewModel(settings = settings, aliasDao = aliasDao)
        vm.aliasCreated.first { it }

        val flipped = vm.finish()

        assertTrue("finish() should flip when an alias exists", flipped)
        assertEquals(true, settings.onboarded.first())
        assertEquals(
            "Primary should self-heal to the existing alias",
            mapOf("en" to "id-test"),
            settings.pointers.value.byLanguage,
        )
    }

    // -- the voice step (#87) ------------------------------------------------

    @Test
    fun useVoiceSavesTheFirstAliasNamedAfterItsVoiceMarksPrimaryAndGoesToTheBatteryStep() = runTest {
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = false,
        )
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(settings = settings, aliasDao = aliasDao, installer = POCKET_ON_DISK)
        vm.prepareVoiceStep()

        vm.useVoice()

        val row = aliasDao.upsertedAliases.single()
        // English Pocket's catalog order puts Alba first; the alias takes her name.
        assertEquals("Alba", row.name)
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, row.voiceId)
        assertEquals(POCKET, row.engine)
        assertEquals(1.0f, row.speed)
        assertEquals(EffectPreset.NONE.name, row.effectPreset)
        assertEquals(
            "The primary points at the created row's id, not its label",
            mapOf("en" to row.id),
            settings.pointers.value.byLanguage,
        )
        // One path for everyone: the battery step, then notifications.
        // onboarded stays false until finish() on the final step.
        assertEquals(false, settings.onboarded.first())
        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.first())
        assertTrue("aliasCreated flips once the alias is saved", vm.aliasCreated.first { it })
    }

    @Test
    fun aPickedVoiceIsTheOneSaved() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao, installer = POCKET_ON_DISK)
        vm.prepareVoiceStep()

        vm.pickVoice(PocketVoiceCatalog.voiceId("ramone"))
        assertEquals("Lukas", vm.selectedVoice.first { it != null }!!.displayName)
        vm.useVoice()

        assertEquals("Lukas", aliasDao.upsertedAliases.single().name)
    }

    @Test
    fun usingTheSameVoiceAgainEditsTheSameAlias() = runTest {
        // "Use Alba" a second time (setup run again): one alias, not two.
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao, installer = POCKET_ON_DISK)
        vm.prepareVoiceStep()

        vm.useVoice()
        vm.back()
        vm.useVoice()

        assertEquals(1, aliasDao.upsertedAliases.map { it.id }.distinct().size)
    }

    @Test
    fun aFirstRunHasNothingInstalledOutOfTheBox() = runTest {
        // #235: no built-in voice. Room is seeded with every catalog voice,
        // but nothing is on disk: the engine step ticks English Pocket to
        // download, and the voice step has nothing to offer until it lands.
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(
            installer = installer,
            voices = PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + VitsVoiceCatalog.voices,
        )
        vm.probeDone.first { it }
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)

        vm.prepareVoiceStep()

        assertEquals(emptyList<VoiceGroup>(), vm.voiceGroups.first { it != null })
        assertNull(vm.selectedVoice.value)
        assertTrue("nothing downloads before Install", installer.installCalls.isEmpty())
    }

    @Test
    fun withNothingInstalledThereIsNothingToUse() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.prepareVoiceStep()

        assertEquals(emptyList<VoiceGroup>(), vm.voiceGroups.first { it != null })
        assertNull(vm.selectedVoice.value)
        vm.useVoice()

        assertTrue(aliasDao.upsertedAliases.isEmpty())
    }

    @Test
    fun theListWaitsForTheDiskProbe() = runTest {
        val vm = newViewModel(installer = POCKET_ON_DISK)
        assertNull("no empty state before the probe", vm.voiceGroups.value)

        vm.prepareVoiceStep()

        assertEquals(listOf(POCKET), vm.voiceGroups.first { it != null }!!.map { it.engine.name })
    }

    @Test
    fun aSpanishPhoneLeadsWithAnInstalledEngineThatSpeaksSpanish() = runTest {
        // The phone check recommends Pocket (English only); Pocket Spanish
        // speaks Spanish, so it leads and its first voice is picked.
        val spanish = PocketLanguages.SPANISH.engine
        val vm = newViewModel(
            installer = DiskInstaller(engines = setOf(POCKET, spanish), packs = emptySet()),
            speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE),
            voices = PocketVoiceCatalog.voices + PocketLanguages.SPANISH.voices,
            phone = Locale.forLanguageTag("es-ES"),
        )
        vm.recommendation.first { it != null }
        vm.prepareVoiceStep()

        val groups = vm.voiceGroups.first { it != null }!!
        assertEquals(spanish, groups.first().engine.name)
        assertEquals(spanish, vm.selectedVoice.value?.engine)
        assertEquals(listOf(spanish), groups.filter { it.isRecommended }.map { it.engine.name })
    }

    @Test
    fun anEnglishPhoneLeadsWithTheRecommendedEngine() = runTest {
        val vm = newViewModel(
            installer = DiskInstaller(engines = setOf(VITS, POCKET), packs = setOf(HIDDEN_PACK)),
            speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE),
            voices = VitsVoiceCatalog.voices + PocketVoiceCatalog.voices,
        )
        vm.recommendation.first { it != null }
        vm.prepareVoiceStep()

        val groups = vm.voiceGroups.first { it != null }!!
        // Chaowen on disk is hidden (#264), so VITS has no voice to offer.
        assertEquals(listOf(POCKET), groups.map { it.engine.name })
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, vm.selectedVoice.value?.id)
    }

    @Test
    fun aSampleStopsWhenTheVoiceIsUsed() = runTest {
        val player = RecordingPlayer().apply { holdUntilCancel = true }
        val vm = newViewModel(installer = POCKET_ON_DISK, player = player)
        vm.prepareVoiceStep()
        val ramone = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("ramone") }

        vm.togglePreview(ramone, "Hello, I'm Lukas.")
        assertEquals(PreviewState.Playing(ramone.id), vm.previewState.value)
        assertEquals("hearing a voice doesn't pick it", "Alba", vm.selectedVoice.value?.displayName)

        vm.useVoice()

        assertEquals(PreviewState.Idle, vm.previewState.value)
        assertEquals(ramone.id, player.calls.single().voiceId)
    }

    /**
     * #357: the download already made English Pocket's alias, named after its
     * first voice; "Use Lukas" (ramone, #385) gives that alias the voice and its name, and
     * makes it English's primary. No second alias.
     */
    @Test
    fun useVoiceEditsTheAliasTheDownloadMade() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val made = alias("Alba").copy(id = "id-made", voiceId = PocketVoiceCatalog.DEFAULT_VOICE_ID)
        val aliasDao = FakeAliasDao(initial = listOf(made))
        val vm = newViewModel(settings = settings, aliasDao = aliasDao, installer = POCKET_ON_DISK)
        vm.prepareVoiceStep()

        vm.pickVoice(PocketVoiceCatalog.voiceId("ramone"))
        vm.selectedVoice.first { it?.displayName == "Lukas" }
        vm.useVoice()

        assertEquals(listOf(made.copy(name = "Lukas", voiceId = PocketVoiceCatalog.voiceId("ramone"))), aliasDao.getAll().first())
        assertEquals(mapOf("en" to "id-made"), settings.pointers.value.byLanguage)
        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
    }

    /**
     * #365 M1: setup reached again (settings reset) with the user's own alias
     * on the engine, "Work" on Alba at 1.4×. "Use Alba" leaves it as it is and
     * makes a new alias, which becomes English's primary.
     */
    @Test
    fun useVoiceLeavesTheUsersOwnAliasAloneAndMakesANewOne() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val work = alias("Work").copy(voiceId = PocketVoiceCatalog.DEFAULT_VOICE_ID, speed = 1.4f)
        val aliasDao = FakeAliasDao(initial = listOf(work))
        val vm = newViewModel(settings = settings, aliasDao = aliasDao, installer = POCKET_ON_DISK)
        vm.prepareVoiceStep()
        vm.selectedVoice.first { it?.displayName == "Alba" }

        vm.useVoice()

        val all = aliasDao.getAll().first()
        assertEquals(work, all.single { it.id == work.id })
        val made = all.single { it.id != work.id }
        assertEquals("Alba" to PocketVoiceCatalog.DEFAULT_VOICE_ID, made.name to made.voiceId)
        assertEquals(mapOf("en" to made.id), settings.pointers.value.byLanguage)
    }

    // -- device-driven card labels; the Recommended card first (#63) ------

    @Test
    fun cardsStartInCatalogOrderWhileTheProbeIsPending() = runTest {
        // Catalog order (English Pocket, the Pocket languages) with the
        // static isRecommended flag is what the step shows before the probe
        // lands: the flagged card is English Pocket, already first.
        val vm = newViewModel(speedGuesses = true, deviceProbe = NeverAnswers())

        assertEquals(
            CATALOG_CARDS,
            vm.engines.value.map { it.descriptor.name },
        )
        assertTrue("no measured fit before the probe answers",
            vm.engines.value.all { it.fit == null })
        assertNull(vm.recommendation.value)
    }

    @Test
    fun fastDeviceListsPocketFirstWithThePill() = runTest {
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE))

        val cards = vm.engines.first { cards -> cards.any { it.fit != null } }

        // Issue #63: the Recommended card leads, the rest keep catalog order;
        // engines for other languages than the phone's English wait behind
        // Show more (#155).
        assertEquals(
            listOf(POCKET) + (ENGLISH_CARDS - POCKET),
            cards.direct(),
        )
        assertEquals(OTHER_CARDS, cards.behindShowMore())
        // Issue #19: Pocket, on both flavors since #29.
        assertEquals(
            listOf(POCKET),
            cards.filter { it.showsRecommended }.map { it.descriptor.name },
        )
        assertEquals(EngineFit.RECOMMENDED, cards.first().fit)
        // VITS isn't listed while Chinese is hidden (#264); a Pocket language card still gets its fit.
        assertEquals(EngineFit.FINE, cards.first { it.descriptor.name == POCKET_DE }.fit)
    }

    @Test
    fun slowDeviceStillRecommendsPocketWithTheSlowWarning() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = FakeDeviceProbe(
                DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0),
            ),
        )

        val cards = vm.engines.first { cards -> cards.any { it.fit != null } }

        // #235: English Pocket is the one English engine (Kitten was the slow
        // phone's pick before), so it keeps the pill and says it may be slow.
        assertEquals(ENGLISH_CARDS, cards.direct())
        assertEquals(listOf(POCKET), cards.filter { it.showsRecommended }.map { it.descriptor.name })
        val pocket = cards.first { it.descriptor.name == POCKET }
        assertEquals(EngineFit.RECOMMENDED, pocket.fit)
        assertTrue(pocket.mayBeSlow)
    }

    @Test
    fun fastDevicePreTicksPocket() = runTest {
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE))
        vm.recommendation.first { it != null }

        // #63 follow-up: the recommended download is ticked, and only it.
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun slowDevicePreTicksOnlyPocket() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)),
        )
        vm.recommendation.first { it != null }

        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun aToggleBeforeTheVerdictKeepsTheUsersSelection() = runTest {
        val probe = CompletableDeferred<DeviceProbe>()
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = object : DeviceProbeSource {
                override suspend fun probe(): DeviceProbe = probe.await()
            },
        )

        vm.toggle(POCKET_DE)
        probe.complete(FAST_PHONE)
        vm.recommendation.first { it != null }

        assertEquals(setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    // -- the engine step waits for the phone check (#76) --------------------

    @Test
    fun whileCheckingTheListIsHiddenAndInstallDoesNothing() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer, speedGuesses = true, deviceProbe = NeverAnswers())
        vm.next()

        vm.installSelected()

        assertFalse("still checking", vm.probeDone.value)
        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertTrue("no installs while checking", installer.installCalls.isEmpty())
    }

    @Test
    fun aVerdictFinishesTheCheckSortedAndTicked() = runTest {
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE))

        vm.probeDone.first { it }

        assertEquals(listOf(POCKET), vm.recommendation.value?.engines)
        assertEquals(POCKET, vm.engines.value.first().descriptor.name)
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun noVerdictStillFinishesTheCheckWithTheStaticList() = runTest {
        // No benchmark and no CPU score: recommend() returns null.
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(DeviceProbe(null, null)))

        vm.probeDone.first { it }

        assertNull(vm.recommendation.value?.speed)
        assertStaticList(vm)
    }

    @Test
    fun aThrowingProbeStillFinishesTheCheckWithTheStaticList() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = object : DeviceProbeSource {
                override suspend fun probe(): DeviceProbe = throw IllegalStateException("ORT init")
            },
        )

        vm.probeDone.first { it }

        assertNull(vm.recommendation.value?.speed)
        assertStaticList(vm)
    }

    @Test
    fun aCheckPastTheCapShowsTheStaticListAndALateVerdictTicksNothing() = runTest {
        val probe = CompletableDeferred<DeviceProbe>()
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = object : DeviceProbeSource {
                override suspend fun probe(): DeviceProbe = probe.await()
            },
        )

        advanceTimeBy(PROBE_WAIT_MS - 1)
        assertFalse("still inside the cap", vm.probeDone.value)
        advanceTimeBy(2)
        assertTrue("the cap ends the wait", vm.probeDone.value)
        assertNull(vm.recommendation.value?.speed)
        assertStaticList(vm)

        // The verdict lands while the list is visible: it re-sorts and
        // relabels (the screen scrolls to the top) but ticks nothing. A slow
        // phone's verdict, so the relabel shows: Pocket may be slow here.
        assertFalse(vm.engines.value.first().mayBeSlow)
        probe.complete(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0))
        vm.recommendation.first { it?.speed != null }
        assertEquals(POCKET, vm.engines.value.first().descriptor.name)
        assertTrue(vm.engines.value.first().mayBeSlow)
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    // -- the user's languages first (#99) -----------------------------------

    @Test
    fun aGermanAndEnglishPhoneIsOfferedPocketGermanAndPocketTicked() = runTest {
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE), languages = listOf(Locale.GERMANY, Locale.US))
        vm.probeDone.first { it }

        val cards = vm.engines.value
        // The picks, then the rest for German and English; the other
        // languages' engines behind Show more (#155).
        val german = listOf(POCKET_DE, POCKET)
        assertEquals(german, cards.direct())
        assertEquals(CATALOG_CARDS - german.toSet(), cards.behindShowMore())
        assertEquals(listOf(POCKET_DE, POCKET), cards.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(POCKET_DE, POCKET), vm.selectedEngineIds.value)
    }

    // -- "Languages you speak" (#155) ----------------------------------------

    @Test
    fun anEnglishPhoneHasTheGermanEnginesBehindShowMore() = runTest {
        val vm = newViewModel()
        vm.probeDone.first { it }

        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertEquals(OTHER_CARDS, vm.engines.value.behindShowMore())
        assertTrue(POCKET_DE in vm.engines.value.behindShowMore())
        assertEquals(listOf(Locale.US), vm.userLanguages.value)
    }

    @Test
    fun addingGermanListsAndTicksItsEnginesAndRemovingItPutsThemBack() = runTest {
        val languages = MutableStateFlow(listOf(Locale.US))
        val vm = newViewModel(languageFlow = languages)
        vm.probeDone.first { it }
        vm.toggle(POCKET) // the user's own untick survives the change
        assertEquals(emptySet<String>(), vm.selectedEngineIds.value)

        languages.value = listOf(Locale.US, Locale.GERMAN)

        assertEquals(listOf(Locale.US, Locale.GERMAN), vm.userLanguages.value)
        assertEquals(listOf(POCKET, POCKET_DE), vm.engines.value.direct())
        assertEquals("German's pick is ticked", setOf(POCKET_DE), vm.selectedEngineIds.value)

        languages.value = listOf(Locale.US)

        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertTrue(POCKET_DE in vm.engines.value.behindShowMore())
        assertEquals("nothing behind Show more stays ticked", emptySet<String>(), vm.selectedEngineIds.value)
    }

    @Test
    fun untickingALanguageUnticksItsPickUnlessTheUserTickedIt() = runTest {
        // The 6a's case: Japanese from the phone and Gboard, Pocket Japanese its pick (#172).
        val languages = MutableStateFlow(listOf(Locale.US, Locale.JAPAN))
        val vm = newViewModel(languageFlow = languages)
        vm.probeDone.first { it }
        assertEquals(setOf(POCKET, POCKET_JA), vm.selectedEngineIds.value)

        languages.value = listOf(Locale.US)

        assertTrue("Pocket Japanese moves behind Show more", POCKET_JA in vm.engines.value.behindShowMore())
        assertEquals("and is no longer ticked", setOf(POCKET), vm.selectedEngineIds.value)

        // Ticked by the user, it stays ticked when its language goes.
        languages.value = listOf(Locale.US, Locale.JAPAN)
        vm.toggle(POCKET_JA) // off
        vm.toggle(POCKET_JA) // on again, by hand
        languages.value = listOf(Locale.US)
        assertEquals(setOf(POCKET, POCKET_JA), vm.selectedEngineIds.value)
    }

    @Test
    fun aTickBehindShowMoreSurvivesALanguageChange() = runTest {
        // Ticked by the user inside Show more: a language change leaves it.
        val languages = MutableStateFlow(listOf(Locale.US))
        val vm = newViewModel(languageFlow = languages)
        vm.probeDone.first { it }
        vm.toggle(POCKET_DE)

        languages.value = listOf(Locale.US, Locale.JAPAN)

        assertTrue(POCKET_DE in vm.engines.value.behindShowMore())
        assertTrue(POCKET_DE in vm.selectedEngineIds.value)
    }

    @Test
    fun developerModeDoesNotChangeSetupsList() = runTest {
        // Setup never offers developer engines; Show more is for everyone.
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        settings.setShowDeveloperEngines(true)
        val vm = newViewModel(settings = settings)
        vm.probeDone.first { it }

        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertEquals(OTHER_CARDS, vm.engines.value.behindShowMore())
    }

    @Test
    fun anInstalledEngineForAnotherLanguageStaysListed() = runTest {
        // Setup run again with Pocket German on disk: the installer's first
        // state comes from the engine's directory.
        val files = java.nio.file.Files.createTempDirectory("onboarding-155").toFile()
        java.io.File(files, "engines/$POCKET_DE").mkdirs()
        val installer = EngineInstaller(filesDir = { files }, engineHandle = { }, httpFetcher = { _ -> throw java.io.IOException("not used") })
        val vm = try {
            newViewModel(installer = installer).also { it.probeDone.first { done -> done } }
        } finally {
            files.deleteRecursively()
        }

        assertEquals(listOf(POCKET, POCKET_DE), vm.engines.value.direct())
    }

    @Test
    fun aSlowJapanesePhoneIsOfferedPocketJapaneseWithTheSlowWarning() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)),
            languages = listOf(Locale.JAPAN),
        )
        vm.probeDone.first { it }

        val pocketJa = vm.engines.value.first()
        assertEquals(POCKET_JA, pocketJa.descriptor.name)
        assertTrue(pocketJa.showsRecommended)
        assertTrue("the fastest native engine, slow here", pocketJa.mayBeSlow)
        assertEquals(setOf(POCKET_JA), vm.selectedEngineIds.value)
    }

    @Test
    fun aChinesePhoneIsNotOfferedVitsWhileChineseIsHidden() = runTest {
        // #173 made Mandarin's pick VITS, whose install for zh fetched chaowen;
        // with Chinese hidden (#264) nothing speaks it, so VITS is neither
        // listed nor ticked.
        val vm = newViewModel(languages = listOf(Locale.CHINA))
        vm.probeDone.first { it }
        assertFalse(VITS in vm.selectedEngineIds.value)
        assertTrue(vm.engines.value.none { it.descriptor.name == VITS })
    }

    @Test
    fun withoutASpeedVerdictAGermanPhoneIsStillOfferedPocketGerman() = runTest {
        val vm = newViewModel(languages = listOf(Locale.GERMANY))
        vm.probeDone.first { it }

        assertEquals(POCKET_DE, vm.engines.value.first().descriptor.name)
        assertEquals(setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun aGermanPhonePastTheCapStillGetsPocketGermanTicked() = runTest {
        // The APK has no voice (#112): the language's engine must be ticked
        // even when the phone check is too slow to give a speed verdict.
        val vm = newViewModel(speedGuesses = true, deviceProbe = NeverAnswers(), languages = listOf(Locale.GERMANY))

        advanceTimeBy(PROBE_WAIT_MS + 1)

        assertTrue(vm.probeDone.value)
        assertEquals(setOf(POCKET_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun theRecommendedDownloadCanBeUnticked() = runTest {
        val vm = newViewModel()
        vm.probeDone.first { it }
        assertTrue(vm.selectedEngineIds.value.contains(POCKET))

        vm.toggle(POCKET)

        assertFalse(vm.selectedEngineIds.value.contains(POCKET))
    }

    private fun List<EngineCardState>.direct() = filter { !it.isMore }.map { it.descriptor.name }

    private fun List<EngineCardState>.behindShowMore() = filter { it.isMore }.map { it.descriptor.name }

    private fun assertStaticList(vm: OnboardingViewModel) {
        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertEquals(OTHER_CARDS, vm.engines.value.behindShowMore())
        assertEquals(listOf(POCKET), vm.engines.value.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    // -- Skip, with or without a voice (#145) ------------------------------

    @Test
    fun aFreshInstallSkipsTheDownloadsAndFinishesSetupWithoutAVoice() = runTest {
        // Offline at first launch: nothing on disk, nothing downloaded.
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(installer = installer, settings = settings, aliasDao = aliasDao)
        vm.next()
        vm.probeDone.first { it }
        assertTrue("a new user is offered Skip (#145), unlike an upgrader (#287)", vm.offersSkip.value)

        vm.skipEngineInstall()

        assertEquals("past the empty voice step", OnboardingStep.BackgroundUnrestricted, vm.step.value)
        assertTrue(vm.withoutVoice.value)
        vm.advancePastBackground()
        vm.advancePastNotifications()
        assertEquals(OnboardingStep.SystemDefault, vm.step.value)

        assertTrue("finish() completes without an alias", vm.finish())
        assertEquals(true, settings.onboarded.first())
        assertEquals("no primary without a voice", emptyMap<String, String>(), settings.pointers.value.byLanguage.orEmpty())
        assertTrue(installer.installCalls.isEmpty())
        assertTrue(aliasDao.upsertedAliases.isEmpty())
    }

    @Test
    fun anEngineAlreadyOnDiskSkipsToTheVoiceStep() = runTest {
        val vm = newViewModel(installer = POCKET_ON_DISK)
        vm.next()

        vm.skipEngineInstall()

        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)
        assertFalse(vm.withoutVoice.value)
        assertFalse("finishing still needs an alias", vm.finish())
    }

    @Test
    fun backAfterSkippingReturnsToTheEnginesAndNeedsAVoiceAgain() = runTest {
        val vm = newViewModel()
        vm.next()
        vm.skipEngineInstall()

        vm.back()

        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertFalse(vm.withoutVoice.value)
        assertFalse(vm.finish())
    }

    @Test
    fun aDoubleTappedSkipStillLeavesOneWayBack() = runTest {
        val disk = CompletableDeferred<Unit>()
        val vm = newViewModel(installer = SlowDiskInstaller(disk))
        vm.next()

        vm.skipEngineInstall()
        vm.skipEngineInstall()
        disk.complete(Unit)
        advanceUntilIdle()

        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        vm.back()
        assertEquals(OnboardingStep.EnginePick, vm.step.value)
        assertFalse(vm.withoutVoice.value)
    }

    @Test
    fun backWhileSkipChecksTheDiskWins() = runTest {
        val disk = CompletableDeferred<Unit>()
        val vm = newViewModel(installer = SlowDiskInstaller(disk))
        vm.next()

        vm.skipEngineInstall()
        vm.back()
        disk.complete(Unit)
        advanceUntilIdle()

        assertEquals(OnboardingStep.Welcome, vm.step.value)
        assertFalse(vm.withoutVoice.value)
    }

    @Test
    fun whenEveryDownloadFailedTheVoiceStepSkipsOnWithoutAVoice() = runTest {
        val vm = newViewModel(installer = RecordingInstaller(behaviour = { Result.failure(java.io.IOException("offline")) }))
        vm.next()
        vm.installSelected()
        vm.next()
        vm.prepareVoiceStep()
        assertEquals(emptyList<VoiceGroup>(), vm.voiceGroups.first { it != null })

        vm.continueWithoutVoice()

        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        assertTrue(vm.finish())
        // Back leads to the voice step it left, and Retry behind it.
        vm.back()
        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)
        assertFalse(vm.withoutVoice.value)
    }

    // -- Cancel on a download (#346 q15) --------------------------------------

    @Test
    fun cancellingTheOnlyDownload_cancelsIt_andGoesBackToTheEnginePicker() = runTest {
        val download = CompletableDeferred<Result<Unit>>()
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) }, waitFor = download)
        val vm = newViewModel(installer = installer)
        vm.next()
        vm.installSelected()

        vm.cancelInstall(POCKET)
        advanceUntilIdle()

        assertEquals(listOf(POCKET), installer.cancelCalls)
        assertFalse("the cancelled engine is no longer picked", POCKET in vm.selectedEngineIds.value)
        assertEquals("pick again or Skip", OnboardingStep.EnginePick, vm.step.value)
    }

    /** Review of #346: a Cancel while the disk is still checked was lost, and the download ran on. */
    @Test
    fun cancellingWhileTheDiskIsChecked_neverStartsTheDownload() = runTest {
        val disk = CompletableDeferred<Unit>()
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) }, verifyWaits = disk)
        val vm = newViewModel(installer = installer)
        vm.next()
        vm.installSelected()

        vm.cancelInstall(POCKET)
        disk.complete(Unit)
        advanceUntilIdle()

        assertTrue("no download after a cancel", installer.installCalls.isEmpty())
        assertEquals(OnboardingStep.EnginePick, vm.step.value)
    }

    @Test
    fun cancellingOneOfTwoDownloads_keepsTheOtherOnTheProgressStep() = runTest {
        val download = CompletableDeferred<Result<Unit>>()
        val installer = RecordingInstaller(
            behaviour = { Result.success(Unit) },
            waits = mapOf(POCKET to download, POCKET_DE to CompletableDeferred()),
        )
        val vm = newViewModel(installer = installer)
        vm.next()
        vm.toggle(POCKET_DE)
        vm.installSelected()

        vm.cancelInstall(POCKET_DE)
        advanceUntilIdle()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
        download.complete(Result.success(Unit))
        advanceUntilIdle()
        val rows = vm.selectedEngineIds.value.map { vm.installStates.value[it] }
        assertTrue("Continue goes on once the one left is done", installingCanContinue(rows, needsAnInstall = false))
    }

    // -- system Back mirrors vm.back() (#148) --------------------------------

    @Test
    fun backDuringADownloadStaysOnTheProgressStep() = runTest {
        val download = CompletableDeferred<Result<Unit>>()
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) }, waitFor = download)
        val vm = newViewModel(installer = installer)
        vm.next()
        vm.installSelected()

        vm.back()

        assertEquals("the step has no Back while it downloads", OnboardingStep.Installing, vm.step.value)
        download.complete(Result.failure(java.io.IOException("offline")))
        advanceUntilIdle()
        vm.back()
        assertEquals(OnboardingStep.EnginePick, vm.step.value)
    }

    @Test
    fun backWalksEveryStepToTheStart() = runTest {
        val vm = newViewModel(installer = POCKET_ON_DISK)
        vm.next()
        vm.installSelected()
        vm.next()
        vm.prepareVoiceStep()
        vm.selectedVoice.first { it != null }
        vm.useVoice()
        vm.advancePastBackground()
        vm.advancePastNotifications()
        assertEquals(OnboardingStep.SystemDefault, vm.step.value)

        val walked = List(7) { vm.back(); vm.step.value }

        assertEquals(
            listOf(
                OnboardingStep.NotificationPermission,
                OnboardingStep.BackgroundUnrestricted,
                OnboardingStep.ChooseVoice,
                OnboardingStep.Installing,
                OnboardingStep.EnginePick,
                OnboardingStep.Welcome,
                OnboardingStep.Welcome,
            ),
            walked,
        )
    }

    @Test
    fun backFromTheLastStepSkipsANotificationStepThatIsNotAsked() = runTest {
        // Android 12 and below: the notification step moves straight on, so
        // Back onto it would bounce straight back.
        val vm = newViewModel(asksNotifications = false)
        vm.next()
        vm.skipEngineInstall()
        vm.advancePastBackground()
        vm.advancePastNotifications()

        vm.back()

        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
    }

    @Test
    fun backFromAVoiceStepReachedBySkipReturnsToTheEngines() = runTest {
        // Nothing was downloaded, so the progress step would list rows that
        // never start, with Continue off and no Back.
        val vm = newViewModel(installer = POCKET_ON_DISK)
        vm.next()
        vm.skipEngineInstall()
        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)

        vm.back()

        assertEquals(OnboardingStep.EnginePick, vm.step.value)
    }

    // -- no speed guesses while SpeedGuess is off (#145) --------------------

    @Test
    fun withGuessesOffSetupNeitherWaitsOnTheProbeNorWarns() = runTest {
        var probed = 0
        val vm = newViewModel(
            deviceProbe = object : DeviceProbeSource {
                override suspend fun probe(): DeviceProbe {
                    probed++
                    return DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)
                }
            },
        )

        vm.probeDone.first { it }

        assertEquals("no phone check runs", 0, probed)
        assertNull(vm.recommendation.value?.speed)
        assertTrue("no May be slow anywhere", vm.engines.value.none { it.mayBeSlow })
        assertTrue(vm.engines.value.none { it.fit == EngineFit.MAY_BE_SLOW })
        assertStaticList(vm)
    }

    @Test
    fun withGuessesOffLanguagesStillDecide() = runTest {
        // English takes the static pick (English Pocket); the speed model isn't asked.
        val vm = newViewModel(deviceProbe = FakeDeviceProbe(FAST_PHONE), languages = listOf(Locale.GERMANY, Locale.US))
        vm.probeDone.first { it }

        assertEquals(listOf(POCKET_DE, POCKET), vm.engines.value.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(POCKET_DE, POCKET), vm.selectedEngineIds.value)

        val japanese = newViewModel(
            deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)),
            languages = listOf(Locale.JAPAN),
        )
        japanese.probeDone.first { it }
        val pocketJa = japanese.engines.value.first()
        assertEquals(POCKET_JA, pocketJa.descriptor.name)
        assertTrue(pocketJa.showsRecommended)
        assertFalse("no slow warning on a guess", pocketJa.mayBeSlow)
    }

    // -- voice step: only what can actually speak ---------------------------

    @Test
    fun theVoiceStepListsOnlyInstalledEngines() = runTest {
        val vm = newViewModel(
            installer = DiskInstaller(engines = setOf(POCKET_DE, VITS), packs = setOf(HIDDEN_PACK)),
            voices = PocketVoiceCatalog.voices + PocketLanguages.GERMAN.voices + VitsVoiceCatalog.voices,
        )

        vm.prepareVoiceStep()

        assertEquals(
            "Catalog order, installed engines only — no English Pocket, nor VITS with only hidden Chaowen (#264)",
            listOf(POCKET_DE),
            vm.voiceGroups.first { it != null }!!.map { it.engine.name },
        )
    }

    @Test
    fun vitsVoicesSkipUnreleasedAndHiddenPacks() = runTest {
        // The hidden (#264) and an unreleased pack are on disk. Production never
        // flips VoiceMeta.isInstalled, so the old isInstalled filter fell back to
        // all seeded VITS rows. Neither pack's voices are offered, so neither is VITS.
        val vm = newViewModel(
            installer = DiskInstaller(
                engines = setOf(POCKET, VITS),
                packs = setOf(HIDDEN_PACK, UNRELEASED_PACK),
            ),
            voices = PocketVoiceCatalog.voices + VitsVoiceCatalog.voices,
        )
        vm.prepareVoiceStep()

        assertTrue(vm.voiceGroups.first { it != null }!!.none { it.engine.name == VITS })
    }

    // -- helpers ----------------------------------------------------------

    // -- upgrader mode (#268) --------------------------------------------------

    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")

    /** A 1.3.x user's alias, named after its voice as 1.3.x setup named it, now on [voiceId] (#269's default voice). */
    private fun upgraderAlias(name: String, voiceId: String) = alias(name).copy(voiceId = voiceId, speed = 1.3f)

    /** Start upgrader mode with [missing], wait for the phone check, install the ticked engines. */
    private suspend fun OnboardingViewModel.upgradeAndInstall(missing: Set<OnboardingStep>, onComplete: () -> Unit) {
        startUpgrade(missing, onComplete)
        probeDone.first { it }
        installSelected()
        awaitDownloadsSettled()
    }

    private suspend fun OnboardingViewModel.awaitDownloadsSettled() = installStates.first { states ->
        states.isNotEmpty() && states.values.all { it is InstallState.Installed || it is InstallState.Failed }
    }

    @Test
    fun anUpgraderGoesFromTheDownloadsToTheEndWithNoVoiceStepAndTheirAliasesUntouched() = runTest {
        // #290 (Max, 2026-11-29): no voice pick in the upgrade; aliases keep the
        // default voices the update gave them, and "Update completed" means done.
        val settings = FakeSettings(initialId = kathleen, initialOnboarded = true)
        settings.setOldPrimary("id-Mary")
        settings.addRetiredVoiceMoves(listOf(app.marmalade.tts.data.RetiredVoiceMove("Mary", "a:mary", kathleen)))
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Mary", kathleen)))
        val vm = newViewModel(settings = settings, aliasDao = aliasDao)
        var completed = 0

        vm.startUpgrade(emptySet(), onComplete = { completed++ })
        assertEquals("the intro stands in for Welcome", OnboardingStep.EnginePick, vm.step.value)
        vm.probeDone.first { it }
        vm.installSelected()
        vm.awaitDownloadsSettled()
        assertTrue(vm.installStates.value.values.all { it is InstallState.Installed })
        assertEquals("not done before the downloads lead on", 0, completed)

        vm.next()
        vm.next() // a double tap on Continue

        assertTrue(vm.upgradeComplete.first { it })
        assertEquals("never the voice step", OnboardingStep.Installing, vm.step.value)
        assertEquals("the intro's flag clears at Update completed, once", 1, completed)
        assertTrue(
            "the voices-changed card's record goes with it, even if Next is never tapped",
            settings.retiredVoiceMoves.first().isEmpty(),
        )
        assertTrue("no alias written", aliasDao.upsertedAliases.isEmpty())
        assertEquals("the default voice the update gave stays", kathleen, settings.defaultVoiceId.first())
        assertEquals("id-Mary", settings.pointers.value.legacyId ?: settings.pointers.value.byLanguage?.get("en"))
        assertEquals(true, settings.onboarded.first())
    }

    @Test
    fun anUpgraderSeesOnlyTheMissingPermissionStepAndItsFinishEndsTheUpgrade() = runTest {
        val settings = FakeSettings(initialId = kathleen, initialOnboarded = true)
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen)))
        val vm = newViewModel(settings = settings, aliasDao = aliasDao)
        var completed = 0
        vm.upgradeAndInstall(setOf(OnboardingStep.SystemDefault), onComplete = { completed++ })

        vm.next()
        assertEquals("straight from the downloads", OnboardingStep.SystemDefault, vm.step.value)
        assertFalse(vm.upgradeComplete.value)
        vm.back()
        assertEquals("Back skips the steps it didn't show, to the downloads", OnboardingStep.Installing, vm.step.value)
        vm.next()
        assertEquals(OnboardingStep.SystemDefault, vm.step.value)
        assertEquals("not done on a permission step", 0, completed)

        assertFalse("the host waits for upgradeComplete", vm.finishSetup())
        assertTrue(vm.upgradeComplete.first { it })
        assertEquals(1, completed)
        assertTrue(aliasDao.upsertedAliases.isEmpty())
    }

    @Test
    fun anUpgraderMissingBatteryAndNotificationsSeesBothInOrder() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen)))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.upgradeAndInstall(setOf(OnboardingStep.BackgroundUnrestricted, OnboardingStep.NotificationPermission), onComplete = {})

        vm.next()
        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        vm.advancePastBackground()
        assertEquals(OnboardingStep.NotificationPermission, vm.step.value)
        vm.back()
        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        vm.advancePastBackground()
        vm.advancePastNotifications()
        assertTrue("no system-voice step: Marmalade already is", vm.upgradeComplete.first { it })
    }

    @Test
    fun anUpgraderWithNoAliasFinishesWithoutOne() = runTest {
        // Before #290 their voice pick made one; now setup writes no alias at all.
        val settings = FakeSettings(initialId = kathleen, initialOnboarded = true)
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(settings = settings, aliasDao = aliasDao)
        vm.upgradeAndInstall(emptySet(), onComplete = {})

        vm.next()

        assertTrue(vm.upgradeComplete.first { it })
        assertTrue(aliasDao.upsertedAliases.isEmpty())
        assertEquals(emptyMap<String, String>(), settings.pointers.value.byLanguage.orEmpty())
        assertEquals(kathleen, settings.defaultVoiceId.first())
    }

    // -- q27 (Max, 2026-12-06): no system-engine step for a screen-reader user
    // without an on-device voice. Marmalade as the system engine with nothing
    // to speak with would leave their screen reader silent.

    /** A new user's setup with a voice used on the voice step, up to the step after notifications. */
    private suspend fun OnboardingViewModel.setupWithAVoice() {
        next()
        installSelected()
        next()
        prepareVoiceStep()
        selectedVoice.first { it != null }
        useVoice()
        step.first { it == OnboardingStep.BackgroundUnrestricted }
        advancePastBackground()
        advancePastNotifications()
    }

    /** A new user's setup with the downloads skipped (nothing on disk), up to the step after notifications. */
    private suspend fun OnboardingViewModel.setupWithoutAVoice() {
        next()
        probeDone.first { it }
        skipEngineInstall()
        step.first { it == OnboardingStep.BackgroundUnrestricted }
        advancePastBackground()
        advancePastNotifications()
    }

    @Test
    fun withoutAScreenReaderTheSystemEngineStepShowsWithOrWithoutAVoice() = runTest {
        // Max's q3 (2026-12-05) stands: someone may add a cloud voice right after setup.
        val noVoice = newViewModel(screenReaderOn = { false })
        noVoice.setupWithoutAVoice()
        assertEquals(OnboardingStep.SystemDefault, noVoice.step.value)
        assertFalse(noVoice.setupDone.value)

        val voice = newViewModel(installer = POCKET_ON_DISK, screenReaderOn = { false })
        voice.setupWithAVoice()
        assertEquals(OnboardingStep.SystemDefault, voice.step.value)
        assertFalse(voice.setupDone.value)
    }

    @Test
    fun aScreenReaderUserWithAnOnDeviceVoiceSeesTheSystemEngineStep() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val vm = newViewModel(installer = POCKET_ON_DISK, settings = settings, screenReaderOn = { true })

        vm.setupWithAVoice()

        assertEquals(OnboardingStep.SystemDefault, vm.step.first { it == OnboardingStep.SystemDefault })
        assertFalse(vm.setupDone.value)
        assertEquals("not finished until its Finish", false, settings.onboarded.first())
    }

    @Test
    fun aScreenReaderUserWithNoVoiceSkipsTheSystemEngineStepAndSetupEnds() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = false)
        val vm = newViewModel(settings = settings, screenReaderOn = { true })

        vm.setupWithoutAVoice()

        assertTrue("the host leaves setup", vm.setupDone.first { it })
        assertEquals("never the system-engine step", OnboardingStep.NotificationPermission, vm.step.value)
        assertTrue(vm.withoutVoice.value)
        assertEquals(true, settings.onboarded.first())
    }

    @Test
    fun aCloudVoiceIsNoOnDeviceVoice() = runTest {
        // A cloud voice's row (even one marked installed) and nothing on disk.
        val cloud = VoiceMeta(
            id = app.marmalade.tts.data.CloudApiVoiceCatalog.voiceId("openai", "tts-1", "alloy"),
            engine = app.marmalade.tts.data.CloudApiVoiceCatalog.ENGINE,
            displayName = "alloy",
            languageCode = "en-US",
            sampleRate = 24_000,
            gender = null,
            isInstalled = true,
        )
        val vm = newViewModel(voices = PocketVoiceCatalog.voices + cloud, screenReaderOn = { true })

        vm.setupWithoutAVoice()

        assertTrue(vm.setupDone.first { it })
    }

    @Test
    fun theScreenReaderIsCheckedWhenTheStepWouldShow() = runTest {
        // TalkBack turned on mid-setup counts.
        var screenReader = false
        val vm = newViewModel(screenReaderOn = { screenReader })
        vm.next()
        vm.probeDone.first { it }
        vm.skipEngineInstall()
        vm.step.first { it == OnboardingStep.BackgroundUnrestricted }
        vm.advancePastBackground()

        screenReader = true
        vm.advancePastNotifications()

        assertTrue(vm.setupDone.first { it })
    }

    @Test
    fun aScreenReaderUpgraderWithNoOnDeviceVoiceEndsWithoutTheSystemEngineStep() = runTest {
        // The upgrade flow has the same step (when Marmalade isn't the system
        // engine yet) and the same rule. Its downloads lead on only once the new
        // engine installed (#287), so in practice an upgrader has a voice; this
        // fake installer reports success with nothing on disk.
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen)))
        val vm = newViewModel(aliasDao = aliasDao, screenReaderOn = { true })
        vm.upgradeAndInstall(setOf(OnboardingStep.SystemDefault), onComplete = {})

        vm.next()

        assertTrue(vm.upgradeComplete.first { it })
        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertFalse("an upgrader ends through upgradeComplete", vm.setupDone.value)
    }

    @Test
    fun aScreenReaderUpgraderWithAnOnDeviceVoiceSeesTheSystemEngineStep() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen)))
        val vm = newViewModel(installer = POCKET_ON_DISK, aliasDao = aliasDao, screenReaderOn = { true })
        vm.startUpgrade(setOf(OnboardingStep.SystemDefault), onComplete = {})
        vm.probeDone.first { it }
        vm.installSelected()
        vm.awaitDownloadsSettled()

        vm.next()

        assertEquals(OnboardingStep.SystemDefault, vm.step.first { it == OnboardingStep.SystemDefault })
        assertFalse(vm.upgradeComplete.value)
    }

    // #308: the ViewModel is activity-scoped, so setup's Room subscriptions
    // must end with setup rather than run as long as the app is open.
    @Test
    fun setupsAliasSubscriptionEndsWhenSetupIsDone() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("alba")))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliasCreated.first { it }
        assertEquals(1, aliasDao.subscribers)

        assertTrue(vm.finish())
        advanceUntilIdle()

        assertEquals(0, aliasDao.subscribers)
    }

    @Test
    fun anUpgradersAliasSubscriptionEndsAtUpdateCompleted() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen)))
        val vm = newViewModel(installer = RecordingInstaller(behaviour = { Result.success(Unit) }), aliasDao = aliasDao)
        vm.aliasCreated.first { it }
        vm.upgradeAndInstall(emptySet(), onComplete = {})
        vm.next()
        vm.upgradeComplete.first { it }
        advanceUntilIdle()

        assertEquals(0, aliasDao.subscribers)
    }

    // #308 L15: UpgradeFlow shows setup only once `upgrading`, so a ViewModel
    // rebuilt after process death must never be upgrading while still on Welcome.
    @Test
    fun upgradingTurnsOnOnlyOnceTheEngineStepIsThere() = runTest {
        val vm = newViewModel(aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen))))
        assertEquals(OnboardingStep.Welcome, vm.step.value)
        val stepsSeen = mutableListOf<OnboardingStep>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.upgrading.collect { if (it) stepsSeen += vm.step.value }
        }

        vm.startUpgrade(emptySet(), onComplete = {})

        assertEquals(listOf(OnboardingStep.EnginePick), stepsSeen)
    }

    // #287 (Max, 2026-11-29): an upgrader can't skip installing the new engine.

    @Test
    fun anUpgraderIsNotOfferedSkipAndSkippingTheDownloadsDoesNothing() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer, aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen))))
        assertTrue(vm.offersSkip.value)
        assertFalse(vm.upgrading.value)
        var completed = false
        vm.startUpgrade(emptySet(), onComplete = { completed = true })
        assertFalse(vm.offersSkip.value)
        assertTrue(vm.upgrading.value)

        vm.skipEngineInstall()
        vm.continueWithoutVoice()
        advanceUntilIdle()

        assertEquals("still on the engine step", OnboardingStep.EnginePick, vm.step.value)
        assertFalse(vm.withoutVoice.value)
        assertFalse(vm.upgradeComplete.value)
        assertFalse(completed)
        assertTrue(installer.installCalls.isEmpty())
    }

    @Test
    fun anUpgraderWhoseDownloadsAllFailedCanOnlyRetryOrGoBack() = runTest {
        // Offline: every download fails. Continue leads nowhere (the screen keeps
        // it off) and Skip does nothing; Retry, or Back to the engine step.
        var result: Result<Unit> = Result.failure(java.io.IOException("offline"))
        val vm = newViewModel(
            installer = RecordingInstaller(behaviour = { result }),
            aliasDao = FakeAliasDao(initial = listOf(upgraderAlias("Reading", kathleen))),
        )
        var completed = false
        vm.upgradeAndInstall(emptySet(), onComplete = { completed = true })
        assertTrue(vm.installStates.value.values.all { it is InstallState.Failed })

        vm.next()
        vm.continueWithoutVoice()
        advanceUntilIdle()
        assertEquals(OnboardingStep.Installing, vm.step.value)
        assertFalse(vm.upgradeComplete.value)
        assertFalse("the intro stays due", completed)

        // Retry, back online: now it leads on.
        result = Result.success(Unit)
        vm.installStates.value.keys.forEach { vm.retry(it) }
        vm.installStates.first { states -> states.values.all { it is InstallState.Installed } }
        vm.back()
        assertEquals("Back to the engine step, whose Back is the intro", OnboardingStep.EnginePick, vm.step.value)
        vm.installSelected()
        vm.awaitDownloadsSettled()
        vm.next()
        assertTrue(vm.upgradeComplete.first { it })
        assertTrue(completed)
    }

    @Test
    fun aFreshInstallStillGetsTheVoiceStepAfterTheDownloads() = runTest {
        val vm = newViewModel()
        assertFalse(vm.upgrading.value)
        vm.next()
        vm.probeDone.first { it }
        vm.installSelected()
        vm.awaitDownloadsSettled()

        vm.next()

        assertEquals(OnboardingStep.ChooseVoice, vm.step.value)
        assertFalse(vm.upgradeComplete.value)
    }

    @Test
    fun theProgressStepsContinueNeedsAnInstalledEngineOnlyForAnUpgrader() {
        val installed = InstallState.Installed
        val failed = InstallState.Failed.from(java.io.IOException("offline"), "")
        val downloading = InstallState.Downloading(1L, 2L, "")
        // A new user (#145): on once everything settled, failed or not, or nothing was picked.
        assertTrue(installingCanContinue(emptyList(), needsAnInstall = false))
        assertTrue(installingCanContinue(listOf(failed), needsAnInstall = false))
        assertFalse(installingCanContinue(listOf(installed, downloading), needsAnInstall = false))
        // An upgrader (#287, #290): one engine installed, and nothing still running.
        assertFalse(installingCanContinue(emptyList(), needsAnInstall = true))
        assertFalse(installingCanContinue(listOf(failed, failed), needsAnInstall = true))
        assertFalse(installingCanContinue(listOf(installed, downloading), needsAnInstall = true))
        assertFalse(installingCanContinue(listOf(installed, null), needsAnInstall = true))
        assertTrue(installingCanContinue(listOf(installed, failed), needsAnInstall = true))
    }

    private fun newViewModel(
        installer: EngineInstaller = RecordingInstaller(behaviour = { Result.success(Unit) }),
        settings: FakeSettings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = false,
        ),
        aliasDao: FakeAliasDao = FakeAliasDao(),
        deviceProbe: DeviceProbeSource = FakeDeviceProbe(DeviceProbe(null, null)),
        voices: List<VoiceMeta> = PocketVoiceCatalog.voices,
        player: RecordingPlayer = RecordingPlayer(),
        phone: Locale = Locale.US,
        languages: List<Locale> = listOf(phone),
        /** "Languages you speak" as it changes; [languages] alone when null. */
        languageFlow: Flow<List<Locale>>? = null,
        /** Off as shipped ([app.marmalade.tts.perf.SpeedGuess]); the speed-verdict tests turn it on. */
        speedGuesses: Boolean = false,
        asksNotifications: Boolean = true,
        emptyVoiceCheck: EmptyVoiceCheck = EmptyVoiceCheck.NONE,
        screenReaderOn: () -> Boolean = { false },
    ): OnboardingViewModel {
        val voiceDao = FakeDao(voices = voices)
        return OnboardingViewModel(
            installer, settings, aliasDao, voiceDao, deviceProbe, player, speedGuesses, asksNotifications,
            languageFlow ?: flowOf(languages),
            fakePrimaryAliases(settings, aliasDao, works = { emptyVoiceCheck.of(it) == null }),
            fakeEngineAliases(aliasDao, voiceDao, works = { emptyVoiceCheck.of(it) == null }, languages = languages),
            screenReaderOn,
        )
    }

    private fun alias(name: String) = VoiceAlias(
        name = name,
        id = "id-$name",
        engine = POCKET,
        voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed = 1.0f,
        effectPreset = EffectPreset.NONE.name,
        createdAt = 0L,
    )

    private companion object {
        /** Renders Pocket comfortably (twice the Pixel 6a reference). */
        val FAST_PHONE = DeviceProbe(measuredKittenRtf = 0.13, computeScore = 20.0)

        const val POCKET = PocketVoiceCatalog.ENGINE
        val POCKET_DE = PocketLanguages.GERMAN.engine
        val POCKET_JA = PocketLanguages.JAPANESE.engine
        const val VITS = VoicePackCatalog.VITS_MARMALADE_ENGINE

        /** The released pack, hidden with Chinese for now (#264): never offered, even on disk. */
        val HIDDEN_PACK: String = VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id

        /** A staged pack that ordinary users must not be offered. */
        val UNRELEASED_PACK: String = VoicePackCatalog.forEngine(VITS).first { !it.released }.id

        /**
         * The cards onboarding shows, in catalog order. Pocket ships on both
         * flavors since issue #29. Pocket's language engines (#68) follow
         * English Pocket, but not Pocket Hindi while Hindi is hidden (#264).
         * VITS Marmalade (user-visible since v1.1) came last; with Chaowen
         * hidden it has no released pack, so setup doesn't list it.
         */
        val CATALOG_CARDS: List<String> = listOf(POCKET) +
            (PocketLanguages.engineNames - PocketLanguages.HINDI.engine)

        /**
         * The cards an English-only phone is listed (#155): English Pocket
         * alone, the one English engine since #235 (Kitten left, and VITS's
         * released pack is Chinese since Jenny's went).
         */
        val ENGLISH_CARDS: List<String> = listOf(POCKET)

        /** Behind Show more on an English-only phone (Max, 2026-11-07): every other card, in catalog order. */
        val OTHER_CARDS: List<String> = CATALOG_CARDS - ENGLISH_CARDS.toSet()

        /** English Pocket on disk, nothing else. */
        val POCKET_ON_DISK: EngineInstaller
            get() = DiskInstaller(engines = setOf(POCKET), packs = emptySet())
    }
}

/** Canned [DeviceProbeSource] — the real one needs an ORT session + sysfs. */
internal class FakeDeviceProbe(private val result: DeviceProbe) : DeviceProbeSource {
    override suspend fun probe(): DeviceProbe = result
}

/** A probe still running: the check never finishes inside the test. */
private class NeverAnswers : DeviceProbeSource {
    override suspend fun probe(): DeviceProbe = awaitCancellation()
}

/**
 * Recording fake — extends `EngineInstaller` to satisfy the type, but
 * substitutes both [install] and [uninstall] with deterministic
 * record-and-return behaviour.
 *
 * Standing the real installer up needs an HTTP server (see
 * [app.marmalade.tts.install.EngineInstallerTest]); that's already
 * covered elsewhere.
 */
internal class RecordingInstaller(
    private val behaviour: () -> Result<Unit>,
    /** When set, every install waits for it and returns its result. */
    private val waitFor: CompletableDeferred<Result<Unit>>? = null,
    /** Per engine, in place of [waitFor]. */
    private val waits: Map<String, CompletableDeferred<Result<Unit>>> = emptyMap(),
    /** When set, the disk check waits for it. */
    private val verifyWaits: CompletableDeferred<Unit>? = null,
) : EngineInstaller(
    filesDir = { java.io.File("/tmp/onboarding-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    val installCalls = mutableListOf<String>()

    /** The language each engine was installed for (null: none, the default pack). */
    val installLanguages = mutableMapOf<String, String?>()
    val discardCalls = mutableListOf<String>()
    val cancelCalls = mutableListOf<String>()

    /** As the real one: the cancelled install returns [InstallCancelledException]. */
    override suspend fun cancelInstall(engineName: String) {
        cancelCalls += engineName
        (waits[engineName] ?: waitFor)?.complete(Result.failure(InstallCancelledException()))
    }

    override suspend fun discardDownload(engineName: String): Result<Unit> {
        discardCalls += engineName
        return Result.success(Unit)
    }

    // Nothing on disk in these tests — a fresh onboarding. Overridden (rather
    // than inheriting the base disk check) so it resolves synchronously on the
    // test dispatcher instead of hopping to Dispatchers.IO, which runInstall's
    // "skip if already installed" guard now calls before installing.
    override suspend fun verify(engineName: String): InstallState {
        verifyWaits?.await()
        return InstallState.NotInstalled
    }

    override suspend fun install(
        engineName: String,
        language: String?,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        installCalls += engineName
        installLanguages[engineName] = language
        return (waits[engineName] ?: waitFor)?.await() ?: behaviour()
    }
}

/** Nothing on disk, but the disk check waits for [disk]: a slow phone's Skip. */
internal class SlowDiskInstaller(private val disk: CompletableDeferred<Unit>) : EngineInstaller(
    filesDir = { java.io.File("/tmp/onboarding-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    override suspend fun verify(engineName: String): InstallState {
        disk.await()
        return InstallState.NotInstalled
    }

    override suspend fun verifyPack(packId: String): InstallState = InstallState.NotInstalled
}

/**
 * [EngineInstaller] reporting a fixed on-disk state: [engines] verify as
 * installed, and so do [packs] of a pack-based engine. Both overrides resolve
 * synchronously so the alias step's disk probe needs no real files.
 */
internal class DiskInstaller(
    private val engines: Set<String>,
    private val packs: Set<String>,
    /** On disk and speaking, with a newer download in the catalog. */
    private val outdated: Set<String> = emptySet(),
) : EngineInstaller(
    filesDir = { java.io.File("/tmp/onboarding-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    override suspend fun verify(engineName: String): InstallState =
        when (engineName) {
            in engines -> InstallState.Installed
            in outdated -> InstallState.Outdated(installedSha256 = "old", expectedSha256 = "new")
            else -> InstallState.NotInstalled
        }

    override suspend fun verifyPack(packId: String): InstallState =
        if (packId in packs) InstallState.Installed else InstallState.NotInstalled

    // A complete Pocket download when Pocket is on disk.
    override suspend fun pocketVoiceKeys(): Set<String> =
        if (PocketVoiceCatalog.ENGINE in engines) {
            PocketVoiceCatalog.voices.mapTo(HashSet()) { it.id.substringAfter(':') }
        } else {
            emptySet()
        }

    // The same for a Pocket language (#175).
    override suspend fun pocketLanguageVoiceKeys(engine: String): Set<String> =
        if (engine in engines) PocketLanguages.byEngine(engine)!!.voiceKeys.toSet() else emptySet()
}
