package app.marmalade.tts.data

import app.marmalade.tts.install.VoicePackCatalog

/**
 * What is left of Kokoro (#209, Max 2026-11-14: removed completely in 1.4.0,
 * both Kokoro, `kokoro-direct-v1_0`, hexgrad's Kokoro-82M, and Kokoro German,
 * `kokoro-de-v1_0`, Thorsten-Voice's fine-tune of it). Max ruled the model not
 * ethical on 2026-11-10, and its voices are unconsented. The app no longer
 * offers, downloads or runs either engine; only the ids stay, so an install
 * from 1.3.x or older moves its aliases and default voice off them
 * ([retirements], through [allRetirements]) and deletes their downloads
 * ([RetiredEngineFiles]).
 */
object RetiredKokoro {

    const val ENGINE = "kokoro-direct-v1_0"
    const val GERMAN_ENGINE = "kokoro-de-v1_0"

    /** The two engines' ids, which are also their download directories under `engines/`. */
    val ENGINES: List<String> = listOf(ENGINE, GERMAN_ENGINE)

    fun voiceId(voiceKey: String): String = "$ENGINE:$voiceKey"

    private val pocketEn = PocketVoiceCatalog::voiceId
    private val es = PocketLanguages.SPANISH::voiceId
    private val fr = PocketLanguages.FRENCH::voiceId
    private val hi = PocketLanguages.HINDI::voiceId
    private val it = PocketLanguages.ITALIAN::voiceId
    private val ja = PocketLanguages.JAPANESE::voiceId
    private val pt = PocketLanguages.PORTUGUESE::voiceId
    private val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)

    /**
     * THE TABLE: every Kokoro voice (its key; Kokoro German's Thorsten by its
     * full id) → the voice that replaces it. Data only: the fallbacks come
     * from rules ([retirements]), so a change of pick is one line here
     * (#213's lab lets Max match them by ear). Each replacement speaks the
     * same language, is of the same gender (Kokoro's key says both: first
     * letter the language, second `f`/`m`), and is a voice on data-curator's
     * clear list (2026-11-14), which `RetiredEnginesTest` checks; the one
     * exception is Hindi's Rasa, withheld until #200 replaces her.
     *
     * Today's picks (#160, #171, #172, #173, #209): English → Pocket's
     * donors by gender, and men by accent too (women Mary, since Jenny,
     * #171's pick for the British women, is parked for her licence terms,
     * Max 2026-11-14; American men Stephen, British men Ramone); Spanish →
     * Rita (#171: her Spanish is confirmed, data-curator #40) and, for Alex,
     * Rony, a Spanish-speaking man among Kyutai's donors (#209); Hindi →
     * Rasa; Japanese → Kurage, FM44;
     * Mandarin → the VITS Chaowen pack, the one consented Mandarin voice, so
     * the men get it too; French Siwis → the same speaker on Pocket; Sara →
     * Paola; the Portuguese men → Edresson, Portuguese's featured voice;
     * Thorsten → himself on Pocket German. No native voice exists yet for an
     * Italian man or a Portuguese woman (Max: "voices can be found later"),
     * so Nicola → Edresson (Portuguese is Italian's closest language a clear
     * man speaks) and Dora → Rita (Spanish is Portuguese's closest language a
     * clear woman speaks).
     */
    val TARGETS: Map<String, String> = mapOf(
        "af_alloy" to pocketEn("mary"),
        "af_aoede" to pocketEn("mary"),
        "af_bella" to pocketEn("mary"),
        "af_heart" to pocketEn("mary"),
        "af_jessica" to pocketEn("mary"),
        "af_kore" to pocketEn("mary"),
        "af_nicole" to pocketEn("mary"),
        "af_nova" to pocketEn("mary"),
        "af_river" to pocketEn("mary"),
        "af_sarah" to pocketEn("mary"),
        "af_sky" to pocketEn("mary"),
        "am_adam" to pocketEn("stephen"),
        "am_echo" to pocketEn("stephen"),
        "am_eric" to pocketEn("stephen"),
        "am_fenrir" to pocketEn("stephen"),
        "am_liam" to pocketEn("stephen"),
        "am_michael" to pocketEn("stephen"),
        "am_onyx" to pocketEn("stephen"),
        "am_puck" to pocketEn("stephen"),
        "am_santa" to pocketEn("stephen"),
        "bf_alice" to pocketEn("mary"),
        "bf_emma" to pocketEn("mary"),
        "bf_isabella" to pocketEn("mary"),
        "bf_lily" to pocketEn("mary"),
        "bm_daniel" to pocketEn("ramone"),
        "bm_fable" to pocketEn("ramone"),
        "bm_george" to pocketEn("ramone"),
        "bm_lewis" to pocketEn("ramone"),
        "ef_dora" to es("rita"),
        "em_alex" to es("rony"),
        "ff_siwis" to fr("siwis"),
        "hf_alpha" to hi("rasa_female"),
        "hf_beta" to hi("rasa_female"),
        "hm_omega" to hi("rasa_male"),
        "hm_psi" to hi("rasa_male"),
        "if_sara" to it("paola"),
        "im_nicola" to it("edresson"),
        "jf_alpha" to ja("kurage"),
        "jf_gongitsune" to ja("kurage"),
        "jf_nezumi" to ja("kurage"),
        "jf_tebukuro" to ja("kurage"),
        "jm_kumo" to ja("fm44"),
        "pf_dora" to pt("rita"),
        "pm_alex" to pt("edresson"),
        "pm_santa" to pt("edresson"),
        "zf_xiaobei" to chaowen,
        "zf_xiaoni" to chaowen,
        "zf_xiaoxiao" to chaowen,
        "zf_xiaoyi" to chaowen,
        "zm_yunjian" to chaowen,
        "zm_yunxi" to chaowen,
        "zm_yunxia" to chaowen,
        "zm_yunyang" to chaowen,
        "$GERMAN_ENGINE:thorsten" to PocketLanguages.GERMAN.voiceId("thorsten"),
    )

    /**
     * Where every Kokoro voice goes ([TARGETS]), with fallbacks for an install
     * that lacks the target ([Retirement.resolve] takes the first it can
     * speak; the voices-changed card, #170, offers the download when that is
     * only Kitten, [Retirement.LAST_RESORT]):
     *  - English Pocket: Javert for a man (a v21 download has only Alba and
     *    Javert), then Kitten's first voice of the gender (Rosie, Bruno).
     *    Never Alba for a woman (#198): Kyutai labels Alba's voice male.
     *  - Another Pocket engine: its fallback for the gender
     *    ([PocketLanguages.fallbackKeysFor]), never one of the other gender.
     *  - Chaowen: none (no other Mandarin voice).
     */
    val retirements: Map<String, Retirement> by lazy {
        TARGETS.entries.associate { (from, to) -> (if (':' in from) from else voiceId(from)) to retirementFor(to) }
    }

    private fun retirementFor(target: String): Retirement {
        val engine = target.substringBefore(':')
        val gender = SharedVoices.byKey(target.substringAfter(':'))?.gender
        return when {
            engine == PocketVoiceCatalog.ENGINE -> {
                val fallbacks = if (gender == "female") {
                    listOf(pocketEn("mary"), KittenDirectVoiceCatalog.voiceId("Rosie"))
                } else {
                    listOf(pocketEn("javert"), KittenDirectVoiceCatalog.voiceId("Bruno"))
                }
                Retirement(target, fallbacks - target)
            }
            PocketLanguages.isPocket(engine) -> {
                val sameGender = pocketRetirement(target).fallbacks
                    .filter { SharedVoices.byKey(it.substringAfter(':'))?.gender == gender }
                Retirement(target, sameGender)
            }
            else -> Retirement(target)
        }
    }
}
