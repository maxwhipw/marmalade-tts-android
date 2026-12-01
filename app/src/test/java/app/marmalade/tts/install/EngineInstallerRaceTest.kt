package app.marmalade.tts.install

import app.marmalade.tts.R
import app.marmalade.tts.data.probeInstalledVoiceAssets
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Install, uninstall and probe racing each other (#119, blind review
 * CORRECT-1, 5, 6, 16, 17). Downloads are held mid-body by [GateStream] or
 * mid-connect by [GatedFetcher] (latches, no sleeps), so each interleaving is
 * deterministic. Robolectric for the real org.json the Pocket fixture's
 * layout check needs ([EngineInstallerTest]).
 */
@RunWith(RobolectricTestRunner::class)
class EngineInstallerRaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var fetcher: FakeHttpFetcher
    private lateinit var installer: TestInstaller
    private val filesChanged = mutableListOf<String>()

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        fetcher = FakeHttpFetcher()
        installer = newInstaller()
    }

    private fun newInstaller(dir: File = filesDir) = TestInstaller(
        EngineFilesDir { dir },
        FakeNativeEngineHandle(),
        fetcher,
        filesChanged = { filesChanged += it },
    )

    // -- CORRECT-1: a pack-based engine's card shows its default pack's progress

    @Test
    fun `installing a pack-based engine shows the download on the engine`() = runTest {
        val engine = VoicePackCatalog.VITS_MARMALADE_ENGINE
        val pack = VoicePackCatalog.byId(EngineCatalog.byName(engine)!!.defaultPackId!!)!!
        // The real catalog pack: the download stalls long before its sha256
        // would be checked, and a Cancel ends it.
        val stream = GateStream(ByteArray(64 * 1024), servedBytes = 32 * 1024)
        fetcher.streams[pack.archive.url] = { stream }
        installer.usableSpaceOverride = Long.MAX_VALUE

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(engine) {} }
        stream.awaitStall()

        assertTrue(
            "the engine card reads the engine's state: ${installer.state(engine).value}",
            installer.state(engine).value is InstallState.Downloading,
        )
        // A screen opened mid-download re-probes; that must not offer Install.
        assertTrue(
            "a re-probe mid-download: ${installer.verify(engine)}",
            installer.verify(engine) is InstallState.Downloading,
        )

        installer.cancelInstall(engine)
        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        assertFalse("the cancel's abort never reached the download", stream.timedOut)
        assertEquals(InstallState.NotInstalled, installer.state(engine).value)
    }

    /**
     * Setup and recommendations install a pack-based engine for a language
     * (#173): that language's released pack downloads, not the default one,
     * and the engine card's Cancel stops it.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.installsPackFor(language: String?, expected: VoicePack) {
        val engine = VoicePackCatalog.VITS_MARMALADE_ENGINE
        val stream = GateStream(ByteArray(64 * 1024), servedBytes = 32 * 1024)
        fetcher.streams[expected.archive.url] = { stream }
        installer.usableSpaceOverride = Long.MAX_VALUE

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(engine, language) {} }
        stream.awaitStall()
        assertTrue(
            "installing for $language downloads ${expected.id}: ${installer.packState(expected.id).value}",
            installer.packState(expected.id).value is InstallState.Downloading,
        )

        installer.cancelInstall(engine)
        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        assertFalse("the cancel's abort never reached the download", stream.timedOut)
    }

    @Test
    fun `installing the VITS engine for Chinese never fetches the hidden chaowen`() = runTest {
        // Chaowen while Chinese isn't hidden (#173); hidden for now (#264), so the engine's default pack.
        installsPackFor("zh", VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM)
    }

    @Test
    fun `installing the VITS engine for a language it has no pack for, or none, fetches the default pack`() = runTest {
        // English had Jenny (Dioco) until #235; now no released pack speaks it. The default is Chaowen while it
        // isn't hidden, the Ukrainian pack while it is (#264; only F-Droid developer mode lists the engine then).
        installsPackFor("en", VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM)
        installsPackFor(null, VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM)
    }

    @Test
    fun `a pack-based engine's card settles when the screen that installed it closes`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (pack, archive) = pack()
        val stream = GateStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[pack.archive.url] = { stream }

        val screen = Job()
        launch(screen, start = CoroutineStart.UNDISPATCHED) { installer.installPackBasedEngine(engine, pack) {} }
        stream.awaitStall()
        screen.cancel()
        stream.open()
        screen.join()

        assertEquals(
            "the card stayed on the install's last progress",
            InstallState.Installed,
            installer.state(engine.name).value,
        )
    }

    // -- CORRECT-5: uninstall vs a running install ------------------------

    @Test
    fun `an uninstall during an install leaves the engine uninstalled`() = runTest {
        val (descriptor, archive) = bundle()
        val connecting = GatedFetcher(archive)
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), connecting)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        connecting.awaitStall()
        assertTrue(installer.uninstall(descriptor.name).isSuccess)
        connecting.open()
        install.await()

        assertFalse("the uninstall's cancel never reached the download", connecting.timedOut)
        assertFalse(
            "the install brought the engine back after the uninstall",
            File(filesDir, "engines/${descriptor.name}").exists(),
        )
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `uninstalling a pack-based engine during a pack install leaves no pack behind`() = runTest {
        val (pack, archive) = pack()
        val connecting = GatedFetcher(archive)
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), connecting)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(pack) {} }
        connecting.awaitStall()
        assertTrue(installer.uninstall(VoicePackCatalog.VITS_MARMALADE_ENGINE).isSuccess)
        connecting.open()
        install.await()

        assertFalse("the uninstall's cancel never reached the download", connecting.timedOut)
        assertFalse(File(filesDir, "engines/${VoicePackCatalog.VITS_MARMALADE_ENGINE}").exists())
        assertEquals(InstallState.NotInstalled, installer.packState(pack.id).value)
    }

    @Test
    fun `uninstalling a pack stops its running install`() = runTest {
        val (pack, archive) = pack()
        val connecting = GatedFetcher(archive)
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), connecting)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(pack) {} }
        connecting.awaitStall()
        assertTrue(installer.uninstallPack(pack.id).isSuccess)
        connecting.open()

        assertTrue(
            "the install wasn't cancelled: ${install.await()}",
            install.await().exceptionOrNull() is InstallCancelledException,
        )
        assertFalse("the uninstall's cancel never reached the download", connecting.timedOut)
        assertFalse(File(filesDir, "engines/${pack.engine}/packs/${pack.id}").exists())
        assertEquals(InstallState.NotInstalled, installer.packState(pack.id).value)
    }

    @Test
    fun `uninstalling the pack a pack-based engine is installing stops it`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (pack, archive) = pack()
        val connecting = GatedFetcher(archive)
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), connecting)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.installPackBasedEngine(engine, pack) {} }
        connecting.awaitStall()
        assertTrue(installer.uninstallPack(pack.id).isSuccess)
        connecting.open()

        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        assertFalse("the uninstall's cancel never reached the download", connecting.timedOut)
        assertEquals(InstallState.NotInstalled, installer.state(engine.name).value)
        assertEquals(InstallState.NotInstalled, installer.packState(pack.id).value)
    }

    // -- #142: the engine card follows a pack uninstall ----------------------

    @Test
    fun `removing a pack-based engine's last pack takes its card off Installed`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (pack, archive) = pack()
        fetcher.payloads[pack.archive.url] = archive
        assertTrue(installer.installPackBasedEngine(engine, pack) {}.isSuccess)
        assertEquals(InstallState.Installed, installer.state(engine.name).value)

        assertTrue(installer.uninstallPack(pack.id).isSuccess)

        assertEquals(
            "the engine's card after its last pack was removed",
            InstallState.NotInstalled,
            installer.state(engine.name).value,
        )
    }

    @Test
    fun `a pack installed after the last one was removed puts the card back on Installed`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (first, firstArchive) = pack()
        val (second, secondArchive) = pack(VoicePackCatalog.ZH_CHAOWEN_MEDIUM)
        fetcher.payloads[first.archive.url] = firstArchive
        fetcher.payloads[second.archive.url] = secondArchive
        assertTrue(installer.installPackBasedEngine(engine, first) {}.isSuccess)
        assertTrue(installer.uninstallPack(first.id).isSuccess)
        assertEquals(InstallState.NotInstalled, installer.state(engine.name).value)

        // From the engine's detail page, which stays open.
        assertTrue(installer.installPack(second) {}.isSuccess)

        assertEquals(InstallState.Installed, installer.state(engine.name).value)
    }

    /** #144: the engine card's Failed is its default pack's; retrying that pack from the engine page clears it. */
    @Test
    fun `a pack installed after the engine's download failed clears the engine card's error`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (pack, archive) = pack()
        fetcher.streams[pack.archive.url] = { FailingAfterStream(1024, IOException("connection reset")) }
        assertTrue(installer.installPackBasedEngine(engine, pack) {}.isFailure)
        assertTrue(installer.state(engine.name).value is InstallState.Failed)
        // A screen re-probing leaves it.
        installer.verify(engine.name)
        assertTrue(installer.state(engine.name).value is InstallState.Failed)

        fetcher.streams.remove(pack.archive.url)
        fetcher.payloads[pack.archive.url] = archive
        assertTrue(installer.installPack(pack) {}.isSuccess)

        assertEquals(InstallState.Installed, installer.state(engine.name).value)
    }

    @Test
    fun `removing one of two packs leaves the engine installed`() = runTest {
        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        val (first, firstArchive) = pack()
        val (second, secondArchive) = pack(VoicePackCatalog.ZH_CHAOWEN_MEDIUM)
        fetcher.payloads[first.archive.url] = firstArchive
        fetcher.payloads[second.archive.url] = secondArchive
        assertTrue(installer.installPackBasedEngine(engine, first) {}.isSuccess)
        assertTrue(installer.installPack(second) {}.isSuccess)

        assertTrue(installer.uninstallPack(first.id).isSuccess)

        assertEquals(InstallState.Installed, installer.state(engine.name).value)
    }

    @Test
    fun `an uninstall waits for an install that is already swapping in`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        val swapping = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        installer.onRename = { _, _, rename ->
            swapping.countDown()
            assertTrue(proceed.await(10, TimeUnit.SECONDS))
            rename()
        }

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        assertTrue(swapping.await(10, TimeUnit.SECONDS))
        // Past the cancel point, so the uninstall can only wait for the lock.
        val uninstall = async(start = CoroutineStart.UNDISPATCHED) { installer.uninstall(descriptor.name) }
        proceed.countDown()

        assertTrue(install.await().isSuccess)
        assertTrue(uninstall.await().isSuccess)
        assertFalse(File(filesDir, "engines/${descriptor.name}").exists())
    }

    // -- CORRECT-6: an engine's voices stay listed while it updates -------

    @Test
    fun `an engine being updated still counts as installed for the voice lists`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        markOutdated(File(filesDir, "engines/${descriptor.name}"))
        val stream = GateStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        val update = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        val assets = probeInstalledVoiceAssets(installer, anyCloudKeySet = false)

        assertTrue(
            "the old files still speak until the swap: ${assets.engines}",
            descriptor.name in assets.engines,
        )
        stream.open()
        assertTrue(update.await().isSuccess)
    }

    // -- CORRECT-16: the final folder swap ---------------------------------

    @Test
    fun `an old install that can't be fully deleted doesn't sink the update`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        // A folder whose files can't be deleted, so deleting the old install
        // stops halfway.
        val stuck = File(filesDir, "engines/${descriptor.name}/stuck").apply { mkdirs() }
        File(stuck, "held").writeText("x")
        assertTrue(stuck.setWritable(false))
        markOutdated(File(filesDir, "engines/${descriptor.name}"))
        try {
            val result = installer.install(descriptor) {}

            assertTrue("the update failed: $result", result.isSuccess)
            assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
            // The undeletable part of the old copy is still there.
            markOutdated(File(filesDir, "engines/${descriptor.name}"))
            assertTrue("the next update failed", installer.install(descriptor) {}.isSuccess)
            assertTrue(installer.uninstall(descriptor.name).isSuccess)
            newInstaller()
            assertFalse(
                "the next start brought the uninstalled engine back",
                File(filesDir, "engines/${descriptor.name}").exists(),
            )
        } finally {
            filesDir.walk().forEach { it.setWritable(true) }
        }
    }

    @Test
    fun `a crash after the old install moved aside restores it at the next start`() = runTest {
        val (descriptor, crashed) = crashDuringUpdate(afterStep = 1)

        val restarted = newInstaller(crashed)

        val engine = File(crashed, "engines/${descriptor.name}")
        assertTrue("the old install is back", File(engine, OLD_MARKER).isFile)
        assertFalse(File(crashed, "engines/${descriptor.name}.old").exists())
        assertFalse(File(crashed, "engines/${descriptor.name}.tmp").exists())
        // The older download, still whole.
        assertTrue(restarted.verifyAgainst(descriptor).let { it is InstallState.Outdated && it.usable })
    }

    @Test
    fun `a crash after the new install moved in keeps it at the next start`() = runTest {
        val (descriptor, crashed) = crashDuringUpdate(afterStep = 2)

        val restarted = newInstaller(crashed)

        val engine = File(crashed, "engines/${descriptor.name}")
        assertFalse("the new install is in place", File(engine, OLD_MARKER).exists())
        assertTrue(File(engine, "flow_lm_main.onnx").isFile)
        assertFalse("the old copy is swept", File(crashed, "engines/${descriptor.name}.old").exists())
        assertEquals(InstallState.Installed, restarted.verifyAgainst(descriptor))
    }

    @Test
    fun `an update releases the engine only after both renames, then deletes the old copy (#313 L6)`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        var renames = 0
        val engine = File(filesDir, "engines/${descriptor.name}")
        val old = File(filesDir, "engines/${descriptor.name}.old")
        val seenAtRelease = mutableListOf<String>()
        installer = TestInstaller(
            EngineFilesDir { filesDir },
            { _ -> seenAtRelease += "renames=$renames old=${old.isDirectory} new=${File(engine, OLD_MARKER).exists().not()}" },
            fetcher,
        )
        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertEquals("a fresh install has nothing to release", emptyList<String>(), seenAtRelease)
        File(engine, OLD_MARKER).writeText("old")
        markOutdated(engine)
        installer.onRename = { _, _, rename -> rename().also { renames++ } }

        assertTrue(installer.install(descriptor) {}.isSuccess)

        // At the release the new copy is in place and the old one still aside, so a
        // request waiting on the engine reloads the new files, never a half-swapped folder.
        assertEquals(listOf("renames=2 old=true new=true"), seenAtRelease)
        assertFalse(old.exists())
    }

    @Test
    fun `a new install that can't move in puts the old one back`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        File(filesDir, "engines/${descriptor.name}/$OLD_MARKER").writeText("old")
        markOutdated(File(filesDir, "engines/${descriptor.name}"))
        val scratch = File(filesDir, "engines/${descriptor.name}.tmp")
        installer.onRename = { from, _, rename -> if (from == scratch) false else rename() }

        val result = installer.install(descriptor) {}

        assertTrue(result.isFailure)
        assertTrue(File(filesDir, "engines/${descriptor.name}/$OLD_MARKER").isFile)
        assertFalse(File(filesDir, "engines/${descriptor.name}.old").exists())
        assertTrue(installer.verifyAgainst(descriptor).let { it is InstallState.Outdated && it.usable })
    }

    @Test
    fun `an update whose new files fail the layout check keeps the old install`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        File(filesDir, "engines/${descriptor.name}/$OLD_MARKER").writeText("old")
        // A bundle whose sha256 matches its catalog entry, but with a graph missing.
        val malformed = buildArchive(EngineInstallerTest.BUNDLE_LAYOUT - "flow_lm_main.onnx", EngineInstallerTest.ARCHIVE_ROOT)
        val update = descriptor.copy(
            archive = descriptor.archive.copy(url = "https://test/pocket-tts-en/v2.tar.bz2", sha256 = sha256Hex(malformed), sizeBytes = malformed.size.toLong()),
        )
        fetcher.payloads[update.archive.url] = malformed

        val result = installer.install(update) {}

        assertTrue("the malformed update succeeded", result.isFailure)
        assertTrue(installer.state(descriptor.name).value is InstallState.Failed)
        val engine = File(filesDir, "engines/${descriptor.name}")
        assertTrue("the old install is gone", File(engine, OLD_MARKER).isFile)
        assertTrue(File(engine, "flow_lm_main.onnx").isFile)
        assertFalse(File(filesDir, "engines/${descriptor.name}.old").exists())
        assertFalse(File(filesDir, "engines/${descriptor.name}.tmp").exists())
        assertEquals(InstallState.Installed, installer.verifyAgainst(descriptor))
    }

    @Test
    fun `an uninstall also removes a copy left moved aside`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        // What an update leaves when it can't delete all of the old copy.
        File(filesDir, "engines/${descriptor.name}").copyRecursively(File(filesDir, "engines/${descriptor.name}.old"))

        assertTrue(installer.uninstall(descriptor.name).isSuccess)
        newInstaller()

        assertFalse("the next start brought it back", File(filesDir, "engines/${descriptor.name}").exists())
    }

    /**
     * Install, mark the install, then update and copy `files/` as it stands
     * right after the swap's [afterStep]th rename (1: old moved aside, 2: new
     * moved in): what a process killed at that instant leaves on disk.
     */
    private suspend fun crashDuringUpdate(afterStep: Int): Pair<EngineDescriptor, File> {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        File(filesDir, "engines/${descriptor.name}/$OLD_MARKER").writeText("old")
        markOutdated(File(filesDir, "engines/${descriptor.name}"))
        val crashed = tempFolder.newFolder("crashed")
        var step = 0
        installer.onRename = { _, _, rename ->
            rename().also { if (++step == afterStep) filesDir.copyRecursively(crashed, overwrite = true) }
        }
        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertEquals("the swap renames twice", 2, step)
        return descriptor to crashed
    }

    // -- CORRECT-17: new files clear the engine's measured speed ----------

    @Test
    fun `an install whose caller went away still reports new files`() = runTest {
        // The real listener is a DataStore edit, which suspends.
        installer = TestInstaller(
            EngineFilesDir { filesDir },
            FakeNativeEngineHandle(),
            fetcher,
            filesChanged = { yield(); filesChanged += it },
        )
        val (descriptor, archive) = bundle()
        val stream = GateStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        // The ViewModel's scope, cancelled when the user leaves the screen.
        val screen = Job()
        launch(screen, start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        screen.cancel()
        stream.open()
        screen.join()

        assertTrue(File(filesDir, "engines/${descriptor.name}").isDirectory)
        assertEquals(listOf(descriptor.name), filesChanged)
    }

    // -- fixtures ----------------------------------------------------------

    private companion object {
        /** A file only the first install has. */
        const val OLD_MARKER = "old-install-marker"
    }

    /** An English Pocket bundle (the layout check routes by this name) and its archive bytes. */
    private fun bundle(): Pair<EngineDescriptor, ByteArray> {
        val archive = buildArchive(EngineInstallerTest.BUNDLE_LAYOUT, EngineInstallerTest.ARCHIVE_ROOT)
        val descriptor = EngineDescriptor(
            name = EngineInstallerTest.ENGINE_NAME,
            displayName = "Pocket TTS",
            descriptionRes = R.string.engine_pocket_desc,
            downloadSizeBytes = archive.size.toLong(),
            installedSizeBytes = archive.size * 2L,
            isRecommended = false,
            archive = EngineArchive(
                url = "https://test/pocket-tts-en/bundle.tar.bz2",
                sha256 = sha256Hex(archive),
                sizeBytes = archive.size.toLong(),
                archiveRoot = EngineInstallerTest.ARCHIVE_ROOT,
            ),
            licenseNotice = "n/a",
            licenseSummaryRes = R.string.engine_pocket_license,
            taglineRes = R.string.engine_pocket_tagline,
            speedTier = SpeedTier.FAST,
            quality = QualityGrade.GOOD,
            languageCodes = listOf("en"),
        )
        return descriptor to archive
    }

    /** A VITS pack under a real catalog id (so `uninstall` resolves its paths) and its bytes. */
    private fun pack(base: VoicePack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM): Pair<VoicePack, ByteArray> {
        val root = "${base.id}/"
        val archive = buildArchive(
            mapOf(
                "model.onnx" to ByteArray(1_500_000) { (it and 0xFF).toByte() },
                "model.onnx.json" to """{"audio":{"sample_rate":16000}}""".toByteArray(),
            ),
            archiveRootName = root,
        )
        val pack = base.copy(
            archive = EngineArchive(
                url = "https://test/vits/${base.id}.tar.bz2",
                sha256 = sha256Hex(archive),
                sizeBytes = archive.size.toLong(),
                archiveRoot = root,
            ),
            installedSizeBytes = archive.size * 2L,
        )
        return pack to archive
    }
}

