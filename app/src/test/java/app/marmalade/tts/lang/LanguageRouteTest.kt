package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [LanguageRoute]'s signals one at a time, on the shipped table (#134). The
 * fixture-wide numbers are [LangRouteEvalTest]'s.
 */
class LanguageRouteTest {

    private val detector = LangDetector(File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)
    private var locale: Locale = Locale.ENGLISH
    private val route = LanguageRoute(detector) { locale }

    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val kitten = KittenDirectVoiceCatalog.ENGINE
    // The shape of an English Kokoro voice id: the route reads the key's prefix.
    private val bella = KokoroDirectVoiceCatalog.voiceId("af_bella")
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")

    private fun en(text: String) = route.utteranceLanguage(text, "en")

    // -- names, products and loanwords never flip English ---------------------

    @Test
    fun `the CLI's reported misroutes stay English`() {
        // #44's symptoms: fr, it and es before.
        assertEquals("en", en("Email sent."))
        assertEquals("en", en("Marco Polo traveled to China."))
        assertEquals("en", en("Okay to delete MiMo?"))
    }

    @Test
    fun `a lone name or loanword is no evidence`() {
        assertEquals("en", en("Giovanni"))
        assertEquals("en", en("Call Giovanni tomorrow."))
        assertEquals("en", en("Cappuccino time."))
        assertEquals("en", en("Café au lait, please."))
        assertEquals("en", en("Gesundheit!"))
    }

    @Test
    fun `a fragment of names only keeps the context`() {
        assertEquals("fr", route.fragmentLanguage("Marco Polo", "fr", "en"))
    }

    @Test
    fun `letters outside the BMP are letters`() {
        // Math-styled text (a notification's bold) is one word, not a crash.
        assertEquals("en", en("𝐍𝐞𝐰 iPhone 16"))
        assertEquals("fr", en("𝐍𝐨𝐮𝐯𝐞𝐚𝐮 : votre téléchargement est terminé et le fichier est prêt."))
    }

    // -- clearly foreign text still switches ----------------------------------

    @Test
    fun `a foreign sentence switches`() {
        assertEquals("fr", en("Votre téléchargement est terminé et le fichier est prêt."))
        assertEquals("es", en("La reunión se ha trasladado al jueves por la tarde."))
        assertEquals("it", en("Ricordati di innaffiare le piante mentre siamo via."))
    }

    @Test
    fun `German nouns count once the text points to German`() {
        assertEquals("de", en("Die Altstadt mit dem Rathaus gehört zum Weltkulturerbe."))
    }

    @Test
    fun `shouted text has no names to tell apart`() {
        assertEquals("fr", en("VOTRE TÉLÉCHARGEMENT EST TERMINÉ ET LE FICHIER EST PRÊT."))
    }

    @Test
    fun `script decides on its own`() {
        assertEquals("ja", en("ダウンロードが完了しました。"))
        assertEquals("zh", en("我们今天去市场买了很多橙子。"))
        assertEquals("hi", en("आपका डाउनलोड पूरा हो गया है।"))
    }

    @Test
    fun `a short unmarked Han run follows the prior, else reads as Chinese`() {
        assertEquals("ja", route.utteranceLanguage("明日", "ja"))
        assertEquals("zh", en("明日"))
    }

    @Test
    fun `Latin text under a non-Latin prior is weighed against English`() {
        assertEquals("en", route.utteranceLanguage("Your download has finished.", "ja"))
        assertEquals("fr", route.utteranceLanguage("Votre téléchargement est terminé et le fichier est prêt.", "ja"))
    }

    // -- context --------------------------------------------------------------

    @Test
    fun `a foreign stretch keeps a short fragment and returns home when text leans home`() {
        val u = route.Utterance("en")
        assertEquals("fr", u.next("Votre téléchargement est terminé et le fichier est prêt."))
        assertEquals("fr", u.next("Oui."))
        assertEquals("en", u.next("Basically, the download is finished and the file is ready."))
    }

    // -- the prior ------------------------------------------------------------

    @Test
    fun `the locale is the prior`() {
        assertEquals("en", route.priorFor(kokoro, bella, null))
        locale = Locale.FRANCE
        assertEquals("fr", route.priorFor(kokoro, bella, null))
        assertEquals("fr", route.priorFor(kitten, KittenDirectVoiceCatalog.DEFAULT_VOICE_ID, LangDetector.AUTO))
    }

    @Test
    fun `a locale language no voice can phonemize counts as English`() {
        locale = Locale("nl", "NL")
        assertEquals("en", route.localeLanguage())
        locale = Locale.KOREA
        assertEquals("en", route.localeLanguage())
        // Android's difference from the CLI: Kokoro's accented tier speaks
        // Bulgarian, though the detector can't score it.
        locale = Locale("bg", "BG")
        assertEquals("bg", route.localeLanguage())
    }

    @Test
    fun `a request's language is the prior in the locale's place`() {
        locale = Locale.FRANCE
        assertEquals("es", route.requestOrLocale("es"))
        assertEquals("bg", route.requestOrLocale("bg"))
        assertEquals("fr", route.requestOrLocale(null))
        assertEquals("fr", route.requestOrLocale("nl"))
        assertEquals("es", route.priorFor(kokoro, bella, null, base = route.requestOrLocale("es")))
        // The voice's own language still comes first.
        assertEquals("fr", route.priorFor(kokoro, siwis, null, base = route.requestOrLocale("es")))
    }

    @Test
    fun `text the table has no trigrams for keeps the prior`() {
        val bulgarian = "Изтеглянето приключи и файлът е готов."
        assertEquals("bg", route.utteranceLanguage(bulgarian, "bg"))
        assertEquals("en", en(bulgarian))
        // Latin text under Bulgarian is weighed against English, as under ja.
        assertEquals("en", route.utteranceLanguage("Your download has finished.", "bg"))
    }

    @Test
    fun `an auto Kokoro voice that isn't English is the prior (44b)`() {
        assertEquals("fr", route.priorFor(kokoro, siwis, null))
        assertEquals("fr", route.priorFor(kokoro, siwis, LangDetector.AUTO))
        assertEquals("ja", route.priorFor(kokoro, KokoroDirectVoiceCatalog.voiceId("jf_alpha"), null))
        // An English voice is no choice of language: the locale decides.
        locale = Locale.ITALY
        assertEquals("it", route.priorFor(kokoro, KokoroDirectVoiceCatalog.voiceId("bm_lewis"), null))
    }

    @Test
    fun `a voice in one non-English language is the prior`() {
        assertEquals("de", route.priorFor(KokoroGermanVoiceCatalog.ENGINE, KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID, null))
        val pocketFr = PocketLanguages.FRENCH
        assertEquals("fr", route.priorFor(pocketFr.engine, pocketFr.defaultVoiceId, LangDetector.AUTO))
    }

    @Test
    fun `an alias's explicit language beats the voice and the locale`() {
        locale = Locale.FRANCE
        assertEquals("es", route.priorFor(kokoro, siwis, "es"))
        assertEquals("pt", route.priorFor(kokoro, bella, "pt-br"))
    }

    @Test
    fun `under a French prior unclear text stays French`() {
        assertEquals("fr", route.utteranceLanguage("OK", "fr"))
        assertEquals("fr", route.utteranceLanguage("Marco Polo", "fr"))
        assertEquals("fr", route.utteranceLanguage("42.", "fr"))
        assertEquals("en", route.utteranceLanguage("Your download has finished and the file is ready to open.", "fr"))
    }
}
