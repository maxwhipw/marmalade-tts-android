package app.marmalade.tts.ui.screen

import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /**
     * #337 review: a primary whose voice is gone (PrimaryAliases keeps it when its language has no alias that
     * works) and that no app is routed to still shows the strip, its one star and "Primary for …", but the
     * strip doesn't invite routing to a silent alias (#294).
     */
    @Test
    fun `a primary that can't speak still shows its strip, not tappable without routes`() {
        assertTrue(showsRoutingStrip(canSpeak = false, hasRoutes = false, primary = true))
        assertFalse(routingStripTappable(primary = true, severalLanguages = true, hasRoutes = false, canSpeak = false))
        assertEquals(
            "Primary for German, Routed apps: all unrouted apps",
            routingStripSpoken(resources, emptyList(), PrimaryLabel(languages = null, names = "German")),
        )
    }

    @Test
    fun `the strip shows and opens as it did for every other card`() {
        assertFalse("a silent non-primary with no routes invites nothing", showsRoutingStrip(canSpeak = false, hasRoutes = false, primary = false))
        assertTrue(showsRoutingStrip(canSpeak = false, hasRoutes = true, primary = false))
        assertTrue(showsRoutingStrip(canSpeak = true, hasRoutes = false, primary = false))
        assertTrue("its routes can be let go", routingStripTappable(primary = false, severalLanguages = false, hasRoutes = true, canSpeak = false))
        assertTrue(routingStripTappable(primary = false, severalLanguages = false, hasRoutes = false, canSpeak = true))
        assertFalse("one language: the primary already reads every app", routingStripTappable(primary = true, severalLanguages = false, hasRoutes = false, canSpeak = true))
        assertTrue(routingStripTappable(primary = true, severalLanguages = true, hasRoutes = false, canSpeak = true))
        assertTrue(routingStripTappable(primary = true, severalLanguages = false, hasRoutes = true, canSpeak = true))
    }

    @Test
    fun `a primary's strip shows one icon fewer, for its star tile`() {
        assertEquals(4, stripIconCount(routed = 6, primary = false))
        assertEquals(3, stripIconCount(routed = 6, primary = true))
        assertEquals(2, stripIconCount(routed = 2, primary = true))
    }
}
