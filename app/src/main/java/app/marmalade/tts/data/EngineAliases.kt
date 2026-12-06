package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import java.util.Locale

/**
 * One alias per downloaded engine (#357, Max 2026-12-06, q22, as revised the
 * same day): no alias is locked; "whenever an installed engine ends up with
 * no alias (its last alias deleted, or switched to another engine's or a
 * cloud voice), the app automatically recreates a default alias for that
 * engine", and "aliases that have their engine removed are left with no
 * voice, and users can delete the alias or update the voice".
 *
 * The rule, computed from what is on the phone now, with nothing stored:
 *  - An engine's **slot** is what is downloaded as one unit: a Pocket engine
 *    (or Small Pocket, or a screen-reader grace engine), or for VITS one voice
 *    pack (one language each, as every alias is). A slot **counts** while a
 *    voice of it can speak ([emptyVoiceOf] is null): downloaded, not of a
 *    hidden language, and for a grace engine while its voice is kept.
 *  - Every counting slot has at least one alias whose voice works on it
 *    ([missing] says which slots need one; [EngineAliasRepository.ensure]
 *    makes it). An alias is on the slot of the voice that actually speaks
 *    ([liveVoiceId]): a retired voice's replacement, a grace user's Kokoro
 *    voice kept as Siwis. Siwis, who stands in for Kokoro voices of several
 *    languages, has a slot per language she still answers for
 *    ([ScreenReaderGrace.siwisOpenLanguages]), as each alias has one
 *    language.
 *  - Any alias can be deleted or given any voice; a slot left with none gets
 *    a fresh one at once ([EngineAliasUpkeep]). A slot that stops counting
 *    (its engine uninstalled) gets none, and its aliases stay, with no voice.
 *    This replaced 1.x's "the last alias can't be deleted", so a cloud-only
 *    app may end up with none.
 */
object EngineAliases {

    /**
     * The slot of on-device voice [liveVoiceId] (a live id, [liveVoiceId]):
     * its engine, or `<engine>/<pack>` for a VITS voice. Null for a cloud
     * voice, which no slot holds, and for an id with no engine.
     */
    fun slotOf(liveVoiceId: String): String? {
        if (CloudApiVoiceCatalog.parseVoiceId(liveVoiceId) != null) return null
        val engine = liveVoiceId.substringBefore(':', missingDelimiterValue = "").ifEmpty { return null }
        return VitsVoiceCatalog.packIdOf(liveVoiceId)?.let { "$engine/$it" } ?: engine
    }

    /**
     * The slot [alias] counts on, or null when it counts on none (its voice
     * can't speak here, or it is a cloud alias): that of the voice that
     * speaks for it ([live], [liveVoiceId]). [works] is asked with the
     * alias's own voice id, as [emptyVoiceOf] judges the live one itself.
     */
    fun aliasSlot(alias: VoiceAlias, live: (String) -> String, works: (String) -> Boolean): String? =
        if (works(alias.voiceId)) slotOf(live(alias.voiceId)) else null

    /**
     * The voices to make an alias of: of [voices] (on-device voices that
     * speak here, best first, each on slot [voiceSlot]), the first of each
     * slot that no alias of [aliases] counts on ([aliasSlot]).
     */
    fun missing(
        voices: List<VoiceMeta>,
        voiceSlot: (VoiceMeta) -> String?,
        aliases: List<VoiceAlias>,
        aliasSlot: (VoiceAlias) -> String?,
    ): List<VoiceMeta> {
        val covered = aliases.mapNotNullTo(HashSet(), aliasSlot)
        return voices.mapNotNull { voice -> voiceSlot(voice)?.let { it to voice } }
            .distinctBy { it.first }
            .filter { it.first !in covered }
            .map { it.second }
    }

    /**
     * Of [aliases], each that is the only one counting on its slot
     * ([aliasSlot]), with that slot: deleting it, or giving it another
     * engine's voice, leaves the engine none, so a fresh alias is made in its
     * place. The delete confirmation says so (Max 2026-12-06).
     */
    fun soleOnSlot(aliases: List<VoiceAlias>, aliasSlot: (VoiceAlias) -> String?): Map<String, String> =
        aliases.mapNotNull { alias -> aliasSlot(alias)?.let { alias.id to it } }
            .groupBy({ it.second }, { it.first })
            .filterValues { it.size == 1 }
            .entries.associate { (slot, ids) -> ids.single() to slot }