/**
 * Holds the connection open (as a slow connect does) until [open], then
 * serves [bytes]; a Cancel's abort makes the open throw instead.
 */
internal class GatedFetcher(private val bytes: ByteArray) : HttpFetcher {
    private val stalled = CountDownLatch(1)
    private val gate = CountDownLatch(1)

    @Volatile
    private var aborted = false

    /** The gate was never opened or aborted: the install's error then hides it. */
    @Volatile
    var timedOut = false
        private set

    fun awaitStall() {
        assertTrue("the download never started connecting", stalled.await(10, TimeUnit.SECONDS))
    }

    fun open() = gate.countDown()

    override fun open(url: String): InputStream = throw IOException("unused")

    override fun openRange(
        url: String,
        fromBytes: Long,
        onConnection: (abort: () -> Unit) -> Unit,
    ): RangeResult {
        onConnection {
            aborted = true
            gate.countDown()
        }
        stalled.countDown()
        if (!gate.await(10, TimeUnit.SECONDS)) timedOut = true
        if (aborted || timedOut) throw IOException("Socket closed")
        return RangeResult(stream = java.io.ByteArrayInputStream(bytes), startedAtBytes = 0L)
    }
}

/**
 * Serves the first [servedBytes] of [bytes], then holds the next read until
 * [open] lets the rest through, or [close] (a Cancel's abort) makes it throw.
 */
internal class GateStream(
    private val bytes: ByteArray,
    private val servedBytes: Int,
) : InputStream() {
    private var position = 0
    private val stalled = CountDownLatch(1)
    private val gate = CountDownLatch(1)

    @Volatile
    private var closed = false

    /** The gate was never opened or closed: the install's error then hides it. */
    @Volatile
    var timedOut = false
        private set

    fun awaitStall() {
        assertTrue("download never reached the gate", stalled.await(10, TimeUnit.SECONDS))
    }

    /** Let the rest of the bytes through. */
    fun open() = gate.countDown()

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (position == servedBytes) {
            stalled.countDown()
            if (!gate.await(10, TimeUnit.SECONDS)) timedOut = true
        }
        if (closed || timedOut) throw IOException("Socket closed")
        if (position >= bytes.size) return -1
        // Never read across the gate.
        val end = if (position < servedBytes) servedBytes else bytes.size
        val n = minOf(len, end - position)
        System.arraycopy(bytes, position, b, off, n)
        position += n
        return n
    }

    override fun close() {
        closed = true
        gate.countDown()
    }
}
