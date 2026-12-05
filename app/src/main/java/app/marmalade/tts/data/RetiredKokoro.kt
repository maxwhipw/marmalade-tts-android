package app.marmalade.tts.data

import app.marmalade.tts.install.VoicePackCatalog

/**
 * What is left of Kokoro (#209, Max 2026-11-14: removed completely in 2.0.0,
 * both Kokoro, `kokoro-direct-v1_0`, hexgrad's Kokoro-82M, and Kokoro German,
 * `kokoro-de-v1_0`, Thorsten-Voice's fine-tune of it). Max ruled the model not
 * ethical on 2026-11-10, and its voices are unconsented. The app no longer
 * offers or downloads either engine, and runs them only for a screen-reader
 * grace user who kept them (#266, [ScreenReaderGrace]: Kokoro as Siwis,
 * Kokoro German as Thorsten); an install from 1.3.x or older otherwise moves
 * its aliases and default voice off them ([retirements], through
 * [allRetirements]) and deletes their downloads ([RetiredEngineFiles]).
 */
object RetiredKokoro {

    const val ENGINE = "kokoro-direct-v1_0"
    const val GERMAN_ENGINE = "kokoro-de-v1_0"

    /**
     * "Kokoro (streaming)", a debug-build-only prototype retired in #13 "E"
     * when Kokoro streamed itself. Start-up moves what pointed at it onto
     * [ENGINE]'s same voice keys, whose [retirements] then move them on.
     * No release build ever had it.
     */
    const val STREAM_DEV_ENGINE = "kokoro-stream-dev"

    /** The two engines' ids, which are also their download directories under `engines/`. */
    val ENGINES: List<String> = listOf(ENGINE, GERMAN_ENGINE)

    fun voiceId(voiceKey: String): String = "$ENGINE:$voiceKey"

    private val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)

    /** Every Kokoro voice key (Kokoro German's Thorsten by its full id). The key says the language (first letter) and gender (second, `f`/`m`). */
    val KEYS: List<String> = (
        "af_alloy af_aoede af_bella af_heart af_jessica af_kore af_nicole af_nova af_river af_sarah af_sky " +
            "am_adam am_echo am_eric am_fenrir am_liam am_michael am_onyx am_puck am_santa " +
            "bf_alice bf_emma bf_isabella bf_lily bm_daniel bm_fable bm_george bm_lewis " +
            "ef_dora em_alex ff_siwis hf_alpha hf_beta hm_omega hm_psi if_sara im_nicola " +
            "jf_alpha jf_gongitsune jf_nezumi jf_tebukuro jm_kumo pf_dora pm_alex pm_santa " +
            "zf_xiaobei zf_xiaoni zf_xiaoxiao zf_xiaoyi zm_yunjian zm_yunxi zm_yunxia zm_yunyang"
        ).split(' ') + "$GERMAN_ENGINE:thorsten"

    /** Kokoro's language letter → the Pocket engine of that language. Mandarin (`z`) has none: Chaowen. */
    private val POCKET_BY_LETTER: Map<Char, String> = mapOf(
        'a' to PocketVoiceCatalog.ENGINE,
        'b' to PocketVoiceCatalog.ENGINE,
        'e' to PocketLanguages.SPANISH.engine,
        'f' to PocketLanguages.FRENCH.engine,
        'h' to PocketLanguages.HINDI.engine,
        'i' to PocketLanguages.ITALIAN.engine,
        'j' to PocketLanguages.JAPANESE.engine,
        'p' to PocketLanguages.PORTUGUESE.engine,
    )

    /**
     * The voices that are the same person on Pocket: they go to themselves, not
     * to their language's default (Kokoro German's Thorsten). French Siwis did
     * until #274: Pocket French's Siwis is withheld (Max hasn't cleared her as
     * a voice, 2026-11-27), so `ff_siwis` goes by the gender rule, to French's
     * first woman (Estelle, its default), outside the grace period.
     */
    private val SAME_SPEAKER: Map<String, String> = mapOf(
        "$GERMAN_ENGINE:thorsten" to PocketLanguages.GERMAN.voiceId("thorsten"),
    )

    /**
     * Where every Kokoro voice goes (Max, 2026-11-27, #269: **no per-voice
     * replacement table**; most upgraders must download new Pocket engines
     * anyway, and after the upgrade flow's setup, #268, people re-pick their
     * voices on the Aliases list, #290). One rule: the Pocket engine of the voice's language, its
     * default for the voice's gender ([genderRetirement]: English women
     * Kathleen, English men Alba; another language its first native of that
     * gender, else its default, so Japanese women Mahiro, Portuguese women
     * Cadu until it has a woman). Two exceptions: the voices that are the
     * same person on Pocket ([SAME_SPEAKER]; no fallback, for the reason
     * [genderRetirement] has none), and Mandarin, every voice of
     * which goes to the VITS Chaowen pack, the one consented Mandarin voice
     * (Hindi's and Mandarin's moves are held while their language is hidden,
     * #264: [movableRetirements] moves nothing onto a [HiddenLanguages] voice,
     * so those aliases keep their Kokoro voice). Until #269 this was a table of
     * per-voice picks (#160, #171, #172, #173, #209, #213's lab), the English
     * ones onto Mary and Stephen, who have left the app.
     */
    val retirements: Map<String, Retirement> by lazy {
        KEYS.associate { key ->
            val id = if (':' in key) key else voiceId(key)
            val same = SAME_SPEAKER[key]
            val letters = key.substringAfter(':')
            val engine = POCKET_BY_LETTER[letters[0]]
            id to when {
                same != null -> Retirement(same)
                engine == null -> Retirement(chaowen)
                else -> genderRetirement(engine, if (letters[1] == 'f') "female" else "male")
            }
        }
    }
}
