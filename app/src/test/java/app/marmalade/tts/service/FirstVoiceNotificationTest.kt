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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The notification an update posts when it left the phone without a voice (#235). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FirstVoiceNotificationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Test
    fun `no engine installed posts one notification offering the system language's voice`() {
        assertTrue(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "en"))
        val posted = shadowOf(manager).allNotifications
        assertEquals(1, posted.size)
        val notification = posted.single()
        assertEquals(FirstVoiceNotification.CHANNEL_ID, notification.channelId)
        assertEquals("Marmalade needs a voice", shadowOf(notification).contentTitle)
        assertEquals("Download English voice", notification.actions.single().title)
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertEquals(PocketVoiceCatalog.ENGINE, tap.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
    }

    @Test
    fun `a German phone is offered Pocket German`() {
        FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "de")
        val tap = shadowOf(shadowOf(manager).allNotifications.single().contentIntent).savedIntent
        assertEquals(PocketLanguages.GERMAN.engine, tap.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
    }

    @Test
    fun `an installed engine posts nothing`() {
        assertFalse(FirstVoiceNotification.postIfNeeded(context, installed = { it == PocketVoiceCatalog.ENGINE }, systemLanguage = "en"))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `notifications turned off post nothing`() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "en"))
    }

    @Test
    fun `only a start through the private entry, naming a catalog engine, downloads`() {
        fun start(component: String, engine: String?) =
            Intent().setClassName(context, component).apply { engine?.let { putExtra(FirstVoiceNotification.EXTRA_ENGINE, it) } }
        assertEquals(
            PocketVoiceCatalog.ENGINE,
            FirstVoiceNotification.engineToDownload(context, start(FirstVoiceNotification.ENTRY, PocketVoiceCatalog.ENGINE))?.name,
        )
        // MainActivity is exported: another app's intent to it never downloads.
        assertNull(FirstVoiceNotification.engineToDownload(context, start(MainActivity::class.java.name, PocketVoiceCatalog.ENGINE)))
        assertNull(FirstVoiceNotification.engineToDownload(context, start(FirstVoiceNotification.ENTRY, "kitten-direct-v0_8")))
        assertNull(FirstVoiceNotification.engineToDownload(context, start(FirstVoiceNotification.ENTRY, null)))
    }
}
