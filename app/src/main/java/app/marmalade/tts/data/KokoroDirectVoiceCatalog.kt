package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta

/**
 * Static catalog of the Kokoro v1.0 voices, served by the direct-ORT
 * `KokoroDirectEngine`: the 53 speakers of the bundle's `voices.bin`, of
 * which the app offers all but [retiredVoices] (29 since #160).
 *
 * Voice naming convention (upstream `hexgrad/Kokoro-82M` v1.0):
 *   First letter (region/language):
 *     a = American English   b = British English   e = Spanish
 *     f = French             h = Hindi              i = Italian
 *     j = Japanese           p = Brazilian Portuguese  z = Mandarin
 *   Second letter (gender): f = female, m = male
 *   Trailing tag: upstream speaker handle (e.g. `af_bella`, `jm_kumo`)
 */
object KokoroDirectVoiceCatalog {

    const val ENGINE = "kokoro-direct-v1_0"
    const val SAMPLE_RATE = 24000

    /**
     * Voice ID used when the system requests "any voice" for en-US.
     * `af_bella` is the highest-rated American-English voice upstream.
     */
    const val DEFAULT_VOICE_ID = "kokoro-direct-v1_0:af_bella"

    fun voiceId(voiceKey: String): String = "$ENGINE:$voiceKey"

    /**
     * The 23 voices retired for consent (#160, Max 2026-11-09), declared
     * before [retiredVoices], which reads it: copies of commercial providers'
     * voices, and the Japanese voices from an announcer's children's-story
     * readings (Koniwa); none with any sign their speakers agreed to becoming
     * app voices (three independent reviews agreed). Each goes to the kept
     * voice of the same language, accent and, where one exists, gender that
     * sounds closest (resemblyzer speaker similarity on Kokoro renders,
     * 2026-11-09). Where the closest was `am_adam`/`am_michael`, still under
     * review, `am_santa` was taken; `bm_lewis` is the only British male left;
     * `jm_kumo` has no male Japanese voice to go to.
     */
    private val CONSENT_RETIRED: Map<String, String> = mapOf(
        "af_alloy" to "af_bella",
        "af_aoede" to "af_bella",
        "af_jessica" to "af_heart",
        "af_kore" to "af_heart",
        "af_nicole" to "af_bella",
        "af_nova" to "af_heart",
        "af_river" to "af_bella",
        "af_sarah" to "af_heart",
        "am_echo" to "am_santa",
        "am_eric" to "am_santa",
        "am_fenrir" to "am_santa",
        "am_liam" to "am_santa",
        "am_onyx" to "am_santa",
        "am_puck" to "am_santa",
        "bf_alice" to "bf_isabella",
        "bf_lily" to "bf_emma",
        "bm_daniel" to "bm_lewis",
        "bm_fable" to "bm_lewis",
        "bm_george" to "bm_lewis",
        "jf_gongitsune" to "jf_alpha",
        "jf_nezumi" to "jf_alpha",
        "jf_tebukuro" to "jf_alpha",
        "jm_kumo" to "jf_alpha",
    )

    /**
     * Voices the app no longer offers (retired id → replacement id), applied
     * on every start by [migrateRetiredVoices] and by system TTS to a request
     * that names one. `af_sky` went in 1.2 (issue #2) for `af_heart`, another
     * American English female voice. Their `voices.bin` rows stay (the bundle
     * is unchanged); [liveVoiceKey] keeps the engine from ever speaking them.
     */
    val retiredVoices: Map<String, String> =
        mapOf(voiceId("af_sky") to voiceId("af_heart")) +
            CONSENT_RETIRED.entries.associate { (from, to) -> voiceId(from) to voiceId(to) }

    /**
     * All 53 Kokoro v1.0 voices, in the exact order Sherpa-ONNX's
     * `voices.bin` packs them (see `scripts/kokoro/v1.0/generate_voices_bin.py`
     * in the sherpa-onnx repo). The list index is the speaker ID passed
     * into `voices.bin` row lookup, so this must stay in lockstep with
     * the bundled binary: a retired voice stays here. `sortOrder` is the
     * speaker index.
     */
    private val speakerVoices: List<VoiceMeta> = listOf(
        // 0–10  American female
        seed("af_alloy"),
        seed("af_aoede"),
        seed("af_bella"),
        seed("af_heart"),
        seed("af_jessica"),
        seed("af_kore"),
        seed("af_nicole"),
        seed("af_nova"),
        seed("af_river"),
        seed("af_sarah"),
        seed("af_sky"),
        // 11–19  American male
        seed("am_adam"),
        seed("am_echo"),
        seed("am_eric"),
        seed("am_fenrir"),
        seed("am_liam"),
        seed("am_michael"),
        seed("am_onyx"),
        seed("am_puck"),
        seed("am_santa"),
        // 20–23  British female
        seed("bf_alice"),
        seed("bf_emma"),
        seed("bf_isabella"),
        seed("bf_lily"),
        // 24–27  British male
        seed("bm_daniel"),
        seed("bm_fable"),
        seed("bm_george"),
        seed("bm_lewis"),
        // 28–29  Spanish (f + m)
        seed("ef_dora"),
        seed("em_alex"),
        // 30  French female
        seed("ff_siwis"),
        // 31–34  Hindi (f + m)
        seed("hf_alpha"),
        seed("hf_beta"),
        seed("hm_omega"),
        seed("hm_psi"),
        // 35–36  Italian (f + m)
        seed("if_sara"),
        seed("im_nicola"),
        // 37–41  Japanese (f + m)
        seed("jf_alpha"),
        seed("jf_gongitsune"),
        seed("jf_nezumi"),
        seed("jf_tebukuro"),
        seed("jm_kumo"),
        // 42–44  Brazilian Portuguese (f + m)
        seed("pf_dora"),
        seed("pm_alex"),
        seed("pm_santa"),
        // 45–48  Mandarin female
        seed("zf_xiaobei"),
        seed("zf_xiaoni"),
        seed("zf_xiaoxiao"),
        seed("zf_xiaoyi"),
        // 49–52  Mandarin male
        seed("zm_yunjian"),
        seed("zm_yunxi"),
        seed("zm_yunxia"),
        seed("zm_yunyang"),
    ).mapIndexed { i, v -> v.copy(sortOrder = i) }

