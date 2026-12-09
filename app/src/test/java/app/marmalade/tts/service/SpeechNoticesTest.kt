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
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.AppUpgrade
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.service.SpeechNotices.Attempt
import app.marmalade.tts.service.SpeechNotices.Notice
import app.marmalade.tts.service.SpeechNotices.UnreadAbout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        java.io.File(files, SpeechNotices.FELL_BACK_FILE).delete()
        java.io.File(files, SpeechNotices.CLOUD_FAILED_FILE).delete()
        java.io.File(files, SpeechNotices.UNREAD_FILE).delete()
        java.io.File(files, SpeechNotices.HINT_FILE).delete()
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
    fun `a screen-reader user already told about an alias isn't shown it again in place of another alias's notice`() {
        // Two apps on two empty aliases, the notice showing for the other one.
        assertEquals(Notice.None, SpeechNotices.decide(attempt(screenReaderOn = true, toldScreenReader = true, emptyNoticeFor = ravi.id)))
        // Not told yet: the change to this alias, silently.
        assertEquals(Notice.EmptyAlias(priya, newlyShown = false), SpeechNotices.decide(attempt(screenReaderOn = true, emptyNoticeFor = ravi.id)))
    }

    @Test
    fun `two apps on two empty aliases don't swap a screen-reader user's notice back and forth`() {
        screenReader(true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        assertTrue(SpeechNotices.onSpeechAttempt(context, ravi))
        assertEquals(listOf("Ravi has no voice"), titles())
        // Both told: alternating requests change nothing.
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
        assertFalse(SpeechNotices.onSpeechAttempt(context, ravi))
        assertEquals(listOf("Ravi has no voice"), titles())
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

    // -- #302C: the primary spoke for an app's alias -------------------------

    private val alba = emptyAlias("p1", "Alba", "pocket-tts-en-v2026_04:alba")

    @Test
    fun `a fall-back posts the silent notice when the interval has passed, screen reader or not`() {
        val fellBack = SpeechNotices.FellBack(priya, alba.name)
        for (screenReaderOn in listOf(false, true)) {
            assertEquals(
                Notice.SpokeInstead(fellBack),
                SpeechNotices.decide(attempt(emptyAlias = null, screenReaderOn = screenReaderOn).copy(fellBack = fellBack, fellBackDue = true)),
            )
        }
        assertEquals(Notice.None, SpeechNotices.decide(attempt(emptyAlias = null).copy(fellBack = fellBack, fellBackDue = false)))
        // The upgrade notice still has priority while the intro is due.
        assertEquals(Notice.Upgrade, SpeechNotices.decide(attempt(emptyAlias = null, introPending = true).copy(fellBack = fellBack)))
    }

    @Test
    fun `the silent notice names both aliases, makes no sound, opens the alias, and comes at most every 6 hours`() {
        val t0 = 1_000_000_000_000L
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, alba.name), nowMs = t0))
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals("Alba is speaking for Priya", shadowOf(notification).contentTitle)
        assertEquals("Priya has no voice, so Alba spoke instead. Tap to pick a voice for Priya.", shadowOf(notification).contentText)
        // Silent: NotificationCompat.setSilent makes it a group child that never alerts, with no sound or vibration.
        assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, notification.groupAlertBehavior)
        assertTrue(notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY == 0)
        assertNull(notification.sound)
        assertNull(notification.vibrate)
        assertEquals(priya.id, SpeechNotices.aliasToOpen(context, shadowOf(notification.contentIntent).savedIntent))
        // Within 6 hours: nothing, even for another alias and after a dismissal.
        manager.cancelAll()
        assertFalse(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(ravi, alba.name), nowMs = t0 + 60 * 60_000L))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // The interval is read back from disk, as after a restart: 6 hours on, the next one, naming its alias.
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(ravi, alba.name), nowMs = t0 + SpeechNotices.FELL_BACK_INTERVAL_MS))
        assertEquals(listOf("Alba is speaking for Ravi"), titles())
        // One at a time: a later one replaces it.
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, alba.name), nowMs = t0 + 2 * SpeechNotices.FELL_BACK_INTERVAL_MS))
        assertEquals(listOf("Alba is speaking for Priya"), titles())
    }

    /** An alias on Pocket French's default voice: no engine is on this test's phone. */
    private val frida = emptyAlias("f1", "Frida", PocketLanguages.FRENCH.defaultVoiceId)

    /**
     * #354 U5: an alias whose engine isn't downloaded gets what its card
     * offers (Max 2026-12-02 C): the card's reason and "Download", which,
     * like the tap, opens Engines on that engine. Still the alias for the
     * extras, so an install takes it down. A failed voice's notice and an
     * alias whose voice no download fixes keep their text.
     */
    @Test
    fun `an alias whose engine isn't downloaded - its notices offer the download, as its card does`() {
        val engine = PocketLanguages.FRENCH.engine
        val reason = "${EngineCatalog.byName(engine)!!.displayName} isn't on this phone"
        fun assertOffers(id: Int, title: String) {
            val notice = shadowOf(manager).getNotification(id)
            assertEquals(title, shadowOf(notice).contentTitle)
            assertEquals(reason, shadowOf(notice).contentText)
            val action = notice.actions.single()
            assertEquals("Download", action.title)
            for (tap in listOf(notice.contentIntent, action.actionIntent)) {
                val intent = shadowOf(tap).savedIntent
                assertTrue(FirstVoiceNotification.opensEngines(context, intent))
                assertEquals(engine, FirstVoiceNotification.engineToShow(context, intent))
            }
            assertEquals(frida.id, notice.extras.getString(SpeechNotices.EXTRA_ALIAS_ID))
        }
        assertTrue(SpeechNotices.onSpeechAttempt(context, emptyAlias = frida))
        assertOffers(SpeechNotices.EMPTY_ALIAS_ID, "Frida has no voice")
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(frida, "Rosie")))
        assertOffers(SpeechNotices.FELL_BACK_ID, "Rosie is speaking for Frida")

        manager.cancelAll()
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(frida, to = null, SpeechNotices.FailedVoice.ON_DEVICE)))
        val failed = shadowOf(manager).getNotification(SpeechNotices.FELL_BACK_ID)
        // A failed voice's notice offers no download: its own text stays.
        assertEquals("Nothing else could read it.", shadowOf(failed).contentText)
        assertNull(failed.actions)
        // Hidden Hindi: no download fixes it, so the card's "Pick a voice" text stays.
        assertTrue(SpeechNotices.onSpeechAttempt(context, emptyAlias = priya))
        val hidden = shadowOf(manager).getNotification(SpeechNotices.EMPTY_ALIAS_ID)
        assertEquals("An app asked Priya to speak. Tap to pick a voice for Priya.", shadowOf(hidden).contentText)
        assertEquals(priya.id, SpeechNotices.aliasToOpen(context, shadowOf(hidden.contentIntent).savedIntent))
    }

    /** Review L21: a cloud failure has its own six hours, so an alias's stand-in doesn't keep it unannounced. */
    @Test
    fun `a cloud failure keeps its own six hours apart from an alias's stand-in`() {
        val t0 = 1_000_000_000_000L
        val cloudAlias = priya.copy(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudVoice)
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(ravi, alba.name), nowMs = t0))
        // An hour later a provider fails: announced, though the stand-in's six hours aren't over.
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(cloudAlias, alba.name, SpeechNotices.FailedVoice.CLOUD), nowMs = t0 + 60 * 60_000L))
        // Its own six hours hold: not again within them, and the stand-in's still hold too.
        assertFalse(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(cloudAlias, alba.name, SpeechNotices.FailedVoice.CLOUD), nowMs = t0 + 2 * 60 * 60_000L))
        assertFalse(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, alba.name), nowMs = t0 + 2 * 60 * 60_000L))
    }

    /** #371 (Max 2026-12-07): a failed voice's notice says which kind failed, then who spoke or that nothing else could. */
    @Test
    fun `a failed voice's notice names its kind, then who spoke instead or that nothing else could`() {
        val nova = alba.copy(id = "n1", name = "Nova")
        fun shown(failed: SpeechNotices.FailedVoice, to: String?): Pair<String, String> {
            manager.cancelAll()
            java.io.File(files, SpeechNotices.CLOUD_FAILED_FILE).delete()
            assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(nova, to, failed)))
            val notice = shadowOf(manager).getNotification(SpeechNotices.FELL_BACK_ID)
            return shadowOf(notice).contentTitle.toString() to shadowOf(notice).contentText.toString()
        }
        assertEquals("Cloud voice for Nova failed" to "Alba spoke instead.", shown(SpeechNotices.FailedVoice.CLOUD, "Alba"))
        assertEquals("Cloud voice for Nova failed" to "Nothing else could read it.", shown(SpeechNotices.FailedVoice.CLOUD, null))
        assertEquals("Offline voice for Nova failed" to "Alba spoke instead.", shown(SpeechNotices.FailedVoice.ON_DEVICE, "Alba"))
        assertEquals("Offline voice for Nova failed" to "Nothing else could read it.", shown(SpeechNotices.FailedVoice.ON_DEVICE, null))
        // The "has no voice" stand-in's notice is unchanged.
        manager.cancelAll()
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, "Alba")))
        val standIn = shadowOf(manager).getNotification(SpeechNotices.FELL_BACK_ID)
        assertEquals("Alba is speaking for Priya", shadowOf(standIn).contentTitle)
    }

    /** #371: every locale has its own failed-voice wording, with the names in it. */
    @Test
    fun `every locale words a failed voice's notice in its own language`() {
        val nova = alba.copy(id = "n1", name = "Nova")
        val english = SpeechNotices.failedVoiceNotice(context, nova, SpeechNotices.FailedVoice.CLOUD, "Alba")
        for (locale in listOf("es", "fr", "hi", "it", "ja", "pt-rBR", "zh-rCN")) {
            org.robolectric.RuntimeEnvironment.setQualifiers(locale)
            val localized = androidx.test.core.app.ApplicationProvider.getApplicationContext<Context>()
            val seen = mutableSetOf<String>()
            for (failed in SpeechNotices.FailedVoice.entries) for (to in listOf("Alba", null)) {
                val (title, text) = SpeechNotices.failedVoiceNotice(localized, nova, failed, to)
                assertTrue("$locale: $title", "Nova" in title && title != english.first)
                if (to != null) assertTrue("$locale: $text", "Alba" in text && text != english.second)
                seen += title
                seen += text
            }
            // Two titles and two texts, each its own.
            assertEquals(locale, 4, seen.size)
        }
        org.robolectric.RuntimeEnvironment.setQualifiers("en")
    }

    /** Review L22: Select to Speak declares spoken feedback but explores nothing by touch: no screen reader for the notices. */
    @Test
    fun `Select to Speak alone is no screen reader for the notices`() {
        val selectToSpeak = NoVoiceLine.EnabledService("com.google.android.marvin.talkback", "Select to Speak", exploresByTouch = false)
        val talkBack = NoVoiceLine.EnabledService("com.google.android.marvin.talkback", "TalkBack", exploresByTouch = true)
        assertFalse(SpeechNotices.screenReaderOn(false) { listOf(selectToSpeak) })
        assertTrue(SpeechNotices.screenReaderOn(false) { listOf(selectToSpeak, talkBack) })
        assertTrue(SpeechNotices.screenReaderOn(true) { emptyList() })
    }

    // -- review fixes: told lines, fixes in the app, 3021 on install ---------

    private val cloudVoice = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "alloy")

    @Test
    fun `a screen-reader user is told again once the alias's voice spoke again and broke later`() {
        screenReader(true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        manager.cancelAll()
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
        // Its voice speaks again (an install): pretend Priya's told voice is one that speaks.
        java.io.File(files, SpeechNotices.TOLD_FILE).writeText("${priya.id} $cloudVoice\n${ravi.id} ${ravi.voiceId}\n")
        SpeechNotices.cancelIfSpeaks(context)
        assertEquals("${ravi.id} ${ravi.voiceId}\n", java.io.File(files, SpeechNotices.TOLD_FILE).readText())
        // Broken again later: told again.
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        manager.cancelAll()
        assertFalse(SpeechNotices.onSpeechAttempt(context, ravi))
    }

    @Test
    fun `fixing or deleting an alias in the app takes its notices down and forgets the told line`() {
        screenReader(true)
        val fellBackFrom = emptyAlias("a3", "Mia")
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(fellBackFrom, alba.name)))
        assertEquals(2, shadowOf(manager).allNotifications.size)
        // Another alias's fix leaves both alone.
        SpeechNotices.aliasFixedOrDeleted(context, ravi.id)
        assertEquals(2, shadowOf(manager).allNotifications.size)

        SpeechNotices.aliasFixedOrDeleted(context, priya.id)
        assertEquals(listOf("Alba is speaking for Mia"), titles())
        assertTrue("told again if it breaks later", SpeechNotices.onSpeechAttempt(context, priya))

        SpeechNotices.aliasFixedOrDeleted(context, fellBackFrom.id)
        assertEquals(listOf("Priya has no voice"), titles())
    }

    @Test
    fun `an alias that loses an app's route has its notices taken down, and stays told`() {
        screenReader(true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
        SpeechNotices.aliasUnrouted(context, priya.id)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // Still broken: no new notice for a screen-reader user.
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
    }

    @Test
    fun `an install takes the silent notice down once the alias's voice speaks`() {
        val t0 = 1_000_000_000_000L
        SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, alba.name), nowMs = t0)
        SpeechNotices.cancelIfSpeaks(context)
        assertEquals("Priya still can't speak", 1, shadowOf(manager).allNotifications.size)
        manager.cancelAll()
        val cloud = emptyAlias("a4", "Nova", cloudVoice)
        SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(cloud, alba.name), nowMs = t0 + SpeechNotices.FELL_BACK_INTERVAL_MS)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        SpeechNotices.cancelIfSpeaks(context)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    // -- "couldn't read some text" (#295, Max 2026-12-02) --------------------

    private val hindiText = "यह फ़ाइल तैयार है।"
    private val japaneseText = "これは東京です。"
    private val hour = 60 * 60_000L

    private fun unread(text: String, spoken: List<String> = listOf("en-US")) = SpeechNotices.UnreadText(text) { spoken }

    private fun unreadNotice() = shadowOf(manager).getNotification(SpeechNotices.UNREAD_ID)

    private fun unreadAttempt(
        about: UnreadAbout = UnreadAbout.Unclear,
        introPending: Boolean = false,
        emptyAlias: VoiceAlias? = null,
        fellBack: SpeechNotices.FellBack? = null,
        unreadDue: Boolean = true,
        engineMissingOffersIt: Boolean = false,
    ) = Attempt(
        introPending = introPending, screenReaderOn = false, upgradeShowing = introPending, emptyAlias = emptyAlias,
        fellBack = fellBack, unread = about, unreadDue = unreadDue, engineMissingOffersIt = engineMissingOffersIt,
    )

    @Test
    fun `unread text - after the intro and "has no voice", before "is speaking for"`() {
        assertEquals(Notice.Unread(UnreadAbout.Unclear), SpeechNotices.decide(unreadAttempt()))
        assertEquals(Notice.None, SpeechNotices.decide(unreadAttempt(introPending = true)))
        assertEquals(Notice.EmptyAlias(priya, newlyShown = true), SpeechNotices.decide(unreadAttempt(emptyAlias = priya)))
        val fellBack = SpeechNotices.FellBack(priya, "Alba")
        assertEquals(Notice.Unread(UnreadAbout.Unclear), SpeechNotices.decide(unreadAttempt(fellBack = fellBack)))
        // Not due: nothing, and never "is speaking for" in its place.
        assertEquals(Notice.None, SpeechNotices.decide(unreadAttempt(fellBack = fellBack, unreadDue = false)))
        assertEquals(Notice.None, SpeechNotices.decide(unreadAttempt(engineMissingOffersIt = true)))
    }

    @Test
    fun `unread text - the language it names, and what this build can offer`() {
        fun about(text: String, spoken: List<String> = listOf("en-US"), offer: Boolean = true, flavor: String = "fdroid") =
            SpeechNotices.unreadAbout(text, { spoken }, offer, flavor)
        for (flavor in listOf("fdroid", "play")) {
            // Hidden languages: not supported, never an offer.
            assertEquals(UnreadAbout.Unsupported("hi"), about(hindiText, flavor = flavor))
            assertEquals(UnreadAbout.Unsupported("zh"), about("你好吗", flavor = flavor))
            assertEquals(UnreadAbout.Unsupported("uk"), about("Її мова", flavor = flavor))
            assertEquals(UnreadAbout.Unsupported("ko"), about("안녕하세요", flavor = flavor))
            // Offered exactly where this flavour's catalog lists Japanese.
            val listed = EngineCatalog.visibleTo(false, flavor).firstOrNull { it.name == PocketLanguages.JAPANESE.engine }
            val expected = if (listed == null) UnreadAbout.Unsupported("ja") else UnreadAbout.Downloadable("ja", listed.name, listed.archive.sizeBytes)
            assertEquals(expected, about(japaneseText, flavor = flavor))
        }
        // Its voice is installed but another was asked; unclear text; an offer withheld.
        assertEquals(UnreadAbout.Unclear, about(japaneseText, spoken = listOf("en-US", "ja-JP")))
        assertEquals(UnreadAbout.Unclear, about("Привет"))
        assertEquals(UnreadAbout.Unclear, about(japaneseText, offer = false))
    }

    /**
     * #354 F1: Latin letters never settle a language, so the resolver's clear
     * one ([SpeakerChoice.unreadLanguage]) is named: Italian text gets the
     * Italian offer, not the "letters" text. Letters that settle it win.
     */
    @Test
    fun `unread text - Latin text names the language the resolver found it clearly in`() {
        fun about(text: String, clear: String?, spoken: List<String> = listOf("de-DE")) =
            SpeechNotices.unreadAbout(text, { spoken }, mayOfferDownload = true, flavor = "fdroid", clearLanguage = clear)
        val italian = EngineCatalog.visibleTo(false, "fdroid").first { it.name == PocketLanguages.ITALIAN.engine }
        assertEquals(UnreadAbout.Downloadable("it", italian.name, italian.archive.sizeBytes), about("oggi il tempo è molto bello", "it"))
        val english = SpeechNotices.offerFor("en", "fdroid")!!
        assertEquals(UnreadAbout.Downloadable("en", english.engine, english.sizeBytes), about("the weather is nice today", "en"))
        assertEquals(UnreadAbout.Unclear, about("oggi il tempo è molto bello", null))
        // A voice of it installed: the plain text, as before.
        assertEquals(UnreadAbout.Unclear, about("the weather is nice today", "en", spoken = listOf("en-US")))
        // The text's own letters come first.
        assertEquals(UnreadAbout.Unsupported("hi"), about(hindiText, "en"))
    }

    @Test
    fun `unread text - a silent notice on a fresh install, once in six hours whichever language, kept apart from the fell-back one`() {
        assertFalse(AppUpgrade.wasUpgraded(files))
        val t0 = 1_000_000_000L
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText), nowMs = t0))
        val notice = unreadNotice()
        assertEquals("Marmalade TTS couldn't read some text", shadowOf(notice).contentTitle)
        assertEquals("Hindi isn't supported yet.", shadowOf(notice).contentText)
        // Silent, as the fell-back notice is.
        assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, notice.groupAlertBehavior)
        // Never the app's text.
        assertFalse(notice.extras.keySet().any { "फ़ाइल" in notice.extras.get(it).toString() })
        // Its tap only opens the app.
        val tap = shadowOf(notice.contentIntent).savedIntent
        assertEquals(ComponentName(context, FirstVoiceNotification.ENTRY), tap.component)
        assertFalse(FirstVoiceNotification.opensEngines(context, tap))
        assertNull(SpeechNotices.aliasToOpen(context, tap))

        assertFalse(SpeechNotices.onSpeechAttempt(context, unread = unread(japaneseText), nowMs = t0 + 6 * hour - 1))
        // The fell-back notice has its own six hours.
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, "Alba"), nowMs = t0 + 1))
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread("Привет"), nowMs = t0 + 6 * hour))
        assertEquals("It uses letters this voice can't read.", shadowOf(unreadNotice()).contentText)
    }

    @Test
    fun `unread text - a download offer opens Engines on that engine, and goes once it is installed`() {
        // PENDING: whether fresh installs get the offer is Max's answer, to be settled before the 2.0.0 release.
        assertTrue(SpeechNotices.OFFER_DOWNLOAD_ON_FRESH_INSTALLS)
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(japaneseText)))
        val notice = unreadNotice()
        assertTrue(shadowOf(notice).contentText.toString(), shadowOf(notice).contentText.startsWith("Tap to download a voice for Japanese ("))
        val tap = shadowOf(notice.contentIntent).savedIntent
        assertTrue(FirstVoiceNotification.opensEngines(context, tap))
        assertEquals(PocketLanguages.JAPANESE.engine, FirstVoiceNotification.engineToShow(context, tap))
        SpeechNotices.cancelOfferOf(context, PocketLanguages.GERMAN.engine)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        SpeechNotices.cancelOfferOf(context, PocketLanguages.JAPANESE.engine)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `unread text - not while engine-missing offers the same language, which doesn't use up its six hours`() {
        FirstVoiceNotification.resetRateLimit(context)
        java.io.File(files, AppUpgrade.UPGRADED_FILE).writeText("")
        try {
            val t0 = 1_000_000_000L
            assertTrue(FirstVoiceNotification.engineMissingFor(context, "jpn", { false }, t0))
            assertFalse(SpeechNotices.onSpeechAttempt(context, unread = unread(japaneseText), nowMs = t0 + hour))
            // Swiped away, still within its limit.
            FirstVoiceNotification.cancel(context)
            assertFalse(SpeechNotices.onSpeechAttempt(context, unread = unread(japaneseText), nowMs = t0 + 2 * hour))
            // Showing after a restart, which forgot the limit.
            assertTrue(FirstVoiceNotification.engineMissingFor(context, "jpn", { false }, t0 + 6 * hour))
            FirstVoiceNotification.resetRateLimit(context)
            assertFalse(SpeechNotices.onSpeechAttempt(context, unread = unread(japaneseText), nowMs = t0 + 7 * hour))
            // Another language isn't what it offers.
            assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText), nowMs = t0 + 7 * hour))
        } finally {
            java.io.File(files, AppUpgrade.UPGRADED_FILE).delete()
            FirstVoiceNotification.resetRateLimit(context)
        }
    }

    @Test
    fun `unread text - nothing with notifications off, and the six hours aren't used up`() {
        shadowOf(manager).setNotificationsEnabled(false)
        // Nor does each such text redo the notice's work (the voice list among it).
        val text = SpeechNotices.UnreadText(hindiText) { error("asked for the installed voices") }
        assertFalse(SpeechNotices.onSpeechAttempt(context, unread = text))
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText)))
    }

    // -- #334: "Looks like you're reading Italian" ------------------------------

    private fun foreign(language: String, muted: Set<String>? = emptySet(), fetched: Boolean = false) =
        SpeechNotices.ForeignText(language, muted = { muted }, fetched = { _, _ -> fetched })

    private fun hintNotice() = shadowOf(manager).allNotifications.single { it.extras.getString(SpeechNotices.EXTRA_HINT_LANGUAGE) != null }

    private val italianOffer get() = checkNotNull(SpeechNotices.offerFor("it")) { "this build's catalog offers Italian" }

    @Test
    fun `download hint - last of all, and only when due`() {
        val offer = italianOffer
        fun attempt(introPending: Boolean = false) = Attempt(introPending = introPending, screenReaderOn = false, upgradeShowing = introPending, hint = offer)
        assertEquals(Notice.DownloadHint(offer), SpeechNotices.decide(attempt()))
        assertEquals(Notice.None, SpeechNotices.decide(attempt().copy(hintDue = false)))
        assertEquals(Notice.None, SpeechNotices.decide(attempt(introPending = true)))
        assertEquals(Notice.EmptyAlias(priya, newlyShown = true), SpeechNotices.decide(attempt().copy(emptyAlias = priya)))
        assertEquals(Notice.Unread(UnreadAbout.Unclear), SpeechNotices.decide(attempt().copy(unread = UnreadAbout.Unclear)))
        val fellBack = SpeechNotices.FellBack(priya, "Alba")
        assertEquals(Notice.SpokeInstead(fellBack), SpeechNotices.decide(attempt().copy(fellBack = fellBack)))
        // "Is speaking for" not due: the hint can still come.
        assertEquals(Notice.DownloadHint(offer), SpeechNotices.decide(attempt().copy(fellBack = fellBack, fellBackDue = false)))
        // ... but never "has no voice" in its place, as before.
        assertEquals(Notice.None, SpeechNotices.decide(attempt().copy(fellBack = fellBack, fellBackDue = false, emptyAlias = priya, hint = null)))
    }

    /**
     * Only what this flavour's catalog (the store listing, for Play) offers,
     * for every language the detector names (#339): English and Japanese
     * have an engine, Hindi and Chinese are hidden in 2.0.0.
     */
    @Test
    fun `download hint - offers exactly what this build's catalog lists`() {
        for (flavor in listOf("fdroid", "play")) {
            for (language in listOf("en", "es", "fr", "de", "it", "pt", "nl", "ja")) {
                assertNotNull("$flavor $language", SpeechNotices.offerFor(language, flavor))
            }
            for (language in listOf("hi", "zh")) assertNull("$flavor $language", SpeechNotices.offerFor(language, flavor))
            for (language in listOf("en", "es", "fr", "de", "it", "pt", "nl", "ja", "hi", "zh")) {
                val listed = EngineCatalog.visibleTo(false, flavor).firstOrNull { e -> e.languageCodes.any { it.substringBefore('-') == language } }
                assertEquals("$flavor $language", listed?.name, SpeechNotices.offerFor(language, flavor)?.engine)
            }
            assertNull(SpeechNotices.offerFor("ko", flavor))
        }
    }

    @Test
    fun `download hint - silent, names the language and size, opens Engines, and never holds the text`() {
        val offer = italianOffer
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it")))
        val notice = hintNotice()
        assertEquals("Looks like you're reading Italian", shadowOf(notice).contentTitle)
        assertEquals(
            "Tap to download Italian (${app.marmalade.tts.ui.formatBytes(context, offer.sizeBytes)}).",
            shadowOf(notice).contentText,
        )
        // Silent: no sound, no vibration, no pop-up, as the other silent notices.
        assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, notice.groupAlertBehavior)
        assertNull(notice.sound)
        assertNull(notice.vibrate)
        assertEquals(FirstVoiceNotification.CHANNEL_ID, notice.channelId)
        // The tap opens Engines on that engine, which downloads nothing by itself.
        val tap = shadowOf(notice.contentIntent).savedIntent
        assertTrue(FirstVoiceNotification.opensEngines(context, tap))
        assertEquals(offer.engine, FirstVoiceNotification.engineToShow(context, tap))
        // One button: "Don't remind me for Italian", to this app's own receiver.
        val button = notice.actions.single()
        assertEquals("Don't remind me for Italian", button.title.toString())
        val mute = shadowOf(button.actionIntent).savedIntent
        assertEquals(ComponentName(context, DownloadHintReceiver::class.java), mute.component)
        assertEquals("it", mute.getStringExtra(SpeechNotices.EXTRA_HINT_LANGUAGE))
    }

    /**
     * #374 (Max 2026-12-08): the text is "Tap to download <language> (<size>)."
     * with no voice count; each translation names the language as a noun
     * where its grammar reads it naturally.
     */
    @Test
    fun `download hint - each language's text names the language and size`() {
        val size = 95_000_000L
        val expected = mapOf(
            "en" to "Tap to download Italian (%s).",
            "es" to "Toca para descargar el italiano (%s).",
            "fr" to "Touchez pour télécharger\u00a0: italien (%s).",
            "it" to "Tocca per scaricare: italiano (%s).",
            "pt-BR" to "Toque para baixar o italiano (%s).",
            "ja" to "タップしてイタリア語をダウンロード（%s）。",
            "zh-CN" to "点按即可下载意大利语（%s）。",
            "hi" to "इतालवी डाउनलोड करने के लिए टैप करें (%s)।",
        )
        for ((tag, text) in expected) {
            val locale = java.util.Locale.forLanguageTag(tag)
            val localized = context.createConfigurationContext(
                android.content.res.Configuration(context.resources.configuration).apply { setLocale(locale) },
            )
            val name = java.util.Locale.ITALIAN.getDisplayLanguage(locale)
            assertEquals(
                tag,
                text.format(app.marmalade.tts.ui.formatBytes(localized, size)),
                localized.getString(app.marmalade.tts.R.string.download_hint_text, name, app.marmalade.tts.ui.formatBytes(localized, size)),
            )
        }
    }

    /** #339: a German-only phone reading a clear English article gets the hint for English. */
    @Test
    fun `download hint - English too`() {
        val offer = checkNotNull(SpeechNotices.offerFor("en")) { "this build's catalog offers English" }
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("en")))
        val notice = hintNotice()
        assertEquals("Looks like you're reading English", shadowOf(notice).contentTitle)
        assertEquals(
            "Tap to download English (${app.marmalade.tts.ui.formatBytes(context, offer.sizeBytes)}).",
            shadowOf(notice).contentText,
        )
        assertEquals("Don't remind me for English", notice.actions.single().title.toString())
        assertEquals(offer.engine, FirstVoiceNotification.engineToShow(context, shadowOf(notice.contentIntent).savedIntent))
    }

    /** A language the detector names with no engine in this build (Chinese, hidden in 2.0.0): nothing posts, and the six hours aren't used. */
    @Test
    fun `download hint - not for a recognised language this build has no engine for`() {
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("zh")))
        assertFalse(java.io.File(files, SpeechNotices.HINT_FILE).exists())
    }

    @Test
    fun `download hint - once in six hours across languages, apart from the other silent notices`() {
        val t0 = 1_000_000_000L
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it"), nowMs = t0))
        manager.cancelAll()
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("es"), nowMs = t0 + 6 * hour - 1))
        // The others keep their own six hours, and this one doesn't use theirs.
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = SpeechNotices.FellBack(priya, "Alba"), nowMs = t0 + 1))
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText), nowMs = t0 + 2))
        manager.cancelAll()
        // Read back from disk, as after a restart.
        // Within the six hours nothing else is asked (a screen reader repeats it on every utterance).
        val asksNothing = SpeechNotices.ForeignText("es", muted = { error("asked the settings") }, fetched = { _, _ -> error("asked the installer") })
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = asksNothing, nowMs = t0 + hour))
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("es"), nowMs = t0 + 6 * hour))
        assertEquals("Looks like you're reading Spanish", shadowOf(hintNotice()).contentTitle)
    }

    @Test
    fun `download hint - never for a language the user said not to remind them of, which doesn't use up the six hours`() {
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it", muted = setOf("it"))))
        assertFalse(java.io.File(files, SpeechNotices.HINT_FILE).exists())
        // Settings unreadable: not posted either.
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it", muted = null)))
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("es", muted = setOf("it"))))
    }

    @Test
    fun `download hint - never while its engine is downloading or installed, or the catalog has none`() {
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it", fetched = true)))
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("ko")))
        assertFalse(java.io.File(files, SpeechNotices.HINT_FILE).exists())
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it")))
    }

    @Test
    fun `download hint - not while engine-missing offers the same engine, nor with notifications off`() {
        FirstVoiceNotification.resetRateLimit(context)
        java.io.File(files, AppUpgrade.UPGRADED_FILE).writeText("")
        try {
            assertTrue(FirstVoiceNotification.engineMissingFor(context, "ita", { false }, 0))
            assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it"), nowMs = hour))
        } finally {
            java.io.File(files, AppUpgrade.UPGRADED_FILE).delete()
            FirstVoiceNotification.resetRateLimit(context)
        }
        manager.cancelAll()
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(SpeechNotices.onSpeechAttempt(context, foreign = foreign("es")))
        assertFalse(java.io.File(files, SpeechNotices.HINT_FILE).exists())
    }

    /** "Don't remind me for Italian": the language the button carries, and the notice goes. */
    @Test
    fun `download hint - its button names the language to mute and takes the notice down`() {
        assertTrue(SpeechNotices.onSpeechAttempt(context, foreign = foreign("it")))
        val mute = shadowOf(hintNotice().actions.single().actionIntent).savedIntent
        assertEquals("it", SpeechNotices.hintMuteRequested(context, mute))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        // Anything else carries no language.
        assertNull(SpeechNotices.hintMuteRequested(context, Intent("other").putExtra(SpeechNotices.EXTRA_HINT_LANGUAGE, "it")))
        assertNull(SpeechNotices.hintMuteRequested(context, null))
    }

    // -- only the "Voice setup" channel turned off (#318) ---------------------

    /** The user turned the channel's notifications off (or back on) in Android's settings. */
    private fun channel(on: Boolean) {
        FirstVoiceNotification.ensureChannel(context)
        manager.getNotificationChannel(FirstVoiceNotification.CHANNEL_ID).importance =
            if (on) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_NONE
    }

    @Test
    fun `channel off - a screen-reader user isn't recorded as told`() {
        screenReader(true)
        channel(on = false)
        assertFalse(SpeechNotices.onSpeechAttempt(context, priya))
        assertFalse(java.io.File(files, SpeechNotices.TOLD_FILE).exists())
        channel(on = true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, priya))
    }

    @Test
    fun `channel off - neither silent notice uses up its six hours`() {
        val fellBack = SpeechNotices.FellBack(priya, "Alba")
        channel(on = false)
        assertFalse(SpeechNotices.onSpeechAttempt(context, fellBack = fellBack))
        assertFalse(java.io.File(files, SpeechNotices.FELL_BACK_FILE).exists())
        assertFalse(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText)))
        assertFalse(java.io.File(files, SpeechNotices.UNREAD_FILE).exists())
        channel(on = true)
        assertTrue(SpeechNotices.onSpeechAttempt(context, fellBack = fellBack))
        assertTrue(SpeechNotices.onSpeechAttempt(context, unread = unread(hindiText)))
    }

    @Test
    fun `channel off - the upgrade and engine-missing notices don't count as shown`() {
        FirstVoiceNotification.resetRateLimit(context)
        channel(on = false)
        introDue()
        assertFalse(SpeechNotices.onSpeechAttempt(context))
        AppUpgrade.clearIntro(files)
        assertFalse(FirstVoiceNotification.engineMissingFor(context, "deu", { false }, nowMs = 0) { true })
        channel(on = true)
        // Its six hours weren't used up.
        assertTrue(FirstVoiceNotification.engineMissingFor(context, "deu", { false }, nowMs = 1) { true })
        FirstVoiceNotification.resetRateLimit(context)
    }
}
