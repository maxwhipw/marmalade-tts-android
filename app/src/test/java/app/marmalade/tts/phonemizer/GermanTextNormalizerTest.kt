package app.marmalade.tts.phonemizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins [GermanTextNormalizer] against the golden `normalizer` vectors from
 * misaki.de.normalize_text_de (see GermanFixtures), plus targeted
 * _int_to_de boundary cases. Robolectric only for the org.json fixture load;
 * the normalizer itself is plain Kotlin.
 */
@RunWith(RobolectricTestRunner::class)
class GermanTextNormalizerTest {

    @Test
    fun `every normalizer vector matches byte-exactly`() {
        for (v in GermanFixtures.normalizer()) {
            assertEquals("normalize(${v.input})", v.expected, GermanTextNormalizer.normalize(v.input))
        }
    }

    @Test
    fun `a day after am, vom or den takes the weak ending (#138)`() {
        fun n(text: String) = GermanTextNormalizer.normalize(text)
        assertEquals("Wir treffen uns am vierzehnten März.", n("Wir treffen uns am 14. März."))
        assertEquals("Vom ersten Juli bis zum dritten August.", n("Vom 1. Juli bis zum 3. August."))
        assertEquals("Am vierundzwanzigsten Dezember zweitausendvierundzwanzig.", n("Am 24.12.2024."))
        assertEquals("Der dritte Platz.", n("Der 3. Platz."))
        assertEquals("Montag, vierzehnte März.", n("Montag, 14. März."))
    }

    @Test
    fun `a date without its year is read as a date (#138)`() {
        fun n(text: String) = GermanTextNormalizer.normalize(text)
        // The #135 measurement heard "achtundzwanzig.zweite".
        assertEquals("Bis zum achtundzwanzigsten Februar.", n("Bis zum 28.02."))
        assertEquals("Am vierzehnten März um zehn Uhr.", n("Am 14.03. um 10 Uhr."))
        assertEquals("Am vierzehnten März, nicht später.", n("Am 14.03., nicht später."))
        assertEquals("Am vierzehnten März. Danach nicht.", n("Am 14.03. Danach nicht."))
        assertEquals("Ab dem dritten Mai.", n("Ab dem 3.5."))
        // A time written with a dot is no date, nor is a day or month out of
        // range, nor a version or section number.
        assertFalse(n("Wir kommen um 9.10.").contains("Oktober"))
        assertFalse(n("Python 3.12.").contains("Dezember"))
        assertFalse(n("Abschnitt 2.3. beschreibt es.").contains("März"))
        assertFalse(n("Seite 32.12.").contains("Dezember"))
        assertFalse(n("Seite 3.13.").contains("dritte"))
    }

    @Test
    fun `intToDe boundaries`() {
        assertEquals("null", GermanTextNormalizer.intToDe(0))
        assertEquals("eins", GermanTextNormalizer.intToDe(1))
        assertEquals("ein", GermanTextNormalizer.intToDe(1, standalone = false))
        assertEquals("einundzwanzig", GermanTextNormalizer.intToDe(21))
        assertEquals("einhundertein", GermanTextNormalizer.intToDe(101))
        assertEquals("eintausendein", GermanTextNormalizer.intToDe(1_001))
        assertEquals("eine Million", GermanTextNormalizer.intToDe(1_000_000))
        assertEquals("eine Milliarde ein", GermanTextNormalizer.intToDe(1_000_000_001))
    }

    /** Review L31: an amount past Long's range stays as written instead of wrapping into another number of euros. */
    @Test
    fun `a huge currency amount isn't wrapped into another number`() {
        val out = GermanTextNormalizer.normalize("Das kostet 100000000000000000000 €")
        assertFalse(out, "Euro" in out)
        assertEquals("zwölf Euro", GermanTextNormalizer.normalize("12 €"))
    }
}
