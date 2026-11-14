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
 * Every Pocket engine offers the shared voice set ([SharedVoices], #175):
 * each voice's shared latent in the APK times this language's speaker
 * projection (the download's `speaker_proj.npy`, #203; before v35 the
 * download's `voice_cache/` held each embedding), and the list puts native
 * speakers of the language first. Same people, same keys, same credits on every engine; a
 * user who picked Jenny hears Jenny in German too.
 *
 * The community models (#172: Saryps Labs' Hindi, takuma104's Japanese) are
 * Pocket checkpoints in the same layout and also bring [ownVoices]: their
 * own consented presets, offered on their engine (the library makes them
 * everyone's once it lists them as ready) and the first of them the default.
 * Japanese also ships its own `mimi_decoder` (takuma104 fine-tuned the
 * decoder); the engine loads whatever graphs a bundle's `bundle.json` names,
 * so that needs no code.
 *
 * @property code       ISO-639-1 language, e.g. `de`.
 * @property engine     The engine id: catalog name, `VoiceMeta.engine`, voice-id
 *                      prefix and directory. Stable: aliases point at it.
 * @property languageTag The voices' `VoiceMeta.languageCode` (BCP-47).
 * @property upstream   The checkpoint's language name (Kyutai's `languages/<upstream>/`).
 * @property ownVoices  This engine's own voices (#172), the first being its
 *                      default; empty for Kyutai's languages, whose default is Alba.
 * @property excludedVoices Shared voices this language's model can't speak
 *                      (#206): not offered on this engine, and retired on it
 *                      to their replacement ([retiredVoices]).
 * @property shortOpeningsApart Whether a 1–2 word sentence that would start a
 *                      chunk ("Bonjour.") is a chunk of its own (#195,
 *                      [app.marmalade.tts.engine.PocketEngine.pocketOuterChunks]):
 *                      only where it measurably helps, since it costs a longer
 *                      pause after the sentence and, in some languages, a garbled
 *                      lone word.
 */
data class PocketLanguage(
    val code: String,
    val engine: String,
    val languageTag: String,
    val upstream: String,
    val ownVoices: List<PocketOwnVoice> = emptyList(),
    val shortOpeningsApart: Boolean = false,
    val excludedVoices: List<PocketVoiceExclusion> = emptyList(),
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
     * Azelma moves to German Mary; none for an engine with [ownVoices]. Plus
     * each of [excludedVoices] → its replacement (#206).
     */
    val retiredVoices: Map<String, String>
        get() {
            val vctk = if (ownVoices.isNotEmpty()) emptyMap() else PocketVoiceCatalog.retiredVoices.entries.associate { (from, to) ->
                voiceId(from.substringAfter(':')) to voiceId(to.substringAfter(':'))
            }
            return vctk + excludedVoices.associate { voiceId(it.key) to voiceId(it.replacement) }
        }

    /** The offered voices as this engine's rows, best-suited first ([SharedVoices.forEngine]). */
    val voices: List<VoiceMeta>
        get() = SharedVoices.forEngine(engine).mapIndexed { i, v ->
            VoiceMeta(
                id = voiceId(v.key),
                engine = engine,
                displayName = v.displayName,
                languageCode = languageTag,
                sampleRate = PocketVoiceCatalog.SAMPLE_RATE,
                gender = v.gender,
                sortOrder = i,
            )
        }

    /** The offered voices' keys, in catalog order. */
    val voiceKeys: List<String> get() = SharedVoices.forEngine(engine).map { it.key }

    /** The picker's credit line for [voiceKey]. */
    fun creditFor(voiceKey: String): VoiceCredit? = SharedVoices.byKey(voiceKey)?.credit

    /** The UI name for [voiceKey]. */
    fun displayNameFor(voiceKey: String): String = PocketVoiceCatalog.displayNameFor(voiceKey)
}

/**
 * A shared voice a Pocket language's model can't speak (#206: Saryps Labs'
 * Hindi goes near-silent on Jessica and Pierre, while every other language
 * speaks them): the engine doesn't offer [key], and a row, alias or default
 * voice on it moves to [replacement], a voice the engine offers, of the same
 * gender. [reason] says why, with the issue that measured it. The voice stays
 * on every other engine.
 */
data class PocketVoiceExclusion(
    val key: String,
    val replacement: String,
    val reason: String,
)

/**
 * A voice of its own in a community Pocket language (#172): a consented
 * reference clip ([sha256] of it), shipped as a shared latent in the APK
 * (#203; before v35 its embedding was in the download's
 * `voice_cache/<key>.emb`). [key] is part of the voice id, so it never
 * changes; [displayName] may.
 */
data class PocketOwnVoice(
    val key: String,
    val displayName: String,
    val gender: String,
    val credit: VoiceCredit,
    val sha256: String,
)

object PocketLanguages {

    // Region tags: the country a request is most likely to name, matching
    // Kokoro's rows where both speak the language (es-ES, fr-FR, it-IT,
    // pt-BR). A request for another region of the language still gets
    // LANG_AVAILABLE and the same voices (TtsLocales).
    val GERMAN = PocketLanguage("de", "pocket-tts-de", "de-DE", "german")
    val FRENCH = PocketLanguage("fr", "pocket-tts-fr", "fr-FR", "french", shortOpeningsApart = true)
    val SPANISH = PocketLanguage("es", "pocket-tts-es", "es-ES", "spanish")
    val PORTUGUESE = PocketLanguage("pt", "pocket-tts-pt", "pt-BR", "portuguese", shortOpeningsApart = true)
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
            PocketOwnVoice("rasa_female", "Rasa Female", "female", RASA_CREDIT, "a5d90a7a84f48327f7ccc939d25c3ec9e0a94691f86d6820a68831e9710f1bfe"),
            PocketOwnVoice("rasa_male", "Rasa Male", "male", RASA_CREDIT, "418d4c5db8b4adec14c2be92faf5eb796b5a4b5966d40562cc8d53cfd1ea9687"),
        ),
        // Each to another French speaker of the same gender who speaks Hindi reliably.
        excludedVoices = listOf(
            PocketVoiceExclusion("jessica", "camille", HINDI_SILENT),
            PocketVoiceExclusion("pierre", "erick", HINDI_SILENT),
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
            PocketOwnVoice("kurage", "Kurage", "female", VoiceCredit(source = "黄琴海月 (CV.黄鏡博人)", license = "CC BY 4.0"), "3cc1f4c01eebc295fbeb3d784526f7ac939f2bb4c875e568923b157727fcdc68"),
            PocketOwnVoice("mahiro", "Mahiro", "female", VoiceCredit(source = "黄琴まひろ (CV.黄鏡博人)", license = "CC BY 4.0"), "b86cb70283572960eb8f58dc576521a4e78464802aff1743e7640222793b6979"),
            PocketOwnVoice("ei", "Ei", "female", VoiceCredit(source = "黄琴影 (CV.黄鏡博人)", license = "CC BY 4.0"), "bee2ff2a9b1718c162ab7e1606b6db0273748a9e8dc3f370f0ec5fbd5e305b0f"),
            PocketOwnVoice("ritsu", "Ritsu", "female", VoiceCredit(source = "カノン (波音リツ)"), "4a8b1ceb8e7d6d4d40f0d778e6609fdeff5489a353201dba1326ed2152181364"),
            PocketOwnVoice("fm44", "FM44", "male", VoiceCredit(source = "FM44 CORPUS (f-matano44)", license = "CC BY 4.0"), "73c19d37692f1b5d0f57b4ee3fa5f9a9ff6afa21665b517fc26469c1abe777d8"),
            PocketOwnVoice("matsukaze", "Matsukaze", "male", VoiceCredit(source = "松風", license = "CC BY 4.0"), "49dbc95f0573932818e5333b2b9f71523c9aaa371d6143738cc2e0bdb426ac2b"),
        ),
    )

    /** Catalog order: the order the Engines screen lists them in. */
    val all: List<PocketLanguage> = listOf(GERMAN, FRENCH, SPANISH, PORTUGUESE, ITALIAN, DUTCH, HINDI, JAPANESE)

    val engineNames: Set<String> = all.mapTo(LinkedHashSet()) { it.engine }

    fun byEngine(engine: String): PocketLanguage? = all.firstOrNull { it.engine == engine }

    /** The keys [engine] doesn't offer ([PocketLanguage.excludedVoices]); empty for English Pocket. */
    fun excludedKeys(engine: String): Set<String> =
        byEngine(engine)?.excludedVoices?.mapTo(HashSet()) { it.key }.orEmpty()

    /** Whether [voiceId] (`engine:key`) is a voice its language excludes (#206), not one retired everywhere. */
    fun isExcluded(voiceId: String): Boolean =
        voiceId.substringAfter(':') in excludedKeys(voiceId.substringBefore(':'))

    /** The default voice key of any Pocket [engine]: a language's own, else English Pocket's Alba. */
    fun defaultVoiceKeyFor(engine: String): String =
        byEngine(engine)?.defaultVoiceKey ?: PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':')

    /**
     * The keys [engine] gives a [gender] voice it can't speak, best first: its
     * default ([defaultVoiceKeyFor]), but never a man's voice for a woman
     * (#198: Alba, the default of English and Kyutai's languages, is
     * male-voiced): Mary, then Jenny, instead.
     */
    fun fallbackKeysFor(engine: String, gender: String?): List<String> {
        val default = defaultVoiceKeyFor(engine)
        val crosses = gender == "female" && SharedVoices.byKey(default)?.gender == "male"
        return if (crosses) listOf("mary", "jenny") else listOf(default)
    }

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

/**
 * #206: off-device, every seed of the Hindi preview line rendered near-silent
 * (−37 to −43 dBFS, no end of speech), and even at expressiveness 0.7 one take
 * in ten to three in ten still did; the other 69 voices and these two on every
 * other language were fine.
 */
private const val HINDI_SILENT = "near-silent on Pocket Hindi (#206)"

/** Rasa's two Hindi voice artists, through Indic Tiny TTS's samples (#172). */
private val RASA_CREDIT = VoiceCredit(source = "Rasa (AI4Bharat), via Indic Tiny TTS", license = "CC BY 4.0")