    /**
     * The name the app shows for [slot]'s engine, as the "isn't on this
     * phone" note names it: a VITS pack's, else the engine's ("Pocket TTS",
     * "Pocket TTS Japanese"), a grace engine's included.
     */
    fun slotName(slot: String): String {
        val engine = slot.substringBefore('/')
        val pack = if (engine == VitsVoiceCatalog.ENGINE) slot.substringAfter('/', "").ifEmpty { null } else null
        return pack?.let { VoicePackCatalog.byId(it)?.displayName }
            ?: EngineCatalog.byName(engine)?.displayName
            ?: ScreenReaderGrace.engineDisplayName(engine)
            ?: engine
    }

    /**
     * The order voices are offered in, best first, for [languages] (the
     * user's, first first): voices in their languages before others, each
     * language's region first (a British phone hears British voices first),
     * then the catalog's `sortOrder` and name. The setup's voice step lists
     * by it, and an engine's automatic alias takes its first voice, so the
     * two agree.
     */
    fun voiceOrder(languages: List<Locale>): Comparator<VoiceMeta> {
        val rank = { v: VoiceMeta -> languages.indexOfFirst { speaksLanguageOf(v, it) }.let { if (it < 0) languages.size else it } }
        return compareBy(rank)
            .thenByDescending { v -> languages.getOrNull(rank(v))?.let { sameRegionAs(v, it) } == true }
            .thenBy { it.sortOrder }
            .thenBy { it.displayName }
    }

    /** Whether [voice] speaks [language]'s language. */
    fun speaksLanguageOf(voice: VoiceMeta, language: Locale): Boolean =
        Locale.forLanguageTag(voice.languageCode).language.equals(language.language, ignoreCase = true)

    private fun sameRegionAs(voice: VoiceMeta, phone: Locale): Boolean =
        phone.country.isNotEmpty() &&
            speaksLanguageOf(voice, phone) &&
            Locale.forLanguageTag(voice.languageCode).country.equals(phone.country, ignoreCase = true)

    /**
     * [aliasNameFor] [voice], with " 2", " 3" … when an alias in [taken]
     * already has it (alias names are unique), the name cut to fit.
     */
    fun uniqueName(voice: VoiceMeta, taken: Set<String>): String {
        val name = aliasNameFor(voice)
        if (name !in taken) return name
        return generateSequence(2) { it + 1 }
            .map { n -> name.take(VoiceAlias.MAX_NAME_LENGTH - " $n".length).trimEnd() + " $n" }
            .first { it !in taken }
    }
}

/**
 * An alias named after its voice (Max, #87 lab): "Alba", not "default".
 * Alias names allow letters, digits, spaces, `-`, `_` and `'`
 * ([VoiceAlias.isValidName]), so anything else is dropped: "Jenny (Dioco)"
 * becomes "Jenny Dioco". spokenName already drops a leading flag emoji.
 */
internal fun aliasNameFor(voice: VoiceMeta): String {
    val kept = voice.spokenName
        .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' || it == '\'' }
        .replace(Regex(" +"), " ")
        .trim()
        .take(VoiceAlias.MAX_NAME_LENGTH)
        .trim()
    return kept.ifEmpty { "default" }
}

/** What the Aliases page needs of [EngineAliasRepository] (#357). */
interface EngineAliasUpkeep {
    /** Give each downloaded engine left with no alias a fresh one ([EngineAliasRepository.ensure]): run after a delete and a save. */
    suspend fun ensure()

    /** Of [aliases], each that is its downloaded engine's last, with that engine's name ([EngineAliases.soleOnSlot]). */
    fun lastOnEngine(aliases: List<VoiceAlias>): Map<String, String>

    companion object {
        /** Nothing to keep up: no fresh aliases, no alias last on its engine (tests). */
        val NONE = object : EngineAliasUpkeep {
            override suspend fun ensure() {}
            override fun lastOnEngine(aliases: List<VoiceAlias>) = emptyMap<String, String>()
        }
    }
}
