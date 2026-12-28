package app.marmalade.tts.data

/**
 * What is left of Kitten (#235, Max 2026-11-18: no built-in voice; Kitten is
 * removed entirely, and Android's own system voice covers accessibility until
 * a Pocket model downloads). Kitten (`kitten-direct-v0_8`, KittenML's Kitten
 * TTS Nano 0.8) phonemizes through espeak-ng. The app no longer offers or
 * downloads it, and runs it only for a screen-reader grace user who kept it
 * (#266, [ScreenReaderGrace], which is why the 2.0.0 APK carries espeak-ng
 * and is GPL); an install from 1.3.x otherwise moves its aliases and default
 * voice off Kitten's eight voices ([retirements], through [allRetirements])
 * and deletes its download ([RetiredEngineFiles]).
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

    /** Kitten's eight voices and their genders (as [KittenDirectVoiceCatalog] has them; that catalog goes with the grace period, this stays). */
    val GENDERS: Map<String, String> = mapOf(
        "Rosie" to "female",
        "Kiki" to "female",
        "Bella" to "female",
        "Luna" to "female",
        "Bruno" to "male",
        "Hugo" to "male",
        "Jasper" to "male",
        "Leo" to "male",
    )

    /**
     * Where every Kitten voice goes: English Pocket's default for its gender
     * ([genderRetirement]: women Kathleen, men Alba; Max, 2026-11-27, #269:
     * no per-voice replacement table; after the upgrade flow's setup, #268,
     * people re-pick on the Aliases list, #290). An install with no Pocket at all (a 1.3.x user who only
     * ever had Kitten) keeps the target, silent until English Pocket is
     * downloaded, which the upgrade flow's setup offers first.
     */
    val retirements: Map<String, Retirement> by lazy {
        GENDERS.entries.associate { (name, gender) -> voiceId(name) to genderRetirement(PocketVoiceCatalog.ENGINE, gender) }
    }
}
