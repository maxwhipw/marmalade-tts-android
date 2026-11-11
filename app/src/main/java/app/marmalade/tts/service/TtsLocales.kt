package app.marmalade.tts.service

import android.speech.tts.TextToSpeech
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PreferredEngine
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import java.util.Locale

/**
 * The one place that knows how Marmalade's BCP-47 voice languages
 * (`VoiceMeta.languageCode`, e.g. `"pt-BR"`) relate to the codes the
 * Android TTS framework speaks.
 *
 * The framework is inconsistent by design: `CHECK_TTS_DATA` wants
 * ISO-639-3 + ISO-3166-alpha-3 tags (`"por-BRA"`), while
 * `onIsLanguageAvailable` / `SynthesisRequest.getLanguage` arrive as
 * either the alpha-2 or the alpha-3 form depending on the caller. Both
 * shapes are handled here so [CheckVoiceDataActivity] and
 * [MarmaladeTtsService] cannot drift apart — which is exactly what they
 * did through v1.0.0-beta.1, the check activity advertising eight
 * non-English locales that the service then rejected.
 *
 * Compact lookup tables for the codes Marmalade actually ships, rather
 * than `Locale.getISO3Language()`, which depends on the device's ICU
 * tables and has been known to disagree across OEMs.
 */
internal object TtsLocales {

    /**
     * English is available once any voice is installed: the English default
     * falls back to the primary alias's voice ([MarmaladeTtsService.englishDefaultVoiceId]).
     * With nothing installed (a fresh install: the APK carries no voice
     * since #112) it is `LANG_MISSING_DATA`, the framework's "can be
     * installed" answer, matching [CheckVoiceDataActivity], which then lists
     * English as unavailable rather than hiding the engine.
     */
    const val BASELINE_LANGUAGE = "en"

    /**
     * Availability of [lang]/[country] given the languages of the voices
     * that are actually installed ([installedLanguages] as BCP-47 codes,
     * i.e. `VoiceMeta.languageCode`).
     *
     * Returns the framework's `TextToSpeech.LANG_*` contract:
     * `LANG_COUNTRY_AVAILABLE` when language *and* country match an
     * installed voice, `LANG_AVAILABLE` for a language-only match, and
     * `LANG_NOT_SUPPORTED` otherwise; English is the exception
     * ([BASELINE_LANGUAGE]): available with any voice installed, and en-US
     * a country match whatever the voices' regions.
     */
    fun availability(
        lang: String?,
        country: String?,
        installedLanguages: Collection<String>,
    ): Int {
        val language = toIso2Language(lang) ?: return TextToSpeech.LANG_NOT_SUPPORTED
        val region = toIso2Region(country)
        val installed = installedLanguages.mapNotNull { parse(it) }
        val languageMatch = installed.filter { it.first == language }
        val countryMatch = region != null && languageMatch.any { it.second == region }
        if (language == BASELINE_LANGUAGE) {
            if (installedLanguages.isEmpty()) return TextToSpeech.LANG_MISSING_DATA
            // en-US is always a country match (the baseline); another English
            // region is one when a voice of that region is installed (en-GB
            // with Kokoro's British voices, #116), else language-level.
            return if (region == "US" || countryMatch) {
                TextToSpeech.LANG_COUNTRY_AVAILABLE
            } else {
                TextToSpeech.LANG_AVAILABLE
            }
        }
        return when {
            languageMatch.isEmpty() -> TextToSpeech.LANG_NOT_SUPPORTED
            countryMatch -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            else -> TextToSpeech.LANG_AVAILABLE
        }
    }

