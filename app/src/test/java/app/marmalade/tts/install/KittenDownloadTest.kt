package app.marmalade.tts.install

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Issue #112: Kitten is a download (engines release v31), no longer a copy
 * inside the APK. Up to v22 the download was the pre-1.2 single kitten.onnx,
 * which the layout check rejects.
 *
 * The download is made by `scripts/kitten-stream/pack.py`. To check a rebuilt
 * archive through the installer before publishing it, point
 * `KITTEN_DOWNLOAD_ARCHIVE` at it and run this class; without it that test is
 * skipped.
 */
@RunWith(RobolectricTestRunner::class)
class KittenDownloadTest {

    // Under build/, not /tmp: the archive test unpacks ~50 MB.
    @get:Rule val tmp = TemporaryFolder(File("build/tmp").apply { mkdirs() })

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val catalog = EngineCatalog.byName(kitten)!!
    private val dir get() = File(tmp.root, "engines/$kitten")

    private fun installedFiles(): Map<String, ByteArray> =
        dir.walkTopDown().filter { it.isFile && it.name != ".install_meta.json" }
            .associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }

    private suspend fun installFrom(descriptor: EngineDescriptor, archive: File): Result<Unit> {
        val fetcher = FakeHttpFetcher().apply { streams[descriptor.archive.url] = { archive.inputStream() } }
        return TestInstaller(EngineFilesDir { tmp.root }, FakeNativeEngineHandle(), fetcher).install(descriptor) {}
    }

    @Test
    fun `the catalog's fingerprint is the SHA256SUMS of its download`() {
        assertEquals(
            "A new Kitten download needs its SHA256SUMS hash in KITTEN_DIRECT's contentFingerprint " +
                "and in PACKED_FROM here (pack.py prints it).",
            PACKED_FROM[catalog.archive.sha256],
            catalog.archive.contentFingerprint,
        )
        assertEquals(catalog.archive.contentFingerprint, sha256Hex(V31_SUMS))
    }

    @Test
    fun `the archive to publish installs with every file its SHA256SUMS lists`() = runTest {
        val path = System.getenv("KITTEN_DOWNLOAD_ARCHIVE")
        assumeTrue("set KITTEN_DOWNLOAD_ARCHIVE to the packed archive", !path.isNullOrBlank())
        val archive = File(path!!)
        assertEquals("size in the catalog", catalog.archive.sizeBytes, archive.length())

        // The catalog descriptor exactly as shipped: its URL, sha256 and size.
        val result = installFrom(catalog, archive)
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        val files = installedFiles()
        val sums = files.getValue(EngineInstaller.CONTENT_FINGERPRINT_FILE)
        assertEquals("fingerprint", catalog.archive.contentFingerprint, sha256Hex(sums))
        val listed = String(sums).lines().filter { it.isNotBlank() }
            .associate { line -> line.substringAfter("  ") to line.substringBefore("  ") }
        assertEquals(listed.keys + EngineInstaller.CONTENT_FINGERPRINT_FILE, files.keys)
        for ((name, sha) in listed) assertEquals(name, sha, sha256Hex(files.getValue(name)))
        assertEquals(catalog.installedSizeBytes, files.values.sumOf { it.size.toLong() })
        assertEquals(InstallState.Installed, TestInstaller(EngineFilesDir { tmp.root }, FakeNativeEngineHandle(), FakeHttpFetcher()).verify(kitten))
    }

    /** A Kitten in the streaming layout with placeholder files, [sums] as its SHA256SUMS, recorded as v22. */
    private fun kittenRecordedAsV22(sums: ByteArray) {
        dir.mkdirs()
        File(dir, "planner.onnx").writeBytes(ByteArray(1_100_000))
        File(dir, "gen.onnx").writeBytes(ByteArray(1_100_000))
        for (voice in KittenDirectVoiceCatalog.voices) {
            for (table in listOf("voices", "genstats")) {
                File(dir, "$table/${voice.displayName.lowercase()}.bin").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(16))
            }
        }
        File(dir, "SHA256SUMS").writeBytes(sums)
        File(dir, ".install_meta.json").writeText("""{"archive_sha256":"$V22_SHA256"}""")
    }

    private fun installer() = EngineInstaller(
        filesDir = { tmp.root },
        engineHandle = { },
        httpFetcher = { _ -> throw IOException("no downloads in this test") },
    )

    @Test
    fun `a Kitten copied from the APK by 1_3 counts as installed and current`() = runTest {
        // 1.3.x copied Kitten from the APK and recorded the catalog entry of its
        // day, v22; its files are v31's. A build without that copy must not offer
        // those users a download of the same files.
        kittenRecordedAsV22(V31_SUMS)

        assertEquals(InstallState.Installed, installer().verify(kitten))
        assertTrue(
            "re-stamped as v31",
            File(dir, ".install_meta.json").readText().contains(catalog.archive.sha256),
        )
    }

    @Test
    fun `start-up's bundle line agrees with the Engines screen on that Kitten`() = runTest {
        // #179: the start-up EngineBundle line read the meta alone and called it
        // OUTDATED until the Engines screen re-stamped it; the release gate then
        // refused to time it.
        kittenRecordedAsV22(V31_SUMS)

        val bundle = installer().installedBundles().single { it.name == kitten }
        assertTrue(bundle.logLine(), bundle.isCurrent)
        assertEquals(catalog.archive.sha256, bundle.installedSha256)
        assertTrue(
            "re-stamped as v31",
            File(dir, ".install_meta.json").readText().contains(catalog.archive.sha256),
        )

        // The fingerprint is enough when the meta is gone, too.
        File(dir, ".install_meta.json").delete()
        assertTrue(installer().installedBundles().single { it.name == kitten }.isCurrent)

        // An older Kitten under the same record stays outdated, unstamped.
        kittenRecordedAsV22("not v31\n".toByteArray())
        assertFalse(installer().installedBundles().single { it.name == kitten }.isCurrent)
        assertTrue(File(dir, ".install_meta.json").readText().contains(V22_SHA256))
    }

    @Test
    fun `an older Kitten under the v22 entry is offered the update`() = runTest {
        // 1.2.x copied the pre-#17 planner (other SHA256SUMS, or none before #17 B).
        kittenRecordedAsV22("not v31\n".toByteArray())
        assertTrue(installer().verify(kitten) is InstallState.Outdated)

        File(dir, "SHA256SUMS").delete()
        assertTrue(installer().verify(kitten) is InstallState.Outdated)
    }

    @Test
    fun `the v22 layout fails the install`() = runTest {
        // What the old catalog entry delivered (#112's repro): one kitten.onnx and the voices.
        val v22 = buildMap {
            put("kitten.onnx", ByteArray(1_100_000))
            for (voice in KittenDirectVoiceCatalog.voices) put("voices/${voice.displayName.lowercase()}.bin", ByteArray(16))
        }
        val archive = File(tmp.root, "v22.tar.gz").apply { writeBytes(buildArchive(v22, catalog.archive.archiveRoot, gzip = true)) }
        val descriptor = catalog.copy(
            archive = catalog.archive.copy(sha256 = sha256Hex(archive.readBytes()), sizeBytes = archive.length()),
        )
        val result = installFrom(descriptor, archive)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message, result.exceptionOrNull()?.message!!.contains("verification failed"))
        assertFalse(dir.exists())
    }

    private companion object {
        /** The Kitten entry up to 1.3.x: the pre-1.2 single kitten.onnx, never fetched by them. */
        const val V22_SHA256 = "591e1e163f7804c9673c8d2b63d6eb5f43bb2f2b620580af84dd32c55b283199"

        /** The v31 bundle's SHA256SUMS, as 1.3.x copied it from the APK. */
        val V31_SUMS: ByteArray =
            KittenDownloadTest::class.java.getResourceAsStream("/kitten-direct-v31.SHA256SUMS")!!.use { it.readBytes() }

        /**
         * sha256 of each published Kitten download → sha256 of the
         * SHA256SUMS it carries (pack.py prints both).
         */
        val PACKED_FROM = mapOf(
            // engines release v31 (#112)
            "9370e0b6f808984c632bb11793d26502cdeef897e906fa3d72d62bc32304323d" to
                "2cf088028b3acbda3e3c1651070432ee3ed10c4e1447efe3d46ec735d0c98c2f",
        )
    }
}
