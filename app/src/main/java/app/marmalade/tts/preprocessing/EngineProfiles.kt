package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   First launch / "Reset to defaults" tap on Settings → Text preprocessing
//     │
//     ▼
//   EngineProfiles.DEFAULT_PROFILES[engineName] ──► Set<String>
//     │
//     ▼
//   SettingsRepository.setEnabledRules(engineName, set)
//                     │
//                     ▼
//                  DataStore writes JSON-y CSV under "preprocessing_rules_<engineName>"
//
//   On read:
//     SettingsRepository.enabledRules(engineName)
//        falls back to DEFAULT_PROFILES[engineName] when no row stored,
//        and to the full rule set as a last resort for unknown engines
//        (matches the CLI's behaviour).
// -----------------------------------------------------------------------------

/**
 * Per-engine default sets of preprocessing rules to apply.
 *
 * Ported verbatim from the CLI's `ENGINE_PROFILES` dict in
 * `marmalade_tts/preprocessing.py`. Engines that handle some patterns
 * natively skip those rules (e.g. EmojiVoice skips `emoji` because
 * it consumes the emoji as a speaker-id signal).
 *
 * Only engines currently in [app.marmalade.tts.install.EngineCatalog] need
 * to appear here — but we keep the full CLI list so the Settings UI can
 * be extended when future engines ship without revisiting this file.
 */
object EngineProfiles {

