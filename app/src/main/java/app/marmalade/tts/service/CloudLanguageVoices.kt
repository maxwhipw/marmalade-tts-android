package app.marmalade.tts.service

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
        if (app.marmalade.tts.data.CloudApiVoiceCatalog.parseVoiceId(voiceId) == null) return null
        return voiceId to name.substring(at + 1)
    }
}
