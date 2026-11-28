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

    // #140: espeak drops a bare "<" or ">" in every language ("x < 7" read
    // "x 7"), reads "<=" as "igual" alone in Spanish and drops it in French;
    // Spanish and Italian read "#1" as "almohadilla uno" / "cancelletto uno"
    // and "&" as "ampersand" / "and", French and Portuguese drop the "#"
    // ("un", "um"). Spanish, French and Portuguese drop "≤" and "≥", and
    // Spanish and French the minus of "-2". tools/espeak-shim-check, 2026-11-06.

    @Test
    fun `a comparison between numbers or short operands is read in words`() {
        assertEquals("x menor que 7 y x mayor que 3", text("x < 7 y x > 3", "es"))
        assertEquals("x inférieur à 7 et x supérieur à 3", text("x < 7 et x > 3", "fr-fr"))
        assertEquals("x minore di 7 e x maggiore di 3", text("x < 7 e x > 3", "it"))
        assertEquals("x menor que 7 e x maior que 3", text("x < 7 e x > 3", "pt-br"))
        assertEquals("x kleiner als 7 und x größer als 3", text("x < 7 und x > 3", "de"))
        assertEquals("n menor o igual que 10, n mayor o igual que menos 2", text("n <= 10, n >= -2", "es"))
        assertEquals("moins 1 inférieur ou égal à x", text("-1 ≤ x", "fr-fr"))
        assertEquals("x maior ou igual a 3", text("x ≥ 3", "pt-br"))
        assertEquals("1 menor que x menor que 5", text("1<x<5", "es"))
        assertEquals("pH maggiore di 7,5.", text("pH > 7,5.", "it"))
        assertEquals("x menor que 7", text("x\u00a0<\u00a07", "es"))
        assertEquals("si x menor que 3", text("si x<3", "es"))
    }

    @Test
    fun `markup, arrows, hearts and long words keep their signs`() {
        for (s in listOf(
            "a -> b", "x => y", "Te <3 mucho", "x << 2", "<b>hola</b>", "a<b>c", "<b>1</b>", "> cita",
            "temperatura < 30", "a <b", "x< 7",
            // Review: a heart glued to a word, menu paths, R's arrow.
            "te amo<3", "Ve a Ajustes > Red > Wi-Fi", "Archivo > Ver > Más", "x<-5", "a -> x > 3",
        )) {
            assertEquals(s, s, text(s, "es"))
        }
        // English voices have the math rule; their text is left alone.
        assertEquals("x < 7", text("x < 7", "en-us"))
    }

    @Test
    fun `a number sign before a number reads as the language's word`() {
        assertEquals("el número 1", text("el #1", "es"))
        assertEquals("il numero 1", text("il #1", "it"))
        assertEquals("le numéro 1", text("le #1", "fr-fr"))
        assertEquals("o número 1", text("o #1", "pt-br"))
        // espeak-de reads it ("Nummer eins"); a note's sharp is no number sign.
        assertEquals("#1", text("#1", "de"))
        assertEquals("do C#7", text("do C#7", "es"))
    }

    @Test
    fun `an ampersand between words is the language's and`() {
        assertEquals("Tom y Jerry", text("Tom & Jerry", "es"))
        assertEquals("padres e hijos", text("padres & hijos", "es"))
        assertEquals("Tom e Jerry", text("Tom & Jerry", "it"))
        // espeak fr/pt/de read it ("et", "e", "und").
        assertEquals("Tom & Jerry", text("Tom & Jerry", "fr-fr"))
        assertEquals("AT&T", text("AT&T", "es"))
    }

    @Test
    fun `German Kokoro reads a comparison too`() {
        // Its normalizer spells the numbers before espeak sees the text, so
        // the words go in before it ("x < sieben" would be too late to tell).
        val spans = mutableListOf<String>()
        GermanG2P { span -> spans += span; "" }.phonemes("Wenn 7 > 3 ist.")
        assertEquals(listOf("Wenn sieben größer als drei ist."), spans)
    }
}
