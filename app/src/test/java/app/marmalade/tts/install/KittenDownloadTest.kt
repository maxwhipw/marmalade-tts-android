package app.marmalade.tts.install

import android.content.Context
import android.content.res.AssetManager
import androidx.test.core.app.ApplicationProvider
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
 * Issue #112: the catalog's Kitten download must be the APK's seed, so a
 * user who removes Kitten and downloads it again (and, once the seed leaves
 * the APK, every new user) gets the model this build reads. Up to v22 the
 * download was the pre-1.2 single kitten.onnx, which the layout check
 * rejects.
 *
 * The download is made by `scripts/kitten-stream/pack.py` from the seed.
 * To check a rebuilt archive through the installer before publishing it,
 * point `KITTEN_DOWNLOAD_ARCHIVE` at it and run this class; without it that
 * test is skipped.
 */
@RunWith(RobolectricTestRunner::class)
class KittenDownloadTest {

    // Under build/, not /tmp: these copy the ~50 MB seed (see EngineInstallerSeedTest).
    @get:Rule val tmp = TemporaryFolder(File("build/tmp").apply { mkdirs() })

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val assets: AssetManager = ApplicationProvider.getApplicationContext<Context>().assets
    private val catalog = EngineCatalog.byName(kitten)!!
    private val dir get() = File(tmp.root, "engines/$kitten")

    /** The seed's files by path relative to its directory, SHA256SUMS included. */
    private fun seedFiles(): Map<String, ByteArray> {
        fun walk(path: String): List<String> {
            val children = assets.list("engines-seed/$kitten/$path".trimEnd('/')).orEmpty()
            return if (children.isEmpty()) listOf(path) else children.flatMap { walk(if (path.isEmpty()) it else "$path/$it") }
        }
        return walk("").associateWith { name -> assets.open("engines-seed/$kitten/$name").use { it.readBytes() } }
    }

    private fun installedFiles(): Map<String, ByteArray> =
        dir.walkTopDown().filter { it.isFile && it.name != ".install_meta.json" }
            .associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }

    private fun assertInstalledIsTheSeed() {
        val seed = seedFiles()
        val installed = installedFiles()
        assertEquals(seed.keys.sorted(), installed.keys.sorted())
        for ((name, bytes) in seed) assertTrue(name, bytes.contentEquals(installed.getValue(name)))
    }

    private suspend fun installFrom(descriptor: EngineDescriptor, archive: File): Result<Unit> {
        val fetcher = FakeHttpFetcher().apply { streams[descriptor.archive.url] = { archive.inputStream() } }
        return TestInstaller(EngineFilesDir { tmp.root }, FakeNativeEngineHandle(), fetcher).install(descriptor) {}
    }

    @Test
    fun `the catalog's Kitten download was packed from this seed`() {
        val seedSums = sha256Hex(assets.open("engines-seed/$kitten/${EngineInstaller.SEED_FINGERPRINT}").use { it.readBytes() })
        assertEquals(
            "The Kitten seed changed (or the catalog's download did) without a matching download: " +
                "pack the seed with scripts/kitten-stream/pack.py, publish it as a new engines release, " +
                "point EngineCatalog's KITTEN_DIRECT at it and add its sha256 here.",
            PACKED_FROM[catalog.archive.sha256],
            seedSums,
        )
    }

    @Test
    fun `a download packed from the seed installs as exactly the seed`() = runTest {
        val archive = File(tmp.root, "kitten.tar.gz").apply { writeBytes(buildArchive(seedFiles(), catalog.archive.archiveRoot, gzip = true)) }
        // The real descriptor (archive root, layout check, sizes) with this archive's checksum.
        val descriptor = catalog.copy(
            archive = catalog.archive.copy(sha256 = sha256Hex(archive.readBytes()), sizeBytes = archive.length()),
        )
        val result = installFrom(descriptor, archive)
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        assertInstalledIsTheSeed()
    }

    @Test
    fun `the archive to publish installs as exactly the seed and needs no re-seed`() = runTest {
        val path = System.getenv("KITTEN_DOWNLOAD_ARCHIVE")
        assumeTrue("set KITTEN_DOWNLOAD_ARCHIVE to the packed archive", !path.isNullOrBlank())
        val archive = File(path!!)
        assertEquals("size in the catalog", catalog.archive.sizeBytes, archive.length())

        // The catalog descriptor exactly as shipped: its URL, sha256 and size.
        val result = installFrom(catalog, archive)
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        assertInstalledIsTheSeed()
        assertEquals(catalog.installedSizeBytes, installedFiles().values.sumOf { it.size.toLong() })

        // A downloaded Kitten counts as the current seed: the app-start refresh copies nothing.
        File(dir, "marker").writeText("left alone")
        val withSeed = EngineInstaller(
            filesDir = { tmp.root },
            engineHandle = { },
            httpFetcher = { _ -> throw IOException("no downloads in this test") },
            seedAssets = { assets },
        )
        assertTrue(withSeed.refreshSeed(assets, kitten).isSuccess)
        assertTrue("re-seeded a downloaded Kitten", File(dir, "marker").exists())
        assertEquals(InstallState.Installed, withSeed.verify(kitten))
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
        // day, v22; its files are v31's. A build without the seed must not offer
        // those users a download of the same files.
        kittenRecordedAsV22(V31_SUMS)

        assertEquals(InstallState.Installed, installer().verify(kitten))
        assertTrue(
            "re-stamped as v31",
            File(dir, ".install_meta.json").readText().contains(catalog.archive.sha256),
        )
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
         * sha256 of each published Kitten download → sha256 of the seed's
         * SHA256SUMS it was packed from (pack.py).
         */
        val PACKED_FROM = mapOf(
            // engines release v31 (#112)
            "9370e0b6f808984c632bb11793d26502cdeef897e906fa3d72d62bc32304323d" to
                "2cf088028b3acbda3e3c1651070432ee3ed10c4e1447efe3d46ec735d0c98c2f",
        )
    }
}
