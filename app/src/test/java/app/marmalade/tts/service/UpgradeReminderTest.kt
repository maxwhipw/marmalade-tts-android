package app.marmalade.tts.service

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.install.AppUpgrade
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #342 (Max 2026-12-05): the upgrade notice again every 12 hours until the upgrade is set up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpgradeReminderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
    private val hour = 60 * 60_000L

    /** An upgrade from 1.3.4: the intro is due. */
    private fun upgradedFrom134() {
        File(context.filesDir, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(context.filesDir, 20_000_000, hadDatabase = true)
    }

    @Test
    fun `due when never posted, or 12 hours after the last post`() {
        assertEquals(0L, UpgradeReminder.dueInMs(null, 1_000))
        assertEquals(12 * hour - 1_000, UpgradeReminder.dueInMs(0, 1_000))
        assertEquals(0L, UpgradeReminder.dueInMs(0, 12 * hour))
        // A clock set back before the last post: due, not 12 more hours of silence.
        assertEquals(0L, UpgradeReminder.dueInMs(5_000, 1_000))
    }

    @Test
    fun `after the update's first post, the next comes 12 hours later, silently, and the alarm follows`() = kotlinx.coroutines.test.runTest {
        upgradedFrom134()
        val t0 = 1_000_000L
        assertTrue(FirstVoiceNotification.postUpgradeNotice(context, "en", nowMs = t0))
        // The first one alerts as before.
        assertEquals(Notification.GROUP_ALERT_ALL, shadowOf(notifications).allNotifications.single().groupAlertBehavior)
        // Start-up's check right after the first post: nothing more, the alarm set for 12 hours on.
        assertFalse(UpgradeReminder.check(context, nowMs = t0 + 1_000))
        assertEquals(t0 + 12 * hour, alarms.peekNextScheduledAlarm().triggerAtTime)
        // The user swiped it away; 12 hours on, the alarm posts it again, with no sound.
        FirstVoiceNotification.cancel(context)
        assertTrue(UpgradeReminder.check(context, nowMs = t0 + 12 * hour))
        val again = shadowOf(notifications).allNotifications.single()
        assertEquals("Marmalade TTS major update", shadowOf(again).contentTitle)
        // NotificationCompat's silent: alerts only as a group summary, which it isn't.
        assertEquals(Notification.GROUP_ALERT_SUMMARY, again.groupAlertBehavior)
        assertEquals(NotificationCompat.GROUP_KEY_SILENT, again.group)
        assertEquals(t0 + 24 * hour, alarms.peekNextScheduledAlarm().triggerAtTime)
    }

    @Test
    fun `no reminder once the upgrade is set up, or a Pocket engine speaks, and the alarm goes`() {
        upgradedFrom134()
        assertTrue(UpgradeReminder.check(context, nowMs = 0))
        assertTrue(alarms.peekNextScheduledAlarm() != null)
        File(context.filesDir, "engines/${PocketVoiceCatalog.ENGINE}").apply { mkdirs() }
            .let { File(it, PocketVoiceLatents.PROJECTION).writeText("x") }
        assertFalse(UpgradeReminder.check(context, nowMs = 24 * hour))
        assertNull(alarms.peekNextScheduledAlarm())

        File(context.filesDir, "engines").deleteRecursively()
        FirstVoiceNotification.upgradeCompleted(context)
        assertFalse(UpgradeReminder.check(context, nowMs = 48 * hour))
        assertNull(alarms.peekNextScheduledAlarm())
    }

    @Test
    fun `a fresh install or a later upgrade gets no reminder`() {
        AppUpgrade.recordStart(context.filesDir, 20_000_000, hadDatabase = false)
        assertFalse(UpgradeReminder.check(context, nowMs = 0))
        AppUpgrade.recordStart(context.filesDir, 20_000_010, hadDatabase = true)
        assertFalse(UpgradeReminder.check(context, nowMs = 0))
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
    }
}
