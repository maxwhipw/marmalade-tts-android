package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog

/**
 * Per-engine rules for turning an alias's stored phonemization language
 * into the language one utterance is phonemized with.
 *
 * The three synthesis routes (system TTS service, the share-sheet
 * foreground service, the Speak screen) each resolve this once per
 * utterance before any chunking, and they must agree — hence one place
 * that decides, rather than the same `if` written three times.
 *
 * The rules, per [Max's 2026-08-07 design][LangDetector] plus his
 * 2026-08-08 call on Kitten: every engine renders its own language and a
 * leftover sentinel clears to null, except the screen-reader grace period's
 * Kitten (#266; 1.4.1 removes it): trained on en-us IPA, it phonemizes
 * through espeak, so an alias that opts into auto-detect reads the detected
 * language's espeak rules on the Kitten voice, accented, as in 1.3.4 (#306
 * L10). The opt-in also matters to system TTS, which hands a non-English
 * utterance to an installed voice of that language
 * ([app.marmalade.tts.service.MarmaladeTtsService.resolveUtteranceLanguage]).
 */
object UtteranceLanguage {

    /**
     * Whether [stored] means "detect this utterance's language": only the
     * [LangDetector.AUTO] sentinel; a null column is the voice's own language
     * on every engine. (Kokoro read a null column as auto-detect until #209
     * removed it.)
     */
    fun isAuto(stored: String?): Boolean = stored == LangDetector.AUTO

    /**
     * The espeak code [engineName] should phonemize [language] (a detected
     * ISO-639-1 code) with on [voiceId], or null for "the engine's own
     * default": Kitten's espeak code for it, null on every other engine.
     */
    @Suppress("UNUSED_PARAMETER")
    fun espeakFor(engineName: String, voiceId: String, language: String?): String? =
        if (engineName == KittenDirectVoiceCatalog.ENGINE) LangDetector.espeakCodeFor(language, KittenDirectVoiceCatalog.ESPEAK_VOICE) else null

    /**
     * The language [engineName] renders [voiceId] in when an utterance
     * resolves to [language], null meaning the voice's own. A measured render
     * speed is kept per language (#54). Kitten names its espeak voice for
     * null, so its headings and paragraphs share one record.
     */
    @Suppress("UNUSED_PARAMETER")
    fun renderLanguage(engineName: String, voiceId: String, language: String?): String? =
        language ?: KittenDirectVoiceCatalog.ESPEAK_VOICE.takeIf { engineName == KittenDirectVoiceCatalog.ENGINE }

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
     * non-English utterance to an installed voice of that language — around
     * this.
     */
    fun resolve(
        route: LanguageRoute,
        engineName: String,
        voiceId: String,
        stored: String?,
        text: String,
        base: String? = null,
    ): String? {
        if (!isAuto(stored)) return stored
        // Every other engine renders its own language: detecting would be wasted.
        if (engineName != KittenDirectVoiceCatalog.ENGINE) return null
        val prior = route.priorFor(engineName, stored, base = base ?: route.localeLanguage())
        val language = route.utteranceLanguage(text, prior)
        return espeakFor(engineName, voiceId, language)
    }
}
