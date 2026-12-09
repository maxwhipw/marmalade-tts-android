package app.marmalade.tts.ui.components

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.marmalade.tts.R
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.db.VoiceMeta

/**
 * Localized display name for a BCP-47 language code, or null when the app has
 * no name for it: cloud providers hand us arbitrary language tags, and calling
 * an unknown tag "English" would be a lie. American and British English are
 * region-qualified so a list holding both reads honestly. Every engine's
 * languages have a name (EngineLanguageNamesTest).
 */
@StringRes
fun languageNameResOrNull(code: String): Int? = when (code) {
    "en-US" -> R.string.language_en_us
    "en-GB" -> R.string.language_en_gb
    "es-ES", "es" -> R.string.language_es
    "fr-FR", "fr" -> R.string.language_fr
    "it-IT", "it" -> R.string.language_it
    "hi-IN", "hi" -> R.string.language_hi
    "pt-BR", "pt" -> R.string.language_pt_br
    "ja-JP", "ja" -> R.string.language_ja
    "zh-CN", "zh" -> R.string.language_zh
    "de-DE", "de" -> R.string.language_de
    "bg-BG", "bg" -> R.string.language_bg
    "uk-UA", "uk" -> R.string.language_uk
    "is-IS", "is" -> R.string.language_is
    "sv-SE", "sv" -> R.string.language_sv
    "kk-KZ", "kk" -> R.string.language_kk
    // The NVCC corpus is Bokmål; upstream's config spells the language "no".
    "nb-NO", "nb", "no" -> R.string.language_nb
    "nl-NL", "nl" -> R.string.language_nl
    "en" -> R.string.language_english
    else -> null
}

/**
 * Localized language name for [code], falling back to the raw tag when the app
 * has no name for it. Used by the engine cards and by the voice rows, whose
 * codes include whatever a cloud provider reports.
 */
@Composable
fun languageDisplayName(code: String): String =
    languageNameResOrNull(code)?.let { stringResource(it) } ?: code

/**
 * The tag a voice row's language label names (#382). A Pocket voice's
 * [VoiceMeta.languageCode] is its engine's (`en-US` for every English Pocket
 * voice), so a row reads the speaker's own tag from data-curator's library
 * ([SharedVoices.byKey]'s `accent`) when it is a variety of that language the
 * app has a name for (Midlands Bedfordshire Dialect's `en-GB`: "English
 * (UK)"), else the engine's language with no region: dwp's plain `en`,
 * Ramone's `en-DE` (data-curator's convention: English with a German accent,
 * not a variety of English) and Alba, who has no tag, read "English". Every
 * other engine's voice keeps its own code.
 */
fun voiceLanguageTag(voice: VoiceMeta): String {
    if (!PocketLanguages.isPocket(voice.engine)) return voice.languageCode
    val language = voice.languageCode.substringBefore('-')
    val accent = SharedVoices.byKey(voice.id.substringAfter(':'))?.accent
    return accent?.takeIf { it.substringBefore('-') == language && languageNameResOrNull(it) != null } ?: language
}
