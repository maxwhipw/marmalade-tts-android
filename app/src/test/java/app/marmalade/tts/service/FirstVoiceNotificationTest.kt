package app.marmalade.tts.service

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.MainActivity
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The upgrade notice (#268) and the missing-voice notice (#267), and who gets which after an update (#293). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FirstVoiceNotificationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun text(notification: android.app.Notification) = shadowOf(notification).contentText.toString()

    private val v134 = 10_030_040L
    private val v200 = 20_000_000L
    private val v201 = 20_000_010L

    /** The first start of [version] on this phone, as start-up runs it, and whether it posted. */
    private fun startAfterUpdate(version: Long): Boolean {
        AppUpgrade.recordStart(context.filesDir, version, hadDatabase = true)
        return FirstVoiceNotification.postAfterUpgrade(context)
    }

    /** No voice, no notice in the shade: an app asking for English is what brings the approved one. */
    private fun assertToldWhenAnAppAsks() {
        assertTrue("nothing at start-up", shadowOf(manager).allNotifications.isEmpty())
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "eng", { false }))
        val posted = shadowOf(manager).allNotifications.single()
        assertEquals("English voice not installed", shadowOf(posted).contentTitle)
        assertTrue(text(posted).startsWith("An app wanted Marmalade TTS to speak English."))
        assertTrue(FirstVoiceNotification.opensEngines(context, shadowOf(posted.contentIntent).savedIntent))
    }

    /** #293: before the update such an install got nothing until its setup was done; the update posts nothing either. */
    @Test
    fun `a new 2_0_0 install with no voice gets nothing at the update, then the approved notice when an app asks (#293)`() {
        FirstVoiceNotification.resetRateLimit(context)
        AppUpgrade.recordStart(context.filesDir, v200, hadDatabase = false)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context))
        assertFalse(startAfterUpdate(v201))
        assertToldWhenAnAppAsks()
    }

    @Test
    fun `someone who set the 2_0_0 upgrade up and later deleted the engine gets the same (#293)`() {
        FirstVoiceNotification.resetRateLimit(context)
        java.io.File(context.filesDir, AppUpgrade.VERSION_FILE).writeText("$v134")
        assertTrue(startAfterUpdate(v200))
        FirstVoiceNotification.upgradeCompleted(context)
        // The upgrade notice counted as offering English; that was more than six hours ago.
        FirstVoiceNotification.resetRateLimit(context)
        assertFalse(startAfterUpdate(v201))
        assertFalse(UpgradeReminder.check(context))
        assertToldWhenAnAppAsks()
    }

    @Test
    fun `a 2_0_0 upgrade not set up yet gets the upgrade notice again at the next update, and its repeats go on (#293)`() {
        val files = context.filesDir
        val halfDay = UpgradeReminder.INTERVAL_MS
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("$v134")
        assertTrue(startAfterUpdate(v200))
        FirstVoiceNotification.cancel(context)

        assertTrue(startAfterUpdate(v201))
        assertEquals("Marmalade TTS major update", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)
        val postedAt = java.io.File(files, UpgradeReminder.LAST_POSTED_FILE).readText().toLong()
        FirstVoiceNotification.cancel(context)
        assertFalse(UpgradeReminder.check(context, nowMs = postedAt + halfDay - 1))
        for (repeat in 1..2) {
            assertTrue(UpgradeReminder.check(context, nowMs = postedAt + repeat * halfDay))
            assertEquals("Marmalade TTS major update", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)
            FirstVoiceNotification.cancel(context)
        }
    }

    @Test
    fun `an update straight from 1_3_4 to 2_0_1 gets the upgrade notice, as to 2_0_0 (#293)`() {
        java.io.File(context.filesDir, AppUpgrade.VERSION_FILE).delete()
        assertTrue(startAfterUpdate(v201))
        assertEquals("Marmalade TTS major update", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)
        assertTrue(AppUpgrade.introPending(context.filesDir))
    }

    @Test
    fun `an upgrade from before 2_0_0 gets the upgrade notice only, which opens the intro and downloads nothing (#268)`() = kotlinx.coroutines.test.runTest {
        val files = context.filesDir
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        // Whatever is installed (a Pocket engine, a grace user's Kitten).
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context))
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Marmalade TTS major update", shadowOf(notification).contentTitle)
        assertEquals("Some voices were replaced. Tap to set up the engines and voices.", shadowOf(notification).contentText)
        // No Download button.
        assertNull(notification.actions)
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertTrue(FirstVoiceNotification.opensIntro(context, tap))
        assertFalse(FirstVoiceNotification.opensEngines(context, tap))
        // Once per upgrade.
        FirstVoiceNotification.cancel(context)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context))
        // Only our private entry opens the intro: MainActivity is exported.
        val foreign = Intent().setClassName(context, MainActivity::class.java.name).putExtra(FirstVoiceNotification.EXTRA_OPEN_INTRO, true)
        assertFalse(FirstVoiceNotification.opensIntro(context, foreign))
        AppUpgrade.clearIntro(files)
    }

    /**
     * R4 Fa L8: setup reached "Update completed" without a Pocket download
     * taking the notice down (opened from the launcher, an engine already
     * there): the notice goes with the intro flag, so a later tap can't run
     * the whole flow again.
     */
    @Test
    fun `Update completed takes the upgrade notice down with the intro flag`() = kotlinx.coroutines.test.runTest {
        val files = context.filesDir
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context))
        assertEquals(1, shadowOf(manager).allNotifications.size)

        FirstVoiceNotification.upgradeCompleted(context)
        assertFalse(AppUpgrade.introPending(files))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `engine missing for a language goes to upgraders and new installs set up with no voice, offers that language's Pocket, one notification (#267, #269)`() {
        FirstVoiceNotification.resetRateLimit(context)
        val files = context.filesDir
        val none = { _: String -> false }
        // A fresh install with a voice, or still in setup, never gets it; one set up with none does (#317).
        AppUpgrade.recordStart(files, 10040000, hadDatabase = false)
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0) { true })
        FirstVoiceNotification.cancel(context)
        FirstVoiceNotification.resetRateLimit(context)
        // An upgraded one does: German's Pocket, by ISO-639-3 or -1.
        AppUpgrade.recordStart(files, 10040010, hadDatabase = true)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        var posted = shadowOf(manager).allNotifications.single()
        assertEquals("German voice not installed", shadowOf(posted).contentTitle)
        assertTrue(text(posted).contains("German"))
        // Rate-limited: the same engine again much later only; another one after a minute, updating the same notification.
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "de", none, nowMs = 1_000))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = 1_000))
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = FirstVoiceNotification.OTHER_ENGINE_MS))
        posted = shadowOf(manager).allNotifications.single()
        assertEquals("Italian voice not installed", shadowOf(posted).contentTitle)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = FirstVoiceNotification.OTHER_ENGINE_MS + FirstVoiceNotification.SAME_ENGINE_MS))
        FirstVoiceNotification.resetRateLimit(context)
        // Nothing to install: hidden Hindi and Chinese, a language no Pocket speaks, an engine that is installed.
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "hin", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "zh", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "kor", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "fr", { it == PocketLanguages.FRENCH.engine }, nowMs = 0))
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun `while the upgrade intro is due, engine missing leaves the upgrade notice alone (#287)`() = kotlinx.coroutines.test.runTest {
        FirstVoiceNotification.resetRateLimit(context)
        val files = context.filesDir
        val none = { _: String -> false }
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(files))
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context))

        assertFalse(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        assertEquals("Marmalade TTS major update", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)

        // Through the intro (a voice chosen): it posts as before, replacing the notice.
        AppUpgrade.clearIntro(files)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        assertTrue(shadowOf(shadowOf(manager).allNotifications.single()).contentTitle.contains("German"))
    }

    @Test
    fun `installing a Pocket engine takes it down, another engine doesn't`() {
        FirstVoiceNotification.postUpgradeNotice(context, systemLanguage = "en")
        FirstVoiceNotification.cancelForInstalled(context, VoicePackCatalog.VITS_MARMALADE_ENGINE)
        FirstVoiceNotification.cancelForInstalled(context, PocketLanguages.HINDI.engine)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        FirstVoiceNotification.cancelForInstalled(context, PocketLanguages.GERMAN.engine)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `notifications turned off post nothing`() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(FirstVoiceNotification.postUpgradeNotice(context, systemLanguage = "en"))
    }

    @Test
    fun `only the notification's own start opens Engines, and nothing downloads (#270)`() {
        fun start(component: String, action: String?) = Intent(action).setClassName(context, component)
        assertTrue(FirstVoiceNotification.opensEngines(context, start(FirstVoiceNotification.ENTRY, FirstVoiceNotification.ACTION_OPEN)))
        // MainActivity is exported: another app's intent to it doesn't count.
        assertFalse(FirstVoiceNotification.opensEngines(context, start(MainActivity::class.java.name, FirstVoiceNotification.ACTION_OPEN)))
        assertFalse(FirstVoiceNotification.opensEngines(context, start(FirstVoiceNotification.ENTRY, null)))
    }

    @Test
    fun `the tap names the engine it offers, so Engines shows it (#300)`() {
        FirstVoiceNotification.resetRateLimit(context)
        AppUpgrade.recordStart(context.filesDir, 10040010, hadDatabase = true)
        AppUpgrade.clearIntro(context.filesDir)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "fr", { false }, nowMs = 0))
        val tap = shadowOf(shadowOf(manager).allNotifications.single().contentIntent).savedIntent
        assertEquals(PocketLanguages.FRENCH.engine, FirstVoiceNotification.engineToShow(context, tap))

        fun start(component: String, engine: String?) =
            Intent(FirstVoiceNotification.ACTION_OPEN).setClassName(context, component).putExtra(FirstVoiceNotification.EXTRA_ENGINE, engine)
        // Not the notification's own start, an engine the catalog doesn't have, or an older notification without one.
        assertNull(FirstVoiceNotification.engineToShow(context, start(MainActivity::class.java.name, PocketLanguages.FRENCH.engine)))
        assertNull(FirstVoiceNotification.engineToShow(context, start(FirstVoiceNotification.ENTRY, "no-such-engine")))
        assertNull(FirstVoiceNotification.engineToShow(context, start(FirstVoiceNotification.ENTRY, null)))
        assertTrue(FirstVoiceNotification.opensEngines(context, start(FirstVoiceNotification.ENTRY, null)))
    }
}
