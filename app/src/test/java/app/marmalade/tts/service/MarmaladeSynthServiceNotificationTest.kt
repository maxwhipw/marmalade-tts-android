package app.marmalade.tts.service

import android.app.KeyguardManager
import android.app.Notification
import android.os.PowerManager
import android.support.v4.media.session.PlaybackStateCompat
import app.marmalade.tts.playback.ArticleView
import app.marmalade.tts.playback.NarratorState
import app.marmalade.tts.playback.OneShotView
import app.marmalade.tts.playback.Origin
import app.marmalade.tts.playback.PausedBy
import app.marmalade.tts.playback.Status
import androidx.core.app.NotificationCompat
import app.marmalade.tts.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * #94: Android 14+ lets the user swipe away a foreground service's
 * notification despite setOngoing. Every notification the service posts must
 * stop the read when dismissed, or the audio plays on with no controls.
 * (Swiping away the shade's media player is not a dismissal: SystemUI only
 * hides it and tells the app nothing.)
 *
 * The service is attached but never created (onCreate needs Hilt), so there is
 * no media session: the plain notification, as on a detached re-post.
 */
@RunWith(RobolectricTestRunner::class)
class MarmaladeSynthServiceNotificationTest {

    private val service = Robolectric.buildService(MarmaladeSynthService::class.java).get()

    private fun article(status: Status) =
        ArticleView("https://example.org/a", 4, 1, 1f, 1f, status, text = "Paragraph one.")

    private fun shot(status: Status) = OneShotView(7, Origin.External, status, queued = 0, text = "A shared text.")

    private fun assertDismissStops(notification: Notification, what: String) {
        val delete = notification.deleteIntent
        assertNotNull("$what: no delete intent", delete)
        assertEquals(what, MarmaladeSynthService.ACTION_STOP, shadowOf(delete).savedIntent.action)
    }

    @Test
    fun `dismissing any playback notification stops the read`() {
        val states = mapOf(
            "before the first state" to null,
            "article buffering" to NarratorState(article = article(Status.Buffering)),
            "article playing" to NarratorState(article = article(Status.Playing)),
            "article paused" to NarratorState(article = article(Status.Paused(PausedBy.User))),
            "article paused by a call" to NarratorState(article = article(Status.Paused(PausedBy.Focus))),
            "article paused by another app" to NarratorState(article = article(Status.Paused(PausedBy.FocusLoss))),
            "share buffering" to NarratorState(oneShot = shot(Status.Buffering)),
            "share playing" to NarratorState(oneShot = shot(Status.Playing)),
        )
        for ((what, state) in states) {
            val ui = state?.let { ServiceUi.render(it, PlaybackStateCompat.STATE_NONE) }
            assertDismissStops(service.buildNotification(ui), what)
        }
    }

    @Test
    fun `dismissing the loading notification stops the read`() {
        assertDismissStops(service.loadingNotification("https://example.org/a"), "loading")
    }

    /**
     * #128 (SEC-3): the notification quotes the start of what is being read,
     * which may be a private message. It follows the phone's "hide sensitive
     * content" setting: private, with a public version for the lock screen
     * that only says what the app is doing.
     */
    @Test
    fun `the lock screen version never quotes the text being read`() {
        val states = mapOf(
            "share playing" to (NarratorState(oneShot = shot(Status.Playing)) to R.string.service_synth_state_speaking),
            "article playing" to (NarratorState(article = article(Status.Playing)) to R.string.service_synth_state_speaking),
            "article paused" to
                (NarratorState(article = article(Status.Paused(PausedBy.User))) to R.string.service_synth_state_paused),
        )
        for ((what, pair) in states) {
            val (state, expected) = pair
            val n = service.buildNotification(ServiceUi.render(state, PlaybackStateCompat.STATE_NONE))
            assertEquals("$what: visibility", NotificationCompat.VISIBILITY_PRIVATE, n.visibility)
            val public = n.publicVersion
            assertNotNull("$what: no public version", public)
            val text = public!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(what, service.getString(expected), text)
            val all = public.extras.keySet().joinToString { public.extras.get(it).toString() }
            assertFalse("$what: public version quotes the text: $all", "shared text" in all || "Paragraph" in all)
        }
    }

    /**
     * #344 q7 (Max, 2026-12-05): the 40-character quote shows only while
     * playing. Buffering, paused (any cause) and finished or stopped never
     * quote; finished and stopped also leave the air, so the service removes
     * the notification. (A finished one-shot is never in the state: the
     * Narrator exposes only active ones.)
     */
    @Test
    fun `the quote shows only while playing`() {
        fun text(state: NarratorState) = service.buildNotification(ServiceUi.render(state, PlaybackStateCompat.STATE_NONE))
            .extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertEquals(
            service.getString(R.string.service_synth_state_speaking_text, "A shared text."),
            text(NarratorState(oneShot = shot(Status.Playing))),
        )
        assertEquals(
            service.getString(R.string.service_synth_state_speaking_text, "Paragraph one."),
            text(NarratorState(article = article(Status.Playing))),
        )
        val quiet = mapOf(
            "article buffering" to NarratorState(article = article(Status.Buffering)),
            "article paused" to NarratorState(article = article(Status.Paused(PausedBy.User))),
            "article paused by a call" to NarratorState(article = article(Status.Paused(PausedBy.Focus))),
            "article paused by another app" to NarratorState(article = article(Status.Paused(PausedBy.FocusLoss))),
            "share buffering" to NarratorState(oneShot = shot(Status.Buffering)),
            "share paused" to NarratorState(oneShot = shot(Status.Paused(PausedBy.User))),
            "article finished" to NarratorState(article = article(Status.Finished)),
            "stopped" to NarratorState(),
        )
        for ((what, state) in quiet) {
            val shown = text(state)
            assertFalse("$what quotes: $shown", "shared text" in shown || "Paragraph" in shown)
        }
        for (what in listOf("article finished", "stopped")) {
            assertFalse("$what is still on air", ServiceUi.render(quiet.getValue(what), PlaybackStateCompat.STATE_NONE).onAir)
        }
    }

    /**
     * #128: the lock screen's media player (Android 13+) is drawn from the full
     * notification, public version or not, so the quote goes whenever the phone
     * is locked or its screen is off.
     */
    @Test
    fun `the quote shows only while the phone is unlocked with the screen on`() {
        val ui = ServiceUi.render(NarratorState(oneShot = shot(Status.Playing)), PlaybackStateCompat.STATE_NONE)
        fun text() = service.buildNotification(ui).extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        val quoted = service.getString(R.string.service_synth_state_speaking_text, "A shared text.")
        val plain = service.getString(R.string.service_synth_state_speaking)
        val keyguard = shadowOf(service.getSystemService(KeyguardManager::class.java))
        val power = shadowOf(service.getSystemService(PowerManager::class.java))

        assertEquals(quoted, text())
        keyguard.setKeyguardLocked(true)
        assertEquals(plain, text())
        keyguard.setKeyguardLocked(false)
        power.setIsInteractive(false)
        assertEquals(plain, text())
        power.setIsInteractive(true)
        assertEquals(quoted, text())
    }
}
