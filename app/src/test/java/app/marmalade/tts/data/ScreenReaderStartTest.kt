package app.marmalade.tts.data

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.Context
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.robolectric.util.ReflectionHelpers

/**
 * #422: the update's first start while TalkBack is turned on but not
 * connected (its own update, a crash, a user in the background). "No screen
 * reader" then deleted Kitten and Kokoro, which can't be downloaded again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenReaderStartTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files: File = context.filesDir
    private val manager = shadowOf(context.getSystemService(AccessibilityManager::class.java))
    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")

    private val talkBack = service("com.google.android.marvin.talkback", "TalkBackService", exploresByTouch = true)
    private val selectToSpeak = service("com.google.android.marvin.talkback", "SelectToSpeakService", exploresByTouch = false)

    private var longWaits = 0

    @After
    fun tearDown() {
        File(files, "engines").deleteRecursively()
        File(files, ScreenReaderGrace.STATE_FILE).delete()
    }

    private fun service(packageName: String, name: String, exploresByTouch: Boolean) = AccessibilityServiceInfo().apply {
        feedbackType = AccessibilityServiceInfo.FEEDBACK_SPOKEN
        if (exploresByTouch) {
            ReflectionHelpers.setField(this, "mCapabilities", AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION)
        }
        ReflectionHelpers.setField(this, "mResolveInfo", ResolveInfo().apply {
            nonLocalizedLabel = name
            serviceInfo = ServiceInfo().also { it.packageName = packageName; it.name = "$packageName.$name" }
        })
    }

    /** What Android says: [enabled] by the user, [installed] now, [connected] now. */
    private fun phone(
        enabled: List<AccessibilityServiceInfo>,
        installed: List<AccessibilityServiceInfo> = listOf(talkBack, selectToSpeak),
        connected: List<AccessibilityServiceInfo> = emptyList(),
    ) {
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            // The short form Android writes: "package/.Class".
            enabled.joinToString(":") { it.resolveInfo.serviceInfo.run { "$packageName/${name.removePrefix(packageName)}" } },
        )
        manager.setInstalledAccessibilityServiceList(installed)
        manager.setEnabledAccessibilityServiceList(connected)
    }

    private fun kittenOnDisk() = File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()

    /** Start-up's two steps, as MarmaladeTtsApplication runs them. */
    private fun TestScope.startUp() = async {
        val on = ScreenReaderGrace.settledScreenReaderOn(context) { longWaits++ }
        ScreenReaderGrace.updateAtStart(files, setOf(bella), { on }).kept
    }

    @Test
    fun `TalkBack restarting at the update keeps the install undecided, then the voice`() = runTest {
        kittenOnDisk()
        phone(enabled = listOf(talkBack))
        val start = startUp()
        // The aliases' readers wait along at first.
        advanceTimeBy(30_000)
        assertEquals(0, longWaits)
        advanceTimeBy(60 * 60_000L)
        // However long it takes: nothing decided, so nothing deleted, and the voice speaks.
        assertFalse(start.isCompleted)
        assertNull(ScreenReaderGrace.read(files))
        assertTrue(ScreenReaderGrace.isKept(files, bella))
        assertEquals("then they are let go, once", 1, longWaits)

        phone(enabled = listOf(talkBack), connected = listOf(talkBack))
        assertEquals(setOf(bella), start.await())
        assertEquals(setOf(bella), ScreenReaderGrace.read(files))
    }

    @Test
    fun `TalkBack being updated, so not installed for a moment, is waited for too`() = runTest {
        kittenOnDisk()
        phone(enabled = listOf(talkBack), installed = emptyList())
        val start = startUp()
        advanceTimeBy(20_000)
        assertFalse(start.isCompleted)
        phone(enabled = listOf(talkBack), connected = listOf(talkBack))
        assertEquals(setOf(bella), start.await())
    }

    @Test
    fun `an update of TalkBack after it kept crashing for a while gets its two minutes too`() = runTest {
        kittenOnDisk()
        phone(enabled = listOf(talkBack))
        val start = startUp()
        advanceTimeBy(10 * 60_000L)
        phone(enabled = listOf(talkBack), installed = emptyList())
        advanceTimeBy(60_000)
        assertFalse(start.isCompleted)
        phone(enabled = listOf(talkBack), connected = listOf(talkBack))
        assertEquals(setOf(bella), start.await())
    }

    @Test
    fun `turned off while it was waited for, the old engines go`() = runTest {
        kittenOnDisk()
        phone(enabled = listOf(talkBack))
        val start = startUp()
        advanceTimeBy(5_000)
        assertFalse(start.isCompleted)
        phone(enabled = emptyList())
        assertEquals(emptySet<String>(), start.await())
        assertEquals(emptySet<String>(), ScreenReaderGrace.read(files))
    }

    @Test
    fun `with no screen reader the old engines go at once, whatever else is turned on`() = runTest {
        kittenOnDisk()
        for (enabled in listOf(emptyList(), listOf(selectToSpeak))) {
            File(files, ScreenReaderGrace.STATE_FILE).delete()
            phone(enabled = enabled)
            assertEquals(emptySet<String>(), startUp().await())
        }
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a service that is gone for good holds the decision up for two minutes only`() = runTest {
        kittenOnDisk()
        phone(enabled = listOf(service("com.example.gone", "Service", exploresByTouch = false)))
        assertEquals(emptySet<String>(), startUp().await())
        assertEquals(120_000L, currentTime)
    }

    @Test
    fun `nothing waits where nothing can be deleted`() = runTest {
        phone(enabled = listOf(talkBack))
        // A new install: no Kitten or Kokoro.
        assertEquals(emptySet<String>(), startUp().await())
        // A grace user whose voice is kept already.
        kittenOnDisk()
        ScreenReaderGrace.write(files, setOf(bella))
        val start = startUp()
        runCurrent()
        assertEquals(setOf(bella), start.await())
        assertEquals(0L, currentTime)
    }
}
