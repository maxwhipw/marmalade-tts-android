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
 * start-up notification to take ([takeNotice]). A fresh install has neither file
 * nor database; reinstalling the same version finds its own version.
 * Backup is off (`allowBackup="false"`). A device-to-device transfer can
 * bring 1.3.x's database (or a pending notice) to a new phone; that install
 * counts as an upgrade of that data, and its first start posts the notice.
 */
object AppUpgrade {

    /** The versionCode that last ran, in `filesDir`. */
    const val VERSION_FILE = "last-run-version.txt"

    /** Present from an upgrade's first start until its notification was considered. */
    const val NOTICE_PENDING_FILE = "upgrade-notice-pending"

    /** Present for good once an upgrade from an older version was seen ([wasUpgraded]). */
    const val UPGRADED_FILE = "upgraded-from-older"

    /**
     * Present from an upgrade from 1.3.x or earlier until the upgrade's setup
     * reaches "Update completed" (#268; #290: with the new engine installed):
     * the app opens on the upgrade intro while it is there ([introPending],
     * [clearIntro]).
     */
    const val INTRO_PENDING_FILE = "upgrade-intro-pending"

    /**
     * The lowest versionCode after 1.3.x (#268, #333): an install that last ran
     * a version below it came from 1.3.x or earlier, before the voice change,
     * and gets the upgrade intro. 2.0.0 is 20_000_000, but its internal test
     * builds, named 1.4.0 before Max renamed the release (#333), ran at
     * 10_040_000: they are past the voice change and get no second intro.
     */
    const val FIRST_AFTER_1_3_X = 10_040_000L

    /**
     * Record that [currentVersion] runs, at process start before anything
     * opens the database ([hadDatabase]: it existed already). True when the
     * version before was older.
     *
     * A version file that exists but doesn't read as a number counts as no
     * upgrade (#312 L8): only this file says which version ran, and guessing
     * "older" would re-run the 2.0.0 intro and notice. It is written to a
     * temporary file and renamed into place, so a power cut can't leave a
     * truncated version ("1004") that reads as older.
     */
    fun recordStart(filesDir: File, currentVersion: Long, hadDatabase: Boolean): Boolean {
        val file = File(filesDir, VERSION_FILE)
        val previous = runCatching { file.readText().trim().toLong() }.getOrNull()
        val upgraded = when {
            previous != null -> previous < currentVersion
            file.exists() -> false
            else -> hadDatabase
        }
        if (previous != currentVersion) runCatching {
            val tmp = File(filesDir, "$VERSION_FILE.tmp")
            tmp.writeText(currentVersion.toString())
            check(tmp.renameTo(file)) { "couldn't replace $VERSION_FILE" }
        }
        if (upgraded) runCatching {
            File(filesDir, NOTICE_PENDING_FILE).createNewFile()
            File(filesDir, UPGRADED_FILE).createNewFile()
            // No version file means 1.3.x or older too.
            if ((previous ?: 0L) < FIRST_AFTER_1_3_X) File(filesDir, INTRO_PENDING_FILE).createNewFile()
        }
        return upgraded
    }

    /** Whether the upgrade intro is still due: an upgrade from 1.3.x or earlier whose setup hasn't reached "Update completed" (#268, #290). */
    fun introPending(filesDir: File): Boolean = File(filesDir, INTRO_PENDING_FILE).exists()

    /** The upgrade's setup reached "Update completed" (#290): the intro no longer opens by itself. */
    fun clearIntro(filesDir: File) {
        File(filesDir, INTRO_PENDING_FILE).delete()
    }

    /**
     * Whether this install was ever upgraded from an older version: the
     * missing-engine notification is for upgraders only
     * ([app.marmalade.tts.service.FirstVoiceNotification.engineMissingFor]).
     */
    fun wasUpgraded(filesDir: File): Boolean = File(filesDir, UPGRADED_FILE).exists()

    /** Whether an upgrade's notice is pending, without taking it. */
    fun noticePending(filesDir: File): Boolean = File(filesDir, NOTICE_PENDING_FILE).exists()

    /** Whether an upgrade's notice is pending; taking it clears it, so it is true once per upgrade. */
    fun takeNotice(filesDir: File): Boolean = File(filesDir, NOTICE_PENDING_FILE).delete()
}
