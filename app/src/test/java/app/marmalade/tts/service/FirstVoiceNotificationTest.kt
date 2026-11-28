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

/** The notification an update posts when it left the phone without a voice (#235) or without Pocket (#267). */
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
    fun `an installed Pocket engine posts nothing`() {
        assertFalse(FirstVoiceNotification.postIfNeeded(context, installed = { it == PocketVoiceCatalog.ENGINE }, systemLanguage = "en"))
        assertFalse(FirstVoiceNotification.postIfNeeded(context, installed = { it == PocketLanguages.ITALIAN.engine }, systemLanguage = "it"))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `a voice that isn't Pocket gets the install-Pocket notification (#267)`() {
        assertTrue(
            FirstVoiceNotification.postIfNeeded(context, installed = { it == VoicePackCatalog.VITS_MARMALADE_ENGINE }, systemLanguage = "en"),
        )
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Install Marmalade's new voice engine", shadowOf(notification).contentTitle)
        assertTrue(shadowOf(notification).contentText.toString().contains("keep using Marmalade TTS"))
        assertEquals("Download English voice", notification.actions.single().title)
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(PocketVoiceCatalog.ENGINE, tap.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
    }

    @Test
    fun `a screen-reader grace user, speaking with Kitten or Kokoro, gets the install-Pocket text too`() {
        assertTrue(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "it", speaksWithoutPocket = true))
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Install Marmalade's new voice engine", shadowOf(notification).contentTitle)
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(PocketLanguages.ITALIAN.engine, tap.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
    }

    @Test
    fun `start-up posts it after an upgrade only, once (#267)`() = kotlinx.coroutines.test.runTest {
        val files = context.filesDir
        // A fresh install: nothing pending, and the engines aren't even checked.
        AppUpgrade.recordStart(files, 10040000, hadDatabase = false)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context) { error("checked the engines") })
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // An upgrade from 1.4.0: the first start posts it, the next doesn't.
        AppUpgrade.recordStart(files, 10040010, hadDatabase = true)
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context) { emptySet() })
        assertEquals(1, shadowOf(manager).allNotifications.size)
        FirstVoiceNotification.cancel(context)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context) { emptySet() })
        // An upgrade that finds Pocket: none, and nothing left pending.
        AppUpgrade.recordStart(files, 10040020, hadDatabase = true)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context) { setOf(PocketVoiceCatalog.ENGINE) })
        assertFalse(AppUpgrade.takeNotice(files))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `engine missing for a language goes to upgraders only, offers that language's Pocket, one notification (#267, #269)`() {
        FirstVoiceNotification.resetRateLimit()
        val files = context.filesDir
        val none = { _: String -> false }
        // A fresh install never gets it.
        AppUpgrade.recordStart(files, 10040000, hadDatabase = false)
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        // An upgraded one does: German's Pocket, by ISO-639-3 or -1.
        AppUpgrade.recordStart(files, 10040010, hadDatabase = true)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        var posted = shadowOf(manager).allNotifications.single()
        assertEquals("Marmalade needs the German voice", shadowOf(posted).contentTitle)
        assertEquals(PocketLanguages.GERMAN.engine, shadowOf(posted.contentIntent).savedIntent.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
        // Rate-limited: the same engine again much later only; another one after a minute, updating the same notification.
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "de", none, nowMs = 1_000))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = 1_000))
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = FirstVoiceNotification.OTHER_ENGINE_MS))
        posted = shadowOf(manager).allNotifications.single()
        assertEquals(PocketLanguages.ITALIAN.engine, shadowOf(posted.contentIntent).savedIntent.getStringExtra(FirstVoiceNotification.EXTRA_ENGINE))
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "it", none, nowMs = FirstVoiceNotification.OTHER_ENGINE_MS + FirstVoiceNotification.SAME_ENGINE_MS))
        FirstVoiceNotification.resetRateLimit()
        // Nothing to install: hidden Hindi and Chinese, a language no Pocket speaks, an engine that is installed.
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "hin", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "zh", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "kor", none, nowMs = 0))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "fr", { it == PocketLanguages.FRENCH.engine }, nowMs = 0))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        // The upgrade's notification already offering English isn't replaced by an English request moments later.
        assertTrue(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "en"))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "eng", none, nowMs = System.currentTimeMillis() + 1_000))
        assertEquals("Marmalade needs a voice", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)
    }

    @Test
    fun `installing a Pocket engine takes it down, another engine doesn't`() {
        FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "en")
        FirstVoiceNotification.cancelForInstalled(context, VoicePackCatalog.VITS_MARMALADE_ENGINE)
        FirstVoiceNotification.cancelForInstalled(context, PocketLanguages.HINDI.engine)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        FirstVoiceNotification.cancelForInstalled(context, PocketLanguages.GERMAN.engine)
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
