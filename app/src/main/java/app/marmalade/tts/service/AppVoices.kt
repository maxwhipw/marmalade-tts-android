package app.marmalade.tts.service

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta

/**
 * What other apps see of Marmalade's voices: the user's aliases, each by its
 * own name (#343, Max 2026-12-05: "We don't expose voices to apps, we expose
 * aliases to apps."). No bare voice and no cloud catalog voice is listed, and
 * a language counts for system TTS only through an alias that speaks it.
 * [MarmaladeTtsService]'s voice list, language answers and default names, and
 * [CheckVoiceDataActivity]'s report, all come from [of], so they agree.
 */
internal object AppVoices {

    /**
     * [alias] as apps see it: `Voice` named [name] in [tag] (BCP-47, the
     * alias's one language). [languages]: what it counts for in language
     * negotiation: [tag] and, for a screen-reader grace user's Siwis alias,
     * every language she reads (#267); nothing for a cloud alias that is no
     * primary, which reads only for apps that pick it (a cloud voice is never
     * a fallback, #325), so its language isn't one a plain request is read in.
     */
    data class Listed(val alias: VoiceAlias, val tag: String, val languages: List<String>) {
        val name: String get() = alias.name
        val cloud: Boolean get() = PrimaryAliases.isCloud(alias)
    }

    /**
     * The aliases of [aliases] that can speak now: an on-device one whose
     * voice ([live]) is among [onPhone] (what system TTS may use:
     * [MarmaladeTtsService.advertisableVoices]), a cloud one whose provider
     * has a key ([keyed]) and whose language system TTS can name. On-device
     * first. Alias names are unique (Room's index), so a name is one alias.
     * [primaryIds]: the primaries' ids ([PrimaryAliases.ids]).
     */
    fun of(
        aliases: List<VoiceAlias>,
        primaryIds: Set<String>,
        languageOf: (VoiceAlias) -> String,
        onPhone: List<VoiceMeta>,
        live: (voiceId: String) -> String,
        keyed: (providerId: String) -> Boolean,
    ): List<Listed> {
        val (cloud, onDevice) = aliases.partition(PrimaryAliases::isCloud)
        val local = onDevice.mapNotNull { alias ->
            val voice = onPhone.firstOrNull { it.id == live(alias.voiceId) && it.engine != CloudApiVoiceCatalog.ENGINE }
                ?: return@mapNotNull null
            val language = languageOf(alias)
            // The voice's region when it is in the alias's language (en-GB); a grace Siwis alias is in its own.
            val tag = voice.languageCode.takeIf { TtsLocales.toIso2Language(it.substringBefore('-')) == language } ?: language
            Listed(alias, tag, (listOf(tag) + ScreenReaderGrace.languagesOf(voice)).distinct())
        }
        val online = cloud.mapNotNull { alias ->
            val provider = CloudApiVoiceCatalog.parseVoiceId(alias.voiceId)?.providerId ?: return@mapNotNull null
            val language = languageOf(alias).takeIf { TtsLocales.toIso2Language(it) != null && keyed(provider) }
                ?: return@mapNotNull null
            Listed(alias, language, listOf(language).filter { alias.id in primaryIds })
        }
        return local + online
    }

    /**
     * The languages [listed] makes available, for [CheckVoiceDataActivity]'s
     * report: theirs, and English with any on-device alias listed, the
     * baseline [TtsLocales.availability] gives the service's answers, so both
     * agree (q24, decided 2026-12-06: English is available only with an
     * on-device alias listed or an English alias of its own).
     */
    fun languages(listed: List<Listed>): List<String> =
        (listed.flatMap { it.languages } + listOfNotNull(BASELINE_TAG.takeIf { listed.any { !it.cloud } })).distinct()

    /** English as the baseline is US English: en-US is a country match ([TtsLocales.availability]). */
    private const val BASELINE_TAG = "en-US"
}
