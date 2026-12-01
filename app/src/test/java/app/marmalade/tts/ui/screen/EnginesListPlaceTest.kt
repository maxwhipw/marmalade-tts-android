package app.marmalade.tts.ui.screen

import app.marmalade.tts.install.EngineCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A notification tap's engine on the Engines list (#300): "French voice not
 * installed" opened Engines with French behind "Show 8 more engines".
 */
class EnginesListPlaceTest {

    private val first = EngineCatalog.all.take(2)
    private val more = EngineCatalog.all.drop(2).take(8)

    @Test
    fun anEngineBehindShowMoreOpensItAndCountsFromTheTop() {
        val french = more[5]
        assertEquals(EnginesListPlace(index = 7, behindShowMore = true), enginesListPlace(french.name, first, more))
    }

    @Test
    fun aRecommendedEngineIsShownWithoutOpeningShowMore() {
        assertEquals(EnginesListPlace(index = 1, behindShowMore = false), enginesListPlace(first[1].name, first, more))
    }

    @Test
    fun anEngineTheListDoesNotHoldIsNowhere() {
        assertNull(enginesListPlace("no-such-engine", first, more))
    }
}
