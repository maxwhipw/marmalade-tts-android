package app.marmalade.tts.lang

import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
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
//     the main alias (PrimaryAliases.main), if on-device; else the first
//       on-device alias in the list (primaries first), else an installed
//       on-device voice, else the default voice (an error if not on disk)
//
//   Privacy rule (Max, 2026-09-28): the auto-pick NEVER picks a cloud voice.
//   Sending the text to a provider happens only when the user made that cloud
//   alias the language's primary: a cloud voice is never a fallback (Max,
//   2026-12-03, #325), so a cloud main alias doesn't take a language nobody
//   speaks. Callers:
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

        /** Nothing installed speaks it: the main alias, or an on-device voice when that is a cloud one. */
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
        return VoiceDecision(nobodySpeaks(primaries, pickable), language, VoiceDecision.Reason.NoVoiceForLanguage)
    }

    /**
     * Who reads a language nothing here speaks: the main alias, never a cloud
     * one (Max 2026-12-03, #325: a cloud voice is never a fallback); then the
     * first on-device alias whose voice is on disk, then an installed
     * on-device voice, then the default voice, which fails if it isn't on disk.
     */
    private fun nobodySpeaks(primaries: PrimaryAliases, pickable: List<VoiceMeta>): VoiceChoice {
        val main = primaries.main
        if (main == null || !PrimaryAliases.isCloud(main)) return VoiceChoice.Primary
        primaries.ordered.firstOrNull { alias -> !PrimaryAliases.isCloud(alias) && pickable.any { it.id == alias.voiceId } }?.let { alias ->
            return VoiceChoice.Alias(aliasId = alias.id, voiceId = alias.voiceId, engine = alias.engine, speed = alias.speed)
        }
        val voice = installedVoiceFor(TtsLocales.BASELINE_LANGUAGE, pickable) ?: pickable.firstOrNull { it.engine != CloudApiVoiceCatalog.ENGINE }
        return VoiceChoice.Installed(voice?.id ?: PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, voice?.engine ?: PocketVoiceCatalog.ENGINE)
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
