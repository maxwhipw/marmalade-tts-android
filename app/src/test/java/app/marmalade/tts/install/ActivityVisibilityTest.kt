package app.marmalade.tts.install

import android.app.Activity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Whether the user can see the app, for a download the background may cut off (#313 M7b). */
@RunWith(RobolectricTestRunner::class)
class ActivityVisibilityTest {

    private class TestActivity(private val rotating: Boolean = false) : Activity() {
        override fun isChangingConfigurations() = rotating
    }

    @Test
    fun `no activity started yet counts as the background`() {
        val visibility = ActivityVisibility()
        assertTrue(visibility.backgroundedSince(visibility.mark()))
    }

    @Test
    fun `leaving the screen, even briefly, counts from the mark on`() {
        val visibility = ActivityVisibility()
        val activity = TestActivity()
        visibility.onActivityStarted(activity)
        val mark = visibility.mark()
        assertFalse(visibility.backgroundedSince(mark))

        visibility.onActivityStopped(activity)
        assertTrue(visibility.backgroundedSince(mark))
        visibility.onActivityStarted(activity)
        assertTrue("it left at some point since the mark", visibility.backgroundedSince(mark))
        assertFalse("a new mark starts clean", visibility.backgroundedSince(visibility.mark()))
    }

    @Test
    fun `moving between our own activities or rotating isn't leaving`() {
        val visibility = ActivityVisibility()
        val first = TestActivity()
        visibility.onActivityStarted(first)
        val mark = visibility.mark()

        val second = TestActivity()
        visibility.onActivityStarted(second)
        visibility.onActivityStopped(first)
        assertFalse(visibility.backgroundedSince(mark))

        // A rotation stops the old activity before the new one starts.
        val rotating = TestActivity(rotating = true)
        visibility.onActivityStarted(rotating)
        visibility.onActivityStopped(second)
        visibility.onActivityStopped(rotating)
        visibility.onActivityStarted(TestActivity())
        assertFalse(visibility.backgroundedSince(mark))
    }
}
