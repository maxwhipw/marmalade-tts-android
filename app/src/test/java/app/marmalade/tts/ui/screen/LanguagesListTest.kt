package app.marmalade.tts.ui.screen

import app.marmalade.tts.lang.LanguageChoices
import app.marmalade.tts.lang.LanguageSignals
import app.marmalade.tts.lang.UserLanguages
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one list of "Languages you speak" (#155, design C2): the user's
 * languages first, then every other offered language; an order fixed while
 * the screen is open; search over names, own spellings and codes.
 */
class LanguagesListTest {

    private val ui = Locale.ENGLISH

    /** The 6a's case: English and Japanese from the phone, Japanese unticked. */
    private val signals = LanguageSignals(system = listOf(Locale.US, Locale.JAPAN))
    private val start = UserLanguages.setTicked(LanguageChoices(), "ja", ticked = false)
    private val offered = listOf("en", "ja", "de", "es", "fr", "it", "nl", "pt", "hi", "zh")

    private fun rows(choices: LanguageChoices) = UserLanguages.rows(signals, choices)

    private fun shown(order: List<String>, choices: LanguageChoices, query: String = "") =
        LanguagesViewModel.items(order, rows(choices), offered, query, ui)

    @Test
    fun `the user's languages lead, then the others by name`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        assertEquals(listOf("en", "ja", "zh", "nl", "fr", "de", "hi", "it", "pt", "es"), order)
        val items = shown(order, start)
        assertEquals(order, items.map { it.code })
        assertEquals(listOf("en", "ja"), items.filter { it.row != null }.map { it.code })
        assertEquals(false, items.single { it.code == "ja" }.row?.ticked)
    }

    @Test
    fun `a language ticked on the screen stays where it is until the screen reopens`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        val added = UserLanguages.tick(signals, start, "de", ticked = true)
        val items = shown(order, added)
        assertEquals(order, items.map { it.code })
        assertEquals(true, items.single { it.code == "de" }.row?.ticked)
        // Reopened, it sits with the user's languages.
        assertEquals(listOf("en", "ja", "de"), LanguagesViewModel.order(rows(added), offered, ui).take(3))
    }

    @Test
    fun `unticking a language the user added leaves an unticked row in its place`() {
        val withGerman = UserLanguages.tick(signals, start, "de", ticked = true)
        val order = LanguagesViewModel.order(rows(withGerman), offered, ui)
        val removed = UserLanguages.tick(signals, withGerman, "de", ticked = false)
        val items = shown(order, removed)
        assertEquals(order, items.map { it.code })
        assertNull("no longer one of the user's", items.single { it.code == "de" }.row)
    }

    @Test
    fun `a language that turns up while the screen is open goes last`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        val withHebrew = LanguageSignals(system = listOf(Locale.US, Locale.JAPAN, Locale.forLanguageTag("he")))
        val items = LanguagesViewModel.items(order, UserLanguages.rows(withHebrew, start), offered, "", ui)
        assertEquals("he", items.last().code)
    }

    @Test
    fun `search matches the name, the language's own spelling and the code`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        assertEquals(listOf("de"), shown(order, start, "Ger").map { it.code })
        assertEquals(listOf("de"), shown(order, start, "deutsch").map { it.code })
        assertEquals(listOf("de"), shown(order, start, " ger ").map { it.code })
        assertTrue("de" in shown(order, start, "DE").map { it.code })
        assertEquals(listOf("ja"), shown(order, start, "日本").map { it.code })
    }

    @Test
    fun `the user's matches come first`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        val items = shown(order, start, "e")
        assertEquals(listOf("en", "ja"), items.take(2).map { it.code })
        assertTrue(items.drop(2).all { it.row == null })
    }

    @Test
    fun `nothing matches - an empty list`() {
        val order = LanguagesViewModel.order(rows(start), offered, ui)
        assertTrue(shown(order, start, "Klingon").isEmpty())
    }

    @Test
    fun `the offered languages are the engines' own, once each`() {
        val codes = LanguagesViewModel.offeredCodes()
        assertEquals(codes.distinct(), codes)
        assertTrue(codes.containsAll(listOf("en", "de", "ja", "fr", "es", "pt", "it")))
        // Hindi and Chinese are hidden for now (#264): not addable.
        assertTrue(codes.none { it == "hi" || it == "zh" })
    }
}
