package app.marmalade.tts.lang

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.service.TtsLocales

// -----------------------------------------------------------------------------
//   Which voice reads a text in its own language (Max, 2026-09-28)
// -----------------------------------------------------------------------------
//
//   Once per article (reader; again when a primary alias changes, #66) or per
//   shared text (share), the text's language decides who reads it (#319):
//
//     text language (LanguageRoute: unclear text is the phone's language,
//       │   or the main alias's where no primary speaks the phone's, #134)
//       ▼
//     that language's primary alias?        → it (a cloud one only because the
//       ▼ none                                user made it primary)
//     an installed, released, on-device     → that voice, dry, at 1.0x
//       │ voice of that language?             (the language's Pocket first,
//       │                                    catalog order —
//       │                                    TtsLocales.defaultVoiceFor)
//       ▼ none
//     the main alias (PrimaryAliases.main)
//
//   Privacy rule (Max, 2026-09-28): the auto-pick NEVER picks a cloud voice.
//   Sending the text to a provider happens only when the user made that cloud
//   alias the language's primary, or it is the main alias. Callers:
//   reader/LanguageAwareReaderVoicePicker and MarmaladeSynthService's share
//   route, both through LanguageVoiceSelector. System TTS decides per request
//   (service/SpeakerResolver.kt).
// -----------------------------------------------------------------------------

/** The voice a text is spoken in. */
sealed interface VoiceChoice {

    /** The main alias ([app.marmalade.tts.data.PrimaryAliases.main]), resolved when it speaks. */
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
        /** The language's primary alias. */
        LanguagePrimary,

        /** An installed voice speaks it; no alias does. */
        InstalledVoice,

        /** Nothing installed speaks it: the main alias. */
        NoVoiceForLanguage,
    }
}

object VoiceForLanguage {

    /** The language subtag of a BCP-47 tag or bare code, lowercased: `en-GB` → `en`. */
    fun languageOf(tag: String?): String? =
        tag?.trim()?.split('-', '_')?.firstOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * The voice for a text in [language], given the [primaries] and the
     * [pickable] voices ([app.marmalade.tts.data.pickableVoices]: on disk,
     * released, developer-gated). See the file comment.
     */
    fun choose(language: String, primaries: PrimaryAliases, pickable: List<VoiceMeta>): VoiceDecision {
        val main = primaries.main
        val primary = primaries.byLanguage[language]
        // One whose voice isn't on disk can't speak it; the main alias is the last resort either way.
        val speaks = primary != null &&
            (primary.id == main?.id || PrimaryAliases.isCloud(primary) || pickable.any { it.id == primary.voiceId })
        primary?.takeIf { speaks }?.let { alias ->
            val voice = if (alias.id == main?.id) VoiceChoice.Primary
            else VoiceChoice.Alias(aliasId = alias.id, voiceId = alias.voiceId, engine = alias.engine, speed = alias.speed)
            return VoiceDecision(voice, language, VoiceDecision.Reason.LanguagePrimary)
        }
        installedVoiceFor(language, pickable, TtsLocales.pocketVoiceKeyOf(main?.voiceId))?.let { voice ->
            return VoiceDecision(VoiceChoice.Installed(voice.id, voice.engine), language, VoiceDecision.Reason.InstalledVoice)
        }
        return VoiceDecision(VoiceChoice.Primary, language, VoiceDecision.Reason.NoVoiceForLanguage)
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
     * e.g. `article lang=de main=pocket-tts-en-v2026_04:alba ->
     * pocket-tts-de:thorsten (installed voice)`.
     */
    fun describe(subject: String, decision: VoiceDecision, mainVoiceId: String?): String =
        "$subject lang=${decision.language} main=${mainVoiceId ?: "none"} -> " + when (val voice = decision.voice) {
            is VoiceChoice.Alias -> "${voice.voiceId} (alias ${voice.aliasId})"
            is VoiceChoice.Installed -> "${voice.voiceId} (installed voice)"
            VoiceChoice.Primary ->
                if (decision.reason == VoiceDecision.Reason.LanguagePrimary) "main" else "main (no installed voice speaks it)"
        }
}
