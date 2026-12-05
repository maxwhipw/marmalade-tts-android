package app.marmalade.tts.install

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Automatic updates (#270): only when turned on, only unmetered, only what is installed and outdated. */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoUpdatesTest {

    private val pocket = PocketVoiceCatalog.ENGINE
    private val pack = VoicePackCatalog.all.first().id
    private val outdated = InstallState.Outdated("old", "new")

    /** Reports fixed states; installs wait on [gate] until released or cancelled. */
    private class FakeInstaller(
        val engines: MutableMap<String, InstallState>,
        val packs: MutableMap<String, InstallState> = mutableMapOf(),
    ) : EngineInstaller(
        filesDir = EngineFilesDir { File("/tmp/auto-updates-test-unused") },
        engineHandle = { },
        httpFetcher = { throw IOException("not used") },
    ) {
        val installs = mutableListOf<String>()
        val cancels = mutableListOf<String>()
        val stops = mutableListOf<InstallStop>()
        var gate = CompletableDeferred<Result<Unit>>()
        var throwOn: String? = null

        override suspend fun verify(engineName: String) = engines[engineName] ?: InstallState.NotInstalled
        override suspend fun verifyPack(packId: String) = packs[packId] ?: InstallState.NotInstalled

        private val updating = mutableMapOf<InstallStop, String>()

        override suspend fun update(name: String, isPack: Boolean, stop: InstallStop): Result<Unit> {
            val target = if (isPack) "pack:$name" else name
            installs += target
            stops += stop
            updating[stop] = target
            if (name == throwOn) throw IllegalStateException("boom")
            return gate.await()
        }

        override suspend fun stopUpdate(stop: InstallStop) {
            cancels += updating.getValue(stop)
            gate.complete(Result.failure(InstallCancelledException()))
        }

        // AutoUpdates cancels only its own update (#307 M1), never every install of the target.
        override suspend fun cancelInstall(engineName: String): Unit = throw AssertionError("cancelInstall($engineName)")
        override suspend fun cancelPackInstall(packId: String): Unit = throw AssertionError("cancelPackInstall($packId)")
    }

    private class Run(val installer: FakeInstaller, on: Boolean, free: Boolean) {
        val enabled = MutableStateFlow(on)
        val unmetered = MutableStateFlow(free)
    }

    private fun TestScope.start(
        installer: FakeInstaller,
        on: Boolean,
        free: Boolean,
        installScope: CoroutineScope = backgroundScope,
        visibility: AppVisibility = AppVisibility.ALWAYS_VISIBLE,
        inUse: (String) -> Boolean = { false },
    ): Run {
        val run = Run(installer, on, free)
        val updates = AutoUpdates(installer, run.enabled, run.unmetered, installScope, visibility, inUse = inUse)
        backgroundScope.launch { updates.run() }
        runCurrent()
        return run
    }

    @Test
    fun `off by default, nothing updates even on Wi-Fi`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        start(installer, on = false, free = true)
        assertEquals(emptyList<String>(), installer.installs)
    }

    @Test
    fun `turned on, nothing updates on mobile data or a metered network`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        start(installer, on = true, free = false)
        assertEquals(emptyList<String>(), installer.installs)
    }

    @Test
    fun `turned on and unmetered, each outdated engine and pack updates, nothing new is downloaded`() = runTest {
        val installer = FakeInstaller(
            engines = mutableMapOf(
                pocket to outdated,
                PocketLanguages.GERMAN.engine to InstallState.Installed,
                // Can't speak until updated (#241): an update all the same.
                PocketLanguages.FRENCH.engine to InstallState.Outdated("v29", "v35", usable = false),
            ),
            packs = mutableMapOf(pack to outdated),
        )
        installer.gate.complete(Result.success(Unit))
        start(installer, on = true, free = true)
        // The pack only while its language isn't hidden: every pack is in 2.0.0 (#264, #307).
        val packUpdate = listOfNotNull("pack:$pack".takeIf { !app.marmalade.tts.data.HiddenLanguages.hidesPack(pack) })
        assertEquals((listOf(pocket, PocketLanguages.FRENCH.engine) + packUpdate).sorted(), installer.installs.sorted())
    }

    @Test
    fun `a hidden language's engine or pack is never updated, even outdated on disk`() = runTest {
        val installer = FakeInstaller(
            engines = mutableMapOf(PocketLanguages.HINDI.engine to outdated),
            packs = mutableMapOf(
                VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id to outdated,
                VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id to outdated,
            ),
        )
        installer.gate.complete(Result.success(Unit))
        start(installer, on = true, free = true)
        assertEquals(emptyList<String>(), installer.installs)
    }

    @Test
    fun `turning it on while on Wi-Fi starts the update`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.success(Unit))
        val run = start(installer, on = false, free = true)
        run.enabled.value = true
        runCurrent()
        assertEquals(listOf(pocket), installer.installs)
    }

    @Test
    fun `leaving Wi-Fi mid-update cancels it, and Wi-Fi again resumes it`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        val run = start(installer, on = true, free = true)
        assertEquals(listOf(pocket), installer.installs)
        run.unmetered.value = false
        runCurrent()
        assertEquals(listOf(pocket), installer.cancels)
        // A cancel isn't a try: back on Wi-Fi it goes again.
        installer.gate = CompletableDeferred()
        run.unmetered.value = true
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
    }

    @Test
    fun `switching it off mid-update cancels it`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        val run = start(installer, on = true, free = true)
        run.enabled.value = false
        runCurrent()
        assertEquals(listOf(pocket), installer.cancels)
    }

    @Test
    fun `a failed update isn't retried in a loop`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(IOException("404")))
        val run = start(installer, on = true, free = true)
        run.unmetered.value = false
        runCurrent()
        run.unmetered.value = true
        runCurrent()
        assertEquals(listOf(pocket), installer.installs)
        assertEquals(emptyList<String>(), installer.cancels)
    }

    @Test
    fun `a download the background cut off is tried again, not counted as tried`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(InstallInterruptedException()))
        val run = start(installer, on = true, free = true)
        installer.gate = CompletableDeferred()
        run.unmetered.value = false
        runCurrent()
        run.unmetered.value = true
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
    }

    /** Fa L25: it waited for the network to drop and come back, which may not happen for days. */
    @Test
    fun `a cut-off download goes again later while the phone stays on Wi-Fi`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(InstallInterruptedException()))
        start(installer, on = true, free = true)
        installer.gate = CompletableDeferred()
        assertEquals(listOf(pocket), installer.installs)
        advanceTimeBy(AutoUpdates.RETRY_MS - 1_000)
        runCurrent()
        assertEquals(listOf(pocket), installer.installs)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
    }

    /** Fa L25: a Wi-Fi drop reaches the socket before the network change stops the update. */
    @Test
    fun `a dropped connection isn't counted as tried, a failure is`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(java.net.SocketException("Software caused connection abort")))
        val run = start(installer, on = true, free = true)
        installer.gate = CompletableDeferred()
        installer.gate.complete(Result.failure(IOException("HTTP 404")))
        run.unmetered.value = false
        runCurrent()
        run.unmetered.value = true
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
        // The 404 counted: no third try, and no retry timer.
        advanceTimeBy(AutoUpdates.RETRY_MS * 2)
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
    }

    /** Fa L25 review: a download host that never answers isn't retried forever. */
    @Test
    fun `a cut-off download stops being retried after a few tries`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(InstallInterruptedException()))
        start(installer, on = true, free = true)
        repeat(AutoUpdates.MAX_CUT_OFFS + 2) {
            advanceTimeBy(AutoUpdates.RETRY_MS + 1_000)
            runCurrent()
        }
        assertEquals(List(AutoUpdates.MAX_CUT_OFFS) { pocket }, installer.installs)
    }

    /** R3 review M1: an engine in use (a reader session, TalkBack) isn't updated now, but later. */
    @Test
    fun `an engine in use is left until it's free`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.success(Unit))
        var busy = true
        start(installer, on = true, free = true, inUse = { it == pocket && busy })
        assertEquals(emptyList<String>(), installer.installs)
        busy = false
        advanceTimeBy(AutoUpdates.RETRY_MS + 1_000)
        runCurrent()
        assertEquals(listOf(pocket), installer.installs)
    }

    /** R3 review M1: a swap deferred because the engine came into use goes again later. */
    @Test
    fun `a deferred update goes again and isn't counted as tried`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        installer.gate.complete(Result.failure(InstallDeferredException()))
        start(installer, on = true, free = true)
        installer.gate = CompletableDeferred()
        installer.gate.complete(Result.success(Unit))
        advanceTimeBy(AutoUpdates.RETRY_MS + 1_000)
        runCurrent()
        assertEquals(listOf(pocket, pocket), installer.installs)
    }

    /** Visible until [leave]; counts leaves like [ActivityVisibility]. */
    private class FakeVisibility : AppVisibility {
        var visible = true
        var leaves = 0L
        fun leave() {
            visible = false
            leaves++
        }
        override fun mark() = leaves
        override fun backgroundedSince(mark: Long) = !visible || leaves != mark
    }

    @Test
    fun `an update's stop reports whether the app left the screen since the update began`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated))
        val visibility = FakeVisibility()
        start(installer, on = true, free = true, visibility = visibility)
        val stop = installer.stops.single()
        assertFalse(stop.backgrounded())
        visibility.leave()
        assertTrue(stop.backgrounded())
        // Back on screen: it was still away at some point during the download.
        visibility.visible = true
        assertTrue(stop.backgrounded())
    }

    @Test
    fun `a download the user already started is left alone`() = runTest {
        // verify reports the live download while an install holds the engine's lock.
        val installer = FakeInstaller(mutableMapOf(pocket to InstallState.Downloading(1, 10, "")))
        start(installer, on = true, free = true)
        assertEquals(emptyList<String>(), installer.installs)
    }

    /** Holds the first update on the gate, applies [meanwhile] to the other target, then lets it finish. */
    private fun TestScope.secondTargetAfter(meanwhile: (FakeInstaller, String) -> Unit): FakeInstaller {
        val french = PocketLanguages.FRENCH.engine
        val installer = FakeInstaller(mutableMapOf(pocket to outdated, french to outdated))
        start(installer, on = true, free = true)
        val first = installer.installs.single()
        meanwhile(installer, if (first == pocket) french else pocket)
        installer.gate.complete(Result.success(Unit))
        runCurrent()
        return installer
    }

    @Test
    fun `an engine removed while another updates isn't downloaded`() = runTest {
        val installer = secondTargetAfter { fake, other -> fake.engines[other] = InstallState.NotInstalled }
        assertEquals(1, installer.installs.size)
    }

    @Test
    fun `an engine the user started updating meanwhile is left to them`() = runTest {
        val installer = secondTargetAfter { fake, other -> fake.engines[other] = InstallState.Downloading(1, 10, "") }
        assertEquals(1, installer.installs.size)
    }

    @Test
    fun `an engine updated meanwhile to a newer catalog download isn't fetched again for the old one`() = runTest {
        val installer = secondTargetAfter { fake, other -> fake.engines[other] = InstallState.Installed }
        assertEquals(1, installer.installs.size)
    }

    @Test
    fun `an install that throws doesn't stop the others or the process`() = runTest {
        val installer = FakeInstaller(mutableMapOf(pocket to outdated, PocketLanguages.FRENCH.engine to outdated))
        installer.throwOn = pocket
        installer.gate.complete(Result.success(Unit))
        // A supervisor like production's: backgroundScope would report the failed install as the test's error.
        val installs = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        start(installer, on = true, free = true, installScope = installs)
        assertEquals(setOf(pocket, PocketLanguages.FRENCH.engine), installer.installs.toSet())
        installs.cancel()
    }

    @Test
    fun `only a validated unmetered network that isn't mobile data or roaming allows updates`() {
        assertTrue(allowsAutoUpdate(notMetered = true, notRoaming = true, cellular = false, validated = true))
        assertFalse(allowsAutoUpdate(notMetered = false, notRoaming = true, cellular = false, validated = true)) // a metered hotspot
        assertFalse(allowsAutoUpdate(notMetered = true, notRoaming = false, cellular = false, validated = true))
        assertFalse(allowsAutoUpdate(notMetered = true, notRoaming = true, cellular = true, validated = true)) // an "unmetered" mobile plan
        assertFalse(allowsAutoUpdate(notMetered = true, notRoaming = true, cellular = false, validated = false)) // a captive portal (#307 L11)
    }
}
