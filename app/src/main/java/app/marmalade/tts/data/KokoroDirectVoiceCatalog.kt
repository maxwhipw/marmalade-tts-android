package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog

/**
 * Static catalog of the Kokoro v1.0 voices, served by the direct-ORT
 * `KokoroDirectEngine`: the 53 speakers of the bundle's `voices.bin`, of
 * which the app offers all but the retired ones ([retirements]): 29 after
 * #160, and #171 retires the rest language by language as each gets a
 * consented substitute on another engine: all but French, Italian and
 * Brazilian Portuguese so far.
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

    fun voiceId(voiceKey: String): String = "$ENGINE:$voiceKey"

    /**
     * Where Kokoro's voices go (#171, Max 2026-11-10: Kokoro isn't an ethical
     * model and leaves every language; #160 retired the first 23 for
     * consent). Every target is a consented voice on another engine;
     * [Retirement.resolve] takes the first one this install can speak. A
     * language is in only once its substitute exists; the rest stay offered.
     * The table is provisional (Max reviews it, and picks the English default
     * by ear: [PocketVoiceCatalog.ENGLISH_DEFAULT_KEY]).
     */
    val retirements: Map<String, Retirement> by lazy {
        english() + spanish() + hindiAndJapanese() + MANDARIN
    }

    /**
     * English → Pocket's consented donors by accent and gender: American
     * women → Mary, American men → Stephen, British women → Jenny, British
     * men → Ramone. Without that voice (no Pocket, or a v21 download with
     * only Alba and Javert): the other woman donor (Jenny, Mary) for a
     * woman, Javert for a man, then Kitten's first voice of the same gender
     * (Rosie, Bruno), so a moved alias keeps speaking and sounds like what
     * its record says. Never Alba for a woman (#198): Kyutai labels Alba's
     * voice male, and so does [SharedVoices].
     */
    private fun english(): Map<String, Retirement> {
        val pocket = PocketVoiceCatalog::voiceId
        val rosie = KittenDirectVoiceCatalog.voiceId("Rosie")
        val man = listOf(pocket("javert"), KittenDirectVoiceCatalog.voiceId("Bruno"))
        val groups = listOf(
            "af_alloy af_aoede af_bella af_heart af_jessica af_kore af_nicole af_nova af_river af_sarah af_sky" to
                Retirement(pocket("mary"), listOf(pocket("jenny"), rosie)),
            "am_adam am_echo am_eric am_fenrir am_liam am_michael am_onyx am_puck am_santa" to
                Retirement(pocket("stephen"), man),
            "bf_alice bf_emma bf_isabella bf_lily" to Retirement(pocket("jenny"), listOf(pocket("mary"), rosie)),
            "bm_daniel bm_fable bm_george bm_lewis" to Retirement(pocket("ramone"), man),
        )
        return groups.flatMap { (keys, to) -> keys.split(' ').map { voiceId(it) to to } }.toMap()
    }

    /**
     * Spanish → Pocket Spanish's Rita, the one donor whose Spanish is
     * confirmed (data-curator #40). Nothing else on the phone speaks Spanish
     * natively, so without Pocket Spanish it falls to Kitten
     * ([Retirement.LAST_RESORT]: accented, but it speaks) and the
     * voices-changed card (#170) offers the download.
     */
    private fun spanish(): Map<String, Retirement> {
        val rita = Retirement(PocketLanguages.all.single { it.code == "es" }.voiceId("rita"))
        return listOf("ef_dora", "em_alex").associate { voiceId(it) to rita }
    }

    /**
     * Hindi and Japanese → their Pocket engines (#172) by gender: Hindi women
     * → Rasa Female, men → Rasa Male; Japanese women → Kurage, Kumo → FM44.
     * Japanese includes #160's four unconsented voices (an announcer's
     * children's-story readings, Koniwa), which went to Alpha until then.
     * Without that Pocket engine, Kitten ([Retirement.LAST_RESORT]) until the
     * voices-changed card's download.
     */
    private fun hindiAndJapanese(): Map<String, Retirement> {
        val hi = PocketLanguages.HINDI::voiceId
        val ja = PocketLanguages.JAPANESE::voiceId
        val groups = listOf(
            "hf_alpha hf_beta" to Retirement(hi("rasa_female")),
            "hm_omega hm_psi" to Retirement(hi("rasa_male")),
            "jf_alpha jf_gongitsune jf_nezumi jf_tebukuro" to Retirement(ja("kurage")),
            "jm_kumo" to Retirement(ja("fm44")),
        )
        return groups.flatMap { (keys, to) -> keys.split(' ').map { voiceId(it) to to } }.toMap()
    }

    /**
     * Mandarin → the VITS chaowen pack (#173). Chaowen is the one consented
     * Mandarin voice, a single speaker, so Kokoro's men get it too. Without
     * the pack, Kitten ([Retirement.LAST_RESORT]: accented English rather
     * than silence) until the voices-changed card's pack download.
     */
    private val MANDARIN: Map<String, Retirement> by lazy {
        val chaowen = Retirement(VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id))
        listOf(
            "zf_xiaobei", "zf_xiaoni", "zf_xiaoxiao", "zf_xiaoyi",
            "zm_yunjian", "zm_yunxi", "zm_yunxia", "zm_yunyang",
        ).associate { voiceId(it) to chaowen }
    }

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

    /** The voices the app offers: every speaker but the retired ones ([retirements]). */
    val voices: List<VoiceMeta> by lazy { speakerVoices.filter { it.id !in retirements } }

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
