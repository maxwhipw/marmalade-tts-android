package app.marmalade.tts.ui.onboarding

import app.marmalade.tts.data.EngineAliases
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import java.util.Locale

// -----------------------------------------------------------------------------
// The voice step's list (#87, Max's concept A): the voices on the phone,
// grouped by engine, and the one picked before the user touches anything.
//
//   - The user's languages are the system's list, first first (#99).
//   - Within an engine: voices in the user's languages first, in the list's
//     order (each language's region first, so a British phone hears an
//     engine's British voices first), then the catalog's `sortOrder`:
//     Pocket's native speakers first, VITS by language. A full best-first
//     order for Pocket is Max's ear to set, not ours.
//   - Engines: the first one with a voice in the user's first language,
//     taking them in [engineOrder] (the recommended engines first); none →
//     the same for their next language, and so on; none at all → the first
//     engine. The rest follow in [engineOrder].
//   - The default voice is the first voice of the first group. Before #87 it
//     was each catalog's fixed DEFAULT_VOICE_ID, which ignored the phone's
//     language (a Spanish phone with Kokoro got US-English Bella) and
//     the catalogs' own order.
// -----------------------------------------------------------------------------

/** One engine's voices on the voice step, in the order they are listed. */
data class VoiceGroup(
    val engine: EngineDescriptor,
    val voices: List<VoiceMeta>,
    /** A recommended engine: its header carries the Recommended label. */
    val isRecommended: Boolean,
)

/**
 * Group the pickable [voices] by engine for the voice step. Engines missing
 * from [engineOrder] or from the catalog are left out (onboarding offers
 * catalog engines only).
 */
internal fun firstVoiceGroups(
    voices: List<VoiceMeta>,
    engineOrder: List<String>,
    languages: List<Locale>,
    recommendedEngines: Set<String>,
): List<VoiceGroup> {
    val order = EngineAliases.voiceOrder(languages)
    val groups = engineOrder.distinct().mapNotNull { name ->
        val descriptor = EngineCatalog.byName(name) ?: return@mapNotNull null
        val own = voices.filter { it.engine == name }
        if (own.isEmpty()) return@mapNotNull null
        VoiceGroup(
            engine = descriptor,
            voices = own.sortedWith(order),
            isRecommended = name in recommendedEngines,
        )
    }
    val lead = languages.firstNotNullOfOrNull { language ->
        groups.firstOrNull { g -> g.voices.any { EngineAliases.speaksLanguageOf(it, language) } }
    } ?: groups.firstOrNull()
    return listOfNotNull(lead) + groups.filter { it !== lead }
}

/** The voice the step picks before the user does: the first of the first group. */
internal fun List<VoiceGroup>.defaultVoice(): VoiceMeta? = firstOrNull()?.voices?.firstOrNull()
