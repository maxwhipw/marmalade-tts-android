package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FailingAfterStream
import app.marmalade.tts.install.FakeHttpFetcher
import app.marmalade.tts.install.GateStream
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.UserLanguageRepository
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.SpeedGuess
import app.marmalade.tts.util.MainDispatcherRule
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [EnginesViewModel] over the real installer and a temp `files/` dir.
 * Robolectric because the VM reads the system locales for its
 * recommendation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class EnginesViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `the pack count drops when the engine is uninstalled`() = runTest(timeout = 10.seconds) {
        val vm = viewModelWithJennyOnDisk(EngineInstaller(EngineFilesDir { filesDir }, { }, { throw IOException("not used") }))

        vm.uninstall(JENNY.engine)

        // Times out (the test's 10 s) when the count stays on its last probe.
        vm.packSummaries.first { it[JENNY.engine]?.installedCount == 0 }
    }

    @Test
    fun `a pack update that downloads and then fails leaves the pack counted`() = runTest(timeout = 10.seconds) {
        val fetcher = FakeHttpFetcher()
        // Not the pack's bytes: the sha256 check fails once the rest goes through.
        val stream = GateStream(ByteArray(128 * 1024), servedBytes = 64 * 1024)
        fetcher.streams[JENNY.archive.url] = { stream }
        val installer = object : EngineInstaller(EngineFilesDir { filesDir }, { }, fetcher) {
            override fun usableSpaceBytes(dir: File): Long = Long.MAX_VALUE
        }
        val vm = viewModelWithJennyOnDisk(installer)
        backgroundScope.launch { vm.packSummaries.collect {} }

        // The old files still speak while the update downloads, and after it fails.
        val update = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(JENNY.id) {} }
        stream.awaitStall()
        advanceUntilIdle()
        try {
            assertEquals("mid-download", 1, vm.packSummaries.value[JENNY.engine]?.installedCount)
        } finally {
            stream.open()
        }
        assertTrue(update.await().isFailure)
        assertTrue(installer.packState(JENNY.id).value is InstallState.Failed)
        advanceUntilIdle()
        assertEquals("after the failure", 1, vm.packSummaries.value[JENNY.engine]?.installedCount)
    }

    /** #144: reopening the Engines tab re-probes every engine; a failed download's card keeps its error. */
    @Test
    fun `a failed download keeps its error when the screen is opened again`() = runTest(timeout = 10.seconds) {
        val kitten = EngineCatalog.byName(KittenDirectVoiceCatalog.ENGINE)!!
        val fetcher = FakeHttpFetcher()
        fetcher.streams[kitten.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        val installer = object : EngineInstaller(EngineFilesDir { filesDir }, { }, fetcher) {
            override fun usableSpaceBytes(dir: File): Long = Long.MAX_VALUE
        }
        assertTrue(installer.install(kitten.name) {}.isFailure)
        val failed = installer.state(kitten.name).value as InstallState.Failed

        val vm = enginesViewModel(
            installer,
            FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID),
            FakeDeviceProbe(),
        )
        vm.refresh().join()

        assertEquals(failed, vm.installStates.value[kitten.name])
        assertEquals(failed, installer.state(kitten.name).value)
    }

    /**
     * #150: the installer publishes Failed before `install` returns, so a
     * Retry can start while the failed install is still finishing. Its late
     * result must not land over the retry's download. The first install's
     * return is held until the card shows the retry downloading.
     */
    @Test
    fun `a retry's download isn't replaced by the failed install's late result`() = runTest(timeout = 10.seconds) {
        val kitten = EngineCatalog.byName(KittenDirectVoiceCatalog.ENGINE)!!
        val gate = CountDownLatch(1)
        val firstReturn = CompletableDeferred<Unit>()
        var attempt = 0
        var installs = 0
        val installer = object : EngineInstaller(
            EngineFilesDir { filesDir },
            { },
            { _ ->
                if (++attempt > 1) gate.await()
                throw IOException("net dropped")
            },
        ) {
            override fun usableSpaceBytes(dir: File): Long = Long.MAX_VALUE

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
        val vm = enginesViewModel(
            installer,
            FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID),
            FakeDeviceProbe(),
        )
        try {
            vm.install(kitten.name)
            vm.installStates.first { it[kitten.name] is InstallState.Failed }

            vm.install(kitten.name)
            // The installer's own Downloading, mirrored onto the card: the retry is under way.
            vm.installStates.first { (it[kitten.name] as? InstallState.Downloading)?.totalBytes?.let { n -> n > 0 } == true }
            firstReturn.complete(Unit)
            advanceUntilIdle()

            val card = vm.installStates.value[kitten.name]
            assertTrue("the old failure replaced the retry's download: $card", card is InstallState.Downloading)
        } finally {
            gate.countDown()
        }
        // Let the retry finish before the test (and its Main) goes away.
        installer.state(kitten.name).first { it is InstallState.Failed }
    }

    /** #145: while SpeedGuess is off, a slow phone's probe puts no "May be slow" on any card. */
    @Test
    fun `a slow phone's probe labels nothing slow without guesses`() = runTest(timeout = 10.seconds) {
        val vm = enginesViewModel(
            EngineInstaller(EngineFilesDir { filesDir }, { }, { throw IOException("not used") }),
            FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID),
            FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.9, computeScore = 4.0)),
        )
        vm.refresh().join()
        advanceUntilIdle()

        val recommendation = vm.recommendation.value
        assertEquals(SpeedGuess.ENABLED, recommendation.speed != null)
        if (!SpeedGuess.ENABLED) assertTrue(EngineCatalog.all.none { recommendation.mayBeSlow(it.name) })
    }

    // -- "Languages you speak" (#155) ----------------------------------------

    @Test
    fun `a language added in Languages you speak lists its engines`() = runTest(timeout = 10.seconds) {
        val settings = FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        val languages = UserLanguageRepository(RuntimeEnvironment.getApplication(), settings)
        val vm = enginesViewModel(EngineInstaller(EngineFilesDir { filesDir }, { }, { throw IOException("not used") }), settings, FakeDeviceProbe(), languages)
        vm.refresh().join()
        advanceUntilIdle()
        assertFalse(KOKORO_DE in vm.recommendation.value.listed)

        languages.tick("de", ticked = true)
        advanceUntilIdle()

        assertEquals("de", vm.userLanguages.value.map(UserLanguages::code).last())
        assertTrue(KOKORO_DE in vm.recommendation.value.listed)
        assertTrue(KOKORO_DE in vm.recommendation.value.engines)
    }

    @Test
    fun `the active engine stays listed though it isn't installed`() = runTest(timeout = 10.seconds) {
        val settings = FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        val alias = VoiceAlias(
            name = "Ralf", id = "id-ralf", engine = KOKORO_DE, voiceId = KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID,
            speed = 1f, effectPreset = "NONE", createdAt = 0L,
        )
        settings.setPrimaryAliasId(alias.id)
        val vm = enginesViewModel(
            EngineInstaller(EngineFilesDir { filesDir }, { }, { throw IOException("not used") }),
            settings,
            FakeDeviceProbe(),
            aliasDao = FakeAliasDao(initial = listOf(alias)),
        )
        vm.refresh().join()

        assertTrue(KOKORO_DE in vm.ownEngines.value)
        val (shown, _) = vm.recommendation.value.split(EngineCatalog.visibleTo(false).map { it.name }, { it }, { it in vm.ownEngines.value })
        assertTrue(KOKORO_DE in shown)
    }

    private fun enginesViewModel(
        installer: EngineInstaller,
        settings: FakeSettings,
        probe: FakeDeviceProbe,
        languages: UserLanguageRepository = UserLanguageRepository(RuntimeEnvironment.getApplication(), settings),
        aliasDao: FakeAliasDao = FakeAliasDao(),
    ) = EnginesViewModel(installer, settings, probe, RuntimeEnvironment.getApplication(), languages, aliasDao)

    private suspend fun viewModelWithJennyOnDisk(installer: EngineInstaller): EnginesViewModel {
        File(filesDir, "engines/${JENNY.engine}/packs/${JENNY.id}").apply {
            mkdirs()
            File(this, "model.onnx").writeBytes(ByteArray(1_100_000))
            File(this, "model.onnx.json").writeText("{}")
        }
        val vm = enginesViewModel(
            installer,
            FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID),
            FakeDeviceProbe(),
        )
        vm.refresh()
        vm.packSummaries.first { it[JENNY.engine]?.installedCount == 1 }
        return vm
    }

    private val filesDir: File by lazy { tempFolder.newFolder("files") }

    private companion object {
        val JENNY = VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM
        const val KOKORO_DE = KokoroGermanVoiceCatalog.ENGINE
    }
}
