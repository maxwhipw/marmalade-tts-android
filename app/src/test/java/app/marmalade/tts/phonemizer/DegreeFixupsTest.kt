package app.marmalade.tts.phonemizer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #138: espeak read "20 °C" as "… grados C" in every language (the #135
 * measurement heard it on Kokoro, since removed, in es/fr/it/pt/de). The
 * words it gets now were checked through the real espeak build (tools/espeak-shim-check).
 */
class DegreeFixupsTest {

    @Test
    fun `the scale letter becomes the scale's name in each language`() {
        assertEquals("Hoy hace 20 grados Celsius.", DegreeFixups.apply("Hoy hace 20 °C.", "es"))
        assertEquals("Il fait 20 degrés Celsius.", DegreeFixups.apply("Il fait 20 °C.", "fr-fr"))
        assertEquals("Ci sono 20 gradi Celsius.", DegreeFixups.apply("Ci sono 20°C.", "it"))
        assertEquals("Faz 20 graus Celsius.", DegreeFixups.apply("Faz 20 ° C.", "pt-br"))
        assertEquals("Es sind 20 Grad Celsius.", DegreeFixups.apply("Es sind 20 °C.", "de"))
        assertEquals("It is 70 degrees Fahrenheit.", DegreeFixups.apply("It is 70 °F.", "en-us"))
    }

    @Test
    fun `one degree is singular, with the article espeak reads right`() {
        assertEquals("Hace un grado Celsius.", DegreeFixups.apply("Hace 1 °C.", "es"))
        assertEquals("Ci sono un grado Celsius.", DegreeFixups.apply("Ci sono 1 °C.", "it"))
        assertEquals("Faz um grau Celsius.", DegreeFixups.apply("Faz 1 °C.", "pt-br"))
        assertEquals("It is one degree Celsius.", DegreeFixups.apply("It is 1 °C.", "en-gb"))
        // French takes the singular below two.
        assertEquals("Il fait 1,5 degré Celsius.", DegreeFixups.apply("Il fait 1,5 °C.", "fr-fr"))
        assertEquals("Il fait 2,5 degrés Celsius.", DegreeFixups.apply("Il fait 2,5 °C.", "fr-fr"))
        // Not French: 1,5 is plural.
        assertEquals("Hace 1,5 grados Celsius.", DegreeFixups.apply("Hace 1,5 °C.", "es"))
    }

    @Test
    fun `a minus sign is said`() {
        assertEquals("Hace menos 5 grados Celsius.", DegreeFixups.apply("Hace -5 °C.", "es"))
        assertEquals("Il fait moins 5 degrés Celsius.", DegreeFixups.apply("Il fait −5°C.", "fr-fr"))
        // A range's hyphen is no minus, spaced or not.
        assertEquals("Entre 15-20 grados Celsius.", DegreeFixups.apply("Entre 15-20 °C.", "es"))
        assertEquals("Entre 15 - 20 grados Celsius.", DegreeFixups.apply("Entre 15 - 20 °C.", "es"))
        assertEquals("from 15 - 20 degrees Celsius", DegreeFixups.apply("from 15 - 20 °C", "en-us"))
    }

    @Test
    fun `a number already in words keeps them`() {
        assertEquals("Es sind zwanzig Grad Celsius.", DegreeFixups.apply("Es sind zwanzig °C.", "de"))
        assertEquals("It is twenty degrees Celsius.", DegreeFixups.apply("It is twenty °C.", "en-us"))
        // One, as Kitten's number rule and German's normalizer spell it.
        assertEquals("It is one degree Celsius.", DegreeFixups.apply("It is one °C.", "en-us"))
        assertEquals("Es ist ein Grad Celsius.", DegreeFixups.apply("Es ist eins °C.", "de"))
        // No number at all.
        assertEquals("in grados Celsius", DegreeFixups.apply("in °C", "es"))
    }

    @Test
    fun `text without a scale, or in a language with no words, is unchanged`() {
        assertEquals("Hace 20°.", DegreeFixups.apply("Hace 20°.", "es"))
        assertEquals("°Celsius", DegreeFixups.apply("°Celsius", "es"))
        assertEquals("20 °C", DegreeFixups.apply("20 °C", "hi"))
        assertEquals("Hace calor.", DegreeFixups.apply("Hace calor.", "es"))
    }
}
