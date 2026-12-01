package app.marmalade.tts.service

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.MainActivity
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.service.SpeechNotices.Attempt
import app.marmalade.tts.service.SpeechNotices.Notice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        java.io.File(files, SpeechNotices.TOLD_FILE).delete()
    }

    /** An alias on hidden Hindi's voice: it can't speak (#294). */
    private fun emptyAlias(id: String, name: String = id, voiceId: String = RetiredKokoro.voiceId("hf_alpha")) =
        VoiceAlias(name = name, id = id, engine = voiceId.substringBefore(':'), voiceId = voiceId, speed = 1f, effectPreset = "NONE", createdAt = 0L)

    private val priya = emptyAlias("a1", "Priya")
    private val ravi = emptyAlias("a2", "Ravi")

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

    // -- decide: every rule of #302B -----------------------------------------

    private fun attempt(
        emptyAlias: VoiceAlias? = priya,
        introPending: Boolean = false,
        screenReaderOn: Boolean = false,
        voiceInstalled: Boolean = true,
        emptyNoticeFor: String? = null,
        toldScreenReader: Boolean = false,
    ) = Attempt(
        introPending = introPending,
        screenReaderOn = screenReaderOn,
        upgradeShowing = false,
        emptyAlias = emptyAlias,
        voiceInstalled = voiceInstalled,
        emptyNoticeFor = emptyNoticeFor,
        toldScreenReader = toldScreenReader,
    )

    @Test
    fun `an alias with no voice, nothing showing - its notice, with sound`() {
        assertEquals(Notice.EmptyAlias(priya, newlyShown = true), SpeechNotices.decide(attempt()))
    }

    @Test
    fun `its notice showing for that alias - nothing`() {
        assertEquals(Notice.None, SpeechNotices.decide(attempt(emptyNoticeFor = priya.id)))
        assertEquals(Notice.None, SpeechNotices.decide(attempt(emptyNoticeFor = priya.id, screenReaderOn = true)))
    }

    @Test
    fun `its notice showing for another alias - changed to this one, silently`() {
        assertEquals(Notice.EmptyAlias(priya, newlyShown = false), SpeechNotices.decide(attempt(emptyNoticeFor = ravi.id)))
    }

    @Test
    fun `a screen-reader user gets it once per alias`() {
        assertEquals(Notice.EmptyAlias(priya, newlyShown = true), SpeechNotices.decide(attempt(screenReaderOn = true)))
        assertEquals(Notice.None, SpeechNotices.decide(attempt(screenReaderOn = true, toldScreenReader = true)))
    }

    @Test
    fun `an alias that speaks - nothing`() {
        assertEquals(Notice.None, SpeechNotices.decide(attempt(emptyAlias = null)))
        assertTrue(SpeechNotices.engineMissingMayPost(emptyAlias = null, voiceInstalled = true))
    }

    @Test
    fun `while the upgrade intro is due only the upgrade notice can post`() {
        assertEquals(Notice.Upgrade, SpeechNotices.decide(attempt(introPending = true)))
        assertEquals(Notice.None, SpeechNotices.decide(attempt(introPending = true, screenReaderOn = true)))
    }

    @Test
    fun `no voice installed at all - engine-missing speaks for it, not this notice`() {
        assertEquals(Notice.None, SpeechNotices.decide(attempt(voiceInstalled = false)))
        assertTrue(SpeechNotices.engineMissingMayPost(priya, voiceInstalled = false))
        // With a voice installed, this notice replaces engine-missing for the request.
        assertFalse(SpeechNotices.engineMissingMayPost(priya, voiceInstalled = true))
    }

    // -- onSpeechAttempt: the "has no voice" notice in the shade -------------

    private fun emptyNotices() = shadowOf(manager).allNotifications.filter {
        it.extras.containsKey(SpeechNotices.EXTRA_ALIAS_ID)
    }

    @Test
    fun `the notice names the alias, opens it in the editor, and never stacks`() {
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        val notification = emptyNotices().single()
        assertEquals("Priya has no voice", shadowOf(notification).contentTitle)
        assertEquals("An app asked Priya to speak. Tap to pick a voice for Priya.", shadowOf(notification).contentText)
        assertTrue(notification.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(notification.actions.isNullOrEmpty())
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertEquals(priya.id, SpeechNotices.aliasToOpen(context, tap))
        assertFalse(FirstVoiceNotification.opensEngines(context, tap))
        assertFalse(FirstVoiceNotification.opensIntro(context, tap))
        // Showing: nothing more.
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        // Another alias: the same notification, now naming it.
        assertTrue(SpeechNotices.onSpeechAttempt(context, ravi))
        assertEquals(listOf("Ravi has no voice"), titles())
        // Swiped away: back on the next attempt.
        manager.cancel(SpeechNotices.EMPTY_ALIAS_ID)
        assertTrue(SpeechNotices.onSpeechAttempt(context, ravi))
        assertEquals(listOf("Ravi has no voice"), titles())
    }

    @Test
    fun `a screen-reader user who swiped it away isn't told again about that alias`() {
        screenReader(true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        manager.cancel(SpeechNotices.EMPTY_ALIAS_ID)
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // Another alias is news.
        assertTrue(SpeechNotices.onSpeechAttempt(context, ravi))
        screenReader(false)
        manager.cancel(SpeechNotices.EMPTY_ALIAS_ID)
        // Without a screen reader, every attempt after a dismissal.
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
    }

    @Test
    fun `while the intro is due, an alias with no voice gets the upgrade notice instead`() {
        introDue()
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        assertEquals(listOf("Marmalade TTS major update"), titles())
        assertTrue(emptyNotices().isEmpty())
    }

    @Test
    fun `no voice installed - not posted`() {
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya, voiceInstalled = false))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `an install takes it down once the voice it named speaks`() {
        SpeechNotices.onSpeechAttempt(context, priya)
        SpeechNotices.cancelIfSpeaks(context)
        assertEquals(1, emptyNotices().size)
        // A voice that speaks (cloud voices are never empty here).
        manager.cancel(SpeechNotices.EMPTY_ALIAS_ID)
        SpeechNotices.onSpeechAttempt(context, emptyAlias("a3", "Cloud", CloudApiVoiceCatalog.voiceId("openai", "tts-1", "alloy")))
        assertEquals(1, emptyNotices().size)
        SpeechNotices.cancelIfSpeaks(context)
        assertTrue(emptyNotices().isEmpty())
    }

    @Test
    fun `only the notice's own start opens an alias`() {
        val foreign = Intent(SpeechNotices.ACTION_OPEN_ALIAS).setClassName(context, MainActivity::class.java.name)
            .putExtra(SpeechNotices.EXTRA_ALIAS_ID, priya.id)
        assertNull(SpeechNotices.aliasToOpen(context, foreign))
        assertNull(SpeechNotices.aliasToOpen(context, null))
        val engines = Intent(FirstVoiceNotification.ACTION_OPEN).setClassName(context, FirstVoiceNotification.ENTRY)
        assertNull(SpeechNotices.aliasToOpen(context, engines))
    }
}
