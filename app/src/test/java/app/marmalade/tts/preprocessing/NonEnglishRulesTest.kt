package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #136 / #138: an espeak engine reading French, Spanish, Italian or
 * Portuguese runs only the language-neutral rules
 * ([EngineProfiles.forUtterance]). Before, its full default set read "à 9:30
 * le 3/11/2026" as "à nine thirtyle March eleventh, 2026", "#5" as "number 5"
 * and "<3" as "heart" inside French speech (the same in es/it/pt; #135 heard
 * it on Kokoro, removed in #209). Kitten does that on an auto alias, which
 * phonemizes the detected language on its English voice; a VITS pack in
 * another language does it too (#140).
 */
class NonEnglishRulesTest {

    private val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })
    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val defaults = EngineProfiles.defaultsFor(kitten)

    private companion object {
        const val KITTEN_VOICE = "kitten-direct-v0_8:expr-voice-2-f"
    }

    private val samples = listOf(
        "fr-fr" to "Le billet coûte 5 € et le train part à 9:30 le 3/11/2026. Remise de 75%, voir #5. Je t'aime <3",
        "es" to "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos. Ticket #5. Te quiero <3",
        "it" to "Ci vediamo alle 9:30 del 3/11/2026. Costa 5 €, sconto del 75%. Biglietto #5. Ti amo <3",
        "pt-br" to "Até às 9:30 de 3/11/2026. Custa R$ 5 ou 5 €, desconto de 75%. Bilhete #5. Te amo <3",
    )

    private val englishWords = Regex("\\b(nine|thirty|March|eleventh|number|heart|percent|euros?|dollars?)\\b")

    private fun kittenFor(text: String, espeak: String) =
        preprocessor.apply(text, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, defaults, espeak))

    @Test
    fun `non-English Kitten text gets no English words`() {
        // Before (#138): "a las nine thirty el March eleventh, 2026 ... 75 percent".
        for ((espeak, text) in samples) {
            val out = kittenFor(text, espeak)
            assertFalse("$espeak: $out", englishWords.containsMatchIn(out))
            // Digits and symbols are left for espeak to read in the language.
            for (kept in listOf("9:30", "3/11/2026", "75%", "#5", "<3")) {
                assertEquals("$espeak keeps $kept: $out", true, kept in out)
            }
        }
    }

    @Test
    fun `structural cleanup still runs`() {
        assertEquals("Bonjour, le monde.", kittenFor("**Bonjour**, le monde", "fr-fr"))
    }

    @Test
    fun `English Kitten text is unchanged`() {
        assertEquals(defaults, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, defaults, "en-us"))
        assertEquals(defaults, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, defaults, "en-gb"))
        assertEquals(
            preprocessor.apply("Meet at 9:30, ticket #5 <3", defaults),
            kittenFor("Meet at 9:30, ticket #5 <3", "en-us"),
        )
    }

    @Test
    fun `a user's own rule set is narrowed, never widened`() {
        val custom = setOf("markdown", "currency", "date")
        assertEquals(setOf("markdown"), EngineProfiles.forUtterance(kitten, KITTEN_VOICE, custom, "es"))
    }

    @Test
    fun `other engines keep their rules`() {
        val engine = "pocket-tts-en-v2026_04"
        val rules = EngineProfiles.defaultsFor(engine)
        assertEquals(rules, EngineProfiles.forUtterance(engine, "$engine:x", rules, "es"))
    }

    @Test
    fun `a VITS pack in another language gets no English words (#140)`() {
        val vits = VitsVoiceCatalog.ENGINE
        val vitsDefaults = EngineProfiles.defaultsFor(vits)
        val text = "Зустрінемося о 9:30, знижка 75%. Квиток #5."
        // A VITS voice carries no phonemization language: its pack's decides.
        // Before: "о nine thirty, знижка 75 percent. Квиток number five."
        val ukrainian = VitsVoiceCatalog.voiceId("uk-lada-x_low")
        val out = preprocessor.apply(text, EngineProfiles.forUtterance(vits, ukrainian, vitsDefaults, null))
        assertFalse(out, englishWords.containsMatchIn(out))
        for (kept in listOf("9:30", "75%", "#5")) assertEquals("keeps $kept: $out", true, kept in out)
        // The English pack keeps the full set.
        val jenny = VitsVoiceCatalog.voiceId("en-jenny_dioco-medium")
        assertEquals(vitsDefaults, EngineProfiles.forUtterance(vits, jenny, vitsDefaults, null))
    }

    @Test
    fun `an unresolved language keeps the full set`() {
        assertEquals(defaults, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, defaults, null))
    }
}
