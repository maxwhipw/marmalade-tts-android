package app.marmalade.tts.phonemizer

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The text every espeak voice gets ([EspeakPhonemizer.textFor]). Robolectric,
 * because the date and price words are `android.icu` spell-out.
 *
 * #102 / #140: since #136, French, Spanish, Italian and Portuguese Kokoro
 * leave numbers to espeak, which reads a slash date digit by digit ("tres
 * barra once barra dos mil veintiséis", French and Portuguese "trois onze
 * deux mille vingt-six") and a price symbol before the number ("ere dólar
 * doce coma cincuenta" for "R$ 12,50", "us dólar cinco" for "US$ 5",
 * "dólar tres punto cinco" for "$3.5"); checked with tools/espeak-shim-check,
 * 2026-11-04. Those two come from Pocket's spell-out (PocketNumbers) instead.
 */
@RunWith(RobolectricTestRunner::class)
class EspeakTextTest {

    private fun text(text: String, voice: String) = EspeakPhonemizer.textFor(text, voice)

    @Test
    fun `slash dates are read day first with the month's name`() {
        assertEquals("el tres de noviembre de dos mil veintiséis", text("el 3/11/2026", "es"))
        assertEquals("le trois novembre deux mille vingt-six", text("le 3/11/2026", "fr-fr"))
        assertEquals("il tre novembre duemilaventisei", text("il 3/11/2026", "it"))
        assertEquals("em três de novembro de dois mil e vinte e seis", text("em 3/11/2026", "pt-br"))
        assertEquals("hasta el veintiocho de febrero", text("hasta el 28/02", "es"))
        assertEquals("el veinticuatro de octubre de dos mil veintiséis", text("el 24.10.2026", "es"))
    }

    @Test
    fun `lettered and bare currency symbols are read as the currency`() {
        assertEquals("doze reais e cinquenta", text("R$ 12,50", "pt-br"))
        assertEquals("doce reales con cincuenta", text("R$ 12,50", "es"))
        // French "reais" sends espeak-fr into English ("ɹˈiːiz"); "réaux" it reads.
        assertEquals("douze réaux cinquante", text("R$ 12,50", "fr-fr"))
        assertEquals("dodici reais e cinquanta", text("R$ 12,50", "it"))
        assertEquals("cinco dólares", text("US$ 5", "pt-br"))
        assertEquals("cinco dólares", text("US$ 5", "es"))
        assertEquals("cinq dollars", text("US$ 5", "fr-fr"))
        assertEquals("cinque dollari", text("US$ 5", "it"))
        assertEquals("tres dólares con cincuenta", text("$3.5", "es"))
        assertEquals("doce euros con cincuenta", text("12,50 €", "es"))
    }

    @Test
    fun `other numbers are left to espeak`() {
        // espeak reads clock times, percent and plain numbers in the language.
        // A version number is no date (review): "3.12.10" was "tres de diciembre de diez".
        for (s in listOf("a las 9:30, un 75% menos", "1.234,56", "24/7", "8/10", "Python 3.12.10")) {
            assertEquals(s, text(s, "es"))
        }
    }

    @Test
    fun `English and German voices are unchanged`() {
        val s = "3/11/2026 R$ 12,50"
        assertEquals(s, text(s, "en-us"))
        assertEquals(s, text(s, "en-gb"))
        // Kokoro German's normalizer has read its text already.
        assertEquals(s, text(s, "de"))
    }

    @Test
    fun `the Spanish and degree fixups still run`() {
        assertEquals("veinte grados Celsius", text("veinte °C", "es"))
        assertEquals("a pie", text("á pie", "es"))
    }
}
