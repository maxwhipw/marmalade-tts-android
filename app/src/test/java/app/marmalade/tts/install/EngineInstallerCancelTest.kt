package app.marmalade.tts.install

import app.marmalade.tts.R
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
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
 * Cancel on a downloading engine or pack (#131): [EngineInstaller.cancelInstall]
 * stops the download, deletes what it left on disk and settles the target on
 * its disk state, all under the target's install lock so it can't race the
 * next install (#119).
 *
 * The downloads are held mid-stream by [StallingStream], which blocks a read
 * until it is closed, the way a dead connection does. Robolectric for the
 * real org.json the Pocket fixture's layout check needs ([EngineInstallerTest]).
 */
@RunWith(RobolectricTestRunner::class)
class EngineInstallerCancelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var fetcher: FakeHttpFetcher
    private lateinit var installer: TestInstaller

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        fetcher = FakeHttpFetcher()
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)
    }

    @Test
    fun `cancel mid-download deletes the partial and returns to not installed`() = runTest {
        val (descriptor, archive) = bundle()
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        assertTrue("the half-downloaded archive is on disk before the cancel", partial.length() > 0L)
        assertTrue(installer.state(descriptor.name).value is InstallState.Downloading)

        installer.cancelInstall(descriptor.name)
        val result = install.await()

        assertTrue("got $result", result.exceptionOrNull() is InstallCancelledException)
        assertTrue("the stalled read was unblocked by closing its stream", stream.closed)
        assertFalse("partial archive deleted", partial.exists())
        assertFalse(File(filesDir, "engines/${descriptor.name}.tmp").exists())
        assertFalse(File(filesDir, "engines/${descriptor.name}").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `cancel aborts the download through the fetcher's abort, not the stream`() = runTest {
        // The real fetcher's abort is conn.disconnect(): closing an OkHttp
        // stream from another thread mid-read throws in okio.
        val (descriptor, archive) = bundle()
        val stream = StallingStream(archive, servedBytes = archive.size / 2, closeThrows = true)
        var aborted = false
        val aborting = object : HttpFetcher {
            override fun open(url: String): InputStream = stream
            override fun openRange(
                url: String,
                fromBytes: Long,
                onConnection: (abort: () -> Unit) -> Unit,
            ) = RangeResult(
                stream = stream,
                startedAtBytes = 0L,
                abort = {
                    aborted = true
                    stream.unblock()
                },
            )
        }
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), aborting)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        installer.cancelInstall(descriptor.name)

        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        assertTrue(aborted)
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `cancel aborts a connection that hangs while opening`() = runTest {
        // A dead network can hang the open itself (connect, or waiting for
        // the response headers) for the fetcher's whole timeout.
        val (descriptor, _) = bundle()
        val opening = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val hanging = object : HttpFetcher {
            override fun open(url: String): InputStream = throw IOException("unused")
            override fun openRange(
                url: String,
                fromBytes: Long,
                onConnection: (abort: () -> Unit) -> Unit,
            ): RangeResult {
                onConnection { aborted.countDown() }
                opening.countDown()
                if (!aborted.await(10, TimeUnit.SECONDS)) throw IOException("connect timed out")
                throw IOException("Socket closed")
            }
        }
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), hanging)

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        assertTrue(opening.await(10, TimeUnit.SECONDS))
        installer.cancelInstall(descriptor.name)

        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        assertEquals("aborted, not timed out", 0L, aborted.count)
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `cancel stops a download whose stream ignores close`() = runTest {
        // The pipeline checks between reads too, so a stream that can't be
        // closed from another thread still stops at its next read.
        val (descriptor, _) = bundle()
        val stream = EndlessStream()
        fetcher.streams[descriptor.archive.url] = { stream }

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitReads()
        installer.cancelInstall(descriptor.name)
        val result = install.await()

        assertTrue("got $result", result.exceptionOrNull() is InstallCancelledException)
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `cancelling an update keeps the installed engine`() = runTest {
        val (installed, oldArchive) = bundle()
        fetcher.payloads[installed.archive.url] = oldArchive
        assertTrue(installer.install(installed) {}.isSuccess)
        // The catalog's newer download of the same engine.
        val (descriptor, archive) = bundle(newerLayout())
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        val update = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        installer.cancelInstall(descriptor.name)

        assertTrue(update.await().exceptionOrNull() is InstallCancelledException)
        assertTrue(File(filesDir, "engines/${descriptor.name}/flow_lm_main.onnx").isFile)
        // The older download, still whole and still an update.
        assertTrue(installer.state(descriptor.name).value.let { it is InstallState.Outdated && it.usable })
    }

    @Test
    fun `a cancel with nothing installing doesn't stop the next install`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive

        installer.cancelInstall(descriptor.name)

        assertTrue(installer.install(descriptor) {}.isSuccess)
        assertEquals(InstallState.Installed, installer.state(descriptor.name).value)
    }

    @Test
    fun `a cancel also stops an install queued behind the running one`() = runTest {
        val (descriptor, archive) = bundle()
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        val first = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitStall()
        // Waits on the install lock behind the first.
        val second = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        installer.cancelInstall(descriptor.name)

        assertTrue(first.await().exceptionOrNull() is InstallCancelledException)
        assertTrue(second.await().exceptionOrNull() is InstallCancelledException)
        assertEquals("the queued install never fetched", 1, fetcher.requested.size)
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `an install queued behind another of the same download doesn't fetch it again (#307 M1)`() = runTest {
        val changed = mutableListOf<String>()
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher, { changed += it })
        val (descriptor, archive) = bundle()
        val stream = GatedStream(archive, heldAt = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        // An automatic update, then the user's tap on the same engine.
        val first = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.awaitHeld()
        val second = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        stream.release()

        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertEquals("downloaded once", 1, fetcher.requested.size)
        assertEquals("its files changed once", listOf(descriptor.name), changed)
        assertEquals(InstallState.Installed, installer.state(descriptor.name).value)
    }

    @Test
    fun `an install over a whole folder with no install meta downloads it (#313)`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.payloads[descriptor.archive.url] = archive
        assertTrue(installer.install(descriptor) {}.isSuccess)
        val meta = File(filesDir, "engines/${descriptor.name}/.install_meta.json")
        assertTrue(meta.delete())
        fetcher.requested.clear()

        // It reads as installed, but nothing records which download it holds.
        assertTrue(installer.install(descriptor) {}.isSuccess)

        assertEquals(listOf(descriptor.archive.url), fetcher.requested)
        assertTrue(meta.isFile)
    }

    @Test
    fun `a pack install queued behind another of the same download doesn't fetch it again (#307 M1)`() = runTest {
        val (pack, archive) = pack()
        val stream = GatedStream(archive, heldAt = archive.size / 2)
        fetcher.streams[pack.archive.url] = { stream }

        val first = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(pack) {} }
        stream.awaitHeld()
        val second = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(pack) {} }
        stream.release()

        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertEquals("downloaded once", 1, fetcher.requested.size)
        assertEquals(InstallState.Installed, installer.packState(pack.id).value)
    }

    @Test
    fun `stopping an automatic update leaves the user's install queued behind it to download (#307 M1)`() = runTest {
        val (descriptor, archive) = bundle()
        val stalling = StallingStream(archive, servedBytes = archive.size / 2)
        var opened = 0
        fetcher.streams[descriptor.archive.url] = { if (opened++ == 0) stalling else archive.inputStream() }

        val stop = InstallStop()
        val update = async(start = CoroutineStart.UNDISPATCHED) { installer.installViaDescriptor(descriptor, {}, stop) }
        stalling.awaitStall()
        val tap = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        // Wi-Fi went.
        installer.stopUpdate(stop)

        assertTrue(update.await().exceptionOrNull() is InstallCancelledException)
        assertTrue("the stalled read was unblocked", stalling.closed)
        assertTrue(tap.await().isSuccess)
        assertEquals(2, fetcher.requested.size)
        assertEquals(InstallState.Installed, installer.state(descriptor.name).value)
    }

    @Test
    fun `stopping an automatic update keeps its stamped partial for the next try (#313)`() = runTest {
        val (descriptor, archive) = bundle()
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }
        val stop = InstallStop()

        val update = async(start = CoroutineStart.UNDISPATCHED) { installer.installViaDescriptor(descriptor, {}, stop) }
        stream.awaitStall()
        // Wi-Fi went.
        installer.stopUpdate(stop)

        assertTrue(update.await().exceptionOrNull() is InstallCancelledException)
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        assertTrue("kept so the next unmetered spell resumes it", partial.length() > 0L)
        assertEquals(descriptor.archive.sha256, File(filesDir, "engines/${descriptor.name}.archive.sha256").readText())
        assertFalse(File(filesDir, "engines/${descriptor.name}.tmp").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `a user's cancel still stops an automatic update, and deletes its partial`() = runTest {
        val (descriptor, archive) = bundle()
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[descriptor.archive.url] = { stream }

        val update = async(start = CoroutineStart.UNDISPATCHED) {
            installer.installViaDescriptor(descriptor, {}, InstallStop())
        }
        stream.awaitStall()
        installer.cancelInstall(descriptor.name)

        assertTrue(update.await().exceptionOrNull() is InstallCancelledException)
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.sha256").exists())
    }

    // -- #313 M7b: a download the background cut off ----------------------

    @Test
    fun `an automatic update cut off in the background keeps its partial and shows the old install, not Failed`() = runTest {
        val (old, oldArchive) = bundle()
        fetcher.payloads[old.archive.url] = oldArchive
        assertTrue(installer.install(old) {}.isSuccess)
        markOutdated(File(filesDir, "engines/${old.name}"))
        val (descriptor, archive) = bundle(newerLayout())
        // Same URL: a stream takes precedence over the payload.
        fetcher.streams[descriptor.archive.url] = { FailingAfterStream(archive.size / 2, java.net.SocketTimeoutException("timeout")) }

        val result = installer.installViaDescriptor(descriptor, {}, InstallStop(backgrounded = { true }))

        assertTrue("got $result", result.exceptionOrNull() is InstallInterruptedException)
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        assertEquals("kept so the next try resumes", archive.size / 2L, partial.length())
        assertFalse(File(filesDir, "engines/${descriptor.name}.tmp").exists())
        assertTrue(installer.state(descriptor.name).value is InstallState.Outdated)
        assertTrue(File(filesDir, "engines/${descriptor.name}/flow_lm_main.onnx").isFile)
    }

    @Test
    fun `the same failure while the app is on screen is a failure`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.streams[descriptor.archive.url] = { FailingAfterStream(archive.size / 2, java.net.SocketTimeoutException("timeout")) }

        val result = installer.installViaDescriptor(descriptor, {}, InstallStop(backgrounded = { false }))

        assertFalse(result.exceptionOrNull() is InstallCancelledException)
        assertTrue(installer.state(descriptor.name).value is InstallState.Failed)
    }

    @Test
    fun `a full disk, an HTTP error or a wrong download in the background is still a failure`() = runTest {
        val (descriptor, archive) = bundle()
        fetcher.streams[descriptor.archive.url] = { throw IOException("HTTP 500 fetching ${descriptor.archive.url}") }
        val serverError = installer.installViaDescriptor(descriptor, {}, InstallStop(backgrounded = { true }))
        assertFalse(serverError.exceptionOrNull() is InstallCancelledException)
        assertTrue(installer.state(descriptor.name).value is InstallState.Failed)

        fetcher.streams[descriptor.archive.url] = {
            FailingAfterStream(archive.size / 2, IOException("write failed: ENOSPC (No space left on device)"))
        }
        val full = installer.installViaDescriptor(descriptor, {}, InstallStop(backgrounded = { true }))
        assertFalse(full.exceptionOrNull() is InstallCancelledException)
        assertEquals(InstallFailure.NO_SPACE, (installer.state(descriptor.name).value as InstallState.Failed).failure)

        fetcher.streams.remove(descriptor.archive.url)
        fetcher.payloads[descriptor.archive.url] = archive
        val wrong = descriptor.copy(archive = descriptor.archive.copy(sha256 = "0".repeat(64)))
        val mismatch = installer.installViaDescriptor(wrong, {}, InstallStop(backgrounded = { true }))
        assertFalse(mismatch.exceptionOrNull() is InstallCancelledException)
        assertTrue(installer.state(descriptor.name).value is InstallState.Failed)
    }

    @Test
    fun `cancel on a pack download deletes the partial and returns to not installed`() = runTest {
        val archive = buildArchive(
            mapOf(
                "model.onnx" to ByteArray(1_500_000) { (it and 0xFF).toByte() },
                "model.onnx.json" to """{"audio":{"sample_rate":16000}}""".toByteArray(),
            ),
            archiveRootName = "${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}/",
        )
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.copy(
            archive = EngineArchive(
                url = "https://test/vits/pack.tar.bz2",
                sha256 = sha256Hex(archive),
                sizeBytes = archive.size.toLong(),
                archiveRoot = "${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}/",
            ),
            installedSizeBytes = archive.size * 2L,
        )
        val stream = StallingStream(archive, servedBytes = archive.size / 2)
        fetcher.streams[pack.archive.url] = { stream }

        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.installPack(pack) {} }
        stream.awaitStall()
        installer.cancelPackInstall(pack.id)

        assertTrue(install.await().exceptionOrNull() is InstallCancelledException)
        val packs = File(filesDir, "engines/${pack.engine}/packs")
        assertFalse(File(packs, "${pack.id}.archive.tmp").exists())
        assertFalse(File(packs, "${pack.id}.tmp").exists())
        assertFalse(File(packs, pack.id).exists())
        assertEquals(InstallState.NotInstalled, installer.packState(pack.id).value)
    }

    /** [bundle]'s layout with one file changed, so its download has another sha. */
    private fun newerLayout(): Map<String, ByteArray> =
        EngineInstallerTest.BUNDLE_LAYOUT + ("tokenizer.model" to "tokenizer v2".toByteArray())

    /** A Ukrainian-shaped voice pack served from a test URL, and its archive bytes. */
    private fun pack(): Pair<VoicePack, ByteArray> {
        val root = "${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}/"
        val archive = buildArchive(
            mapOf(
                "model.onnx" to ByteArray(1_500_000) { (it and 0xFF).toByte() },
                "model.onnx.json" to """{"audio":{"sample_rate":16000}}""".toByteArray(),
            ),
            archiveRootName = root,
        )
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.copy(
            archive = EngineArchive(
                url = "https://test/vits/pack.tar.bz2",
                sha256 = sha256Hex(archive),
                sizeBytes = archive.size.toLong(),
                archiveRoot = root,
            ),
            installedSizeBytes = archive.size * 2L,
        )
        return pack to archive
    }

    /** An English Pocket bundle (the layout check routes by this name) and its archive bytes. */
    private fun bundle(
        layout: Map<String, ByteArray> = EngineInstallerTest.BUNDLE_LAYOUT,
    ): Pair<EngineDescriptor, ByteArray> {
        val archive = buildArchive(layout, EngineInstallerTest.ARCHIVE_ROOT)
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
}

