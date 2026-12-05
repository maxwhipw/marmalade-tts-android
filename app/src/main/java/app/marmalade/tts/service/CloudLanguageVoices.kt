package app.marmalade.tts.service

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.db.VoiceMeta

/**
 * The names of the voices system TTS lists for a cloud alias in the language
 * it is primary for, when its catalog voice is listed under another one
 * (#328 review M1): OpenAI's voices are all en-US, so a German cloud
 * primary's own voice would make Android stamp every request of a client
 * that called `setLanguage(GERMAN)` as English, and short German text would
 * miss the alias. `<voiceId>@<language>` (`cloud-api-v1:openai:gpt-4o-mini-tts:alloy@de`)
 * is listed in that language and named as its default, so the request keeps
 * the language. Only the service hands these out, as a language's default:
 * a request naming one is that echo, never an app's pick of a voice.
 */
internal object CloudLanguageVoices {

    private const val SEPARATOR = '@'

    fun name(voiceId: String, language: String): String = "$voiceId$SEPARATOR$language"

    fun isOne(name: String): Boolean = parse(name) != null

    /** The cloud voice id and the language of [name], or null when it is no such name. */
    fun parse(name: String): Pair<String, String>? {
        val at = name.lastIndexOf(SEPARATOR)
        if (at <= 0 || at == name.length - 1) return null
        val voiceId = name.substring(0, at)
        if (CloudApiVoiceCatalog.parseVoiceId(voiceId) == null) return null
        return voiceId to name.substring(at + 1)
    }

    /**
     * One voice per language a cloud alias of [primaries] is primary for,
     * when its provider is [keyed] (review L2) and its voice, among [listed],
     * is listed under another language: `alloy` (en-US) primary for German
     * gives `alloy@de` in German. One already listed in its language (Venice's
     * `ef_dora`, es-ES, primary for Spanish) gets none (re-check F2).
     */
    fun of(primaries: PrimaryAliases, keyed: (providerId: String) -> Boolean, listed: List<VoiceMeta>): List<VoiceMeta> =
        primaries.byLanguage.mapNotNull { (language, alias) ->
            val provider = CloudApiVoiceCatalog.parseVoiceId(alias.voiceId)?.providerId ?: return@mapNotNull null
            val row = listed.firstOrNull { it.id == alias.voiceId } ?: return@mapNotNull null
            when {
                !keyed(provider) || TtsLocales.toIso2Language(language) == null -> null
                TtsLocales.toIso2Language(row.languageCode.substringBefore('-')) == language -> null
                else -> row.copy(id = name(row.id, language), displayName = "${row.displayName} ($language)", languageCode = language)
            }
        }
}
