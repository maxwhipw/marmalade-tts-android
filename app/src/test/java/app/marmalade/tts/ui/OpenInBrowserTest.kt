package app.marmalade.tts.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Settings → About's links with no browser on the phone (#312 L10). */
@RunWith(RobolectricTestRunner::class)
class OpenInBrowserTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `no browser installed is a quiet no, not a crash`() {
        shadowOf(app).checkActivities(true) // unresolvable intents throw ActivityNotFoundException, as on a phone
        assertFalse(openInBrowser(app, "https://github.com/maxwhipw/marmalade-tts-android/issues"))
    }

    @Test
    fun `a link opens when something can`() {
        assertTrue(openInBrowser(app, "https://example.org"))
        val started = shadowOf(app).nextStartedActivity
        assertTrue(started.dataString == "https://example.org")
    }
}