    /**
     * Pick the voice to speak a [lang]/[country] request with, out of
     * [voices] (already filtered to what's installed).
     *
     * Engine order: the language's preferred VITS pack
     * ([VoicePackCatalog.PREFERRED_PACK]: Mandarin's chaowen, #173) first,
     * then Kokoro (or Kokoro German) and the language's own Pocket engine (#68), in the order [PocketLanguages.prefersPocket] gives
     * for the language ([preferred], #99 decision 1: Kokoro first for now),
     * then the rest. Within an engine the
     * first catalog row for the language wins, which keeps the choice stable
     * across calls, except that a Pocket engine speaks with [preferVoiceKey]
     * when it has that voice: Kyutai's Pocket languages have English Pocket's
     * voices, so a user who reads in Pocket's Jenny hears Jenny in German
     * too (Hindi and Japanese have their own voices, so they start at their
     * first). English Pocket is English's own Pocket (#171), ahead of Kitten,
     * and speaks [PocketVoiceCatalog.ENGLISH_DEFAULT_KEY] unless there's a
     * Pocket voice to keep; with one (a Pocket German primary reading
     * English) it keeps that voice.
     */
    fun defaultVoiceFor(
        lang: String?,
        country: String?,
        voices: List<VoiceMeta>,
        preferVoiceKey: String? = null,
        preferred: Map<String, PreferredEngine> = PocketLanguages.PREFERRED_ENGINE,
    ): VoiceMeta? {
        val language = toIso2Language(lang) ?: return null
        val region = toIso2Region(country)
        val candidates = voices.filter { parse(it.languageCode)?.first == language }
        if (candidates.isEmpty()) return null
        val pocketFirst = PocketLanguages.prefersPocket(language, preferred)
        val order = compareBy<VoiceMeta> {
            // English Pocket is English's own Pocket (#171: it takes English
            // over from Kokoro), and any language's when there's a Pocket
            // voice to keep.
            val pocket = it.engine in PocketLanguages.engineNames ||
                (it.engine == PocketVoiceCatalog.ENGINE && (language == BASELINE_LANGUAGE || preferVoiceKey != null))
            val kokoro = it.engine == KokoroDirectVoiceCatalog.ENGINE || it.engine == KokoroGermanVoiceCatalog.ENGINE
            val preferredPack = VoicePackCatalog.PREFERRED_PACK[language]
            when {
                preferredPack != null && VitsVoiceCatalog.packIdOf(it.id) == preferredPack -> -1
                pocket -> if (pocketFirst) 0 else 1
                kokoro -> if (pocketFirst) 1 else 0
                else -> 2
            }
        }.thenBy { !(PocketLanguages.isPocket(it.engine) && it.id.substringAfter(':') == preferVoiceKey) }
            .thenBy { it.id != PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID }
        // Exact region first (en-GB request → bf_emma, not af_bella),
        // then any voice of the language.
        return candidates
            .filter { region != null && parse(it.languageCode)?.second == region }
            .minWithOrNull(order)
            ?: candidates.minWithOrNull(order)
    }

    /**
     * The voice key a Pocket language engine should keep for a user on
     * [voiceId] ([defaultVoiceFor]'s `preferVoiceKey`): the key when the
     * voice is a Pocket voice more than one engine offers (#175: the shared
     * set, on every engine), else null. A voice only one engine has (Hindi's
     * and Japanese's own, #172) has no twin to keep, so its users reading
     * another language get that language's usual order. A key the catalog
     * doesn't know (a clone, a retired voice) is kept as before.
     */
    fun pocketVoiceKeyOf(voiceId: String?): String? {
        val engine = voiceId?.substringBefore(':', "") ?: return null
        if (!PocketLanguages.isPocket(engine)) return null
        val key = voiceId.substringAfter(':')
        return key.takeIf { SharedVoices.byKey(it) == null || SharedVoices.isShared(it) }
    }

    /** `Locale` to hand the framework for a voice's `languageCode`. */
    fun localeFor(bcp47: String): Locale = Locale.forLanguageTag(bcp47.replace('_', '-'))

