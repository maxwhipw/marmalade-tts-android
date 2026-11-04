package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog

/**
 * Per-engine rules for turning an alias's stored phonemization language
 * into the espeak code one utterance is actually phonemized with.
 *
 * The three synthesis routes (system TTS service, the share-sheet
 * foreground service, the Speak screen) each resolve this once per
 * utterance before any chunking, and they must agree — hence one place
 * that decides, rather than the same `if` written three times.
 *
 * The rules, per [Max's 2026-08-07 design][LangDetector] plus his
 * 2026-08-08 call on Kitten:
 *
 * - **Kokoro** phonemizes through espeak in every language we ship, and
 *   auto-detect is its default: a null column means the same as the
 *   [LangDetector.AUTO] sentinel, which is what lets rows written before
 *   detection existed behave correctly with no migration.
 * - **Kitten** is trained on en-us IPA but phonemizes through espeak too,
 *   and the APK carries the full espeak data tree. So an alias that opts
 *   into auto-detect gets the detected language's espeak rules on the
 *   Kitten voice — accented and imperfect, and better than reading
 *   Spanish through English letter rules. It is opt-in, not the default:
 *   a null column stays English.
 * - **Pocket** doesn't phonemize through espeak at all, so there is
 *   nothing to point anywhere; a leftover sentinel clears to null.
 */
object UtteranceLanguage {

    /**
     * Whether [stored] means "detect this utterance's language" on
     * [engineName]. Only Kokoro reads a null column as auto-detect.
     */
    fun isAuto(engineName: String, stored: String?): Boolean =
        stored == LangDetector.AUTO ||
            (stored == null && engineName == KokoroDirectVoiceCatalog.ENGINE)

    /**
     * The espeak code [engineName] should phonemize [language] with on
     * [voiceId], or null for "the engine's own default".
     *
     * [language] is an ISO-639-1 code ([LanguageRoute]'s verdict), not an
     * espeak code — the region comes from the voice, never from the text.
     */
    fun espeakFor(engineName: String, voiceId: String, language: String?): String? =
        when (engineName) {
            KokoroDirectVoiceCatalog.ENGINE -> LangDetector.espeakCodeFor(
                language,
                KokoroDirectVoiceCatalog.espeakVoiceFor(voiceId.substringAfter(':')),
            )
            KittenDirectVoiceCatalog.ENGINE -> LangDetector.espeakCodeFor(
                language,
                KittenDirectVoiceCatalog.ESPEAK_VOICE,
            )
            else -> null
        }

    /**
     * The language [engineName] renders [voiceId] in when an utterance
     * resolves to [language], null meaning the voice's own (its espeak
     * voice). A measured render speed is kept per language (#54), and
     * headings and short lines resolve to null where the paragraphs around
     * them resolve to the voice's language: they are one language.
     */
    fun renderLanguage(engineName: String, voiceId: String, language: String?): String? =
        language ?: when (engineName) {
            KokoroDirectVoiceCatalog.ENGINE -> KokoroDirectVoiceCatalog.espeakVoiceFor(voiceId.substringAfter(':'))
            KittenDirectVoiceCatalog.ENGINE -> KittenDirectVoiceCatalog.ESPEAK_VOICE
            else -> null
        }

    /**
     * [stored] resolved against this utterance's own [text].
     *
     * An explicit language always outranks detection. Otherwise the text is
     * in its prior's language ([LanguageRoute.priorFor]: on an English voice
     * [base], else the system locale's) unless it is clearly in another
     * (#134). The Narrator passes the whole text's language as [base], so a
     * short segment follows the article around it.
     *
     * This is the no-rerouting form: the voice never changes. The system
     * TTS service adds the one case that does move the voice — handing a
     * non-English utterance to an installed Kokoro voice — around this.
     */
    fun resolve(
        route: LanguageRoute,
        engineName: String,
        voiceId: String,
        stored: String?,
        text: String,
        base: String? = null,
    ): String? {
        if (!isAuto(engineName, stored)) return stored
        val prior = route.priorFor(engineName, voiceId, stored, base = base ?: route.localeLanguage())
        val language = route.utteranceLanguage(text, prior)
        return espeakFor(engineName, voiceId, language)
    }
}
