package app.marmalade.tts.lang

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.service.TtsLocales

// -----------------------------------------------------------------------------
//   Which voice reads a text in its own language (Max, 2026-09-28)
// -----------------------------------------------------------------------------
//
//   The reader and plain-text shares normally speak in the primary alias. That
//   alias's voice may not speak the text's language, though: an English
//   voice handed Chinese phonemizes it as Chinese but speaks it with the
//   English speaker. So once per article (reader; again when the primary alias
//   changes, #66) or per shared text (share):
//
//     text language (LanguageRoute: unclear text is the primary's own
//       │   language when that is one non-English language, else the
//       │   system locale's, #134)
//       ▼
//     primary alias's voice speaks it?      → primary alias
//       ▼ no
//     another on-device alias whose voice  → that alias (createdAt order —
//       │ speaks it?                          the alias list's own order)
//       ▼ none
//     an installed, released, on-device     → that voice, dry, at 1.0x
//       │ voice of that language?             (the language's Pocket first,
//       │                                    catalog order —
//       │                                    TtsLocales.defaultVoiceFor)
//       ▼ none
//     primary alias (the old behaviour)
//
//   "Speaks it" is the voice's own VoiceMeta.languageCode, compared on the
//   language subtag only (en-US and en-GB are both English). A multilingual
//   cloud voice (OpenAI-style, stored as en-US for want of a language) has no
//   one language: as the primary it is always kept (spokenLanguage).
//
//   Privacy rule (Max, 2026-09-28): the auto-pick NEVER picks a cloud voice —
//   neither an installed cloud voice nor another alias that uses one. Sending
//   the text to a provider happens only when the user made that cloud alias
//   their primary. Callers: reader/LanguageAwareReaderVoicePicker and
//   MarmaladeSynthService's share route, both through LanguageVoiceSelector.
//   System TTS (MarmaladeTtsService) decides per utterance and only for an
//   auto-detect alias, with the same two steps after its voice: the user's
//   own alias first (aliasSpeaking, #314), then an installed voice
//   (installedVoiceFor), so German on an English alias reaches the user's
//   German alias, else an installed German voice (#60). Its stand-in for an
//   alias that can't speak (#302E) tries the user's alias of the request's
//   language before an engine's default voice too.
// -----------------------------------------------------------------------------

/** The voice a text is spoken in. */
sealed interface VoiceChoice {

    /** The primary alias, resolved by the service exactly as before. */
    data object Primary : VoiceChoice

    /** Another of the user's aliases: its voice, effect and language, at its speed. */
    data class Alias(
        val aliasId: String,
        val voiceId: String,
        val engine: String,
        val speed: Float,
    ) : VoiceChoice

    /** An installed voice no alias uses; spoken dry, at 1.0x. */
    data class Installed(val voiceId: String, val engine: String) : VoiceChoice
}

/** A choice plus why it was made, for the one log line per text. */
data class VoiceDecision(
    val voice: VoiceChoice,
    /** The text's language (ISO-639-1). */
    val language: String,
    val reason: Reason,
) {
    enum class Reason {
        /**
         * The primary route's voice language is unknown: it has no catalog
         * row, or it is a multilingual cloud voice with no one language.
         */
        PrimaryVoiceUnknown,

        /** The primary alias's voice speaks the language. */
        PrimarySupports,

        /** Another alias's voice speaks it. */
        OtherAlias,

        /** An installed voice speaks it; no alias does. */
        InstalledVoice,

        /** Nothing installed speaks it — keep the primary, as before. */
        NoVoiceForLanguage,
    }
}

object VoiceForLanguage {

    /** The language subtag of a BCP-47 tag or bare code, lowercased: `en-GB` → `en`. */
    fun languageOf(tag: String?): String? =
        tag?.trim()?.split('-', '_')?.firstOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * The language [voice] speaks, as a VoiceMeta.languageCode, or null when
     * it has no one language — a multilingual cloud voice, whose stored
     * `en-US` is a placeholder ([CloudApiVoiceCatalog.hasKnownLanguage]).
     */
    fun spokenLanguage(voice: VoiceMeta): String? =
        if (voice.engine == CloudApiVoiceCatalog.ENGINE && !CloudApiVoiceCatalog.hasKnownLanguage(voice.id)) {
            null
        } else {
            voice.languageCode
        }

    /** True when [voiceLanguage] (a VoiceMeta.languageCode) is [language], region ignored. */
    fun speaks(voiceLanguage: String?, language: String): Boolean =
        languageOf(voiceLanguage) == languageOf(language)

