package app.marmalade.tts.data

/**
 * What is left of Kitten (#235, Max 2026-11-18: no built-in voice; Kitten is
 * removed entirely, and Android's own system voice covers accessibility until
 * a Pocket model downloads). Kitten (`kitten-direct-v0_8`, KittenML's Kitten
 * TTS Nano 0.8) phonemized through espeak-ng, which went with it, so the APK
 * is MIT. The app no longer offers, downloads or runs it; only the ids stay,
 * so an install from 1.3.x moves its aliases and default voice off Kitten's
 * eight voices ([retirements], through [allRetirements]) and deletes its
 * download ([RetiredEngineFiles]).
 */
object RetiredKitten {

    const val ENGINE = "kitten-direct-v0_8"

    /**
     * Kitten Mini (`kitten-direct-mini-v0_8`), retired in 1.0.0-beta.1: the
     * same eight voices, so start-up moves its aliases onto Kitten's ids
     * first, and [retirements] takes them on from there.
     */
    const val MINI_ENGINE = "kitten-direct-mini-v0_8"

    /** Both engines' ids, which are also their download directories under `engines/`. */
    val ENGINES: List<String> = listOf(ENGINE, MINI_ENGINE)

    /** Kitten's voice ids are `<engine>:<display name>`, capitalized: `kitten-direct-v0_8:Bella`. */
    fun voiceId(name: String): String = "$ENGINE:$name"

    private val pocketEn = PocketVoiceCatalog::voiceId

    /**
     * THE TABLE: every Kitten voice → the voice that replaces it. Data only,
     * so a change of pick is one line here. **Every row is pending Max**
     * (#235): these are #213's proposals (the voice-mapping lab: the closest
     * consented English Pocket voice of the same gender, by ECAPA similarity
     * and pitch), and the mapping is still his open call. Kitten's women go to
     * Mary, the only English woman the app ships; its men go to Ramone, the
     * closest by ear and score for all four.
     */
    val TARGETS: Map<String, String> = mapOf(
        "Rosie" to pocketEn("mary"), // pending Max (#213 proposal)
        "Kiki" to pocketEn("mary"), // pending Max (#213 proposal)
        "Bella" to pocketEn("mary"), // pending Max (#213 proposal)
        "Luna" to pocketEn("mary"), // pending Max (#213 proposal)
        "Bruno" to pocketEn("ramone"), // pending Max (#213 proposal)
        "Hugo" to pocketEn("ramone"), // pending Max (#213 proposal)
        "Jasper" to pocketEn("ramone"), // pending Max (#213 proposal)
        "Leo" to pocketEn("ramone"), // pending Max (#213 proposal)
    )

    /**
     * Where every Kitten voice goes ([TARGETS]), with the English Pocket
     * fallbacks for an install whose download lacks the target
     * ([englishPocketRetirement]). An install with no Pocket at all (a 1.3.x
     * user who only ever had Kitten) keeps the target, and the voices-changed
     * card (#170) offers its download.
     */
    val retirements: Map<String, Retirement> by lazy {
        TARGETS.entries.associate { (from, to) -> voiceId(from) to englishPocketRetirement(to) }
    }
}
