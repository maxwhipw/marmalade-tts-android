package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #136: Kokoro reading French, Spanish, Italian or Portuguese runs only the
 * language-neutral rules ([EngineProfiles.forUtterance]). Before, its full
 * default set read "à 9:30 le 3/11/2026" as "à nine thirtyle March eleventh,
 * 2026", "#5" as "number 5" and "<3" as "heart" inside French speech (the
 * same in es/it/pt; #135 heard it on the emulator).
 */
class KokoroNonEnglishRulesTest {

    private val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })
    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val defaults = EngineProfiles.defaultsFor(kokoro)

    private val samples = listOf(
        "fr-fr" to "Le billet coûte 5 € et le train part à 9:30 le 3/11/2026. Remise de 75%, voir #5. Je t'aime <3",
        "es" to "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos. Ticket #5. Te quiero <3",
        "it" to "Ci vediamo alle 9:30 del 3/11/2026. Costa 5 €, sconto del 75%. Biglietto #5. Ti amo <3",
        "pt-br" to "Até às 9:30 de 3/11/2026. Custa R$ 5 ou 5 €, desconto de 75%. Bilhete #5. Te amo <3",
    )

    private val englishWords = Regex("\\b(nine|thirty|March|eleventh|number|heart|percent|euros?|dollars?)\\b")

    private fun kokoroFor(text: String, espeak: String) =
        preprocessor.apply(text, EngineProfiles.forUtterance(kokoro, defaults, espeak, text))

    @Test
    fun `non-English Kokoro text gets no English words`() {
        for ((espeak, text) in samples) {
            val out = kokoroFor(text, espeak)
            assertFalse("$espeak: $out", englishWords.containsMatchIn(out))
            // Digits and symbols are left for espeak to read in the language.
            for (kept in listOf("9:30", "3/11/2026", "75%", "#5", "<3")) {
                assertEquals("$espeak keeps $kept: $out", true, kept in out)
            }
        }
    }

    @Test
    fun `structural cleanup still runs`() {
        assertEquals("Bonjour, le monde.", kokoroFor("**Bonjour**, le monde", "fr-fr"))
    }

    @Test
    fun `English Kokoro text is unchanged`() {
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, defaults, "en-us", "Meet at 9:30"))
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, defaults, "en-gb", "Meet at 9:30"))
        assertEquals(
            preprocessor.apply("Meet at 9:30, ticket #5 <3", defaults),
            kokoroFor("Meet at 9:30, ticket #5 <3", "en-us"),
        )
    }

    @Test
    fun `a user's own rule set is narrowed, never widened`() {
        val custom = setOf("markdown", "currency", "date")
        assertEquals(setOf("markdown"), EngineProfiles.forUtterance(kokoro, custom, "es", "Hola"))
    }

    @Test
    fun `Kitten on auto reading Spanish gets no English words either (#138)`() {
        val kitten = KittenDirectVoiceCatalog.ENGINE
        val kittenDefaults = EngineProfiles.defaultsFor(kitten)
        val text = "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos."
        // Before: "a las nine thirty el March eleventh, 2026 ... 75 percent".
        val out = preprocessor.apply(text, EngineProfiles.forUtterance(kitten, kittenDefaults, "es", text))
        assertFalse(out, englishWords.containsMatchIn(out))
        for (kept in listOf("9:30", "3/11/2026", "75%")) assertEquals("keeps $kept: $out", true, kept in out)
        // English Kitten keeps its full set.
        assertEquals(kittenDefaults, EngineProfiles.forUtterance(kitten, kittenDefaults, "en-us", "Meet at 9:30"))
    }

    @Test
    fun `Chinese on Kokoro gets no English words, though it phonemizes as en-us (#138)`() {
        val text = "会议在9:30开始，打75%折。"
        // Before: "会议在nine thirty开始，打75 percent折。"
        assertEquals(text, preprocessor.apply(text, EngineProfiles.forUtterance(kokoro, defaults, "en-us", text)))
        // An English sentence with a Chinese name in it is still English.
        val english = "I met 王伟 at 9:30."
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, defaults, "en-us", english))
    }

    @Test
    fun `other engines keep their rules`() {
        for (engine in listOf("pocket-tts-en-v2026_04", "vits-marmalade-v1")) {
            val rules = EngineProfiles.defaultsFor(engine)
            assertEquals(rules, EngineProfiles.forUtterance(engine, rules, "es", "Hola a las 9:30"))
        }
    }

    @Test
    fun `an unresolved language keeps the full set`() {
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, defaults, null, "Meet at 9:30"))
    }
}
