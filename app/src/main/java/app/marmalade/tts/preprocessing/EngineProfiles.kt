package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.lang.ChineseNumbers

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
//        and to DEFAULT_PROFILES["kitten"] as a last resort for unknown
//        engines (matches the CLI's behaviour).
// -----------------------------------------------------------------------------

/**
 * Per-engine default sets of preprocessing rules to apply.
 *
 * Ported verbatim from the CLI's `ENGINE_PROFILES` dict in
 * `marmalade_tts/preprocessing.py`. Engines that handle some patterns
 * natively skip those rules (e.g. Kokoro doesn't need `number` because
 * misaki normalizes digits internally; EmojiVoice skips `emoji` because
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
     * Kitten family default rules — applies to both Kitten Direct variants.
     *
     * Kitten ships no native text normalization, so this is the full rule set
     * (every rule in [PreprocessingRules.ALL]; `year` since #192: espeak reads
     * "in 1850" as "one thousand eight hundred fifty" and the rule's "eighteen
     * fifty" as written). It includes the espeak-specific
     * `heteronym` and `respell` fixups: Kitten phonemizes English through
     * espeak, so it needs them.
     */
    private val KITTEN_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
        "currency", "percentage", "ordinal", "time", "date",
        "email", "url", "filename", "abbreviation", "year", "number",
        "heteronym", "respell",
        "math", "ampersand", "number_sign", "hashtag", "emoji",
        "repeated_punctuation", "terminal_punctuation",
    )

    /**
     * Kokoro family default rules. Kokoro (via misaki upstream) handles
     * numbers, abbreviations, and some symbols natively — skip those rules.
     *
     * NOTE the deliberate divergence from the CLI's `kokoro` profile: the CLI
     * omits BOTH `heteronym` and `respell` for kokoro, because CLI-kokoro
     * phonemizes with misaki, which disambiguates heteronyms via POS tags and
     * has its own lexicon. Android's KokoroDirect instead routes English
     * through espeak (untied espeak + EnPhonemeFixups — see the
     * KokoroEspeakG2P.kt header), so it needs the same espeak fixups as Kitten.
     * Hence `heteronym` and `respell` ARE included here.
     */
    private val KOKORO_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "heart", "separators", "parens",
        "currency", "percentage", "time", "date",
        "email", "url", "filename",
        "heteronym", "respell",
        "math", "ampersand", "number_sign", "hashtag", "emoji",
        "repeated_punctuation", "terminal_punctuation",
    )

    /**
     * Native German Kokoro (`kokoro-de-v1_0`) default rules.
     *
     * Unlike the multilingual Kokoro (which relies on the English generic
     * rules for currency/time/date because its misaki frontend only normalizes
     * English), the native German engine phonemizes through
     * [app.marmalade.tts.phonemizer.GermanG2P], whose GermanTextNormalizer
     * expands numbers, ordinals, abbreviations, currency, times and dates **in
     * German**. Running the English generic expanders first would clobber the
     * text before the German normalizer ever sees it (e.g. "5 €" → "5 euros"),
     * so those are dropped here on top of the [KOKORO_DEFAULTS] omissions.
     * `heteronym`/`respell` are English espeak fixups (see [KITTEN_DEFAULTS])
     * and are dropped too — this engine's espeak voice is German. So are
     * `heart` and `number_sign`, whose words are English ("Ich <3 dich" read
     * "Ich heart dich"); espeak-de reads a "#" left alone as "Nummer". So are
     * `percentage`, `math` and `ampersand` (#121 CORRECT-8: "50 percent",
     * "2 times 3 equals 6", "Kinder and Eltern"): espeak-de reads "50%",
     * "×", "÷", "=", "≠", "≤", "±" and "&" itself ("fünfzig Prozent", "mal",
     * "gleich", "und"; tools/espeak-shim-check, 2026-11-04). A bare "<" or
     * ">" it drops, as every espeak voice does, so `GermanG2P` writes words
     * for a comparison first (SymbolWords, #140). What remains is the
     * language-agnostic structural cleanup, `hashtag` ("Hashtag" is German
     * too), and `email`, `url` and `filename`, whose "at"/"dot" espeak-de
     * reads no worse than the raw address ("user ät example kom", the dot
     * unspoken).
     */
    private val KOKORO_GERMAN_DEFAULTS: Set<String> = setOf(
        "code", "linebreaks", "markdown", "html", "separators", "parens",
        "email", "url", "filename",
        "hashtag", "emoji",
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
     * The rules [engineName] runs on one utterance, [text], phonemized as
     * [espeakLanguage] on [voiceId]: [enabled], except that Kokoro and Kitten
     * (#136, #138) reading anything but English, and a VITS pack in another
     * language (#140), keep only the [STRUCTURAL] ones among them. Every
     * other rule writes English words ("nine thirty", "March eleventh",
     * "number 5", "heart") and reads slash dates month first, which French,
     * Spanish, Italian or Portuguese speech would say as English; espeak
     * reads the digits and symbols left alone in the utterance's own
     * language (dates and prices with help:
     * [app.marmalade.tts.phonemizer.EspeakPhonemizer.textFor]). Kitten does
     * that on an auto alias, which phonemizes the detected language on its
     * English voice. A VITS voice has no phonemization language: its pack's
     * language is the one it speaks. English (`en-us`, `en-gb`) is unchanged.
     *
     * Chinese phonemizes as `en-us` on Kokoro (Han runs take its lexicon),
     * so it is told by its text ([ChineseNumbers.isChinese]); Kokoro reads
     * its numbers in Chinese itself.
     *
     * Kokoro German runs no rule outside [KOKORO_GERMAN_DEFAULTS], so a
     * rule set customised before a rule left them (#130) loses it too.
     */
    fun forUtterance(engineName: String, voiceId: String, enabled: Set<String>, espeakLanguage: String?, text: String): Set<String> {
        val nonEnglish = espeakLanguage != null && !espeakLanguage.startsWith("en")
        val narrow = when (engineName) {
            KokoroDirectVoiceCatalog.ENGINE -> nonEnglish || ChineseNumbers.isChinese(text)
            KittenDirectVoiceCatalog.ENGINE -> nonEnglish
            VitsVoiceCatalog.ENGINE -> VitsVoiceCatalog.packVoiceOf(voiceId)?.languageCode?.startsWith("en") == false
            KokoroGermanVoiceCatalog.ENGINE -> return enabled intersect KOKORO_GERMAN_DEFAULTS
            else -> false
        }
        return if (narrow) enabled intersect STRUCTURAL else enabled
    }

    /**
     * Default preprocessing rule sets per engine name. Kitten Direct uses the
     * Kitten defaults; Kokoro Direct uses the Kokoro defaults. Pocket TTS uses
     * [POCKET_DEFAULTS] (no espeak, so no heteronym/respell).
     */
    val DEFAULT_PROFILES: Map<String, Set<String>> = mapOf(
        "kitten-direct-v0_8" to KITTEN_DEFAULTS,
        "kokoro-direct-v1_0" to KOKORO_DEFAULTS,
        "kokoro-de-v1_0" to KOKORO_GERMAN_DEFAULTS,
        "pocket-tts-en-v2026_04" to POCKET_DEFAULTS,
        *PocketLanguages.engineNames.map { it to POCKET_LANGUAGE_DEFAULTS }.toTypedArray(),
        // Developer-only clean-room Pocket engine — same profile as production Pocket.
        "pocket-tts-en-v2026_04-dev" to POCKET_DEFAULTS,
        // VITS Marmalade: the checkpoints normalize nothing upstream — espeak
        // gets the text as-is — so every rule applies, same as Kitten
        // (including the espeak heteronym/respell fixups). A pack in another
        // language runs only the structural ones ([forUtterance]).
        "vits-marmalade-v1" to KITTEN_DEFAULTS,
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
     * Kitten Nano profile for any unknown engine.
     */
    fun defaultsFor(engineName: String): Set<String> =
        DEFAULT_PROFILES[engineName] ?: KITTEN_DEFAULTS
}
