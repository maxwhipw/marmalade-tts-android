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

    /** 2.0.0's versionCode (#333). */
    private val v200 = 20000000L

    /** The internal 2.0.0 test builds, named 1.4.0 before the rename (#333), ran at this versionCode. */
    private val rcNamed140 = 10040000L

    @Test
    fun `a fresh install is no upgrade, its later starts neither`() {
        val files = tempFolder.newFolder()
        assertFalse(AppUpgrade.recordStart(files, v200, hadDatabase = false))
        assertFalse(AppUpgrade.takeNotice(files))
        assertFalse(AppUpgrade.wasUpgraded(files))
        assertEquals(v200.toString(), File(files, AppUpgrade.VERSION_FILE).readText())
        // Its database exists from now on; the version file says it was this version.
        assertFalse(AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    @Test
    fun `an upgrade from 1_3_x, which wrote no version file, is told by its database`() {
        val files = tempFolder.newFolder()
        assertFalse(AppUpgrade.wasUpgraded(files))
        assertTrue(AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertTrue(AppUpgrade.takeNotice(files))
        // An upgrader stays one (the missing-engine notification asks this).
        assertTrue(AppUpgrade.wasUpgraded(files))
        // Once per upgrade.
        assertFalse(AppUpgrade.takeNotice(files))
        assertFalse(AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    @Test
    fun `an upgrade from an older 2_0 is told by the version file, a same-version reinstall isn't one`() {
        val files = tempFolder.newFolder()
        AppUpgrade.recordStart(files, v200, hadDatabase = false)
        assertTrue(AppUpgrade.recordStart(files, v200 + 10, hadDatabase = true))
        assertTrue(AppUpgrade.takeNotice(files))
        // Reinstalling the same version (adb install -r) or going back isn't an upgrade.
        assertFalse(AppUpgrade.recordStart(files, v200 + 10, hadDatabase = true))
        assertFalse(AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertFalse(AppUpgrade.takeNotice(files))
    }

    /**
     * R4 Fa L1: the markers come before the version. A marker that can't be
     * created (here a dangling link where the file goes; in the field, a
     * process killed between the two writes) leaves the old version on file,
     * so the next start sees the upgrade again instead of losing it.
     */
    @Test
    fun `an upgrade whose markers aren't all there yet is seen again at the next start`() {
        val files = tempFolder.newFolder()
        val blocked = File(files, AppUpgrade.UPGRADED_FILE)
        java.nio.file.Files.createSymbolicLink(blocked.toPath(), File(files, "missing/target").toPath())
        assertTrue(AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertFalse(File(files, AppUpgrade.VERSION_FILE).exists())

        blocked.delete()
        assertTrue("seen again", AppUpgrade.recordStart(files, v200, hadDatabase = true))
        assertTrue(AppUpgrade.wasUpgraded(files))
        assertTrue(AppUpgrade.introPending(files))
        assertTrue(AppUpgrade.takeNotice(files))
        assertEquals(v200.toString(), File(files, AppUpgrade.VERSION_FILE).readText())
        assertFalse(AppUpgrade.recordStart(files, v200, hadDatabase = true))
    }

    @Test
    fun `an upgrade from 1_3_x leaves the intro due until setup reaches Update completed (#268, #290)`() {
        // 1.3.x wrote no version file: its database tells.
        val from13 = tempFolder.newFolder()
        AppUpgrade.recordStart(from13, v200 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from13))
        // Later starts keep it due (the intro opens on each launch) until setup reaches "Update completed".
        AppUpgrade.recordStart(from13, v200 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from13))
        AppUpgrade.clearIntro(from13)
        assertFalse(AppUpgrade.introPending(from13))
        // A later upgrade (2.0.0 to 2.0.1) doesn't bring it back.
        AppUpgrade.recordStart(from13, v200 + 14, hadDatabase = true)
        assertFalse(AppUpgrade.introPending(from13))

        // A 1.3.x versionCode on file (a 1.3.4 that already wrote one, an RC before the voice change) counts too.
        val from134 = tempFolder.newFolder()
        File(from134, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(from134, v200 + 4, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(from134))
    }

    @Test
    fun `a 2_0_0 test build named 1_4_0 updated to 2_0_0 is a later upgrade, not a 1_3_x one (#333)`() {
        // Its version file says 10040000, which it wrote at its own first start.
        val rc = tempFolder.newFolder()
        AppUpgrade.recordStart(rc, rcNamed140, hadDatabase = false)
        assertFalse(AppUpgrade.introPending(rc))

        assertTrue(AppUpgrade.recordStart(rc, v200, hadDatabase = true))
        assertFalse("no second upgrade intro", AppUpgrade.introPending(rc))
        // Like any later upgrade: its notice is the install-Pocket check, if anything.
        assertTrue(AppUpgrade.takeNotice(rc))
        assertEquals(v200.toString(), File(rc, AppUpgrade.VERSION_FILE).readText())

        // An RC whose intro was still due when it updated keeps it due until setup completes.
        val rcMidSetup = tempFolder.newFolder()
        AppUpgrade.recordStart(rcMidSetup, rcNamed140, hadDatabase = true) // from 1.3.x: intro due
        assertTrue(AppUpgrade.introPending(rcMidSetup))
        AppUpgrade.recordStart(rcMidSetup, v200, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(rcMidSetup))
    }

    @Test
    fun `the threshold sits between 1_3_x and the first build after it`() {
        assertTrue(10030040L < AppUpgrade.FIRST_AFTER_1_3_X) // 1.3.4
        assertEquals(rcNamed140, AppUpgrade.FIRST_AFTER_1_3_X)
        assertTrue(v200 > AppUpgrade.FIRST_AFTER_1_3_X)
    }

    @Test
    fun `a fresh install or an upgrade from 2_0_0 on never gets the intro`() {
        val fresh = tempFolder.newFolder()
        AppUpgrade.recordStart(fresh, v200 + 4, hadDatabase = false)
        assertFalse(AppUpgrade.introPending(fresh))
        AppUpgrade.recordStart(fresh, v200 + 14, hadDatabase = true)
        assertFalse(AppUpgrade.introPending(fresh))
    }

    @Test
    fun `an unreadable version file is no upgrade, and is replaced whole (#312 L8)`() {
        for (junk in listOf("", "garbage")) {
            val files = tempFolder.newFolder()
            File(files, AppUpgrade.VERSION_FILE).writeText(junk)

            assertFalse("'$junk' counts as no upgrade", AppUpgrade.recordStart(files, v200, hadDatabase = true))
            assertFalse(AppUpgrade.introPending(files))
            assertFalse(AppUpgrade.takeNotice(files))
            assertEquals(v200.toString(), File(files, AppUpgrade.VERSION_FILE).readText())
            assertFalse("no temporary file left", File(files, AppUpgrade.VERSION_FILE + ".tmp").exists())
        }
    }
}