    /**
     * The voice to speak in, given:
     *
     * @param language     the text's language ([LanguageRoute]).
     * @param primary      the primary alias, or null when none is set.
     * @param primaryVoice the catalog row for the voice the primary route
     *                     speaks with — the primary alias's voice, or the
     *                     service's default voice when there is no primary.
     *                     Null when there is no such row.
     * @param aliases      every alias, in the alias list's order.
     * @param pickable     the voices a user could pick right now
     *                     ([app.marmalade.tts.data.pickableVoices]): on disk,
     *                     released, developer-gated.
     *
     * Never moves the text TO a cloud voice — not another alias's, not an
     * installed one: text goes to a provider only when a cloud alias is the
     * user's own primary, which this keeps like any other primary.
     */
    fun choose(
        language: String,
        primary: VoiceAlias?,
        primaryVoice: VoiceMeta?,
        aliases: List<VoiceAlias>,
        pickable: List<VoiceMeta>,
    ): VoiceDecision {
        fun keep(reason: VoiceDecision.Reason) = VoiceDecision(VoiceChoice.Primary, language, reason)

        val primaryLanguage = primaryVoice?.let(::spokenLanguage)
            ?: return keep(VoiceDecision.Reason.PrimaryVoiceUnknown)
        if (speaks(primaryLanguage, language)) {
            return keep(VoiceDecision.Reason.PrimarySupports)
        }

        // Cloud voices are excluded here and below: see the privacy rule above.
        val onDevice = pickable.filter { it.engine != CloudApiVoiceCatalog.ENGINE }
        aliasSpeaking(language, aliases.filter { it.id != primary?.id }, onDevice)?.let { alias ->
            return VoiceDecision(
                voice = VoiceChoice.Alias(
                    aliasId = alias.id,
                    voiceId = alias.voiceId,
                    engine = alias.engine,
                    speed = alias.speed,
                ),
                language = language,
                reason = VoiceDecision.Reason.OtherAlias,
            )
        }

        installedVoiceFor(language, onDevice, TtsLocales.pocketVoiceKeyOf(primaryVoice.id))?.let { voice ->
            return VoiceDecision(
                voice = VoiceChoice.Installed(voiceId = voice.id, engine = voice.engine),
                language = language,
                reason = VoiceDecision.Reason.InstalledVoice,
            )
        }
        return keep(VoiceDecision.Reason.NoVoiceForLanguage)
    }

    /**
     * The first of [aliases] (the alias list's order) whose voice is one of
     * [voices], is on-device, speaks [language] (ISO-639-1) and [works], or
     * null. Never a cloud alias (the privacy rule above). One rule for
     * [choose] (the reader, shares) and system TTS's auto-detect reroute and
     * stand-in (#314), which pass `works` = the voice can speak here.
     */
    fun aliasSpeaking(
        language: String,
        aliases: List<VoiceAlias>,
        voices: List<VoiceMeta>,
        works: (VoiceAlias) -> Boolean = { true },
    ): VoiceAlias? {
        val onDevice = voices.filter { it.engine != CloudApiVoiceCatalog.ENGINE }.associateBy { it.id }
        return aliases.firstOrNull { alias ->
            onDevice[alias.voiceId]?.let { speaks(spokenLanguage(it), language) } == true && works(alias)
        }
    }

    /**
     * The on-device voice among [voices] that speaks [language], or null:
     * the language's Pocket engine (in [preferVoiceKey], the voice the user
     * is on, when they are on a Pocket voice) first, then catalog order ([TtsLocales.defaultVoiceFor]). Region is deliberately not asked
     * for: detection knows the language, not the country. Never a cloud voice
     * (the privacy rule above).
     */
    fun installedVoiceFor(language: String, voices: List<VoiceMeta>, preferVoiceKey: String? = null): VoiceMeta? =
        TtsLocales.defaultVoiceFor(language, null, voices.filter { it.engine != CloudApiVoiceCatalog.ENGINE }, preferVoiceKey)

    /**
     * The one log line for [decision] about a [subject] (`article`, `share`),
     * e.g. `article lang=de primary=pocket-tts-en-v2026_04:alba unsupported ->
     * pocket-tts-de:thorsten (installed voice)`.
     */
    fun describe(subject: String, decision: VoiceDecision, primaryVoiceId: String?): String {
        val head = "$subject lang=${decision.language} primary=${primaryVoiceId ?: "none"}"
        return head + when (val voice = decision.voice) {
            is VoiceChoice.Alias -> " unsupported -> ${voice.voiceId} (alias ${voice.aliasId})"
            is VoiceChoice.Installed -> " unsupported -> ${voice.voiceId} (installed voice)"
            VoiceChoice.Primary -> when (decision.reason) {
                VoiceDecision.Reason.PrimaryVoiceUnknown -> " voice language unknown -> primary"
                VoiceDecision.Reason.NoVoiceForLanguage ->
                    " unsupported, no installed voice speaks it -> primary"
                else -> " supported -> primary"
            }
        }
    }
}
