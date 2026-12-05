package app.marmalade.tts.lang

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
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

    /** An English voice's engine: no choice of language, so the locale decides. */
    private val pocketEn = PocketVoiceCatalog.ENGINE
    private val pocketFr = PocketLanguages.FRENCH.engine

    private fun en(text: String) = route.utteranceLanguage(text, "en")

    /** One pass, the same answers as the two it replaces (#319). */
    @Test
    fun judge_isTheLanguageAndItsEvidence() {
        for (text in listOf(
            "Votre téléchargement est terminé et le fichier est prêt.", "Der Download ist abgeschlossen und die Datei ist bereit.",
            "Your download has finished.", "Marco Polo", "42.", "", "明日", "Привет",
        )) for (prior in listOf("en", "de", "nl", "ja")) {
            val language = route.utteranceLanguage(text, prior)
            assertEquals(LanguageRoute.Judged(language, route.evidenceLetters(text, language)), route.judge(text, prior))
        }
    }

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

    /** Review C L7 (Max 2026-12-02: "Chinese if a unique kanji"): a long kana-free run needs a Chinese-only character to leave a Japanese context. */
    @Test
    fun `a long unmarked Han run stays Japanese in a Japanese context`() {
        assertEquals("ja", route.utteranceLanguage("国際連合安全保障理事会", "ja"))
        assertEquals("zh", en("国際連合安全保障理事会"))
        // A Chinese-only character settles it whatever the context.
        assertEquals("zh", route.utteranceLanguage("我们今天去市场买了很多橙子。", "ja"))
    }

    @Test
    fun `Latin text under a non-Latin prior is weighed against English`() {
        assertEquals("en", route.utteranceLanguage("Your download has finished.", "ja"))
        assertEquals("fr", route.utteranceLanguage("Votre téléchargement est terminé et le fichier est prêt.", "ja"))
    }

    // -- Dutch, which the trigram table can't score (#311 M1) -----------------

    private val dutch = "Je download is klaar en het bestand staat nu op je telefoon, dus je kunt het meteen gebruiken."

    @Test
    fun `Dutch text stays with a Dutch prior, and clearly foreign text still switches`() {
        // The Dutch voice is a prior; before, nl wasn't a language the route
        // knew, so the prior was English and Dutch text went to another voice.
        assertEquals("nl", route.priorFor(PocketLanguages.DUTCH.engine, LangDetector.AUTO))
        assertEquals("nl", route.utteranceLanguage(dutch, "nl"))
        assertEquals("nl", route.utteranceLanguage("Morgen gaan we met de trein naar Amsterdam, want het weer is mooi.", "nl"))
        assertEquals("nl", route.utteranceLanguage("42.", "nl"))
        assertEquals("en", route.utteranceLanguage("Your download has finished and the file is ready to use on your phone.", "nl"))
        assertEquals("fr", route.utteranceLanguage("Votre téléchargement est terminé et le fichier est prêt.", "nl"))
        // An English voice on a Dutch phone: the locale is the prior.
        locale = Locale("nl", "NL")
        assertEquals("nl", route.priorFor(pocketEn, null))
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
        assertEquals("en", route.priorFor(pocketEn, null))
        locale = Locale.FRANCE
        assertEquals("fr", route.priorFor(pocketEn, null))
        assertEquals("fr", route.priorFor(pocketEn, LangDetector.AUTO))
    }

    @Test
    fun `a locale language no voice can phonemize counts as English`() {
        // Dutch has a voice since Pocket Dutch (#311 M1).
        locale = Locale("nl", "NL")
        assertEquals("nl", route.localeLanguage())
        locale = Locale.KOREA
        assertEquals("en", route.localeLanguage())
        // Android's difference from the CLI: Bulgarian counts as a language a
        // voice can speak (Kitten's accented tier did, until #235), though the
        // detector can't score it.
        locale = Locale("bg", "BG")
        assertEquals("bg", route.localeLanguage())
    }

    @Test
    fun `a request's language is the prior in the locale's place`() {
        locale = Locale.FRANCE
        assertEquals("es", route.requestOrLocale("es"))
        assertEquals("bg", route.requestOrLocale("bg"))
        assertEquals("fr", route.requestOrLocale(null))
        assertEquals("nl", route.requestOrLocale("nl"))
        assertEquals("fr", route.requestOrLocale("ko"))
        assertEquals("es", route.priorFor(pocketEn, null, base = route.requestOrLocale("es")))
        // The voice's own language still comes first.
        assertEquals("fr", route.priorFor(pocketFr, null, base = route.requestOrLocale("es")))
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
    fun `a voice in one non-English language is the prior (44b)`() {
        assertEquals("fr", route.priorFor(pocketFr, null))
        assertEquals("fr", route.priorFor(pocketFr, LangDetector.AUTO))
        assertEquals("de", route.priorFor(PocketLanguages.GERMAN.engine, null))
        assertEquals("ja", route.priorFor(PocketLanguages.JAPANESE.engine, null))
        // An English voice is no choice of language: the locale decides.
        locale = Locale.ITALY
        assertEquals("it", route.priorFor(pocketEn, null))
    }

    @Test
    fun `an alias's explicit language beats the voice and the locale`() {
        locale = Locale.FRANCE
        assertEquals("es", route.priorFor(pocketFr, "es"))
        assertEquals("pt", route.priorFor(pocketEn, "pt-br"))
    }

    @Test
    fun `under a French prior unclear text stays French`() {
        assertEquals("fr", route.utteranceLanguage("OK", "fr"))
        assertEquals("fr", route.utteranceLanguage("Marco Polo", "fr"))
        assertEquals("fr", route.utteranceLanguage("42.", "fr"))
        assertEquals("en", route.utteranceLanguage("Your download has finished and the file is ready to open.", "fr"))
    }
}
