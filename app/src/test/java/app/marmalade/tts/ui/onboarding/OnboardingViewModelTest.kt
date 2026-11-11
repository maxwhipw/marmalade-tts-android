package app.marmalade.tts.ui.onboarding

import app.marmalade.tts.audio.EffectPreset
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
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
        assertFalse(vm.selectedEngineIds.value.contains(KOKORO))

        vm.toggle(KOKORO)
        assertTrue(vm.selectedEngineIds.value.contains(KOKORO))

        vm.toggle(KOKORO)
        assertFalse(vm.selectedEngineIds.value.contains(KOKORO))
    }

    @Test
    fun installSelectedDrivesInstallerAndLandsInstalledState() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer)

        vm.installSelected()

        assertEquals(OnboardingStep.Installing, vm.step.value)
        // Only the recommended engine (Kitten, with no speed verdict) is ticked.
        assertEquals(listOf("kitten-direct-v0_8"), installer.installCalls)
        assertEquals(InstallState.Installed, vm.installStates.value["kitten-direct-v0_8"])
    }

    @Test
    fun skipEngineInstallDownloadsNothing() = runTest {
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer)
        vm.toggle(KOKORO)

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

        val state = vm.installStates.value["kitten-direct-v0_8"]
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

        val state = vm.installStates.value[KITTEN] as InstallState.Failed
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

        vm.removeDownload(KITTEN)

        assertEquals(listOf(KITTEN), installer.discardCalls)
        // Still Failed, so Retry stays offered and Continue stays enabled —
        // flipping to NotInstalled would strand the Installing step.
        val state = vm.installStates.value[KITTEN] as InstallState.Failed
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
        // (kitten), so the running count grows by exactly one.
        vm.retry("kitten-direct-v0_8")
        assertEquals(2, installer.installCalls.size)
        assertEquals(InstallState.Installed, vm.installStates.value["kitten-direct-v0_8"])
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
            vm.installStates.first { it[KITTEN] is InstallState.Failed }
            val seen = mutableListOf<InstallState?>()
            backgroundScope.launch(Dispatchers.Unconfined) {
                vm.installStates.collect { seen += it[KITTEN] }
            }

            vm.retry(KITTEN)
            // The installer's own Downloading, mirrored onto the row: the retry is under way.
            vm.installStates.first { (it[KITTEN] as? InstallState.Downloading)?.totalBytes?.let { n -> n > 0 } == true }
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
            vm.retry(KITTEN)
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(10_000) {
                    vm.installStates.first { (it[KITTEN] as? InstallState.Downloading)?.totalBytes?.let { n -> n > 0 } == true }
                }
            }
            val row = vm.installStates.value[KITTEN]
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
    fun finishWithoutAliasIsBlocked() = runTest {
        // No aliases in the DB → finish() must refuse to flip onboarded.
        val settings = FakeSettings(
            initialId = "kitten-direct-v0_8:Bella",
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
    fun finishWithExistingAliasFlipsOnboardedAndAutoAssignsPrimary() = runTest {
        // Existing-alias edge case (sideloaded data): finish() should
        // flip onboarded *and* auto-promote the existing alias to primary
        // when no primary is set yet.
        val existing = VoiceAlias(
            name = "narrator",
            id = "id-test",
            engine = "kitten-direct-v0_8",
            voiceId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID,
            speed = 1.0f,
            effectPreset = EffectPreset.NONE.name,
            createdAt = 0L,
        )
        val settings = FakeSettings(
            initialId = "kitten-direct-v0_8:Bella",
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
            "id-test",
            settings.primaryAliasId.first(),
        )
    }

    // -- the voice step (#87) ------------------------------------------------

    @Test
    fun useVoiceSavesTheFirstAliasNamedAfterItsVoiceMarksPrimaryAndGoesToTheBatteryStep() = runTest {
        val settings = FakeSettings(
            initialId = "kitten-direct-v0_8:Bella",
            initialOnboarded = false,
        )
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(settings = settings, aliasDao = aliasDao, installer = KITTEN_ON_DISK)
        vm.prepareVoiceStep()

        vm.useVoice()

        val row = aliasDao.upsertedAliases.single()
        // Kitten's best-first order puts Rosie first; the alias takes her name.
        assertEquals("Rosie", row.name)
        assertEquals(KittenDirectVoiceCatalog.voiceId("Rosie"), row.voiceId)
        assertEquals(KITTEN, row.engine)
        assertEquals(1.0f, row.speed)
        assertEquals(EffectPreset.NONE.name, row.effectPreset)
        assertEquals(
            "The primary points at the created row's id, not its label",
            row.id,
            settings.primaryAliasId.first(),
        )
        // One path for everyone: the battery step, then notifications.
        // onboarded stays false until finish() on the final step.
        assertEquals(false, settings.onboarded.first())
        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.first())
        assertTrue("aliasCreated flips once the alias is saved", vm.aliasCreated.first { it })
        assertFalse(
            "Finish setup must not flash in while the step leaves",
            vm.aliasOnEntry.value,
        )
    }

    @Test
    fun aPickedVoiceIsTheOneSaved() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao, installer = KITTEN_ON_DISK)
        vm.prepareVoiceStep()

        vm.pickVoice(KittenDirectVoiceCatalog.voiceId("Leo"))
        assertEquals("Leo", vm.selectedVoice.first { it != null }!!.displayName)
        vm.useVoice()

        assertEquals("Leo", aliasDao.upsertedAliases.single().name)
    }

    @Test
    fun usingTheSameVoiceAgainEditsTheSameAlias() = runTest {
        // "Use Rosie" a second time (setup run again): one alias, not two.
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao, installer = KITTEN_ON_DISK)
        vm.prepareVoiceStep()

        vm.useVoice()
        vm.back()
        vm.useVoice()

        assertEquals(1, aliasDao.upsertedAliases.map { it.id }.distinct().size)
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
        val vm = newViewModel(installer = KITTEN_ON_DISK)
        assertNull("no empty state before the probe", vm.voiceGroups.value)

        vm.prepareVoiceStep()

        assertEquals(listOf(KITTEN), vm.voiceGroups.first { it != null }!!.map { it.engine.name })
    }

    @Test
    fun aSpanishPhoneLeadsWithAnInstalledEngineThatSpeaksSpanish() = runTest {
        // The phone check recommends Pocket (English only); Pocket Spanish
        // speaks Spanish, so it leads and its first voice is picked. Kokoro is
        // installed but no longer speaks Spanish (#171).
        val spanish = PocketLanguages.SPANISH.engine
        val vm = newViewModel(
            installer = DiskInstaller(engines = setOf(KITTEN, KOKORO, POCKET, spanish), packs = emptySet()),
            speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE),
            voices = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices + PocketVoiceCatalog.voices +
                PocketLanguages.SPANISH.voices,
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
            installer = DiskInstaller(engines = setOf(KITTEN, KOKORO, POCKET), packs = emptySet()),
            speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE),
            voices = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices + PocketVoiceCatalog.voices,
        )
        vm.recommendation.first { it != null }
        vm.prepareVoiceStep()

        val groups = vm.voiceGroups.first { it != null }!!
        assertEquals(listOf(POCKET, KITTEN, KOKORO), groups.map { it.engine.name })
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, vm.selectedVoice.value?.id)
    }

    @Test
    fun aSampleStopsWhenTheVoiceIsUsed() = runTest {
        val player = RecordingPlayer().apply { holdUntilCancel = true }
        val vm = newViewModel(installer = KITTEN_ON_DISK, player = player)
        vm.prepareVoiceStep()
        val leo = KittenDirectVoiceCatalog.voices.first { it.displayName == "Leo" }

        vm.togglePreview(leo, "Hello, I'm Leo.")
        assertEquals(PreviewState.Playing(leo.id), vm.previewState.value)
        assertEquals("hearing a voice doesn't pick it", "Rosie", vm.selectedVoice.value?.displayName)

        vm.useVoice()

        assertEquals(PreviewState.Idle, vm.previewState.value)
        assertEquals(leo.id, player.calls.single().voiceId)
    }

    @Test
    fun finishSetupWithAnAliasAlreadySavedMovesOnWithoutAnother() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator")))
        val vm = newViewModel(aliasDao = aliasDao, installer = KITTEN_ON_DISK)
        vm.aliasCreated.first { it }
        vm.prepareVoiceStep()

        assertTrue("the step offers Finish setup", vm.aliasOnEntry.value)
        assertTrue(vm.skipVoiceStep())

        assertEquals(OnboardingStep.BackgroundUnrestricted, vm.step.value)
        assertTrue(aliasDao.upsertedAliases.isEmpty())
    }

    // -- device-driven card labels; the Recommended card first (#63) ------

    @Test
    fun cardsStartInCatalogOrderWhileTheProbeIsPending() = runTest {
        // Catalog order (Kitten, Kokoro, Pocket) with the static
        // isRecommended flag is what the step shows before the probe lands:
        // the flagged card is Kitten, already first.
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
        assertEquals(EngineFit.FINE, cards.first { it.descriptor.name == KITTEN }.fit)
    }

    @Test
    fun slowDeviceKeepsKittenFirstAndWarnsOnTheHeavyEngines() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = FakeDeviceProbe(
                DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0),
            ),
        )

        val cards = vm.engines.first { cards -> cards.any { it.fit != null } }

        // Kitten is both recommended and first in the catalog: nothing moves.
        assertEquals(ENGLISH_CARDS, cards.direct())
        assertEquals(listOf(KITTEN), cards.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(EngineFit.RECOMMENDED, cards.first { it.descriptor.name == KITTEN }.fit)
        assertEquals(EngineFit.MAY_BE_SLOW, cards.first { it.descriptor.name == KOKORO }.fit)
        assertEquals(EngineFit.MAY_BE_SLOW, cards.first { it.descriptor.name == POCKET }.fit)
    }

    @Test
    fun fastDevicePreTicksPocket() = runTest {
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE))
        vm.recommendation.first { it != null }

        // #63 follow-up: the recommended download is ticked, and only it.
        assertEquals(setOf(POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun slowDevicePreTicksOnlyKitten() = runTest {
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)),
        )
        vm.recommendation.first { it != null }

        assertEquals(setOf(KITTEN), vm.selectedEngineIds.value)
    }

    @Test
    fun aToggleBeforeTheVerdictKeepsTheUsersSelection() = runTest {
        val probe = CompletableDeferred<DeviceProbe>()
        val vm = newViewModel(
            speedGuesses = true, deviceProbe = object : DeviceProbeSource {
                override suspend fun probe(): DeviceProbe = probe.await()
            },
        )

        vm.toggle(KOKORO)
        probe.complete(FAST_PHONE)
        vm.recommendation.first { it != null }

        assertEquals(setOf(KOKORO), vm.selectedEngineIds.value)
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
        // relabels (the screen scrolls to the top) but ticks nothing.
        probe.complete(FAST_PHONE)
        vm.recommendation.first { it?.speed != null }
        assertEquals(POCKET, vm.engines.value.first().descriptor.name)
        assertEquals(setOf(KITTEN), vm.selectedEngineIds.value)
    }

    // -- the user's languages first (#99) -----------------------------------

    @Test
    fun aGermanAndEnglishPhoneIsOfferedKokoroGermanAndPocketTicked() = runTest {
        // Kokoro German while #99's decision 1 is open (PocketLanguages.PREFERRED_ENGINE).
        val vm = newViewModel(speedGuesses = true, deviceProbe = FakeDeviceProbe(FAST_PHONE), languages = listOf(Locale.GERMANY, Locale.US))
        vm.probeDone.first { it }

        val cards = vm.engines.value
        // The picks, then the rest for German and English; the other
        // languages' engines behind Show more (#155).
        val german = listOf(KOKORO_DE, POCKET, KITTEN, POCKET_DE, VITS)
        assertEquals(german, cards.direct())
        assertEquals(CATALOG_CARDS - german.toSet(), cards.behindShowMore())
        assertEquals(listOf(KOKORO_DE, POCKET), cards.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(KOKORO_DE, POCKET), vm.selectedEngineIds.value)
    }

    // -- "Languages you speak" (#155) ----------------------------------------

    @Test
    fun anEnglishPhoneHasTheGermanEnginesBehindShowMore() = runTest {
        val vm = newViewModel()
        vm.probeDone.first { it }

        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertEquals(OTHER_CARDS, vm.engines.value.behindShowMore())
        assertTrue(KOKORO_DE in vm.engines.value.behindShowMore())
        assertEquals(listOf(Locale.US), vm.userLanguages.value)
    }

    @Test
    fun addingGermanListsAndTicksItsEnginesAndRemovingItPutsThemBack() = runTest {
        val languages = MutableStateFlow(listOf(Locale.US))
        val vm = newViewModel(languageFlow = languages)
        vm.probeDone.first { it }
        vm.toggle(POCKET) // the user's own tick survives the change

        languages.value = listOf(Locale.US, Locale.GERMAN)

        assertEquals(listOf(Locale.US, Locale.GERMAN), vm.userLanguages.value)
        assertEquals(listOf(KITTEN, KOKORO_DE, POCKET, POCKET_DE, VITS), vm.engines.value.direct())
        assertEquals("German's pick is ticked", setOf(KITTEN, POCKET, KOKORO_DE), vm.selectedEngineIds.value)

        languages.value = listOf(Locale.US)

        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertTrue(KOKORO_DE in vm.engines.value.behindShowMore())
        assertEquals("nothing behind Show more stays ticked", setOf(KITTEN, POCKET), vm.selectedEngineIds.value)
    }

    @Test
    fun untickingALanguageUnticksItsPickUnlessTheUserTickedIt() = runTest {
        // The 6a's case: Japanese from the phone and Gboard, Pocket Japanese its pick (#172).
        val languages = MutableStateFlow(listOf(Locale.US, Locale.JAPAN))
        val vm = newViewModel(languageFlow = languages)
        vm.probeDone.first { it }
        assertEquals(setOf(KITTEN, POCKET_JA), vm.selectedEngineIds.value)

        languages.value = listOf(Locale.US)

        assertTrue("Pocket Japanese moves behind Show more", POCKET_JA in vm.engines.value.behindShowMore())
        assertEquals("and is no longer ticked", setOf(KITTEN), vm.selectedEngineIds.value)

        // Ticked by the user, it stays ticked when its language goes.
        languages.value = listOf(Locale.US, Locale.JAPAN)
        vm.toggle(POCKET)
        vm.toggle(POCKET_JA) // off
        vm.toggle(POCKET_JA) // on again, by hand
        languages.value = listOf(Locale.US)
        assertEquals(setOf(KITTEN, POCKET_JA, POCKET), vm.selectedEngineIds.value)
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
        val settings = FakeSettings(initialId = "kitten-direct-v0_8:Bella", initialOnboarded = false)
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

        assertEquals(listOf(KITTEN, POCKET_DE, POCKET, VITS), vm.engines.value.direct())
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
    fun aChinesePhoneInstallsVitsForChineseSoItFetchesChaowen() = runTest {
        // #173: Mandarin's pick is VITS, and its install carries the language
        // so the installer fetches chaowen instead of the default Jenny.
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val vm = newViewModel(installer = installer, languages = listOf(Locale.CHINA))
        vm.probeDone.first { it }
        assertEquals(setOf(VITS), vm.selectedEngineIds.value)

        vm.installSelected()

        assertEquals(listOf(VITS), installer.installCalls)
        assertEquals("zh", installer.installLanguages[VITS])
    }

    @Test
    fun withoutASpeedVerdictAGermanPhoneIsStillOfferedKokoroGerman() = runTest {
        val vm = newViewModel(languages = listOf(Locale.GERMANY))
        vm.probeDone.first { it }

        assertEquals(KOKORO_DE, vm.engines.value.first().descriptor.name)
        assertEquals(setOf(KOKORO_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun aGermanPhonePastTheCapStillGetsKokoroGermanTicked() = runTest {
        // The APK has no voice (#112): the language's engine must be ticked
        // even when the phone check is too slow to give a speed verdict.
        val vm = newViewModel(speedGuesses = true, deviceProbe = NeverAnswers(), languages = listOf(Locale.GERMANY))

        advanceTimeBy(PROBE_WAIT_MS + 1)

        assertTrue(vm.probeDone.value)
        assertEquals(setOf(KOKORO_DE), vm.selectedEngineIds.value)
    }

    @Test
    fun kittenIsAnOrdinaryDownloadThatCanBeUnticked() = runTest {
        val vm = newViewModel()
        vm.probeDone.first { it }
        assertTrue(vm.selectedEngineIds.value.contains(KITTEN))

        vm.toggle(KITTEN)

        assertFalse(vm.selectedEngineIds.value.contains(KITTEN))
    }

    private fun List<EngineCardState>.direct() = filter { !it.isMore }.map { it.descriptor.name }

    private fun List<EngineCardState>.behindShowMore() = filter { it.isMore }.map { it.descriptor.name }

    private fun assertStaticList(vm: OnboardingViewModel) {
        assertEquals(ENGLISH_CARDS, vm.engines.value.direct())
        assertEquals(OTHER_CARDS, vm.engines.value.behindShowMore())
        assertEquals(listOf(KITTEN), vm.engines.value.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(KITTEN), vm.selectedEngineIds.value)
    }

    // -- Skip, with or without a voice (#145) ------------------------------

    @Test
    fun aFreshInstallSkipsTheDownloadsAndFinishesSetupWithoutAVoice() = runTest {
        // Offline at first launch: nothing on disk, nothing downloaded.
        val installer = RecordingInstaller(behaviour = { Result.success(Unit) })
        val settings = FakeSettings(initialId = "kitten-direct-v0_8:Bella", initialOnboarded = false)
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(installer = installer, settings = settings, aliasDao = aliasDao)
        vm.next()
        vm.probeDone.first { it }

        vm.skipEngineInstall()

        assertEquals("past the empty voice step", OnboardingStep.BackgroundUnrestricted, vm.step.value)
        assertTrue(vm.withoutVoice.value)
        vm.advancePastBackground()
        vm.advancePastNotifications()
        assertEquals(OnboardingStep.SystemDefault, vm.step.value)

        assertTrue("finish() completes without an alias", vm.finish())
        assertEquals(true, settings.onboarded.first())
        assertNull("no primary without a voice", settings.primaryAliasId.first())
        assertTrue(installer.installCalls.isEmpty())
        assertTrue(aliasDao.upsertedAliases.isEmpty())
    }

    @Test
    fun anEngineAlreadyOnDiskSkipsToTheVoiceStep() = runTest {
        val vm = newViewModel(installer = KITTEN_ON_DISK)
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
        val vm = newViewModel(installer = KITTEN_ON_DISK)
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
        val vm = newViewModel(installer = KITTEN_ON_DISK)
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
        // English takes the static pick (Kitten), not the speed model's Pocket.
        val vm = newViewModel(deviceProbe = FakeDeviceProbe(FAST_PHONE), languages = listOf(Locale.GERMANY, Locale.US))
        vm.probeDone.first { it }

        assertEquals(listOf(KOKORO_DE, KITTEN), vm.engines.value.filter { it.showsRecommended }.map { it.descriptor.name })
        assertEquals(setOf(KOKORO_DE, KITTEN), vm.selectedEngineIds.value)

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
            installer = DiskInstaller(engines = setOf(KITTEN, VITS), packs = setOf(RELEASED_PACK)),
            voices = KittenDirectVoiceCatalog.voices + VitsVoiceCatalog.voices,
        )

        vm.prepareVoiceStep()

        assertEquals(
            "Catalog order, installed engines only — no Kokoro or Pocket",
            listOf(KITTEN, VITS),
            vm.voiceGroups.first { it != null }!!.map { it.engine.name },
        )
    }

    @Test
    fun vitsVoicesSkipUninstalledAndUnreleasedPacks() = runTest {
        // Both a released and an unreleased pack are on disk; every other
        // pack isn't. Production never flips VoiceMeta.isInstalled, so the
        // old isInstalled filter fell back to all seeded VITS rows.
        val vm = newViewModel(
            installer = DiskInstaller(
                engines = setOf(KITTEN, VITS),
                packs = setOf(RELEASED_PACK, UNRELEASED_PACK),
            ),
            voices = KittenDirectVoiceCatalog.voices + VitsVoiceCatalog.voices,
        )
        vm.prepareVoiceStep()

        val vits = vm.voiceGroups.first { it != null }!!.single { it.engine.name == VITS }.voices

        assertEquals(setOf(RELEASED_PACK), vits.map { VitsVoiceCatalog.packIdOf(it.id) }.toSet())
    }

    // -- helpers ----------------------------------------------------------

    private fun newViewModel(
        installer: EngineInstaller = RecordingInstaller(behaviour = { Result.success(Unit) }),
        settings: FakeSettings = FakeSettings(
            initialId = "kitten-direct-v0_8:Bella",
            initialOnboarded = false,
        ),
        aliasDao: FakeAliasDao = FakeAliasDao(),
        deviceProbe: DeviceProbeSource = FakeDeviceProbe(DeviceProbe(null, null)),
        voices: List<VoiceMeta> = KittenDirectVoiceCatalog.voices,
        player: RecordingPlayer = RecordingPlayer(),
        phone: Locale = Locale.US,
        languages: List<Locale> = listOf(phone),
        /** "Languages you speak" as it changes; [languages] alone when null. */
        languageFlow: Flow<List<Locale>>? = null,
        /** Off as shipped ([app.marmalade.tts.perf.SpeedGuess]); the speed-verdict tests turn it on. */
        speedGuesses: Boolean = false,
        asksNotifications: Boolean = true,
    ): OnboardingViewModel {
        val voiceDao = FakeDao(voices = voices)
        return OnboardingViewModel(
            installer, settings, aliasDao, voiceDao, deviceProbe, player, speedGuesses, asksNotifications,
            languageFlow ?: flowOf(languages),
        )
    }

    private fun alias(name: String) = VoiceAlias(
        name = name,
        id = "id-$name",
        engine = KITTEN,
        voiceId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID,
        speed = 1.0f,
        effectPreset = EffectPreset.NONE.name,
        createdAt = 0L,
    )

    private companion object {
        /** Renders Pocket and Kokoro comfortably (twice the Pixel 6a reference). */
        val FAST_PHONE = DeviceProbe(measuredKittenRtf = 0.13, computeScore = 20.0)

        const val KITTEN = KittenDirectVoiceCatalog.ENGINE
        const val KOKORO = KokoroDirectVoiceCatalog.ENGINE
        const val KOKORO_DE = KokoroGermanVoiceCatalog.ENGINE
        const val POCKET = PocketVoiceCatalog.ENGINE
        val POCKET_DE = PocketLanguages.GERMAN.engine
        val POCKET_JA = PocketLanguages.JAPANESE.engine
        const val VITS = VoicePackCatalog.VITS_MARMALADE_ENGINE

        /** The engine's default pack — released for v1.1. */
        val RELEASED_PACK: String = VoicePackCatalog.releasedForEngine(VITS).first().id

        /** A staged pack that ordinary users must not be offered. */
        val UNRELEASED_PACK: String = VoicePackCatalog.forEngine(VITS).first { !it.released }.id

        /**
         * The cards onboarding shows, in catalog order. The native German
         * Kokoro (`kokoro-de-v1_0`) sits with the Kokoro family. Pocket ships
         * on both flavors since issue #29. VITS Marmalade went user-visible
         * for v1.1 (Max, 2026-09-22), so it appears last on this list.
         * Pocket's language engines (#68) follow English Pocket.
         */
        val CATALOG_CARDS: List<String> = listOf(KITTEN, KOKORO, KOKORO_DE, POCKET) +
            PocketLanguages.engineNames + VITS

        /**
         * The cards an English-only phone is listed (#155): Kitten recommended,
         * the rest in catalog order. Not Kokoro: its English voices retired (#171).
         */
        val ENGLISH_CARDS: List<String> = listOf(KITTEN, POCKET, VITS)

        /** Behind Show more on an English-only phone (Max, 2026-11-07): every other card, in catalog order. */
        val OTHER_CARDS: List<String> = CATALOG_CARDS - ENGLISH_CARDS.toSet()

        /** Kitten on disk, nothing else (a Kitten an older build copied from its APK). */
        val KITTEN_ON_DISK: EngineInstaller
            get() = DiskInstaller(engines = setOf(KITTEN), packs = emptySet())
    }
}

/** Canned [DeviceProbeSource] — the real one needs an ORT session + sysfs. */
private class FakeDeviceProbe(private val result: DeviceProbe) : DeviceProbeSource {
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
private class RecordingInstaller(
    private val behaviour: () -> Result<Unit>,
    /** When set, every install waits for it and returns its result. */
    private val waitFor: CompletableDeferred<Result<Unit>>? = null,
) : EngineInstaller(
    filesDir = { java.io.File("/tmp/onboarding-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    val installCalls = mutableListOf<String>()

    /** The language each engine was installed for (null: none, the default pack). */
    val installLanguages = mutableMapOf<String, String?>()
    val discardCalls = mutableListOf<String>()

    override suspend fun discardDownload(engineName: String): Result<Unit> {
        discardCalls += engineName
        return Result.success(Unit)
    }

    // Nothing on disk in these tests — a fresh onboarding. Overridden (rather
    // than inheriting the base disk check) so it resolves synchronously on the
    // test dispatcher instead of hopping to Dispatchers.IO, which runInstall's
    // "skip if already installed" guard now calls before installing.
    override suspend fun verify(engineName: String): InstallState =
        InstallState.NotInstalled

    override suspend fun install(
        engineName: String,
        language: String?,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        installCalls += engineName
        installLanguages[engineName] = language
        return waitFor?.await() ?: behaviour()
    }
}

/** Nothing on disk, but the disk check waits for [disk]: a slow phone's Skip. */
private class SlowDiskInstaller(private val disk: CompletableDeferred<Unit>) : EngineInstaller(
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
private class DiskInstaller(
    private val engines: Set<String>,
    private val packs: Set<String>,
) : EngineInstaller(
    filesDir = { java.io.File("/tmp/onboarding-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    override suspend fun verify(engineName: String): InstallState =
        if (engineName in engines) InstallState.Installed else InstallState.NotInstalled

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
