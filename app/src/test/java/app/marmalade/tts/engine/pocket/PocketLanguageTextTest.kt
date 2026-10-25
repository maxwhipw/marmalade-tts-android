package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Pocket language engines' text step (#68). Robolectric, because the
 * spell-out is `android.icu` (a plain JVM test has only stubs).
 */
@RunWith(RobolectricTestRunner::class)
class PocketLanguageTextTest {

    private fun numbers(text: String, language: String) = PocketNumbers.expand(text, language)

    @Test
    fun `numbers are spelled out in the engine's language`() {
        assertEquals("Nous nous retrouvons à dix-huit heures trente.", numbers("Nous nous retrouvons à 18:30.", "fr"))
        assertEquals("Nos vemos a las dieciocho horas.", numbers("Nos vemos a las 18 horas.", "es"))
        assertEquals("Vamos às dezoito horas.", numbers("Vamos às 18 horas.", "pt"))
        assertEquals("Ci vediamo alle diciotto.", numbers("Ci vediamo alle 18.", "it"))
        assertEquals("We spreken om achttien uur af.", numbers("We spreken om 18 uur af.", "nl"))
        assertEquals("Wir treffen uns um achtzehn Uhr.", numbers("Wir treffen uns um 18 Uhr.", "de"))
    }

    @Test
    fun `clock times, decimals, percent and grouped thousands`() {
        assertEquals("om negen uur", numbers("om 9:00", "nl"))
        assertEquals("a las nueve y cuarenta y cinco", numbers("a las 9:45", "es"))
        assertEquals("trois virgule cinq pour cent", numbers("3,5 %", "fr"))
        assertEquals("tre virgola zero cinque", numbers("3,05", "it"))
        assertEquals("cinquanta per cento", numbers("50%", "it"))
        assertEquals("douze mille cinq cents habitants", numbers("12 500 habitants", "fr"))
        assertEquals("un millón", numbers("1.000.000", "es"))
        // Outside French a plain space separates two numbers, not thousands.
        assertEquals("tres quinientos", numbers("3 500", "es"))
    }

    @Test
    fun `phone numbers and zero-led strings read digit by digit`() {
        assertEquals("cero seis uno dos tres cuatro cinco seis siete ocho", numbers("0612345678", "es"))
        assertEquals("zéro zéro sept", numbers("007", "fr"))
    }

    @Test
    fun `text without digits, and languages without an expander, are untouched`() {
        val text = "Bonjour, ça va ?"
        assertEquals(text, numbers(text, "fr"))
        assertEquals("Room 101", numbers("Room 101", "en"))
    }

    @Test
    fun `character rewrites follow Kyutai's prepare_text_prompt`() {
        val german = mapOf('"' to "", '„' to "", '“' to "", '’' to "'", '(' to "", ')' to "", '–' to ",")
        assertEquals("Er sagte: Hallo! und ging.", PocketLanguageText.replaceCharacters("Er sagte: „Hallo!“, und ging.", german))
        assertEquals("Das geht's – so", PocketLanguageText.replaceCharacters("Das geht’s – so", german - '–'))
        assertEquals("Das geht's , so", PocketLanguageText.replaceCharacters("Das geht’s – so", german))
        assertEquals("ein Test", PocketLanguageText.replaceCharacters("(ein Test)", german))
        // English bundles carry no map.
        assertEquals("“Hi”", PocketLanguageText.replaceCharacters("“Hi”", emptyMap()))
    }

    @Test
    fun `the step is idempotent, as Pocket prepares a paragraph and then each chunk`() {
        val map = mapOf('«' to "", '»' to "", ':' to ",", '–' to ",")
        for ((text, language) in listOf(
            "Rendez-vous à 18:30 – « au cinéma » : 3,5 % de remise." to "fr",
            "Der Zug fährt um 7:15 Uhr, am 3. Mai 2026, für 12,50 €." to "de",
            "El 50% de 1.200 personas." to "es",
        )) {
            val once = PocketLanguageText.prepare(text, language, map)
            assertEquals(once, PocketLanguageText.prepare(once, language, map))
            assertFalse("digits left in '$once'", once.any { it.isDigit() })
        }
    }
}