    /**
     * Engine name → default set of enabled rule names.
     *
     * The set is unordered; rule *application* order is driven by
     * [PreprocessingRules.ALL] (CLI's `priority` list) and ignores the
     * order the user toggles them in Settings. Storing as a Set instead
     * of a List avoids the question "do duplicates matter?" — they
     * don't.
     */
    /**
     * The full rule set (every rule in [PreprocessingRules.ALL]), for an
     * engine with no native text normalization: VITS Marmalade, and any
     * engine without a profile here (the cloud engine among them). It was
     * Kitten's until #235 removed Kitten, and includes the `heteronym` and
     * `respell` fixups written for English espeak (`year` since #192: espeak
     * read "in 1850" as "one thousand eight hundred fifty").
     * No VITS pack left speaks English, and a pack in another language runs
     * only the [STRUCTURAL] rules ([forUtterance]).
     */
    private val FULL_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
        "currency", "percentage", "ordinal", "time", "date",
        "email", "url", "filename", "abbreviation", "year", "number",
        "heteronym", "respell",
        "math", "ampersand", "number_sign", "hashtag", "emoji",
        "repeated_punctuation", "terminal_punctuation",
    )

    /**
     * Pocket TTS default rules. Pocket does its own phonemization upstream of
     * ORT — no espeak anywhere in the pipeline (see the comment in
     * PocketEngine.kt `synthesize`). Every respelling in `respell` and every
     * heteronym context in `heteronym` is probe-verified against espeak
     * specifically, so those two rules would only corrupt Pocket's readings.
     * Pocket DOES get the engine-agnostic `linebreaks` and `parens`, plus the
     * rest of the generic normalization it has no native handling for, and
     * `year` (#191): the number rule would read "in 1850" as "one thousand
     * eight hundred fifty".
     */
    private val POCKET_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
        "currency", "percentage", "ordinal", "time", "date",
        "email", "url", "filename", "abbreviation", "year", "number",
        "math", "ampersand", "number_sign", "hashtag", "emoji",
        "repeated_punctuation", "terminal_punctuation",
    )

    /**
     * Pocket's language engines (#68) default rules: the language-agnostic
     * structural cleanup only (`code` included: it removes, never writes).
     * Every expander among the rules writes English
     * words ("50 percent", "user at example dot com", "plus", "heart"),
     * which a German or French model would read as English inside its own
     * language; the engine spells out numbers in its own language instead
     * ([app.marmalade.tts.engine.pocket.PocketNumbers]). No espeak fixups:
     * Pocket has no espeak.
     */
    private val POCKET_LANGUAGE_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "separators", "parens",
        "emoji", "repeated_punctuation", "terminal_punctuation",
    )

    /**
     * The language-neutral rules: [POCKET_LANGUAGE_DEFAULTS] (`code`, #143,
     * among them: it removes code silently in every language). All a
     * multilingual engine runs on an utterance that isn't English
     * ([forUtterance]).
     */
    val STRUCTURAL: Set<String> get() = POCKET_LANGUAGE_DEFAULTS

    /**
     * The rules [engineName] runs on one utterance phonemized as
     * [espeakLanguage] on [voiceId]: [enabled], except that a VITS pack in
     * another language (#140) keeps only the [STRUCTURAL] ones among them
     * (Kitten reading anything but English did too, #136, until #235). Every
     * other rule writes English words ("nine thirty", "March eleventh",
     * "number 5", "heart") and reads slash dates month first, which French,
     * Spanish, Italian or Portuguese speech would say as English; the
     * pack's own front end reads the digits and symbols left alone. A VITS
     * voice has no phonemization language: its pack's language is the one it
     * speaks. [espeakLanguage] no longer decides anything (#235).
     */
    @Suppress("UNUSED_PARAMETER")
    fun forUtterance(engineName: String, voiceId: String, enabled: Set<String>, espeakLanguage: String?): Set<String> {
        val narrow = when (engineName) {
            VitsVoiceCatalog.ENGINE -> VitsVoiceCatalog.packVoiceOf(voiceId)?.languageCode?.startsWith("en") == false
            else -> false
        }
        return if (narrow) enabled intersect STRUCTURAL else enabled
    }

    /**
     * Default preprocessing rule sets per engine name. Pocket TTS uses
     * [POCKET_DEFAULTS] (no espeak, so no heteronym/respell).
     */
    val DEFAULT_PROFILES: Map<String, Set<String>> = mapOf(
        "pocket-tts-en-v2026_04" to POCKET_DEFAULTS,
        *PocketLanguages.engineNames.map { it to POCKET_LANGUAGE_DEFAULTS }.toTypedArray(),
        // Developer-only clean-room Pocket engine — same profile as production Pocket.
        "pocket-tts-en-v2026_04-dev" to POCKET_DEFAULTS,
        // Small Pocket (#219): Kyutai's small English models read the same text as English Pocket.
        SmallPocket.ENGINE to POCKET_DEFAULTS,
        // VITS Marmalade: the checkpoints normalize nothing upstream, so
        // every rule applies. A pack in another language runs only the
        // structural ones ([forUtterance]).
        "vits-marmalade-v1" to FULL_DEFAULTS,
        "piper" to setOf(
            // Piper does almost nothing natively — apply everything.
            "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
            "currency", "percentage", "ordinal", "time", "date",
            "email", "url", "filename", "abbreviation", "number",
            "heteronym", "respell",
            "math", "ampersand", "number_sign", "hashtag", "emoji",
        "terminal_punctuation",
        ),
        "coqui" to setOf(
            // Coqui handles basic numbers natively but not much else.
            "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
            "currency", "percentage", "time", "date",
            "email", "url", "filename", "abbreviation",
            "heteronym", "respell",
            "math", "ampersand", "number_sign", "hashtag", "emoji",
        "terminal_punctuation",
        ),
        "pocket" to setOf(
            // Legacy PocketSphinx-derived espeak engine; no native text
            // normalization (distinct from the pocket-tts-* ORT engines above,
            // which do their own phonemization and get no espeak fixups).
            "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
            "currency", "percentage", "ordinal", "time", "date",
            "email", "url", "filename", "abbreviation", "number",
            "heteronym", "respell",
            "math", "ampersand", "number_sign", "hashtag", "emoji",
        "terminal_punctuation",
        ),
        "matcha" to setOf(
            // Matcha-TTS phonemizes only — normalize everything upstream.
            "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
            "currency", "percentage", "ordinal", "time", "date",
            "email", "url", "filename", "abbreviation", "number",
            "heteronym", "respell",
            "math", "ampersand", "number_sign", "hashtag", "emoji",
        "terminal_punctuation",
        ),
        "emojivoice" to setOf(
            // EmojiVoice runs on Matcha-TTS — also no native normalization.
            // The "emoji" rule is INTENTIONALLY omitted: emojivoice
            // consumes the emoji itself (it maps to the speaker id and
            // strips it inside the engine). Stripping early would force
            // every utterance to the neutral speaker.
            "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
            "currency", "percentage", "ordinal", "time", "date",
            "email", "url", "filename", "abbreviation", "number",
            "heteronym", "respell",
            "math", "ampersand", "number_sign", "hashtag",
        ),
    )

    /**
     * Look up the default rule set for [engineName], falling back to the
     * full rule set for any unknown engine.
     */
    fun defaultsFor(engineName: String): Set<String> =
        DEFAULT_PROFILES[engineName] ?: FULL_DEFAULTS
}
