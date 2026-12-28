package app.marmalade.tts.install

import app.marmalade.tts.R
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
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
 * A user's download whose connection drops is retried up to three times,
 * resuming from the partial each time, before it shows Failed (#349). Only a
 * connection problem retries; a Cancel stops it at once.
 *
 * [TestInstaller] pauses 0 ms between tries unless a test sets
 * [TestInstaller.retryPausesMs]. Robolectric for the real org.json the Pocket
 * fixture's layout check needs ([EngineInstallerTest]).
 */
@RunWith(RobolectricTestRunner::class)
class EngineInstallerRetryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
    }

    @Test
    fun `a download that drops twice resumes and installs without showing Failed`() = runTest {
        val (descriptor, archive) = bundle()
        lateinit var installer: TestInstaller
        val fetcher = DroppingFetcher(archive, drops = 2) { installer.state(descriptor.name).value }
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        val result = installer.install(descriptor) {}

        assertTrue("got $result", result.isSuccess)
        assertEquals(InstallState.Installed, installer.state(descriptor.name).value)
        assertEquals("first try plus two retries", 3, fetcher.offsets.size)
        val third = archive.size / 3
        assertEquals("each retry resumed from the partial", listOf(0L, third.toLong(), 2L * third), fetcher.offsets)
        assertTrue(
            "the card kept showing the download between tries: ${fetcher.statesAtOpen}",
            fetcher.statesAtOpen.drop(1).all { it is InstallState.Downloading },
        )
    }

    @Test
    fun `a download that drops four times fails with the connection reason after three retries`() = runTest {
        val (descriptor, archive) = bundle()
        val fetcher = DroppingFetcher(archive, drops = 4, chunk = archive.size / 8)
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        val result = installer.install(descriptor) {}

        assertEquals("first try plus three retries, no more", 4, fetcher.offsets.size)
        val error = result.exceptionOrNull()
        assertTrue("got $error", error is InstallException && error.failure == InstallFailure.CONNECTION)
        val failed = installer.state(descriptor.name).value as InstallState.Failed
        assertEquals(InstallFailure.CONNECTION, failed.failure)
        val partial = File(filesDir, "engines/${descriptor.name}.archive.tmp")
        assertEquals("kept so the user's Retry resumes", 4L * (archive.size / 8), partial.length())
        assertEquals(partial.length(), failed.partialDownloadBytes)
    }

    @Test
    fun `a voice pack download is retried too`() = runTest {
        val (pack, archive) = pack()
        val fetcher = DroppingFetcher(archive, drops = 1)
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        val result = installer.installPack(pack) {}

        assertTrue("got $result", result.isSuccess)
        assertEquals(2, fetcher.offsets.size)
        assertEquals(InstallState.Installed, installer.packState(pack.id).value)
    }

    @Test
    fun `cancel during the pause between tries stops at once and deletes the partial`() = runTest {
        val (descriptor, archive) = bundle()
        val fetcher = DroppingFetcher(archive, drops = 4)
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)
        installer.retryPausesMs = listOf(30_000L, 30_000L, 30_000L)

        val startedAt = System.nanoTime()
        val install = async(start = CoroutineStart.UNDISPATCHED) { installer.install(descriptor) {} }
        assertTrue("the first try never dropped", fetcher.firstDrop.await(10, TimeUnit.SECONDS))
        installer.cancelInstall(descriptor.name)
        val result = install.await()

        assertTrue("got $result", result.exceptionOrNull() is InstallCancelledException)
        assertTrue("didn't wait out the pause", System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(10))
        assertEquals("no retry after the Cancel", 1, fetcher.offsets.size)
        assertFalse(File(filesDir, "engines/${descriptor.name}.archive.tmp").exists())
        assertEquals(InstallState.NotInstalled, installer.state(descriptor.name).value)
    }

    @Test
    fun `a missing download is not retried`() = runTest {
        val (descriptor, archive) = bundle()
        val fetcher = DroppingFetcher(archive, drops = 0, openFailure = InstallException(InstallFailure.NOT_AVAILABLE, "gone"))
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        installer.install(descriptor) {}

        assertEquals(1, fetcher.offsets.size)
        assertEquals(InstallFailure.NOT_AVAILABLE, (installer.state(descriptor.name).value as InstallState.Failed).failure)
    }

    @Test
    fun `an HTTP error or a full disk is not retried and keeps its own reason`() = runTest {
        val (descriptor, archive) = bundle()
        val serverError = DroppingFetcher(archive, drops = 0, openFailure = IOException("HTTP 500"))
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), serverError)
        installer.install(descriptor) {}
        assertEquals(1, serverError.offsets.size)
        assertEquals(null, (installer.state(descriptor.name).value as InstallState.Failed).failure)

        val full = DroppingFetcher(archive, drops = 4, dropWith = { IOException("write failed: ENOSPC (No space left on device)") })
        val second = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), full)
        second.install(descriptor) {}
        assertEquals(1, full.offsets.size)
        assertEquals(InstallFailure.NO_SPACE, (second.state(descriptor.name).value as InstallState.Failed).failure)
    }

    @Test
    fun `an automatic update keeps its own retry policy`() = runTest {
        val (descriptor, archive) = bundle()
        val fetcher = DroppingFetcher(archive, drops = 1)
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        val result = installer.installViaDescriptor(descriptor, {}, InstallStop())

        assertEquals("AutoUpdates retries it later, not the installer", 1, fetcher.offsets.size)
        assertTrue(result.isFailure)
        assertEquals(InstallFailure.CONNECTION, (installer.state(descriptor.name).value as InstallState.Failed).failure)
    }

    /**
     * What Android's HttpURLConnection throws when the other end closes the
     * connection normally before the body is complete (#425).
     */
    private val earlyCloses = listOf<() -> IOException>(
        { ProtocolException("unexpected end of stream") },
        { EOFException("Read error") },
        { IOException("unexpected end of stream on Connection", EOFException("no content")) },
    )

    @Test
    fun `a download the other end closed early is retried like a dropped one`() = runTest {
        val (descriptor, archive) = bundle()
        for ((i, close) in earlyCloses.withIndex()) {
            val files = tempFolder.newFolder("early$i")
            val fetcher = DroppingFetcher(archive, drops = 2, dropWith = close)
            val installer = TestInstaller(EngineFilesDir { files }, FakeNativeEngineHandle(), fetcher)

            val result = installer.install(descriptor) {}

            assertTrue("${close()}: $result", result.isSuccess)
            val third = archive.size / 3
            assertEquals(listOf(0L, third.toLong(), 2L * third), fetcher.offsets)
        }
    }

    @Test
    fun `a download closed early on every try fails with the connection reason`() = runTest {
        val (descriptor, archive) = bundle()
        for ((i, close) in earlyCloses.withIndex()) {
            val files = tempFolder.newFolder("closed$i")
            val fetcher = DroppingFetcher(archive, drops = 0, openFailure = close())
            val installer = TestInstaller(EngineFilesDir { files }, FakeNativeEngineHandle(), fetcher)

            installer.install(descriptor) {}

            assertEquals(4, fetcher.offsets.size)
            assertEquals(InstallFailure.CONNECTION, (installer.state(descriptor.name).value as InstallState.Failed).failure)
        }
    }

    @Test
    fun `an automatic update closed early counts as cut off`() = runTest {
        val (descriptor, archive) = bundle()
        for ((i, close) in earlyCloses.withIndex()) {
            val files = tempFolder.newFolder("auto$i")
            val fetcher = DroppingFetcher(archive, drops = 9, dropWith = close)
            val installer = TestInstaller(EngineFilesDir { files }, FakeNativeEngineHandle(), fetcher)

            val inBackground = installer.installViaDescriptor(descriptor, {}, InstallStop(backgrounded = { true }))
            assertTrue("${inBackground.exceptionOrNull()}", inBackground.exceptionOrNull() is InstallInterruptedException)
            assertEquals("no error card for it", InstallState.NotInstalled, installer.state(descriptor.name).value)

            val onScreen = installer.installViaDescriptor(descriptor, {}, InstallStop())
            assertTrue("AutoUpdates tries it again", onScreen.exceptionOrNull()!!.isConnectionLoss())
        }
    }

    @Test
    fun `a damaged archive that ends early while unpacking is not a connection problem`() = runTest {
        // A whole download (its sha is right) that is only the start of a gzip: unpacking throws an EOFException.
        val broken = byteArrayOf(0x1F, 0x8B.toByte(), 8)
        val (descriptor, _) = bundle()
        val damaged = descriptor.copy(
            archive = descriptor.archive.copy(sha256 = sha256Hex(broken), sizeBytes = broken.size.toLong()),
        )
        val fetcher = DroppingFetcher(broken, drops = 0)
        val installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), fetcher)

        val error = installer.install(damaged) {}.exceptionOrNull()

        assertTrue("got $error", error is EOFException)
        assertEquals(1, fetcher.offsets.size)
        assertEquals(null, (installer.state(descriptor.name).value as InstallState.Failed).failure)
    }

    @Test
    fun `a TLS handshake failure counts as a connection problem`() {
        assertTrue(SSLHandshakeException("filtered").isConnectionLoss())
        assertTrue(IOException("wrapped", javax.net.ssl.SSLException("Read error: Connection reset by peer")).isConnectionLoss())
        assertFalse(IOException("HTTP 503").isConnectionLoss())
    }

    @Test
    fun `retries pause 2, 5 and 10 seconds`() {
        assertEquals(listOf(2_000L, 5_000L, 10_000L), EngineInstaller.DOWNLOAD_RETRY_PAUSES_MS)
    }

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
    private fun bundle(): Pair<EngineDescriptor, ByteArray> {
        val archive = buildArchive(EngineInstallerTest.BUNDLE_LAYOUT, EngineInstallerTest.ARCHIVE_ROOT)
        val descriptor = EngineDescriptor(
            name = EngineInstallerTest.ENGINE_NAME,
            displayName = "Pocket TTS",
            intro = EngineIntro.Credit(R.plurals.engine_pocket_card_line, R.plurals.engine_pocket_line),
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
            languageCodes = listOf("en"),
        )
        return descriptor to archive
    }
}

