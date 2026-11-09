package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import kotlinx.coroutines.flow.first

/**
 * [voiceId] (`engine:key`) moved onto its engine's replacement in [retired]
 * (retired engine → replacement, same voice keys), or null when its engine
 * isn't retired.
 */
internal fun retiredVoiceReplacement(voiceId: String, retired: Map<String, String>): String? {
    val engine = voiceId.substringBefore(':', missingDelimiterValue = "")
    val target = retired[engine] ?: return null
    return target + voiceId.substring(engine.length)
}

/**
 * Move everything that points at a retired engine onto its replacement
 * (issue #13 "E": the debug build's `kokoro-stream-dev` became
 * KokoroDirect's own render, and a test phone's primary alias and default
 * voice pointed at it). Aliases move with [VoiceAliasDao.repointEngine],
 * as Kitten Mini's did, and keep their ids, so the primary alias, per-app
 * routes and fallback pointers follow them; the default voice moves
 * the same way; the retired engine's voice rows go, so nothing offers a
 * voice no engine can speak. Idempotent (a second run finds nothing to
 * move) and a no-op for an empty [retired], which the release build always
 * passes.
 */
internal suspend fun migrateRetiredEngines(
    retired: Map<String, String>,
    aliases: VoiceAliasDao,
    voices: VoiceMetaDao,
    settings: SettingsRepository,
) {
    if (retired.isEmpty()) return
    for ((engine, replacement) in retired) aliases.repointEngine(engine, replacement)
    retiredVoiceReplacement(settings.defaultVoiceId.first(), retired)?.let { settings.setDefaultVoiceId(it) }
    for (engine in retired.keys) voices.deleteByEngine(engine)
}

/**
 * Every catalog's retired voices (retired id → replacement id): what
 * [migrateRetiredVoices] applies at start, and what system TTS speaks a
 * request naming a retired voice with (`MarmaladeTtsService`).
 */
internal val allRetiredVoices: Map<String, String> =
    PocketVoiceCatalog.retiredVoices + PocketDevVoiceCatalog.retiredVoices +
        PocketLanguages.all.fold(emptyMap<String, String>()) { acc, language -> acc + language.retiredVoices } +
        KokoroDirectVoiceCatalog.retiredVoices + VitsVoiceCatalog.retiredVoices

/**
 * [retired] with each Pocket replacement this install can't speak swapped for
 * its engine's default voice (#160). An older English Pocket download (v21)
 * has no Mary, and the engine speaks a missing voice as Alba (#44), so a VCTK
 * alias would sit on Mary while speaking Alba and the moves record would name
 * the wrong voice; this way the alias, the record and the sound all say Alba.
 * [canSpeak] is true for a voice id whose files the install has, or whose
 * engine isn't installed at all (the catalog mapping stands: a fresh install
 * is current). Other engines' entries pass through.
 */
internal fun pocketRetirementsOnDisk(
    retired: Map<String, String>,
    canSpeak: (voiceId: String) -> Boolean,
): Map<String, String> = retired.mapValues { (_, to) ->
    val engine = to.substringBefore(':')
    val pocket = PocketLanguages.isPocket(engine) || engine == PocketDevVoiceCatalog.ENGINE
    if (!pocket || canSpeak(to)) to else "$engine:${PocketVoiceFiles.DEFAULT_KEY}"
}

/**
 * Move everything that points at a retired voice onto its replacement
 * (retired voice id → replacement voice id, same engine), the voice-level
 * twin of [migrateRetiredEngines] (issue #19: Pocket's `marius` dropped for
 * quality, replaced by `alba`). Aliases move with
 * [VoiceAliasDao.repointVoice] and keep their ids, so the primary alias,
 * per-app routes and fallback pointers follow them; the default voice moves
 * the same way; the retired voice rows go, so nothing offers them. What
 * moved is added to [SettingsRepository.retiredVoiceMoves] for a one-time
 * notice (#160).
 * Idempotent (a second run finds nothing to move) and a no-op for an empty
 * [retired].
 */
internal suspend fun migrateRetiredVoices(
    retired: Map<String, String>,
    aliases: VoiceAliasDao,
    voices: VoiceMetaDao,
    settings: SettingsRepository,
) {
    if (retired.isEmpty()) return
    val defaultVoice = settings.defaultVoiceId.first()
    val moved = aliases.getAll().first().mapNotNull { alias ->
        retired[alias.voiceId]?.let { RetiredVoiceMove(alias.name, alias.voiceId, it) }
    } + listOfNotNull(retired[defaultVoice]?.let { RetiredVoiceMove(aliasName = null, from = defaultVoice, to = it) })
    // Recorded before anything moves: a start cut short after the moves would
    // lose the record for good (the next start finds nothing to move), while
    // one cut short before them only records the same moves again, which
    // addRetiredVoiceMoves drops.
    settings.addRetiredVoiceMoves(moved)
    for ((from, to) in retired) aliases.repointVoice(from, to)
    retired[defaultVoice]?.let { settings.setDefaultVoiceId(it) }
    for (from in retired.keys) voices.deleteById(from)
}

/**
 * One thing start-up moved off a retired voice: the alias named
 * [aliasName], or the default voice when that is null, went from voice id
 * [from] to [to].
 */
data class RetiredVoiceMove(val aliasName: String?, val from: String, val to: String) {
    internal companion object {
        // Control characters no alias name or voice id contains: one record
        // per move, three fields each (an empty name is the default voice).
        private const val RECORD = '\u001E'
        private const val FIELD = '\u001F'

        fun encode(moves: List<RetiredVoiceMove>): String =
            moves.joinToString(RECORD.toString()) { move ->
                listOf(move.aliasName.orEmpty(), move.from, move.to).joinToString(FIELD.toString())
            }

        fun decode(stored: String?): List<RetiredVoiceMove> =
            stored.orEmpty().split(RECORD).mapNotNull { record ->
                val fields = record.split(FIELD)
                if (fields.size != 3) return@mapNotNull null
                RetiredVoiceMove(fields[0].ifEmpty { null }, fields[1], fields[2])
            }
    }
}
