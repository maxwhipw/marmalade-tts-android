package app.marmalade.tts.ui.screen

import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// -----------------------------------------------------------------------------
// #337: the alias card's language chip lost its star (Max 2026-12-05: two stars
// on one card was too much), so the routing strip now says the alias is
// primary: TalkBack hears "Primary for <language>" there, in every state, and
// a non-primary's strip says nothing of the kind. Robolectric for the merged
// resources.
// -----------------------------------------------------------------------------

@RunWith(RobolectricTestRunner::class)
class RoutingStripSpokenTest {

    private val resources: Resources
        get() = ApplicationProvider.getApplicationContext<android.app.Application>().resources

    @Test
    fun `a primary with no routed apps is announced as primary`() {
        assertEquals(
            "Primary for German, Routed apps: all unrouted apps",
            routingStripSpoken(resources, emptyList(), PrimaryLabel(languages = null, names = "German")),
        )
    }

    @Test
    fun `a primary with routed apps still says it is primary`() {
        assertEquals(
            "Primary for German, Routed apps: Maps, Kindle, plus all unrouted apps",
            routingStripSpoken(resources, listOf("Maps", "Kindle"), PrimaryLabel(languages = null, names = "German")),
        )
    }

    @Test
    fun `with several languages the primary names its own in both places`() {
        assertEquals(
            "Primary for German, Routed apps: Maps, German in all unrouted apps",
            routingStripSpoken(resources, listOf("Maps"), PrimaryLabel(languages = "German")),
        )
    }

    @Test
    fun `a non-primary is not announced as primary`() {
        assertEquals("Routed apps: Maps", routingStripSpoken(resources, listOf("Maps"), null))
    }
}