/**
 * Serves [bytes] with HTTP Range support. Each of the first [drops] opens
 * serves [chunk] more bytes and then fails the next read with [dropWith], as
 * a dropped connection does; later opens serve the rest. [openFailure], when
 * set, is thrown by every open instead (an HTTP error).
 */
private class DroppingFetcher(
    private val bytes: ByteArray,
    private val drops: Int,
    private val chunk: Int = bytes.size / 3,
    private val openFailure: IOException? = null,
    private val dropWith: () -> IOException = { SocketException("Connection reset") },
    private val stateNow: () -> InstallState? = { null },
) : HttpFetcher {
    /** The `fromBytes` of every open, in order. */
    val offsets = mutableListOf<Long>()

    /** The target's install state at every open. */
    val statesAtOpen = mutableListOf<InstallState?>()

    val firstDrop = CountDownLatch(1)

    override fun open(url: String): InputStream = throw IOException("unused")

    override fun openRange(url: String, fromBytes: Long, onConnection: (abort: () -> Unit) -> Unit): RangeResult {
        offsets += fromBytes
        statesAtOpen += stateNow()
        openFailure?.let { throw it }
        val dropsAt = if (offsets.size <= drops) (fromBytes + chunk).toInt() else bytes.size
        val stream = object : InputStream() {
            private var position = fromBytes.toInt()

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (position >= bytes.size) return -1
                if (position >= dropsAt) {
                    firstDrop.countDown()
                    throw dropWith()
                }
                val n = minOf(len, dropsAt - position)
                System.arraycopy(bytes, position, b, off, n)
                position += n
                return n
            }
        }
        return RangeResult(stream = stream, startedAtBytes = fromBytes)
    }
}
