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
}
