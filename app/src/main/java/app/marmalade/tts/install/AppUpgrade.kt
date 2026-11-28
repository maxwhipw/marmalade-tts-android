package app.marmalade.tts.install

import java.io.File

/**
 * Whether this install was upgraded from an older version, as opposed to
 * freshly installed (#267, Max 2026-11-27: the install-Pocket notification,
 * [app.marmalade.tts.service.FirstVoiceNotification], is for upgrades only;
 * a fresh install keeps its first-run path with no notification).
 *
 * Each process start records the version that runs in [VERSION_FILE]
 * ([recordStart]). A start that finds an older version there, or, before
 * any version wrote the file (1.3.x and older), finds the database an older
 * version created, is an upgrade, and leaves [NOTICE_PENDING_FILE] for the
 * update broadcast to take ([takeNotice]). A fresh install has neither file
 * nor database; reinstalling the same version finds its own version.
 * Backup is off (`allowBackup="false"`). A device-to-device transfer can
 * bring both files to a fresh install, but a fresh install never gets the
 * update broadcast, so its pending notice is never taken.
 */
object AppUpgrade {

    /** The versionCode that last ran, in `filesDir`. */
    const val VERSION_FILE = "last-run-version.txt"

    /** Present from an upgrade's first start until its notification was considered. */
    const val NOTICE_PENDING_FILE = "upgrade-notice-pending"

    /**
     * Record that [currentVersion] runs, at process start before anything
     * opens the database ([hadDatabase]: it existed already). True when the
     * version before was older.
     */
    fun recordStart(filesDir: File, currentVersion: Long, hadDatabase: Boolean): Boolean {
        val file = File(filesDir, VERSION_FILE)
        val previous = runCatching { file.readText().trim().toLong() }.getOrNull()
        val upgraded = if (previous != null) previous < currentVersion else hadDatabase
        if (previous != currentVersion) runCatching { file.writeText(currentVersion.toString()) }
        if (upgraded) runCatching { File(filesDir, NOTICE_PENDING_FILE).createNewFile() }
        return upgraded
    }

    /** Whether an upgrade's notice is pending; taking it clears it, so it is true once per upgrade. */
    fun takeNotice(filesDir: File): Boolean = File(filesDir, NOTICE_PENDING_FILE).delete()
}
