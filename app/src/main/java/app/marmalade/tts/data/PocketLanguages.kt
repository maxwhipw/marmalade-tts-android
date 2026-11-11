package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta

/**
 * One of Kyutai's per-language Pocket checkpoints, shipped as its own engine
 * (#68): Pocket TTS German, French, Spanish, Portuguese, Italian and Dutch.
 *
 * Kyutai trains one model per language (no language token: the language is
 * which checkpoint is loaded), each with its own SentencePiece tokenizer, and
 * all of them share English Pocket's Mimi codec bit for bit. So a language is
 * an engine bundle in English Pocket's layout, run by the same
 * [app.marmalade.tts.engine.PocketEngine] code, in its own directory under
 * `engines/<engine>/`, the way Kokoro German sits beside Kokoro.
 *
 * Every language offers English Pocket's seven voices under the same keys
 * ([PocketVoiceCatalog.voices]): the bundle carries the same reference WAVs,
 * and its `voice_cache/` holds their embeddings through this language's
 * speaker projection. Same people, same names, same credits; a user who
 * picked Jenny hears Jenny in German too.
 *
 * @property code       ISO-639-1 language, e.g. `de`.
 * @property engine     The engine id: catalog name, `VoiceMeta.engine`, voice-id
 *                      prefix and directory. Stable: aliases point at it.
 * @property languageTag The voices' `VoiceMeta.languageCode` (BCP-47).
 * @property upstream   Kyutai's checkpoint name (`languages/<upstream>/`).
 */
data class PocketLanguage(
    val code: String,
    val engine: String,
    val languageTag: String,
    val upstream: String,
) {
    /** The UI name, a proper noun like "Kokoro German" (#85): never translated. */
    val displayName: String get() = "Pocket TTS ${upstream.replaceFirstChar { it.uppercase() }}"

    /** The voice every request in this language falls back to: Alba, as in English. */
    val defaultVoiceId: String get() = voiceId(PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':'))

    fun voiceId(key: String): String = "$engine:$key"

    /**
     * [PocketVoiceCatalog.retiredVoices] under this engine's ids (#160: the
     * VCTK voices were offered in every language), so a German alias on
     * Azelma moves to German Mary.
     */
    val retiredVoices: Map<String, String>
        get() = PocketVoiceCatalog.retiredVoices.entries.associate { (from, to) ->
            voiceId(from.substringAfter(':')) to voiceId(to.substringAfter(':'))
        }

    /** English Pocket's offered voices, as this engine's rows. */
    val voices: List<VoiceMeta>
        get() = PocketVoiceCatalog.voices.map { v ->
            v.copy(id = voiceId(v.id.substringAfter(':')), engine = engine, languageCode = languageTag)
        }
}

object PocketLanguages {

    // Region tags: the country a request is most likely to name, matching
    // Kokoro's rows where both speak the language (es-ES, fr-FR, it-IT,
    // pt-BR). A request for another region of the language still gets
    // LANG_AVAILABLE and the same voices (TtsLocales).
    val GERMAN = PocketLanguage("de", "pocket-tts-de", "de-DE", "german")
    val FRENCH = PocketLanguage("fr", "pocket-tts-fr", "fr-FR", "french")
    val SPANISH = PocketLanguage("es", "pocket-tts-es", "es-ES", "spanish")
    val PORTUGUESE = PocketLanguage("pt", "pocket-tts-pt", "pt-BR", "portuguese")
    val ITALIAN = PocketLanguage("it", "pocket-tts-it", "it-IT", "italian")
    val DUTCH = PocketLanguage("nl", "pocket-tts-nl", "nl-NL", "dutch")

    /** Catalog order: the order the Engines screen lists them in. */
    val all: List<PocketLanguage> = listOf(GERMAN, FRENCH, SPANISH, PORTUGUESE, ITALIAN, DUTCH)

    val engineNames: Set<String> = all.mapTo(LinkedHashSet()) { it.engine }

    fun byEngine(engine: String): PocketLanguage? = all.firstOrNull { it.engine == engine }

    /**
     * True for English Pocket and every language: the engines that run the
     * production Pocket code, read expressiveness and credit their voices by
     * key. Not the clean-reference developer twin.
     */
    fun isPocket(engine: String): Boolean = engine == PocketVoiceCatalog.ENGINE || engine in engineNames

    /**
     * THE SWITCH for #99's decision 1, still open: for each language that
     * both its own Pocket and Kokoro speak, which of the two setup recommends
     * and which speaks it when both are installed. Kokoro (Kokoro German for
     * German), as before Pocket had languages, until an intelligibility
     * measurement decides. Flip a language by setting it to
     * [PreferredEngine.POCKET]. A language missing here prefers its Pocket:
     * Dutch, which no Kokoro speaks, and Spanish, whose Kokoro voices retired
     * (#171). Pocket's languages stay installable and
     * speak whenever they're the only voice for the language, or picked.
     *
     * Read by [app.marmalade.tts.service.TtsLocales.defaultVoiceFor] (system
     * TTS, the reader, shared text, per-utterance language) and
     * [app.marmalade.tts.perf.LanguageRecommender] (setup and the Engines
     * screen).
     */
    val PREFERRED_ENGINE: Map<String, PreferredEngine> = mapOf(
        "de" to PreferredEngine.KOKORO,
        "fr" to PreferredEngine.KOKORO,
        "pt" to PreferredEngine.KOKORO,
        "it" to PreferredEngine.KOKORO,
    )

    /** Whether [language] (ISO-639-1) prefers its own Pocket over Kokoro, per [preferred]. */
    fun prefersPocket(language: String?, preferred: Map<String, PreferredEngine> = PREFERRED_ENGINE): Boolean =
        preferred[language] != PreferredEngine.KOKORO
}

/** A language's preferred engine family, in [PocketLanguages.PREFERRED_ENGINE]. */
enum class PreferredEngine { POCKET, KOKORO }
