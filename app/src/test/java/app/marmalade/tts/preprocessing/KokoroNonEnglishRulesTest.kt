package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.VitsVoiceCatalog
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

    private companion object {
        const val KOKORO_VOICE = "kokoro-direct-v1_0:ff_siwis"
        const val KITTEN_VOICE = "kitten-direct-v0_8:expr-voice-2-f"

        /** A customised German rule set that turned every rule on. */
        val KOKORO_DEFAULTS_ALL = PreprocessingRules.ALL.map { it.name }.toSet()
    }

    private val samples = listOf(
        "fr-fr" to "Le billet coûte 5 € et le train part à 9:30 le 3/11/2026. Remise de 75%, voir #5. Je t'aime <3",
        "es" to "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos. Ticket #5. Te quiero <3",
        "it" to "Ci vediamo alle 9:30 del 3/11/2026. Costa 5 €, sconto del 75%. Biglietto #5. Ti amo <3",
        "pt-br" to "Até às 9:30 de 3/11/2026. Custa R$ 5 ou 5 €, desconto de 75%. Bilhete #5. Te amo <3",
    )

    private val englishWords = Regex("\\b(nine|thirty|March|eleventh|number|heart|percent|euros?|dollars?)\\b")

    private fun kokoroFor(text: String, espeak: String) =
        preprocessor.apply(text, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, espeak, text))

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
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, "en-us", "Meet at 9:30"))
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, "en-gb", "Meet at 9:30"))
        assertEquals(
            preprocessor.apply("Meet at 9:30, ticket #5 <3", defaults),
            kokoroFor("Meet at 9:30, ticket #5 <3", "en-us"),
        )
    }

    @Test
    fun `a user's own rule set is narrowed, never widened`() {
        val custom = setOf("markdown", "currency", "date")
        assertEquals(setOf("markdown"), EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, custom, "es", "Hola"))
    }

    @Test
    fun `Kitten on auto reading Spanish gets no English words either (#138)`() {
        val kitten = KittenDirectVoiceCatalog.ENGINE
        val kittenDefaults = EngineProfiles.defaultsFor(kitten)
        val text = "Nos vemos a las 9:30 el 3/11/2026. Cuesta 5 €, un 75% menos."
        // Before: "a las nine thirty el March eleventh, 2026 ... 75 percent".
        val out = preprocessor.apply(text, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, kittenDefaults, "es", text))
        assertFalse(out, englishWords.containsMatchIn(out))
        for (kept in listOf("9:30", "3/11/2026", "75%")) assertEquals("keeps $kept: $out", true, kept in out)
        // English Kitten keeps its full set.
        assertEquals(kittenDefaults, EngineProfiles.forUtterance(kitten, KITTEN_VOICE, kittenDefaults, "en-us", "Meet at 9:30"))
    }

    @Test
    fun `Chinese on Kokoro gets no English words, though it phonemizes as en-us (#138)`() {
        val text = "会议在9:30开始，打75%折。"
        // Before: "会议在nine thirty开始，打75 percent折。"
        assertEquals(text, preprocessor.apply(text, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, "en-us", text)))
        // An English sentence with a Chinese name in it is still English.
        val english = "I met 王伟 at 9:30."
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, "en-us", english))
    }

    @Test
    fun `other engines keep their rules`() {
        val engine = "pocket-tts-en-v2026_04"
        val rules = EngineProfiles.defaultsFor(engine)
        assertEquals(rules, EngineProfiles.forUtterance(engine, "$engine:x", rules, "es", "Hola a las 9:30"))
    }

    @Test
    fun `a VITS pack in another language gets no English words (#140)`() {
        val vits = VitsVoiceCatalog.ENGINE
        val vitsDefaults = EngineProfiles.defaultsFor(vits)
        val text = "Зустрінемося о 9:30, знижка 75%. Квиток #5."
        // A VITS voice carries no phonemization language: its pack's decides.
        // Before: "о nine thirty, знижка 75 percent. Квиток number five."
        val ukrainian = VitsVoiceCatalog.voiceId("uk-lada-x_low")
        val out = preprocessor.apply(text, EngineProfiles.forUtterance(vits, ukrainian, vitsDefaults, null, text))
        assertFalse(out, englishWords.containsMatchIn(out))
        for (kept in listOf("9:30", "75%", "#5")) assertEquals("keeps $kept: $out", true, kept in out)
        // The English pack keeps the full set.
        val jenny = VitsVoiceCatalog.voiceId("en-jenny_dioco-medium")
        assertEquals(vitsDefaults, EngineProfiles.forUtterance(vits, jenny, vitsDefaults, null, "Meet at 9:30"))
    }

    @Test
    fun `German Kokoro leaves percent, ampersand and math signs to espeak (#121 CORRECT-8)`() {
        val german = KokoroGermanVoiceCatalog.ENGINE
        val germanDefaults = EngineProfiles.defaultsFor(german)
        val text = "Rabatt 50% für Kinder & Eltern, weil 2 × 3 = 6 und x < 7. #Urlaub"
        // Before: "Rabatt 50 percent für Kinder and Eltern, weil 2 times 3 equals 6
        // und x less than 7." espeak-de reads the signs itself: "fünfzig Prozent",
        // "und", "mal", "gleich" (a bare "<" every espeak voice drops).
        for (rules in listOf(germanDefaults, EngineProfiles.forUtterance(german, "$german:x", KOKORO_DEFAULTS_ALL, "de", text))) {
            val out = preprocessor.apply(text, rules)
            assertFalse(out, Regex("\\b(percent|and|times|equals|less than)\\b").containsMatchIn(out))
            for (kept in listOf("50%", "&", "×", "=", "<")) assertEquals("keeps $kept: $out", true, kept in out)
            // "Hashtag" is German too.
            assertEquals(out, true, "hashtag Urlaub" in out)
        }
    }

    @Test
    fun `an unresolved language keeps the full set`() {
        assertEquals(defaults, EngineProfiles.forUtterance(kokoro, KOKORO_VOICE, defaults, null, "Meet at 9:30"))
    }
}
