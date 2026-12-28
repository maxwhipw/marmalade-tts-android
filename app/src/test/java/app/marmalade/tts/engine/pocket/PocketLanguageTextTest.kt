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
    fun `the clock times #186 checked read as times in every Kyutai language`() {
        // Whisper heard each of these back as a time from 6a renders (de, es, fr; 2026-11-11).
        val expected = mapOf(
            "de" to listOf("drei Uhr fünfundvierzig", "zwölf Uhr", "sieben Uhr fünf", "achtzehn Uhr dreißig"),
            "es" to listOf("tres y cuarenta y cinco", "doce", "siete y cinco", "dieciocho y treinta"),
            "fr" to listOf("trois heures quarante-cinq", "douze heures", "sept heures cinq", "dix-huit heures trente"),
            "it" to listOf("tre e quarantacinque", "dodici", "sette e cinque", "diciotto e trenta"),
            "pt" to listOf("três e quarenta e cinco", "doze", "sete e cinco", "dezoito e trinta"),
            "nl" to listOf("drie uur vijfenveertig", "twaalf uur", "zeven uur vijf", "achttien uur dertig"),
        )
        for ((language, words) in expected) {
            assertEquals(language, words, listOf("3:45", "12:00", "7:05", "18:30").map { numbers(it, language) })
        }
    }

    @Test
    fun `grouped thousands keep their decimals, and dates and dotted times are not decimals`() {
        assertEquals("mil doscientos treinta y cuatro coma cincuenta y seis", numbers("1.234,56", "es"))
        assertEquals("mille deux cent trente-quatre virgule cinquante-six", numbers("1 234,56", "fr"))
        assertEquals("alle dieci e trenta", numbers("alle 10.30", "it"))
        assertEquals("om tien uur dertig", numbers("om 10.30 uur", "nl"))
        assertEquals("ventiquattro ottobre duemilaventisei", numbers("24.10.2026", "it"))
        assertEquals("el veinticuatro de octubre de dos mil veintiséis", numbers("el 24/10/2026", "es"))
        assertEquals("op drie november tweeduizendzesentwintig", numbers("op 3-11-2026", "nl"))
        assertEquals("à dix-huit heures trente", numbers("à 18 h 30", "fr"))
        // A colon after a number is not a time.
        assertEquals("Note trois: voir", numbers("Note 3: voir", "fr"))
    }

    @Test
    fun `a dotted number is a time only next to a time word (#311 M5)`() {
        // Prices, percentages and decimals written with a dot read as times:
        // "Cuesta $12.50." was "Cuesta dólares doce y cincuenta".
        assertEquals("Cuesta doce dólares con cincuenta.", numbers("Cuesta \$12.50.", "es"))
        assertEquals("subió tres coma veinticinco por ciento", numbers("subió 3.25%", "es"))
        assertEquals("mide uno coma cincuenta metros", numbers("mide 1.50 metros", "es"))
        assertEquals("costa dodici euro e cinquanta", numbers("costa 12.50 €", "it"))
        assertEquals("fa venti virgola cinquanta gradi", numbers("fa 20.50 °C", "it"))
        // Still times after or before a time word.
        assertEquals("a las diez y quince", numbers("a las 10.15", "es"))
        assertEquals("abre diez y treinta horas", numbers("abre 10.30 horas", "es"))
        assertEquals("dalle nove alle diciotto", numbers("dalle 9.00 alle 18.00", "it"))
        assertEquals("om tien uur dertig", numbers("om 10.30", "nl"))
        assertEquals("tien uur dertig vandaag", numbers("10.30 uur vandaag", "nl"))
    }

    @Test
    fun `typed dates are read with the month's name (#138)`() {
        // The #135 measurement heard "cinco siete dos mil veinticinco" and "veintiocho/cero dos".
        assertEquals("el cinco de julio de dos mil veinticinco a las diez y quince", numbers("el 05/07/2025 a las 10:15", "es"))
        assertEquals("hasta el veintiocho de febrero", numbers("hasta el 28/02", "es"))
        assertEquals("le premier mai deux mille vingt-six", numbers("le 01/05/2026", "fr"))
        assertEquals("il primo maggio", numbers("il 1/05", "it"))
        assertEquals("dia primeiro de março de dois mil e vinte e seis", numbers("dia 1/3/2026", "pt"))
        assertEquals("op vijftien augustus negentienvijfentachtig", numbers("op 15-08-1985", "nl"))
        assertEquals("el cinco de julio de veinticinco", numbers("el 05/07/25", "es"))
        assertEquals("el cinco de noviembre", numbers("el 05/11", "es"))
        // Not dates: a one-digit month without a year, a fraction, a rating or
        // score, a day or month out of range.
        assertEquals("veinticuatro/siete", numbers("24/7", "es"))
        assertEquals("nota ocho/diez", numbers("nota 8/10", "es"))
        assertEquals("ganó once/doce", numbers("ganó 11/12", "es"))
        assertEquals("uno/dos", numbers("1/2", "es"))
        assertEquals("treinta y dos/doce", numbers("32/12", "es"))
    }

    @Test
    fun `German dates through GermanTextNormalizer, which came with Kokoro German (#138)`() {
        assertEquals("am vierzehnten März", numbers("am 14. März", "de"))
        assertEquals("bis zum achtundzwanzigsten Februar.", numbers("bis zum 28.02.", "de"))
    }

    @Test
    fun `prices are read with their currency, cents after`() {
        assertEquals("mil doscientos treinta y cuatro euros con cincuenta y seis", numbers("1.234,56 €", "es"))
        assertEquals("douze euros cinquante", numbers("12,50 €", "fr"))
        assertEquals("tre euro", numbers("€ 3", "it"))
        assertEquals("um euro", numbers("1 €", "pt"))
        assertEquals("twee euro vijftig", numbers("€ 2,50", "nl"))
        assertEquals("veinte dólares", numbers("\$20", "es"))
        assertEquals("deux livres", numbers("2 £", "fr"))
    }

    @Test
    fun `currencies written with letters are read as their own money`() {
        assertEquals("doze reais e cinquenta", numbers("R\$ 12,50", "pt"))
        assertEquals("um real", numbers("R\$ 1,00", "pt"))
        assertEquals("mil e duzentos reais", numbers("R\$1.200", "pt"))
        assertEquals("cinco dólares", numbers("US\$ 5", "pt"))
        assertEquals("veinte dólares", numbers("US\$20", "es"))
        assertEquals("douze francs cinquante", numbers("CHF 12.50", "fr"))
        assertEquals("tre franchi", numbers("3 CHF", "it"))
        // Reais and US dollars in all four (#102); French and Italian read
        // "R$ 12,50" as "R douze dollars cinquante" before.
        assertEquals("doce reales con cincuenta", numbers("R\$ 12,50", "es"))
        assertEquals("un réal", numbers("R\$ 1", "fr"))
        assertEquals("dodici reais e cinquanta", numbers("R\$ 12,50", "it"))
        assertEquals("cinq dollars", numbers("US\$ 5", "fr"))
        assertEquals("un dollaro", numbers("US\$ 1", "it"))
        // Only as a word of its own.
        assertEquals("BR cinco dólares", numbers("BR\$ 5", "pt"))
    }

    @Test
    fun `temperatures, ordinals, and digits against letters`() {
        assertEquals("veinte grados", numbers("20 °C", "es"))
        assertEquals("moins cinq degrés", numbers("-5 °C", "fr"))
        assertEquals("un grado", numbers("1°", "it"))
        assertEquals("premier janvier", numbers("1er janvier", "fr"))
        assertEquals("la première fois", numbers("la 1re fois", "fr"))
        assertEquals("deuxième étage", numbers("2e étage", "fr"))
        assertEquals("primero", numbers("1º", "es"))
        assertEquals("segunda", numbers("2ª", "es"))
        assertEquals("primeira vez", numbers("1ª vez", "pt"))
        assertEquals("il secondo posto", numbers("il 2º posto", "it"))
        assertEquals("de derde keer", numbers("de 3e keer", "nl"))
        assertEquals("MP tres", numbers("MP3", "es"))
        assertEquals("A quatre", numbers("A4", "fr"))
    }

    @Test
    fun `a minus before a number is read as the language's word (#306 M2)`() {
        fun prepare(text: String, language: String) = PocketLanguageText.prepare(text, language, emptyMap())
        // German's hyphen became a space, so "-5 °C" read "fünf Grad".
        assertEquals("Morgen minus fünf Grad.", prepare("Morgen -5 °C.", "de"))
        assertEquals("minus drei Komma fünf", numbers("\u22123,5", "de"))
        assertEquals("Il fait moins cinq.", numbers("Il fait -5.", "fr"))
        assertEquals("menos doce", numbers("-12", "es"))
        assertEquals("menos doze", numbers("-12", "pt"))
        assertEquals("meno dodici", numbers("-12", "it"))
        assertEquals("min twaalf", numbers("-12", "nl"))
        assertEquals("moins cinq euros", numbers("-5 €", "fr"))
        assertEquals("minus fünf Euro", numbers("-5 €", "de"))
        // A hyphen after a letter or between numbers is no minus.
        assertEquals("COVID neunzehn", prepare("COVID-19", "de"))
        assertEquals("Seiten zehn zwanzig", prepare("Seiten 10-20", "de"))
        assertEquals("pages dix-vingt", numbers("pages 10-20", "fr"))
    }

    @Test
    fun `symbols the tokenizers lack become words`() {
        fun prepare(text: String, language: String) = PocketLanguageText.prepare(text, language, emptyMap())
        assertEquals("cincuenta por ciento", prepare("50 %", "es"))
        assertEquals("fünfzig Prozent", prepare("50 %", "de"))
        assertEquals("zwanzig Grad", prepare("20 °C", "de"))
        assertEquals("E Mail", prepare("E-Mail", "de"))
        assertEquals("Tom y Jerry", prepare("Tom & Jerry", "es"))
        assertEquals("dos más dos", prepare("2 + 2", "es"))
        assertEquals("info arobase exemple.fr", prepare("info@exemple.fr", "fr"))
        assertEquals("Le prix en euros.", prepare("Le prix en € .", "fr"))
        // Only the language engines: English Pocket keeps its symbols.
        assertEquals("50 %", PocketSymbols.words("50 %", "en"))
    }

    @Test
    fun `number signs and angle brackets the tokenizers lack are dropped`() {
        fun prepare(text: String, language: String) = PocketLanguageText.prepare(text, language, emptyMap())
        // Missing from all six vocabularies, they'd be unknown-token noise.
        // Their readings depend on use, so they go rather than get a word.
        assertEquals("Ich drei dich", prepare("Ich <3 dich", "de"))
        assertEquals("Platz fünf, C sieben, Urlaub.", prepare("Platz #5, C#7, #Urlaub.", "de"))
        assertEquals("si x cinq", prepare("si x > 5", "fr"))
        assertEquals("#5 <3", PocketSymbols.words("#5 <3", "en"))
    }

    @Test
    fun `phone numbers and zero-led strings read digit by digit`() {
        assertEquals("cero seis uno dos tres cuatro cinco seis siete ocho", numbers("0612345678", "es"))
        assertEquals("zéro zéro sept", numbers("007", "fr"))
    }

    @Test
    fun `German reads phone numbers and zero-led strings digit by digit (#306 M3)`() {
        // It read "007" as "sieben" and "01067" as "tausendsiebenundsechzig".
        assertEquals("null null sieben", numbers("007", "de"))
        assertEquals("PLZ null eins null sechs sieben Dresden", numbers("PLZ 01067 Dresden", "de"))
        assertEquals("null drei null eins zwei drei vier fünf sechs sieben", numbers("030 1234567", "de"))
        assertEquals("null eins sieben eins eins zwei drei", numbers("0171/123", "de"))
        assertEquals("eins zwei drei vier fünf sechs sieben acht neun null", numbers("1234567890", "de"))
        // Still numbers: a padded date, a decimal, a time, an hour before "Uhr".
        assertEquals("am ersten Februar.", numbers("am 01.02.", "de"))
        assertEquals("null Komma fünf", numbers("0,5", "de"))
        assertEquals("neun Uhr fünf", numbers("09:05", "de"))
        assertEquals("um acht Uhr", numbers("um 08 Uhr", "de"))
    }

    @Test
    fun `German reads a dotted time before Uhr (#311 L12)`() {
        // It read "um 9.30 Uhr" as "um neun.dreißig Uhr".
        assertEquals("um neun Uhr dreißig", numbers("um 9.30 Uhr", "de"))
        assertEquals("ab achtzehn Uhr.", numbers("ab 18.00 Uhr.", "de"))
        // Without "Uhr" a dotted pair is a date or a number, as before.
        assertEquals("am ersten Februar.", numbers("am 01.02.", "de"))
    }

    @Test
    fun `German splits digits from letters, as the other languages do (#306 M4)`() {
        // Digits stuck to letters reached the model as digits: noise.
        assertEquals("MP drei", numbers("MP3", "de"))
        assertEquals("A vier", numbers("A4", "de"))
        assertEquals("fünf G", numbers("5G", "de"))
        assertEquals("zehn km", numbers("10km", "de"))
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
            "Il 1º maggio, alle 10.30, 20 °C e 3,50 € a testa: 2ª volta & più." to "it",
            "Le 1er janvier à 18 h, 1 234,56 € & 50 %." to "fr",
            "Op 24.10.2026 om 10.30 uur, -3 °C, € 2,50 en MP3." to "nl",
            "Custa R\$ 12,50 ou US\$ 3, às 18:30." to "pt",
        )) {
            val once = PocketLanguageText.prepare(text, language, map)
            assertEquals(once, PocketLanguageText.prepare(once, language, map))
            assertFalse("digits left in '$once'", once.any { it.isDigit() })
            assertFalse("symbols left in '$once'", once.any { it in "%€$£°ºª+&@" })
            assertFalse("soft hyphen in '$once'", once.contains('\u00AD'))
        }
    }

    @Test
    fun `a number sign before a number is the language's word (#411)`() {
        assertEquals("Voir la page numéro cinq.", numbers("Voir la page n° 5.", "fr"))
        assertEquals("Numéro cinq", numbers("N°5", "fr"))
        assertEquals("número cinco", numbers("n.º 5", "es"))
        assertEquals("número cinco", numbers("nº 5", "pt"))
        assertEquals("numero cinque", numbers("n° 5", "it"))
        assertEquals("nummer vijf", numbers("n° 5", "nl"))
        // Not one: a word ending in n, a temperature.
        assertEquals("un grado", numbers("1°", "it"))
        assertEquals("bon ° cinq", numbers("bon ° 5", "fr"))
        assertEquals("il fait vingt degrés", numbers("il fait 20°", "fr"))
    }

    @Test
    fun `a day with a degree sign before its month is an ordinal (#411)`() {
        assertEquals("il primo maggio", numbers("il 1° maggio", "it"))
        assertEquals("il primo Maggio", numbers("il 1° Maggio", "it"))
        assertEquals("el primero de mayo", numbers("el 1° de mayo", "es"))
        assertEquals("dia primeiro de maio", numbers("dia 1° de maio", "pt"))
        // Still degrees.
        assertEquals("venti gradi all'ombra", numbers("20° all'ombra", "it"))
        assertEquals("un grado", numbers("1°", "it"))
        assertEquals("quaranta gradi maggio", numbers("40° maggio", "it"))
    }
}
