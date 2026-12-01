package app.marmalade.tts.install

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #267: the install-Pocket notification is for an upgrade from an older version, never a fresh install. */
class AppUpgradeTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val v140 = 10040000L

    @Test
    fun `a fresh install is no upgrade, its later starts neither`() {
        val files = tempFolder.newFolder()
        assertFalse(AppUpgrade.recordStart(files, v140, hadDatabase = false))
        assertFalse(AppUpgrade.takeNotice(files))
        assertFalse(AppUpgrade.wasUpgraded(files))
        assertEquals(v140.toString(), File(files, AppUpgrade.VERSION_FILE).readText())
        // Its database exists from now on; the version file says it was this version.
        assertFalse(AppUpgrade.recordStart(files, v140, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    @Test
    fun `an upgrade from 1_3_x, which wrote no version file, is told by its database`() {
        val files = tempFolder.newFolder()
        assertFalse(AppUpgrade.wasUpgraded(files))
        assertTrue(AppUpgrade.recordStart(files, v140, hadDatabase = true))
        assertTrue(AppUpgrade.takeNotice(files))
        // An upgrader stays one (the missing-engine notification asks this).
        assertTrue(AppUpgrade.wasUpgraded(files))
        // Once per upgrade.
        assertFalse(AppUpgrade.takeNotice(files))
        assertFalse(AppUpgrade.recordStart(files, v140, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    @Test
    fun `an upgrade from an older 1_4 is told by the version file, a same-version reinstall isn't one`() {
        val files = tempFolder.newFolder()
        AppUpgrade.recordStart(files, v140, hadDatabase = false)
        assertTrue(AppUpgrade.recordStart(files, v140 + 10, hadDatabase = true))
        assertTrue(AppUpgrade.takeNotice(files))
        // Reinstalling the same version (adb install -r) or going back isn't an upgrade.
        assertFalse(AppUpgrade.recordStart(files, v140 + 10, hadDatabase = true))
        assertFalse(AppUpgrade.recordStart(files, v140, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    @Test
    fun `an upgrade from before 1_4_0 leaves the intro due until setup reaches Update completed (#268, #290)`() {
        // 1.3.x wrote no version file: its database tells.
        val from13 = tempFolder.newFolder()
        AppUpgrade.recordStart(from13, v140 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from13))
        // Later starts keep it due (the intro opens on each launch) until setup reaches "Update completed".
        AppUpgrade.recordStart(from13, v140 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from13))
        AppUpgrade.clearIntro(from13)
        assertFalse(AppUpgrade.introPending(from13))
        // A later upgrade (1.4.0 to 1.4.1) doesn't bring it back.
        AppUpgrade.recordStart(from13, v140 + 14, hadDatabase = true)
        assertFalse(AppUpgrade.introPending(from13))

        // An older versionCode on file (a 1.3.4 that already wrote one, an RC before 1.4.0) counts too.
        val from134 = tempFolder.newFolder()
        File(from134, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(from134, v140 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from134))
    }

    @Test
    fun `a fresh install or an upgrade from 1_4_0 on never gets the intro`() {
        val fresh = tempFolder.newFolder()
        AppUpgrade.recordStart(fresh, v140 + 4, hadDatabase = false)
        assertFalse(AppUpgrade.introPending(fresh))
        AppUpgrade.recordStart(fresh, v140 + 14, hadDatabase = true)
        assertFalse(AppUpgrade.introPending(fresh))
    }

    @Test
    fun `an unreadable version file is no upgrade, and is replaced whole (#312 L8)`() {
        for (junk in listOf("", "garbage")) {
            val files = tempFolder.newFolder()
            File(files, AppUpgrade.VERSION_FILE).writeText(junk)

            assertFalse("'$junk' counts as no upgrade", AppUpgrade.recordStart(files, v140, hadDatabase = true))
            assertFalse(AppUpgrade.introPending(files))
            assertFalse(AppUpgrade.takeNotice(files))
            assertEquals(v140.toString(), File(files, AppUpgrade.VERSION_FILE).readText())
            assertFalse("no temporary file left", File(files, AppUpgrade.VERSION_FILE + ".tmp").exists())
        }
    }
}
