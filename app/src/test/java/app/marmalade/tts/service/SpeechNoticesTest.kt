package app.marmalade.tts.service

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.service.SpeechNotices.Attempt
import app.marmalade.tts.service.SpeechNotices.Notice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What a system-TTS speech attempt posts (#302, Max 2026-11-30). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechNoticesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val files get() = context.filesDir

    @After
    fun tearDown() {
        AppUpgrade.clearIntro(files)
    }

    private fun introDue() {
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(files))
    }

    private fun screenReader(on: Boolean) =
        shadowOf(context.getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(on)

    private fun titles() = shadowOf(manager).allNotifications.map { shadowOf(it).contentTitle.toString() }

    // -- decide: every rule of #302A -----------------------------------------

    @Test
    fun `intro due, no screen reader, not showing - the upgrade notice comes back`() {
        assertEquals(Notice.Upgrade, SpeechNotices.decide(Attempt(introPending = true, screenReaderOn = false, upgradeShowing = false)))
    }

    @Test
    fun `intro due, still showing - nothing, so no second notification and no second sound`() {
        assertEquals(Notice.None, SpeechNotices.decide(Attempt(introPending = true, screenReaderOn = false, upgradeShowing = true)))
    }

    @Test
    fun `intro due, screen reader on - no re-post, showing or not`() {
        assertEquals(Notice.None, SpeechNotices.decide(Attempt(introPending = true, screenReaderOn = true, upgradeShowing = false)))
        assertEquals(Notice.None, SpeechNotices.decide(Attempt(introPending = true, screenReaderOn = true, upgradeShowing = true)))
    }

    @Test
    fun `intro done - the upgrade notice never comes back`() {
        for (screenReaderOn in listOf(false, true)) for (showing in listOf(false, true)) {
            assertEquals(Notice.None, SpeechNotices.decide(Attempt(introPending = false, screenReaderOn = screenReaderOn, upgradeShowing = showing)))
        }
    }

    // -- onSpeechAttempt: the shade itself -----------------------------------

    @Test
    fun `swiped away, the next attempt posts it again, one at a time`() {
        introDue()
        assertTrue(SpeechNotices.onSpeechAttempt(context))
        assertEquals(listOf("Marmalade TTS major update"), titles())
        // Still showing: nothing new.
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        // Swiped away (the user's dismissal removes it from the shade): back on the next attempt.
        FirstVoiceNotification.cancel(context)
        assertTrue(SpeechNotices.onSpeechAttempt(context))
        assertEquals(listOf("Marmalade TTS major update"), titles())
    }

    @Test
    fun `a screen-reader user gets no re-post`() {
        introDue()
        screenReader(true)
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        screenReader(false)
        assertTrue(SpeechNotices.onSpeechAttempt(context))
    }

    @Test
    fun `no intro due - nothing, a fresh install or after the intro`() {
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        introDue()
        AppUpgrade.clearIntro(files)
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `notifications off for the app - nothing`() {
        introDue()
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(SpeechNotices.onSpeechAttempt(context))
    }
}
