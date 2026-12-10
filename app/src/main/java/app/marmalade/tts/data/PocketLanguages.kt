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
 * `engines/<engine>/`.
 *
 * A Pocket engine speaks the voices of the shared set ([SharedVoices], #175)
 * that it offers: each voice's shared latent in the APK times this language's
 * speaker projection (the download's `speaker_proj.npy`, #203; before v35 the
 * download's `voice_cache/` held each embedding). In 2.0.0 that is only the
 * voices recorded in its language ([SharedVoices.offers], #259).
 *
 * The community models (#172: Saryps Labs' Hindi, takuma104's Japanese) are
 * Pocket checkpoints in the same layout and also bring [ownVoices]: their
 * own consented presets, offered on their engine.
 * Japanese also ships its own `mimi_decoder` (takuma104 fine-tuned the
 * decoder); the engine loads whatever graphs a bundle's `bundle.json` names,
 * so that needs no code.
 *
 * @property code       ISO-639-1 language, e.g. `de`.
 * @property engine     The engine id: catalog name, `VoiceMeta.engine`, voice-id
 *                      prefix and directory. Stable: aliases point at it.
 * @property languageTag The voices' `VoiceMeta.languageCode` (BCP-47).
 * @property upstream   The checkpoint's language name (Kyutai's `languages/<upstream>/`).
 * @property ownVoices  This engine's own voices (#172); empty for Kyutai's languages.
 * @property shortOpeningsApart Whether a 1–2 word sentence that would start a
 *                      chunk ("Bonjour.") is a chunk of its own (#195,
 *                      [app.marmalade.tts.engine.PocketEngine.pocketOuterChunks]):
 *                      only where it measurably helps, since it costs a longer
 *                      pause after the sentence and, in some languages, a garbled
 *                      lone word.
 * @property endsOnFirstEos Whether a chunk ends on the first frame whose EOS
 *                      logit passes the threshold, as upstream does (#221),
 *                      instead of going through
 *                      [app.marmalade.tts.engine.pocket.PocketEosGate]'s
 *                      confirmation. Only Japanese: every crossing the gate
 *                      ignored there was the real end.
 */
data class PocketLanguage(
    val code: String,
    val engine: String,
    val languageTag: String,
    val upstream: String,
    val ownVoices: List<PocketOwnVoice> = emptyList(),
    val shortOpeningsApart: Boolean = false,
    val endsOnFirstEos: Boolean = false,
) {
    /** The UI name, a proper noun like "Pocket TTS German" (#85): never translated. */
    val displayName: String get() = "Pocket TTS ${upstream.replaceFirstChar { it.uppercase() }}"

    /** The key every request in this language falls back to ([PocketLanguages.defaultVoiceKeyFor]). */
    val defaultVoiceKey: String get() = PocketLanguages.defaultVoiceKeyFor(engine)

    val defaultVoiceId: String get() = voiceId(defaultVoiceKey)

    fun voiceId(key: String): String = "$engine:$key"

    /**
     * [PocketVoiceCatalog.retiredVoices] under this engine's ids (#160: the
     * VCTK voices were offered in every language), onto the same replacement
     * where this engine offers it, else its fallback for the replacement's
     * gender (#259: a French alias on Azelma moves to Estelle, not to Kathleen,
     * whom only English Pocket offers; German, which offers no woman in
     * 2.0.0, #261, to Thorsten); none for an engine with [ownVoices].
     */
    val retiredVoices: Map<String, String>
        get() = if (ownVoices.isNotEmpty()) emptyMap() else PocketVoiceCatalog.retiredVoices.entries.associate { (from, to) ->
            val key = to.substringAfter(':')
            val here = key.takeIf { it in voiceKeys }
                ?: PocketLanguages.fallbackKeysFor(engine, SharedVoices.byKey(key)?.gender).first()
            voiceId(from.substringAfter(':')) to voiceId(here)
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

    // Region tags: the country a request is most likely to name (es-ES,
    // fr-FR, it-IT, pt-BR, as Kokoro's rows had them). A request for another region of the language still gets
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
    )

    /**
     * takuma104's Japanese Pocket (#172; `takuma104/pocket-tts-ja-cc`, CC BY
     * 4.0, with its own fine-tuned Mimi decoder), with presets cloned only
     * from voices whose owners released them for this (data-curator
     * `research/japanese-voices-2026-11.md`). Hadou never ships: his terms ban
     * religious or political use, which isn't free in the FOSS sense (Max,
     * 2026-11-21). Mahiro leads: she is Japanese's default (Max, 2026-11-18
     * and 11-21, #205; set in #269), so she is also its first woman, the
     * voice a Japanese woman's retired voice lands on
     * ([PocketLanguages.fallbackKeysFor]). Kurage clones from her ITA corpus
     * reference 5 since #269 (Max's pick, 2026-11-23; data-curator 0900eaf).
     */
    val JAPANESE = PocketLanguage(
        "ja", "pocket-tts-ja", "ja-JP", "japanese",
        ownVoices = listOf(
            PocketOwnVoice("mahiro", "Mahiro", "female", VoiceCredit(source = "黄琴まひろ (CV.黄鏡博人)", license = "CC BY 4.0"), "b86cb70283572960eb8f58dc576521a4e78464802aff1743e7640222793b6979"),
            PocketOwnVoice("kurage", "Kurage", "female", VoiceCredit(source = "黄琴海月 (CV.黄鏡博人)", license = "CC BY 4.0"), "65918105dc264fb16ab5eac041b3ec0e94fa4c80bcdadbc43dfc84890949f09c"),
            PocketOwnVoice("ei", "Ei", "female", VoiceCredit(source = "黄琴影 (CV.黄鏡博人)", license = "CC BY 4.0"), "bee2ff2a9b1718c162ab7e1606b6db0273748a9e8dc3f370f0ec5fbd5e305b0f"),
            PocketOwnVoice("ritsu", "Ritsu", "female", VoiceCredit(source = "カノン (波音リツ)"), "4a8b1ceb8e7d6d4d40f0d778e6609fdeff5489a353201dba1326ed2152181364"),
            PocketOwnVoice("fm44", "FM44", "male", VoiceCredit(source = "FM44 CORPUS (f-matano44)", license = "CC BY 4.0"), "73c19d37692f1b5d0f57b4ee3fa5f9a9ff6afa21665b517fc26469c1abe777d8"),
            PocketOwnVoice("matsukaze", "Matsukaze", "male", VoiceCredit(source = "松風", license = "CC BY 4.0"), "49dbc95f0573932818e5333b2b9f71523c9aaa371d6143738cc2e0bdb426ac2b"),
        ),
        endsOnFirstEos = true,
    )

    /** Catalog order: the order the Engines screen lists them in. */
    val all: List<PocketLanguage> = listOf(GERMAN, FRENCH, SPANISH, PORTUGUESE, ITALIAN, DUTCH, HINDI, JAPANESE)

    val engineNames: Set<String> = all.mapTo(LinkedHashSet()) { it.engine }

    fun byEngine(engine: String): PocketLanguage? = all.firstOrNull { it.engine == engine }

    /**
     * Each language's default voice key, THE table (#259): what a request in
     * the language falls back to, the install check's voice, and the speed
     * voice release-smoke reads from this source (`scripts/release-smoke/speed.py`).
     * A MECHANICAL interim (the head, 2026-11-23): the language's featured
     * voice ([VoiceLibraryData.featured]), else its first voice in rank order
     * ([SharedVoices.forEngine]), which `PocketLanguagesTest` checks. #205
     * replaces the picks with Max's, here and nowhere else. Up to #259
     * Kyutai's six languages defaulted to Alba. Max's picks so far (#269,
     * 2026-11-27): English Alba, Japanese Mahiro (who leads Japanese's
     * voices, so the rule still holds); Spanish Javier (zerocool, #385,
     * 2026-12-10, after Rita was held), featured so he leads Spanish.
     */
    val DEFAULT_VOICE_KEYS: Map<String, String> = mapOf(
        "en" to "alba",
        "de" to "thorsten",
        "fr" to "estelle",
        "es" to "zerocool",
        "pt" to "cadu",
        "it" to "paola",
        "nl" to "alex",
        "hi" to "rasa_female",
        "ja" to "mahiro",
    )

    /**
     * Languages whose engine offers only some of its own voices in this release, THE table (#261, Max
     * 2026-11-27): German offers only Thorsten in 2.0.0, on the engine fine-tuned on his recordings
     * (data-curator #192); Kerstin, also recorded in German, comes later. A voice left out stays in the app
     * (its latent, credit and gains); only its engine doesn't offer it ([SharedVoices.offers]), so an alias on
     * it moves to the engine's fallback like any voice the engine stopped offering. Bring one back by adding
     * its key here, or the whole language by dropping its entry. The voice roster's `plan.py` reads this table.
     */
    val ONLY_VOICE_KEYS: Map<String, Set<String>> = mapOf(
        "de" to setOf("thorsten"),
    )

    /** The default voice key of any Pocket [engine] ([DEFAULT_VOICE_KEYS]; English Pocket and its developer twin speak English). */
    fun defaultVoiceKeyFor(engine: String): String = DEFAULT_VOICE_KEYS.getValue(SharedVoices.languageOf(engine))

    /**
     * The keys [engine] gives a [gender] voice it can't speak, best first: its
     * natives of that gender in its order ([SharedVoices.forEngine]), else its
     * default ([defaultVoiceKeyFor]), also for an unknown gender. A woman's
     * voice never gets a man's while the engine has a woman (#198: Alba,
     * English's default, is male-voiced: English gives Kathleen, Max's
     * English women's default since #269; Jenny is withheld, #274);
     * Portuguese has none yet, so its default, Cadu (#259, the head's
     * interim rule of 2026-11-23; Edresson until #274 withheld him).
     */
    fun fallbackKeysFor(engine: String, gender: String?): List<String> {
        val sameGender = if (gender == null) emptyList() else SharedVoices.forEngine(engine).filter { it.gender == gender }.map { it.key }
        return sameGender.ifEmpty { listOf(defaultVoiceKeyFor(engine)) }
    }

    /**
     * True for English Pocket and every language: the engines that run the
     * production Pocket code and credit their voices by
     * key. Not small Pocket (#219), which no routing ranks.
     */
    fun isPocket(engine: String): Boolean = engine == PocketVoiceCatalog.ENGINE || engine in engineNames
}

/** Rasa's two Hindi voice artists, through Indic Tiny TTS's samples (#172). */
private val RASA_CREDIT = VoiceCredit(source = "Rasa (AI4Bharat), via Indic Tiny TTS", license = "CC BY 4.0")
