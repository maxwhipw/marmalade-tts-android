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
 * Kyutai's six languages offer English Pocket's seven voices under the same
 * keys ([PocketVoiceCatalog.voices]): the bundle carries the same reference
 * WAVs, and its `voice_cache/` holds their embeddings through this language's
 * speaker projection. Same people, same names, same credits; a user who
 * picked Jenny hears Jenny in German too.
 *
 * The community models (#172: Saryps Labs' Hindi, takuma104's Japanese) are
 * Pocket checkpoints in the same layout but bring [ownVoices] instead: their
 * own consented presets, credits and default voice, and none of English
 * Pocket's. Japanese also ships its own `mimi_decoder` (takuma104 fine-tuned
 * the decoder); the engine loads whatever graphs a bundle's `bundle.json`
 * names, so that needs no code.
 *
 * @property code       ISO-639-1 language, e.g. `de`.
 * @property engine     The engine id: catalog name, `VoiceMeta.engine`, voice-id
 *                      prefix and directory. Stable: aliases point at it.
 * @property languageTag The voices' `VoiceMeta.languageCode` (BCP-47).
 * @property upstream   The checkpoint's language name (Kyutai's `languages/<upstream>/`).
 * @property ownVoices  This engine's own voices, the first being its default;
 *                      empty for English Pocket's seven.
 */
data class PocketLanguage(
    val code: String,
    val engine: String,
    val languageTag: String,
    val upstream: String,
    val ownVoices: List<PocketOwnVoice> = emptyList(),
) {
    /** The UI name, a proper noun like "Kokoro German" (#85): never translated. */
    val displayName: String get() = "Pocket TTS ${upstream.replaceFirstChar { it.uppercase() }}"

    /** The key every request in this language falls back to: Alba, as in English, or the first own voice. */
    val defaultVoiceKey: String
        get() = ownVoices.firstOrNull()?.key ?: PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':')

    val defaultVoiceId: String get() = voiceId(defaultVoiceKey)

    fun voiceId(key: String): String = "$engine:$key"

    /**
     * [PocketVoiceCatalog.retiredVoices] under this engine's ids (#160: the
     * VCTK voices were offered in every language), so a German alias on
     * Azelma moves to German Mary. None for an engine with [ownVoices].
     */
    val retiredVoices: Map<String, String>
        get() = if (ownVoices.isNotEmpty()) emptyMap() else PocketVoiceCatalog.retiredVoices.entries.associate { (from, to) ->
            voiceId(from.substringAfter(':')) to voiceId(to.substringAfter(':'))
        }

    /** The offered voices as this engine's rows: [ownVoices], or English Pocket's. */
    val voices: List<VoiceMeta>
        get() = if (ownVoices.isNotEmpty()) {
            ownVoices.map { v ->
                VoiceMeta(
                    id = voiceId(v.key),
                    engine = engine,
                    displayName = v.displayName,
                    languageCode = languageTag,
                    sampleRate = PocketVoiceCatalog.SAMPLE_RATE,
                    gender = v.gender,
                )
            }
        } else {
            PocketVoiceCatalog.voices.map { v ->
                v.copy(id = voiceId(v.id.substringAfter(':')), engine = engine, languageCode = languageTag)
            }
        }

    /** The offered voices' keys, in catalog order. */
    val voiceKeys: List<String> get() = voices.map { it.id.substringAfter(':') }

    /** The picker's credit line for [voiceKey]. */
    fun creditFor(voiceKey: String): VoiceCredit? =
        if (ownVoices.isNotEmpty()) ownVoices.firstOrNull { it.key == voiceKey }?.credit else PocketVoiceCatalog.creditFor(voiceKey)

    /** The UI name for [voiceKey]. */
    fun displayNameFor(voiceKey: String): String =
        ownVoices.firstOrNull { it.key == voiceKey }?.displayName ?: PocketVoiceCatalog.displayNameFor(voiceKey)
}

