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

    private fun check(vararg cases: Pair<String, String>) {
        for ((text, expected) in cases) assertEquals(text, expected, GermanTextNormalizer.normalize(text))
    }

    @Test
    fun `a number that ends its line or a decimal is no ordinal (#426)`() = check(
        "Kapitel 12.\nDer Anfang" to "Kapitel zwölf.\nDer Anfang",
        "Äpfel: 5.\nBirnen: 3." to "Äpfel: fünf.\nBirnen: drei.",
        "Es sind 3,5. Dann" to "Es sind drei Komma fünf. Dann",
        "am 14.\nMärz" to "am vierzehnten März",
        "Version 2.10. Dann" to "Version zwei.zehn. Dann",
    )

    @Test
    fun `a number that ends its sentence is no ordinal (#426)`() = check(
        "Er ist 45. Sie ist 43." to "Er ist fünfundvierzig. Sie ist dreiundvierzig.",
        "Von 5 bis 10. Danach nicht." to "Von fünf bis zehn. Danach nicht.",
        "Zwischen 5 und 10. Danach nicht." to "Zwischen fünf und zehn. Danach nicht.",
        "Lotto: 3, 5, 7. Danach nichts." to "Lotto: drei, fünf, sieben. Danach nichts.",
        "Äpfel: 5. Birnen: 3." to "Äpfel: fünf. Birnen: drei.",
        "Er wohnt in Zimmer 5. Danach kommt der Flur." to "Er wohnt in Zimmer fünf. Danach kommt der Flur.",
        "Sie liegt auf Platz 2. Der Rest folgt." to "Sie liegt auf Platz zwei. Der Rest folgt.",
        // An ordinal that ends its sentence keeps the stop.
        "Wir treffen uns am 14. Danach essen wir." to "Wir treffen uns am vierzehnten. Danach essen wir.",
        "Er wurde der 3. Das reichte." to "Er wurde der dritte. Das reichte.",
        // Still ordinals.
        "14. März 2026" to "vierzehnte März zweitausendsechsundzwanzig",
        "Montag, 3. Juni" to "Montag, dritte Juni",
        "Treffen: 3. Mai" to "Treffen: dritte Mai",
        "Jeder Monat, 2. Montag" to "Jeder Monat, zweite Montag",
        "Die 40. Folge läuft im 2. Programm." to "Die vierzigste Folge läuft im zweiten Programm.",
        "Der 1. und 2. Weltkrieg." to "Der erste und zweite Weltkrieg.",
        "Jede 2. Woche." to "Jede zweite Woche.",
        "Beethovens 9. Sinfonie" to "Beethovens neunte Sinfonie",
        "Omas 80. Geburtstag" to "Omas achtzigste Geburtstag",
        "Fußball: 2. Bundesliga" to "Fußball: zweite Bundesliga",
        "Faust; 3. Auflage" to "Faust; dritte Auflage",
        "aus 2. Hand" to "aus zweite Hand",
        "Am 3. 4. 2026" to "Am dritten vierte zweitausendsechsundzwanzig",
        "Es waren 45. 12 davon gingen." to "Es waren fünfundvierzig. zwölf davon gingen.",
        "Es war Punkt 12. Minuten später kam er." to "Es war Punkt zwölf. Minuten später kam er.",
        "Schritt 1. Schritt 2." to "Schritt eins. Schritt zwei.",
        "Es waren 45. 12.000 kamen." to "Es waren fünfundvierzig. zwölftausend kamen.",
        "Windows 10. Microsoft sagt" to "Windows zehn. Microsoft sagt",
        "1. Punkt" to "erste Punkt",
        "Gut. 2. Punkt" to "Gut. zweite Punkt",
        "Gold, 2. Platz" to "Gold, zweite Platz",
        "Montag, 14. März" to "Montag, vierzehnte März",
        "Er kommt am 5. und bleibt." to "Er kommt am fünften und bleibt.",
        "Jedes 2. Mal." to "Jedes zweite Mal.",
    )

    @Test
    fun `prices with a point and prices that end a sentence (#427)`() = check(
        "Das Abo kostet \$9.99." to "Das Abo kostet neun Dollar und neunundneunzig Cent.",
        "12.50 €" to "zwölf Euro und fünfzig Cent",
        "\$1,250.00" to "eintausendzweihundertfünfzig Dollar",
        "\$1,250" to "eintausendzweihundertfünfzig Dollar",
        "1.250 €" to "eintausendzweihundertfünfzig Euro",
        "1.234,56 €" to "eintausendzweihundertvierunddreißig Euro und sechsundfünfzig Cent",
        "1.234.567 €" to "eine Million zweihundertvierunddreißigtausendfünfhundertsiebenundsechzig Euro",
        "12,50 €" to "zwölf Euro und fünfzig Cent",
        "0.999 €" to "ein Euro",
        "Es kostet €5. Dann" to "Es kostet fünf Euro. Dann",
        "€5, und" to "fünf Euro, und",
        "1 €" to "ein Euro",
        "1,01 €" to "ein Euro und ein Cent",
    )

    @Test
    fun `decimals of four digits and dates with a short year (#447 6-14)`() = check(
        "1234,56" to "eintausendzweihundertvierunddreißig Komma fünf sechs",
        "3,1415" to "drei Komma eins vier eins fünf",
        "2006,2010" to "zweitausendsechs,zweitausendzehn",
        "Im Jahr 1985, dann" to "Im Jahr neunzehnhundertfünfundachtzig, dann",
        "Am 24.12.25 ist Heiligabend." to "Am vierundzwanzigsten Dezember fünfundzwanzig ist Heiligabend.",
        "Stand: 24.12.25." to "Stand: vierundzwanzigste Dezember fünfundzwanzig.",
        "am 5.3.26" to "am fünften März sechsundzwanzig",
        "01.02.05" to "erste Februar null fünf",
        "Node 18.12.11" to "Node achtzehn.zwölf.elf",
        "Python 3.12.10" to "Python drei.zwölf.zehn",
    )
}