/**
 * Serves the first [servedBytes] of [bytes], then blocks the next read until
 * the stream is closed (as a dead connection would), which makes it throw.
 */
private class StallingStream(
    private val bytes: ByteArray,
    private val servedBytes: Int,
    /** Throw from [close] while a read is blocked, as okio does. */
    private val closeThrows: Boolean = false,
) : InputStream() {
    private var position = 0
    private val stalled = CountDownLatch(1)
    private val closedLatch = CountDownLatch(1)

    @Volatile
    var closed = false
        private set

    fun awaitStall() {
        assertTrue("download never reached the stall", stalled.await(10, TimeUnit.SECONDS))
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (position >= servedBytes) {
            stalled.countDown()
            closedLatch.await(10, TimeUnit.SECONDS)
            throw IOException("Socket closed")
        }
        val n = minOf(len, servedBytes - position)
        System.arraycopy(bytes, position, b, off, n)
        position += n
        return n
    }

    fun unblock() = closedLatch.countDown()

    override fun close() {
        if (closeThrows && stalled.count == 0L && closedLatch.count > 0L) {
            throw IllegalStateException("Unbalanced enter/exit")
        }
        closed = true
        closedLatch.countDown()
    }
}

/** Serves [bytes], holding the read at [heldAt] until [release]. */
private class GatedStream(private val bytes: ByteArray, private val heldAt: Int) : InputStream() {
    private var position = 0
    private val held = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun awaitHeld() {
        assertTrue("download never reached the hold", held.await(10, TimeUnit.SECONDS))
    }

    fun release() = released.countDown()

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (position == heldAt) {
            held.countDown()
            if (!released.await(10, TimeUnit.SECONDS)) throw IOException("never released")
        }
        if (position >= bytes.size) return -1
        val end = if (position < heldAt) heldAt else bytes.size
        val n = minOf(len, end - position)
        System.arraycopy(bytes, position, b, off, n)
        position += n
        return n
    }
}

/** Zeros forever, a little at a time; [close] does nothing. */
private class EndlessStream : InputStream() {
    private val reads = CountDownLatch(3)

    fun awaitReads() {
        assertTrue("download never started", reads.await(10, TimeUnit.SECONDS))
    }

    override fun read(): Int = 0

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        Thread.sleep(1)
        reads.countDown()
        val n = minOf(len, 1024)
        java.util.Arrays.fill(b, off, off + n, 0)
        return n
    }
}