    /** The voices the app offers: every speaker but [retiredVoices]. */
    val voices: List<VoiceMeta> = speakerVoices.filter { it.id !in retiredVoices }

    /**
     * Map a raw voice key (the `af_bella` part of the voice id — NOT the
     * flagged displayName) to its speaker index in `voices.bin`.
     * O(1) HashMap lookup — the previous linear `indexOfFirst` paid
     * O(53) per `runInference` call. Returns -1 for unknown keys.
     */
    fun speakerIdFor(voiceKey: String): Int =
        SPEAKER_INDEX[voiceKey] ?: -1

    /** Pre-built key→index map; built once at class-load time. */
    private val SPEAKER_INDEX: Map<String, Int> =
        speakerVoices.mapIndexed { i, v -> v.id.substringAfter(':') to i }.toMap()

    /**
     * The raw key the engine speaks a request for [voiceKey] with: its
     * replacement when it is retired ([retiredVoices]), else itself.
     */
    fun liveVoiceKey(voiceKey: String): String =
        retiredVoices[voiceId(voiceKey)]?.substringAfter(':') ?: voiceKey

    /**
     * UI label for a raw voice key: flag + capitalized speaker handle,
     * `"af_bella"` → `"🇺🇸 Bella"`, `"jm_kumo"` → `"🇯🇵 Kumo"`. The raw
     * key stays in the voice id and everywhere machinery-facing
     * ([speakerIdFor], espeak/lang routing, `voices.bin` indexing).
     */
    fun prettyName(voiceKey: String): String {
        val flag = when (voiceKey.firstOrNull()) {
            'a' -> "🇺🇸"
            'b' -> "🇬🇧"
            'e' -> "🇪🇸"
            'f' -> "🇫🇷"
            'h' -> "🇮🇳"
            'i' -> "🇮🇹"
            'j' -> "🇯🇵"
            'p' -> "🇧🇷"
            'z' -> "🇨🇳"
            else -> return voiceKey
        }
        return "$flag ${bareName(voiceKey)}"
    }

    /**
     * The speaker handle alone, `"am_adam"` → `"Adam"` — for surfaces like
     * the alias card subtitle where the flag would be noise.
     */
    fun bareName(voiceKey: String): String =
        voiceKey.substringAfter('_', voiceKey)
            .replaceFirstChar { it.uppercase() }

    /** Gender derivation from Kokoro voice-key second character (`f` / `m`). */
    fun genderFor(voiceKey: String): String? = when {
        voiceKey.length < 2 -> null
        voiceKey[1] == 'f' -> "female"
        voiceKey[1] == 'm' -> "male"
        else -> null
    }

    /** Natural BCP-47 language from Kokoro voice-key first character. */
    fun languageFor(voiceKey: String): String? {
        if (voiceKey.isEmpty()) return null
        return when (voiceKey[0]) {
            'a' -> "en-US"
            'b' -> "en-GB"
            'e' -> "es-ES"
            'f' -> "fr-FR"
            'h' -> "hi-IN"
            'i' -> "it-IT"
            'j' -> "ja-JP"
            'p' -> "pt-BR"
            'z' -> "zh-CN"
            else -> null
        }
    }

    /**
     * Per-voice espeak language code. American/British map to upstream
     * `en-us`/`en-gb`; non-English voices use their language's espeak
     * code, including Hindi — espeak-ng 1.52 ships a working `hi` voice
     * and `hi_dict`, both of which are in the bundle. Codes whose espeak
     * voice FILE is named differently (`fr-fr`, `en-gb`) are mapped by
     * `EspeakPhonemizer.normalizeVoice` before reaching `SetVoiceByName`.
     *
     * Mandarin (`z*`) maps to `en-us`, NOT `cmn`: KokoroDirect phonemizes
     * Han characters through `lexicon-zh.txt` (misaki+pypinyin pre-baked),
     * not espeak — espeak-cmn produces broken IPA for the model. The espeak
     * voice is only used for the non-CJK fragments in mixed text (Latin
     * loanwords, numbers), where en-us is the right reading.
     */
    fun espeakVoiceFor(voiceKey: String): String {
        if (voiceKey.isEmpty()) return "en-us"
        return when (voiceKey[0]) {
            'a' -> "en-us"
            'b' -> "en-gb"
            'e' -> "es"
            'f' -> "fr-fr"
            'h' -> "hi"
            'i' -> "it"
            'j' -> "ja"
            'p' -> "pt-br"
            'z' -> "en-us"  // see kdoc — zh goes through lexicon-zh, not espeak
            else -> "en-us"
        }
    }

    private fun seed(name: String): VoiceMeta = VoiceMeta(
        id = voiceId(name),
        engine = ENGINE,
        displayName = prettyName(name),
        languageCode = languageFor(name)
            ?: error("Unsupported voice key prefix in catalog: '$name'"),
        sampleRate = SAMPLE_RATE,
        gender = genderFor(name),
        isInstalled = false,
    )
}
