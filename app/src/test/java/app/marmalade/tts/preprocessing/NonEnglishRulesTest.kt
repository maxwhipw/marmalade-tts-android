package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.VitsVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #136 / #138 / #140: a voice reading French, Spanish, Italian, Portuguese
 * or Ukrainian runs only the language-neutral rules
 * ([EngineProfiles.forUtterance]). Before, its full default set read "à 9:30
 * le 3/11/2026" as "à nine thirtyle March eleventh, 2026", "#5" as "number 5"
 * and "<3" as "heart" inside French speech (the same in es/it/pt; #135 heard
 * it on Kokoro, removed in #209). A VITS pack in another language narrows so
 * (#140); Kitten did on an auto alias, which phonemized the detected language
 * on its English voice, until #235 removed it.
 */
class NonEnglishRulesTest {

    private val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })
    private val vits = VitsVoiceCatalog.ENGINE
    private val defaults = EngineProfiles.defaultsFor(vits)

    /** A voice of the Ukrainian grapheme pack: its pack's language decides, not the text's. */
    private val ukrainian = VitsVoiceCatalog.voiceId("uk-ukrainian_tts-medium#1")

    private val samples = listOf(
        "fr-fr" to "Le billet coûte 5 € et le train part à 9:30 le 3/11/2026. Remise de 75%, voir #5. Je t'aime <3",
        "es" to "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos. Ticket #5. Te quiero <3",
        "it" to "Ci vediamo alle 9:30 del 3/11/2026. Costa 5 €, sconto del 75%. Biglietto #5. Ti amo <3",
        "pt-br" to "Até às 9:30 de 3/11/2026. Custa R$ 5 ou 5 €, desconto de 75%. Bilhete #5. Te amo <3",
    )

    private val englishWords = Regex("\\b(nine|thirty|March|eleventh|number|heart|percent|euros?|dollars?)\\b")

    private fun nonEnglishVits(text: String) =
        preprocessor.apply(text, EngineProfiles.forUtterance(vits, ukrainian, defaults, null))

    @Test
    fun `non-English VITS text gets no English words`() {
        // Before (#138): "a las nine thirty el March eleventh, 2026 ... 75 percent".
        for ((language, text) in samples) {
            val out = nonEnglishVits(text)
            assertFalse("$language: $out", englishWords.containsMatchIn(out))
            // Digits and symbols are left for the pack's front end.
            for (kept in listOf("9:30", "3/11/2026", "75%", "#5", "<3")) {
                assertEquals("$language keeps $kept: $out", true, kept in out)
            }
        }
    }

    @Test
    fun `structural cleanup still runs`() {
        assertEquals("Bonjour, le monde.", nonEnglishVits("**Bonjour**, le monde"))
    }

    @Test
    fun `a user's own rule set is narrowed, never widened`() {
        val custom = setOf("markdown", "currency", "date")
        assertEquals(setOf("markdown"), EngineProfiles.forUtterance(vits, ukrainian, custom, null))
    }

    @Test
    fun `the phonemization language no longer narrows anything (#235)`() {
        // Kitten narrowed on it until #235; no engine phonemizes through
        // espeak now, so only a VITS voice's pack decides.
        for (engine in listOf("pocket-tts-en-v2026_04", RetiredKitten.ENGINE)) {
            val rules = EngineProfiles.defaultsFor(engine)
            for (language in listOf("es", "fr-fr", "en-us")) {
                assertEquals("$engine/$language", rules, EngineProfiles.forUtterance(engine, "$engine:x", rules, language))
            }
        }
        assertEquals(EngineProfiles.STRUCTURAL, EngineProfiles.forUtterance(vits, ukrainian, defaults, "en-us"))
    }

    @Test
    fun `a VITS pack in another language gets no English words (#140)`() {
        val text = "Зустрінемося о 9:30, знижка 75%. Квиток #5."
        // A VITS voice carries no phonemization language: its pack's decides.
        // Before: "о nine thirty, знижка 75 percent. Квиток number five."
        for (voice in listOf(ukrainian, VitsVoiceCatalog.DEFAULT_VOICE_ID)) {
            val out = preprocessor.apply(text, EngineProfiles.forUtterance(vits, voice, defaults, null))
            assertFalse("$voice: $out", englishWords.containsMatchIn(out))
            for (kept in listOf("9:30", "75%", "#5")) assertEquals("$voice keeps $kept: $out", true, kept in out)
        }
    }

    @Test
    fun `an unresolved language keeps the full set`() {
        // A VITS voice id the catalog doesn't list (Jenny's, retired in #235)
        // has no pack language to narrow to.
        val jenny = VitsVoiceCatalog.voiceId(VitsVoiceCatalog.JENNY_PACK_ID)
        assertEquals(defaults, EngineProfiles.forUtterance(vits, jenny, defaults, null))
    }
}
