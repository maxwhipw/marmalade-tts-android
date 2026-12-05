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
        assertTrue(text(notification).contains("download the English voice"))
        // It never downloads (#270): no button, and its tap opens the Engines tab.
        assertTrue(notification.actions.isNullOrEmpty())
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertTrue(FirstVoiceNotification.opensEngines(context, tap))
    }

    private fun text(notification: android.app.Notification) = shadowOf(notification).contentText.toString()

    @Test
    fun `a German phone is offered Pocket German`() {
        FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "de")
        assertTrue(text(shadowOf(manager).allNotifications.single()).contains("German voice"))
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
        assertTrue(text(notification).contains("keep using Marmalade TTS"))
        assertTrue(text(notification).contains("English voice"))
        assertTrue(notification.actions.isNullOrEmpty())
    }

    @Test
    fun `a screen-reader grace user, speaking with Kitten or Kokoro, gets the install-Pocket text too`() {
        assertTrue(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "it", speaksWithoutPocket = true))
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Install Marmalade's new voice engine", shadowOf(notification).contentTitle)
        assertTrue(text(notification).contains("Italian voice"))
    }

    @Test
    fun `start-up posts it after an upgrade only, once (#267)`() = kotlinx.coroutines.test.runTest {
        val files = context.filesDir
        // A fresh install: nothing pending, and the engines aren't even checked.
        AppUpgrade.recordStart(files, 10040000, hadDatabase = false)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context) { error("checked the engines") })
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // An upgrade from 2.0.0: the first start posts it, the next doesn't.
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
    fun `an upgrade from before 2_0_0 gets the upgrade notice only, which opens the intro and downloads nothing (#268)`() = kotlinx.coroutines.test.runTest {
        val files = context.filesDir
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        // Whatever is installed (a Pocket engine, a grace user's Kitten): the engines aren't even checked.
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context) { error("checked the engines") })
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Marmalade TTS major update", shadowOf(notification).contentTitle)
        assertEquals("Some voices were replaced. Tap to set up the engines and voices.", shadowOf(notification).contentText)
        // No Download button: the first-voice and install-Pocket texts never go to these upgraders.
        assertNull(notification.actions)
        val tap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertTrue(FirstVoiceNotification.opensIntro(context, tap))
        assertFalse(FirstVoiceNotification.opensEngines(context, tap))
        // Once per upgrade.
        FirstVoiceNotification.cancel(context)
        assertFalse(FirstVoiceNotification.postAfterUpgrade(context) { emptySet() })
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
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context) { emptySet() })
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
        // The upgrade's notification already offering English isn't replaced by an English request moments later.
        assertTrue(FirstVoiceNotification.postIfNeeded(context, installed = { false }, systemLanguage = "en"))
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "eng", none, nowMs = System.currentTimeMillis() + 1_000))
        assertEquals("Marmalade needs a voice", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)
    }

    @Test
    fun `while the upgrade intro is due, engine missing leaves the upgrade notice alone (#287)`() = kotlinx.coroutines.test.runTest {
        FirstVoiceNotification.resetRateLimit(context)
        val files = context.filesDir
        val none = { _: String -> false }
        java.io.File(files, AppUpgrade.VERSION_FILE).writeText("10030044")
        AppUpgrade.recordStart(files, 10040000, hadDatabase = true)
        assertTrue(AppUpgrade.introPending(files))
        assertTrue(FirstVoiceNotification.postAfterUpgrade(context) { emptySet() })

        assertFalse(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        assertEquals("Marmalade TTS major update", shadowOf(shadowOf(manager).allNotifications.single()).contentTitle)

        // Through the intro (a voice chosen): it posts as before, replacing the notice.
        AppUpgrade.clearIntro(files)
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", none, nowMs = 0))
        assertTrue(shadowOf(shadowOf(manager).allNotifications.single()).contentTitle.contains("German"))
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
