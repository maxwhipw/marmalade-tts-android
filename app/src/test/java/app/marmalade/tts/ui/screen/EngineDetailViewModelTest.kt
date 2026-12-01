package app.marmalade.tts.ui.screen

import androidx.lifecycle.SavedStateHandle
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackAction
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.util.MainDispatcherRule
import app.marmalade.tts.util.cancelAndJoinScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * State-transition coverage for [EngineDetailViewModel].
 *
 * These cases were ported from the pre-v0.1.11 SettingsViewModelTest when
 * the per-engine preprocessing rules UI moved to the detail screen. The
 * write-back lifecycle (`toggleRule` / `resetRules`) is worth testing
 * because it's a "read latest, mutate by one member, write back" pattern
 * that's easy to break with a stale-StateFlow-read bug — same risk as
 * before, just hosted on a new VM.
 *
 * Also exercises:
 * - navArg routing via [SavedStateHandle] (a programming error would
 *   silently make every engine look like the same one).
 * - install-state flow-through (the screen consumes this for its status
 *   header — regressing it would render every card "not installed").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineDetailViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun enabledRules_initially_reflects_default_profile() = runTest {
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04")
        val emitted = vm.enabledRules.filter { it.isNotEmpty() }.first()
        assertEquals(EngineProfiles.defaultsFor("pocket-tts-en-v2026_04"), emitted)
    }

    @Test
    fun toggleRule_off_removes_rule_from_set() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04", settings = settings)
        // Let the StateFlow seed with the default set first.
        vm.enabledRules.filter { it.isNotEmpty() }.first()

        vm.toggleRule(rule = "currency", enabled = false)

        val persisted = settings.enabledRules("pocket-tts-en-v2026_04")
            .filter { "currency" !in it }
            .first()
        assertFalse("currency must be removed from persisted set", "currency" in persisted)
        // Spot-check an untouched rule remains.
        assertTrue("number must remain in persisted set", "number" in persisted)
    }

    @Test
    fun toggleRule_on_adds_rule_to_set() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        // Seed empty so we have something to add to. ("user disabled all".)
        settings.setEnabledRules("pocket-tts-en-v2026_04", emptySet())
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04", settings = settings)
        vm.enabledRules.first()  // let it settle

        vm.toggleRule(rule = "html", enabled = true)

        val persisted = settings.enabledRules("pocket-tts-en-v2026_04")
            .filter { "html" in it }
            .first()
        assertTrue("html should be added to stored set", "html" in persisted)
    }

    @Test
    fun resetRules_restores_default_profile() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        // Stash a non-default state.
        settings.setEnabledRules("pocket-tts-en-v2026_04", setOf("emoji"))
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04", settings = settings)
        vm.enabledRules.first()

        vm.resetRules()

        val persisted = settings.enabledRules("pocket-tts-en-v2026_04").first()
        assertEquals(EngineProfiles.defaultsFor("pocket-tts-en-v2026_04"), persisted)
    }

    @Test
    fun toggleRule_off_then_on_round_trips_to_same_set() = runTest {
        // No-side-state invariant: off+on lands on the starting set.
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04", settings = settings)
        val before = settings.enabledRules("pocket-tts-en-v2026_04").first()

        vm.toggleRule(rule = "currency", enabled = false)
        settings.enabledRules("pocket-tts-en-v2026_04").filter { "currency" !in it }.first()
        vm.toggleRule(rule = "currency", enabled = true)
        val after = settings.enabledRules("pocket-tts-en-v2026_04").filter { "currency" in it }.first()

        assertEquals(before, after)
    }

    @Test
    fun engineName_is_honored_from_nav_arg() = runTest {
        // The VM picks up the engine name from SavedStateHandle["name"].
        // Use "vits-marmalade-v1" — its default profile is intentionally different
        // from "pocket-tts-en-v2026_04" (Pocket has no espeak, so it skips heteronym / respell),
        // so a misrouted VM that showed Pocket's defaults would be caught here.
        val vm = newViewModel(engineName = "vits-marmalade-v1")
        assertEquals("vits-marmalade-v1", vm.engineName)

        val emitted = vm.enabledRules.filter { it.isNotEmpty() }.first()
        assertNotEquals(EngineProfiles.defaultsFor("pocket-tts-en-v2026_04"), emitted)
        assertEquals(EngineProfiles.defaultsFor("vits-marmalade-v1"), emitted)
    }

    @Test
    fun installState_flows_through_from_installer() = runTest {
        // The detail screen renders its status header off the VM's
        // installState StateFlow. We seed an on-disk engine directory so
        // the installer's internal stateFlow() initialises to Installed,
        // then assert that the VM's StateFlow surfaces that value.
        val tmpDir = createTempDirAndEngine("pocket-tts-en-v2026_04")
        val installer = FakeInstaller(tmpDir)
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04", installer = installer)

        val seen = vm.installState.filter { it is InstallState.Installed }.first()
        assertEquals(InstallState.Installed, seen)
    }

    // -- Voice packs ----------------------------------------------------------

    @Test
    fun packGroups_listEveryVisiblePackBeforeAnyProbe() = runTest {
        // The section must render its full list immediately; waiting for the
        // disk probes would flash an empty "Voice packs" heading.
        val vm = newViewModel(engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE)

        val groups = vm.packGroups.value

        assertEquals(visiblePacks().size, groups.sumOf { it.rows.size })
        assertTrue(groups.all { group -> group.rows.none { it.isUsable } })
        assertEquals(0, vm.packSummary.value.installedCount)
    }

    @Test
    fun refreshPacks_marksTheOnesOnDiskInstalled() = runTest {
        assumePacksListed()
        val installer = FakeInstaller(installedPacks = setOf(LISTED_PACK))
        val vm = newViewModel(
            engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE,
            installer = installer,
        )

        vm.refreshPacks()

        val summary = vm.packSummary.first { it.installedCount == 1 }
        assertEquals(visiblePacks().size, summary.packCount)
        // Read through the flow, not `.value`: these StateFlows are
        // WhileSubscribed, so an unsubscribed `.value` is still the initial
        // (all-NotInstalled) snapshot.
        val installed = vm.packGroups
            .map { groups -> groups.flatMap { it.rows }.filter { it.isUsable } }
            .first { it.isNotEmpty() }
        assertEquals(listOf(LISTED_PACK), installed.map { it.pack.id })
    }

    @Test
    fun installPack_endsInstalledAndLeavesOtherPacksAlone() = runTest {
        assumePacksListed()
        val installer = FakeInstaller()
        val vm = newViewModel(
            engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE,
            installer = installer,
        )

        vm.installPack(LISTED_PACK)

        val row = vm.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == LISTED_PACK } }
            .first { it.state is InstallState.Installed }
        assertEquals(VoicePackAction.UNINSTALL, row.action)
        // Exactly one pack moved — the whole point of per-pack installs.
        assertEquals(setOf(LISTED_PACK), installer.installedPacks)
        assertEquals(1, vm.packSummary.first { it.installedCount > 0 }.installedCount)
    }

    @Test
    fun installPack_failureSurfacesTheReasonOnTheRow() = runTest {
        assumePacksListed()
        // A silent failure would leave the row on its spinner forever.
        val installer = FakeInstaller()
        installer.packInstallFailure = "sha256 mismatch"
        val vm = newViewModel(
            engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE,
            installer = installer,
        )

        vm.installPack(LISTED_PACK)

        val row = vm.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == LISTED_PACK } }
            .first { it.state is InstallState.Failed }
        assertEquals("sha256 mismatch", row.failure?.reason)
        assertEquals(VoicePackAction.RETRY, row.action)
        assertFalse(row.isUsable)
    }

    @Test
    fun uninstallPack_returnsTheRowToInstallable() = runTest {
        assumePacksListed()
        val installer = FakeInstaller(installedPacks = setOf(LISTED_PACK))
        val vm = newViewModel(
            engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE,
            installer = installer,
        )
        vm.refreshPacks()
        vm.packSummary.first { it.installedCount == 1 }

        vm.uninstallPack(LISTED_PACK)

        val row = vm.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == LISTED_PACK } }
            .first { it.state is InstallState.NotInstalled }
        assertEquals(VoicePackAction.INSTALL, row.action)
        assertFalse(installer.installedPacks.contains(LISTED_PACK))
    }

    @Test
    fun aDownloadStartedOnAnEarlierVisitStillShowsItsProgress() = runTest {
        assumePacksListed()
        // U5: leave the page mid-download and come back. The download keeps
        // running, so the new visit's row must show it (no Install button to
        // queue a second download) — even after the screen re-probes the disk.
        val gate = java.util.concurrent.CountDownLatch(1)
        val installer = BlockedDownloadInstaller(gate)
        val packId = LISTED_PACK
        val firstVisit = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        firstVisit.installPack(packId)
        installer.packState(packId).first { it is InstallState.Downloading }

        val secondVisit = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        // Joined, so the probe lands while the download runs (#137).
        secondVisit.refreshPacks().join()

        val busy = secondVisit.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == packId } }
            .first { it.isBusy }
        assertNull("no action while the download runs", busy.action)

        // The download then fails; the second visit hears about it too.
        gate.countDown()
        val failed = secondVisit.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == packId } }
            .first { it.state is InstallState.Failed }
        assertEquals(VoicePackAction.RETRY, failed.action)
    }

    @Test
    fun aFailedPackDownloadKeepsItsErrorWhenTheScreenIsOpenedAgain() = runTest {
        assumePacksListed()
        // #144: the error, Retry and "Remove download" stay until the user acts.
        val gate = java.util.concurrent.CountDownLatch(1)
        val installer = BlockedDownloadInstaller(gate)
        val packId = LISTED_PACK
        val firstVisit = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        firstVisit.installPack(packId)
        installer.packState(packId).first { it is InstallState.Downloading }
        gate.countDown()
        installer.packState(packId).first { it is InstallState.Failed }

        val nextVisit = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        backgroundScope.launch { nextVisit.packGroups.collect {} }
        nextVisit.refreshPacks().join()

        // #178: packGroups is derived on the test Main, which runs unconfined on
        // the installer's IO threads, so right after the join it can still hold
        // an older list. Wait (in real time) for the row to show Failed; a
        // re-probe that replaced it never does.
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(10_000) {
                nextVisit.packGroups.first { groups -> groups.flatMap { it.rows }.any { it.pack.id == packId && it.state is InstallState.Failed } }
            }
        }
        val row = nextVisit.packGroups.value.flatMap { it.rows }.first { it.pack.id == packId }
        assertTrue("the row after a re-probe: ${row.state}", row.state is InstallState.Failed)
        assertEquals(VoicePackAction.RETRY, row.action)
        assertTrue(installer.packState(packId).value is InstallState.Failed)

        // No partial download was kept, so the row offers Dismiss, which runs
        // the Remove-download clean-up.
        assertFalse(row.canRemoveDownload)
        nextVisit.removePackDownload(packId)
        val dismissed = nextVisit.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == packId } }
            .first { it.state !is InstallState.Failed }
        assertEquals(InstallState.NotInstalled, dismissed.state)
        assertNull(dismissed.failure)
        // The first visit's install may still be returning (#178).
        firstVisit.cancelAndJoinScope()
        nextVisit.cancelAndJoinScope()
    }

    /**
     * #150: the installer publishes a pack's Failed before `installPack`
     * returns, so Retry can start while the failed install is still finishing.
     * Its late result must not land over the retry's download. The first
     * install's return is held until the row shows the retry downloading.
     */
    @Test
    fun aPackRetrysDownloadIsNotReplacedByTheFailedInstallsLateResult() = runTest {
        assumePacksListed()
        val gate = java.util.concurrent.CountDownLatch(1)
        val firstReturn = CompletableDeferred<Unit>()
        var attempt = 0
        var installs = 0
        val root = tempRoot("engine-detail-retry-")
        val installer = object : EngineInstaller(
            filesDir = { root },
            engineHandle = { },
            httpFetcher = { _ ->
                if (++attempt > 1) gate.await()
                throw java.io.IOException("net dropped")
            },
        ) {
            override fun usableSpaceBytes(dir: java.io.File): Long = Long.MAX_VALUE

            override suspend fun installPack(
                packId: String,
                onProgress: (InstallState.Downloading) -> Unit,
            ): Result<Unit> {
                val first = ++installs == 1
                val result = super.installPack(packId, onProgress)
                if (first) firstReturn.await()
                return result
            }
        }
        val packId = LISTED_PACK
        val vm = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        backgroundScope.launch { vm.packGroups.collect {} }
        fun row() = vm.packGroups.value.flatMap { it.rows }.first { it.pack.id == packId }
        try {
            vm.installPack(packId)
            vm.packGroups.first { groups -> groups.flatMap { it.rows }.any { it.pack.id == packId && it.state is InstallState.Failed } }

            vm.installPack(packId)
            // The installer's own Downloading, mirrored onto the row: the retry is under way.
            vm.packGroups.first { groups ->
                groups.flatMap { it.rows }.any { r ->
                    r.pack.id == packId && (r.state as? InstallState.Downloading)?.totalBytes?.let { it > 0 } == true
                }
            }
            firstReturn.complete(Unit)
            advanceUntilIdle()

            assertTrue("the old failure replaced the retry's download: ${row().state}", row().state is InstallState.Downloading)
        } finally {
            gate.countDown()
        }
        // Let the retry finish before the test (and its Main) goes away.
        installer.packState(packId).first { it is InstallState.Failed }
    }

    @Test
    fun aCancelledPackDownloadReturnsTheRowToInstallNotRetry() = runTest {
        assumePacksListed()
        // #131: Cancel isn't a failure. The row goes back to Install, with no
        // error text and no "Remove download" (the partial is already gone).
        val gate = java.util.concurrent.CountDownLatch(1)
        val installer = BlockedDownloadInstaller(gate)
        val packId = LISTED_PACK
        val vm = newViewModel(VoicePackCatalog.VITS_MARMALADE_ENGINE, installer = installer)
        vm.installPack(packId)
        installer.packState(packId).first { it is InstallState.Downloading }

        // What vm.cancelPackInstall launches, awaited here so the cancel has
        // landed before the gate opens. It lands while the connection is still
        // opening; the open then fails, and the installer reads that as the
        // cancel it was.
        installer.cancelPackInstall(packId)
        gate.countDown()

        val row = vm.packGroups
            .map { groups -> groups.flatMap { it.rows }.first { it.pack.id == packId } }
            .first { !it.isBusy }
        assertEquals(InstallState.NotInstalled, row.state)
        assertEquals(VoicePackAction.INSTALL, row.action)
        assertNull(row.failure)
    }

    @Test
    fun withDeveloperModeOffThePackSectionShowsOnlyReleasedPacks() = runTest {
        // The release gate at the pack-management surface: an ordinary user
        // configuring the VITS engine sees exactly the released packs
        // (Chaowen since #235, hidden with Chinese for now, #264: none),
        // never the staged one.
        val installer = FakeInstaller()
        val vm = newViewModel(
            engineName = VoicePackCatalog.VITS_MARMALADE_ENGINE,
            installer = installer,
            developerEngines = false,
        )
        vm.refreshPacks()

        // The StateFlow's initial value is computed with the debug-build
        // default (all packs); wait for the released-only steady state that
        // the developer-off setting drives it to.
        val rows = vm.packGroups
            .map { groups -> groups.flatMap { it.rows } }
            .first { it.size == RELEASED_PACKS.size }
        assertEquals(RELEASED_PACKS, rows.map { it.pack.id })
        assertEquals(emptyList<String>(), RELEASED_PACKS)
        assertEquals(0, vm.packSummary.first { it.packCount == 0 }.packCount)
    }

    @Test
    fun aNonPackEngineHasNoPackRows() = runTest {
        // The screen keys its whole section off this being empty.
        val vm = newViewModel(engineName = "pocket-tts-en-v2026_04")

        assertTrue(vm.packGroups.value.isEmpty())
        assertEquals(0, vm.packSummary.value.packCount)
    }

    private fun createTempDirAndEngine(engineName: String): java.io.File {
        // Build the directory layout EngineInstaller.stateFlow() probes
        // ("$filesDir/engines/$engineName" being a directory triggers the
        // Installed initial value). The contents don't matter for the VM
        // test — we never call verify() through to verifyLayout().
        val root = tempRoot("engine-detail-test-")
        java.io.File(root, "engines/$engineName").mkdirs()
        return root
    }

    // -- helpers --------------------------------------------------------------

    /**
     * The packs the VITS section lists in developer mode under this build's
     * flavor: the whole catalog on F-Droid, released packs only on Play.
     */
    private fun visiblePacks() =
        VoicePackCatalog.listedForEngine(VoicePackCatalog.VITS_MARMALADE_ENGINE)
            .filter { it.released || VoicePackCatalog.showsUnreleased(showDeveloper = true) }

    /**
     * Skip while no pack lists: on Play while Chinese is hidden (#264), and in every build while Ukrainian
     * is too (#307). The cases come back with a listed pack; installer-level pack tests still run.
     */
    private fun assumePacksListed() =
        org.junit.Assume.assumeTrue(LISTED_PACK in visiblePacks().map { it.id })

    private fun newViewModel(
        engineName: String,
        settings: FakeSettings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID),
        installer: EngineInstaller = FakeInstaller(),
        // Developer mode on, so the F-Droid build lists the staged packs too.
        // The Play build never lists them, so the pack-mechanics cases run on
        // F-Droid only while no pack is released ([LISTED_PACK]); the release
        // gate itself is covered in VoicePackRowsTest.
        developerEngines: Boolean = true,
    ): EngineDetailViewModel {
        if (developerEngines) {
            kotlinx.coroutines.runBlocking { settings.setShowDeveloperEngines(true) }
        }
        val savedState = SavedStateHandle(mapOf(EngineDetailViewModel.NAV_ARG_NAME to engineName))
        return EngineDetailViewModel(
            settings = settings,
            installer = installer,
            savedStateHandle = savedState,
        )
    }

    private companion object {
        /**
         * The pack the pack-mechanics cases drive: the staged Ukrainian one, listed in F-Droid developer mode.
         * They used Chaowen, the released pack every flavor lists, until #264 hid it with Chinese; #307 hid
         * Ukrainian too, so no build lists a pack and those cases skip ([assumePacksListed]).
         */
        val LISTED_PACK = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id

        /** Every released pack, catalog order. */
        val RELEASED_PACKS = VoicePackCatalog.releasedForEngine(VoicePackCatalog.VITS_MARMALADE_ENGINE).map { it.id }
    }
}

