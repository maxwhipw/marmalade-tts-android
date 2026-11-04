package app.marmalade.tts.lang

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The language-routing fixture (#134) scored by [LangRouteEval]. The tables
 * print to the test's stdout (the test-results XML). Robolectric only for
 * the org.json fixture load.
 */
@RunWith(RobolectricTestRunner::class)
class LangRouteEvalTest {

    @Test
    fun `prints the before table`() {
        for (which in listOf(LangRouteEval.Split.TUNE, LangRouteEval.Split.HOLDOUT, null)) {
            println("\n### ${which?.name?.lowercase() ?: "all"}\n")
            println(LangRouteEval.table(listOf("before (detector)" to LangRouteEval.evaluate(LangRouteEval.BEFORE, which))))
        }
        val all = LangRouteEval.evaluate(LangRouteEval.BEFORE)
        println("\nmisrouted before:")
        for ((l, lang) in all.misrouted) println("  $lang  [${l.category}] ${l.text}")
    }

    @Test
    fun `loads the whole fixture`() {
        val all = LangRouteEval.evaluate(LangRouteEval.BEFORE)
        assertEquals(3380, all.enMisrouted.n)
        assertEquals(168, all.foreign.n)
        assertEquals(48, all.quoted.n)
    }
}
