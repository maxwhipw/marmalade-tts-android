package app.marmalade.tts.lang

import app.marmalade.tts.lang.LangRouteEval.AFTER
import app.marmalade.tts.lang.LangRouteEval.BEFORE
import app.marmalade.tts.lang.LangRouteEval.Split
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The acceptance thresholds of the locale-biased language routing (#134) on
 * the CLI's #44 fixture, the same ones the CLI's `ts/test/langroute.test.ts`
 * asserts. The before/after tables print to the test's stdout (the
 * test-results XML). Robolectric only for the org.json fixture load.
 */
@RunWith(RobolectricTestRunner::class)
class LangRouteEvalTest {

    private val runs = listOf(null, Split.HOLDOUT).map { Triple(it, LangRouteEval.evaluate(BEFORE, it), LangRouteEval.evaluate(AFTER, it)) }

    @Test
    fun `prints the before and after tables`() {
        for (which in listOf(Split.TUNE, Split.HOLDOUT, null)) {
            println("\n### ${which?.name?.lowercase() ?: "all"}\n")
            println(
                LangRouteEval.table(
                    listOf(
                        "before (detector)" to LangRouteEval.evaluate(BEFORE, which),
                        "after (locale prior)" to LangRouteEval.evaluate(AFTER, which),
                    ),
                ),
            )
        }
        println("\nmisrouted after (tune only):")
        for ((l, lang) in LangRouteEval.evaluate(AFTER, Split.TUNE).misrouted) println("  $lang  [${l.category}] ${l.text}")
    }

    @Test
    fun `no name, product, loanword or status line leaves English`() {
        for ((split, _, after) in runs) {
            for (c in LangRouteEval.ZERO_CATEGORIES) {
                assertEquals("$split $c", 0, after.enByCategory.getValue(c).k)
                assertTrue("$split $c", after.enByCategory.getValue(c).n > 0)
            }
        }
    }

    @Test
    fun `at most 0,3 percent of English fragments are misrouted`() {
        for ((split, _, after) in runs) {
            assertTrue("$split ${after.enMisrouted}", after.enMisrouted.rate <= 0.003)
            assertTrue("$split ${after.enReplyMisrouted}", after.enReplyMisrouted.rate <= 0.003)
            assertTrue("$split ${after.quotedEnMisrouted}", after.quotedEnMisrouted.rate <= 0.003)
        }
    }

    @Test
    fun `foreign sentences of 6+ words route no worse than before`() {
        for ((split, before, after) in runs) {
            assertTrue("$split", after.foreignLong.n > 0)
            assertTrue("$split ${after.foreignLong} vs ${before.foreignLong}", after.foreignLong.k >= before.foreignLong.k)
        }
    }

    @Test
    fun `a foreign sentence quoted in an English reply still switches`() {
        for ((split, before, after) in runs) {
            assertTrue("$split ${after.quoted} vs ${before.quoted}", after.quoted.k >= before.quoted.k)
        }
    }

    @Test
    fun `loads the whole fixture`() {
        val all = runs.first().second
        assertEquals(3380, all.enMisrouted.n)
        assertEquals(168, all.foreign.n)
        assertEquals(48, all.quoted.n)
    }
}
