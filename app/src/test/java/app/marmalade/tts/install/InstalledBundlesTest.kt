package app.marmalade.tts.install

import java.io.File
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
 * [EngineInstaller.installedBundles] and the log line the release gate parses
 * (#51). Robolectric for the real org.json the installer reads meta with.
 */
@RunWith(RobolectricTestRunner::class)
class InstalledBundlesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var installer: TestInstaller

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        installer = TestInstaller(EngineFilesDir { filesDir }, FakeNativeEngineHandle(), FakeHttpFetcher())
    }

    /** A meta file as the installer writes it: org.json escapes the slashes. */
    private fun stage(relDir: String, url: String?, sha: String?): File {
        val dir = File(filesDir, "engines/$relDir").apply { mkdirs() }
        if (url != null && sha != null) {
            File(dir, ".install_meta.json")
                .writeText("""{"archive_sha256":"$sha","archive_url":"${url.replace("/", "\\/")}"}""")
        }
        return dir
    }

    private fun catalog(name: String) = EngineCatalog.byName(name)!!.archive

    /** #65: an install from an archive with the same files (another container) is current. */
    @Test
    fun anInstallFromAnArchiveWithTheSameFilesIsCurrent() {
        val old = "ab".repeat(32)
        val archive = EngineArchive(
            url = "https://example.test/releases/download/v29/x.tar.gz",
            sha256 = "cd".repeat(32),
            sizeBytes = 1L,
            sameContentAs = setOf(old),
        )
        assertTrue(InstalledBundle("x", "https://example.test/releases/download/v27/x.tar.bz2", old, archive).isCurrent)
        assertTrue(InstalledBundle("x", archive.url, archive.sha256, archive).isCurrent)
        assertFalse(InstalledBundle("x", null, "ef".repeat(32), archive).isCurrent)
        assertFalse(InstalledBundle("x", null, null, archive).isCurrent)
    }

    @Test
    fun reportsWhatEachEngineOnDiskWasInstalledFrom() = runTest {
        val french = catalog("pocket-tts-fr")
        val old = "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/v22/pocket-tts-fr.tar.gz"
        stage("pocket-tts-fr", old, "ab".repeat(32))
        // Kitten's 1.3.x download: no catalog engine since #235, so not listed
        // (start-up deletes it, RetiredEngineFiles).
        val kittenOld = "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/v31/kitten-direct-v0_8.tar.gz"
        stage("kitten-direct-v0_8", kittenOld, "cd".repeat(32))
        val german = catalog("pocket-tts-de")
        stage("pocket-tts-de", german.url, german.sha256)
        val germanRelease = InstalledBundle.releaseOf(german.url)
        val pocket = stage("pocket-tts-en-v2026_04", url = null, sha = null)
        val pack = VoicePackCatalog.all.first()
        stage("${pack.engine}/packs/${pack.id}", pack.archive.url, pack.archive.sha256)

        val byName = installer.installedBundles().associateBy { it.name }

        // The other Pocket languages aren't on disk, so they aren't listed.
        assertEquals(
            setOf("pocket-tts-fr", "pocket-tts-de", "pocket-tts-en-v2026_04", "${pack.engine}:${pack.id}"),
            byName.keys,
        )
        assertEquals(
            "pocket-tts-fr installed=v22 catalog=${InstalledBundle.releaseOf(french.url)} OUTDATED sha=abababababab",
            byName.getValue("pocket-tts-fr").logLine(),
        )
        assertEquals(
            "pocket-tts-de installed=$germanRelease catalog=$germanRelease current sha=${german.sha256.take(12)}",
            byName.getValue("pocket-tts-de").logLine(),
        )
        assertEquals(
            "pocket-tts-en-v2026_04 installed=? catalog=${InstalledBundle.releaseOf(catalog("pocket-tts-en-v2026_04").url)} OUTDATED sha=?",
            byName.getValue("pocket-tts-en-v2026_04").logLine(),
        )
        assertEquals(true, byName.getValue("${pack.engine}:${pack.id}").isCurrent)
        // Read-only: unlike verify(), a missing meta isn't stamped as current.
        assertFalse(File(pocket, ".install_meta.json").exists())
    }

    @Test
    fun releaseOfReadsTheTagOrGivesUp() {
        assertEquals(
            "v31",
            InstalledBundle.releaseOf("https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/v31/kitten-direct-v0_8.tar.gz"),
        )
        assertEquals("?", InstalledBundle.releaseOf("https://test/ferret.tar.bz2"))
        assertEquals("?", InstalledBundle.releaseOf(null))
    }
}