/** A fresh temp dir, deleted with its contents when the test JVM exits. */
private fun tempRoot(prefix: String): java.io.File =
    kotlin.io.path.createTempDirectory(prefix).toFile().also { dir ->
        Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
    }

/**
 * The real install pipeline over a fetcher that blocks until [gate] opens and
 * then drops the connection — a download that's genuinely in flight in the
 * installer, independent of any one ViewModel.
 */
private class BlockedDownloadInstaller(
    gate: java.util.concurrent.CountDownLatch,
) : EngineInstaller(
    filesDir = tempRoot("engine-detail-dl-").let { temp -> EngineFilesDir { temp } },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ ->
        gate.await()
        throw java.io.IOException("connection reset")
    },
) {
    // The real pack is tens of MB; don't let the test machine's free space
    // decide the outcome.
    override fun usableSpaceBytes(dir: java.io.File): Long = Long.MAX_VALUE
}

/**
 * In-memory [EngineInstaller] for the detail-screen VM tests.
 *
 * The base class's `state()` and `stateFlow()` are final + private — we
 * can't override them. Instead we route the base class through a
 * caller-supplied [filesRoot] so the initial state computed by the base
 * class's `stateFlow()` reflects the on-disk engine directory we set up
 * in the test. Pre-creating `${filesRoot}/engines/<name>/` makes the
 * initial state `Installed`; not creating it leaves it `NotInstalled`.
 *
 * `install()` and `uninstall()` are open in the base class — override
 * them with deterministic no-ops to avoid an HTTP fetch.
 */
private class FakeInstaller(
    filesRoot: java.io.File = tempRoot("engine-detail-"),
    installedPacks: Set<String> = emptySet(),
) : EngineInstaller(
    filesDir = { filesRoot },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used") },
) {
    override suspend fun install(
        engineName: String,
        language: String?,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun uninstall(engineName: String): Result<Unit> =
        Result.success(Unit)

    /** Pack ids this fake reports as present on disk. Mutated by installPack. */
    val installedPacks: MutableSet<String> = installedPacks.toMutableSet()

    /** When non-null, installPack fails with this message instead of succeeding. */
    var packInstallFailure: String? = null

    override suspend fun verifyPack(packId: String): InstallState =
        if (packId in installedPacks) InstallState.Installed else InstallState.NotInstalled

    override suspend fun installPack(
        packId: String,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        packInstallFailure?.let { return Result.failure(java.io.IOException(it)) }
        installedPacks += packId
        return Result.success(Unit)
    }

    override suspend fun uninstallPack(packId: String): Result<Unit> {
        installedPacks -= packId
        return Result.success(Unit)
    }
}