    /**
     * Convert a BCP-47 tag like `"en-US"` to the TTS engine's ISO-639-3 +
     * ISO-3166-1-alpha-3 form (`"eng-USA"`). Variant (third component) is
     * empty for everything we ship.
     *
     * Returns null on inputs we can't parse — those voices are silently
     * dropped from the CHECK_TTS_DATA report rather than crashing the
     * check.
     */
    fun bcp47ToTtsTag(bcp47: String): String? {
        val (lang3, region3) = iso3TripleFor(bcp47) ?: return null
        return if (region3.isNotEmpty()) "$lang3-$region3" else lang3
    }

    /**
     * A voice's language as the `[language, country, variant]` triple
     * `TextToSpeechService.onGetLanguage` must return — ISO-639-3 plus
     * ISO-3166-alpha-3, variant always empty. Null when the language
     * isn't one we map.
     */
    fun iso3TripleFor(bcp47: String): Array<String>? {
        val (lang2, region2) = parse(bcp47) ?: return null
        val lang3 = LANG_2_TO_3[lang2] ?: return null
        return arrayOf(lang3, region2?.let { REGION_2_TO_3[it] ?: it } ?: "", "")
    }

    /** Normalise `"ja"`, `"jpn"`, `"JA"` → `"ja"`. Null when unknown. */
    fun toIso2Language(code: String?): String? {
        val c = code?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (c in LANG_2_TO_3) return c
        return LANG_3_TO_2[c]
    }

    /**
     * Normalise `"JP"`, `"JPN"`, `"jp"` → `"JP"`. Null only when the code
     * is absent; a region we don't have a mapping for is passed through
     * uppercased rather than dropped.
     */
    fun toIso2Region(code: String?): String? {
        val c = code?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (c in REGION_2_TO_3) return c
        return REGION_3_TO_2[c] ?: c
    }

    /** Split a BCP-47 tag into (lowercase alpha-2 lang, uppercase region?). */
    private fun parse(bcp47: String): Pair<String, String?>? {
        val parts = bcp47.split('-', '_')
        val lang = toIso2Language(parts.getOrNull(0)) ?: return null
        return lang to toIso2Region(parts.getOrNull(1))
    }

    // Most code pairs below are exercised by at least one shipped voice (see
    // KokoroDirectVoiceCatalog.languageFor). German (de-DE) gained a trained
    // voice with the native German Kokoro engine (kokoro-de-v1_0, "Thorsten"),
    // so it now carries a VoiceMeta row and is advertised to the system-TTS
    // route once that engine is installed (the route advertises per installed
    // voice, not per engine). Bulgarian stays partial-support only (Max,
    // 2026-09-20) — the multilingual voices phonemize it accented, with no
    // trained voice of its own, so it carries no VoiceMeta row and stays
    // LANG_NOT_SUPPORTED; it is mapped here only so the code shape is
    // expressible. Dutch (nl-NL) arrived with Pocket Dutch (#68), the first
    // language only a Pocket engine speaks. Grow the maps as new engines/voices land — keep them small
    // and obviously correct.
    private val LANG_2_TO_3: Map<String, String> = mapOf(
        "en" to "eng",
        "es" to "spa",
        "fr" to "fra",
        "hi" to "hin",
        "it" to "ita",
        "ja" to "jpn",
        "pt" to "por",
        "zh" to "zho",
        "de" to "deu",
        "bg" to "bul",
        "nl" to "nld",
    )

    private val REGION_2_TO_3: Map<String, String> = mapOf(
        "US" to "USA",
        "GB" to "GBR",
        "ES" to "ESP",
        "FR" to "FRA",
        "IN" to "IND",
        "IT" to "ITA",
        "JP" to "JPN",
        "BR" to "BRA",
        "CN" to "CHN",
        "DE" to "DEU",
        "BG" to "BGR",
        "NL" to "NLD",
    )

    private val LANG_3_TO_2: Map<String, String> =
        LANG_2_TO_3.entries.associate { (k, v) -> v to k }

    private val REGION_3_TO_2: Map<String, String> =
        REGION_2_TO_3.entries.associate { (k, v) -> v to k }
}