/**
 * A voice of its own in a community Pocket language (#172): a consented
 * reference clip in the bundle's `voices/<key>.wav`, with its embedding in
 * `voice_cache/<key>.emb`. [key] is part of the voice id, so it never
 * changes; [displayName] may.
 */
data class PocketOwnVoice(
    val key: String,
    val displayName: String,
    val gender: String,
    val credit: VoiceCredit,
)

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

    /**
     * Saryps Labs' Hindi Pocket (#172; `saryps-labs/pocket-tts-hindi`, CC BY
     * 4.0, Kyutai's Mimi), with the two AI4Bharat Rasa Hindi voice artists,
     * who were hired and paid to record for speech synthesis (consent by
     * inference from the Rasa paper; data-curator `ai4bharat-rasa`). Until real
     * Rasa clips are used, the references are Indic Tiny TTS's published
     * samples of those two voices, hence its credit.
     */
    val HINDI = PocketLanguage(
        "hi", "pocket-tts-hi", "hi-IN", "hindi",
        ownVoices = listOf(
            PocketOwnVoice("rasa_female", "Rasa Female", "female", RASA_CREDIT),
            PocketOwnVoice("rasa_male", "Rasa Male", "male", RASA_CREDIT),
        ),
    )

    /**
     * takuma104's Japanese Pocket (#172; `takuma104/pocket-tts-ja-cc`, CC BY
     * 4.0, with its own fine-tuned Mimi decoder), with presets cloned only
     * from voices whose owners released them for this (data-curator
     * `research/japanese-voices-2026-11.md`). Hadou is left out while his
     * licence's ban on religious use is with Max.
     */
    val JAPANESE = PocketLanguage(
        "ja", "pocket-tts-ja", "ja-JP", "japanese",
        ownVoices = listOf(
            PocketOwnVoice("kurage", "Kurage", "female", VoiceCredit(source = "黄琴海月 (CV.黄鏡博人)", license = "CC BY 4.0")),
            PocketOwnVoice("mahiro", "Mahiro", "female", VoiceCredit(source = "黄琴まひろ (CV.黄鏡博人)", license = "CC BY 4.0")),
            PocketOwnVoice("ei", "Ei", "female", VoiceCredit(source = "黄琴影 (CV.黄鏡博人)", license = "CC BY 4.0")),
            PocketOwnVoice("ritsu", "Ritsu", "female", VoiceCredit(source = "カノン (波音リツ)")),
            PocketOwnVoice("fm44", "FM44", "male", VoiceCredit(source = "FM44 CORPUS (f-matano44)", license = "CC BY 4.0")),
            PocketOwnVoice("matsukaze", "Matsukaze", "male", VoiceCredit(source = "松風", license = "CC BY 4.0")),
        ),
    )

    /** Catalog order: the order the Engines screen lists them in. */
    val all: List<PocketLanguage> = listOf(GERMAN, FRENCH, SPANISH, PORTUGUESE, ITALIAN, DUTCH, HINDI, JAPANESE)

    val engineNames: Set<String> = all.mapTo(LinkedHashSet()) { it.engine }

    fun byEngine(engine: String): PocketLanguage? = all.firstOrNull { it.engine == engine }

    /** The default voice key of any Pocket [engine]: a language's own, else English Pocket's Alba. */
    fun defaultVoiceKeyFor(engine: String): String =
        byEngine(engine)?.defaultVoiceKey ?: PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':')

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
     * Dutch, which no Kokoro speaks, Spanish, whose Kokoro voices retired
     * (#171), and Hindi and Japanese, whose community Pocket models have
     * their own voices (#172). Pocket's languages stay installable and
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

/** Rasa's two Hindi voice artists, through Indic Tiny TTS's samples (#172). */
private val RASA_CREDIT = VoiceCredit(source = "Rasa (AI4Bharat), via Indic Tiny TTS", license = "CC BY 4.0")
