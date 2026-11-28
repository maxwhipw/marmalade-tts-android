package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog

/**
 * What the one-time "voices changed" card says (#170): the user's voices that
 * start-up moved off a retired voice ([RetiredVoiceMove], #160) and still use
 * the replacement, plus any engine a replacement needs that isn't installed.
 */
data class VoiceChangeNotice(
    val lines: List<VoiceChangeLine>,
    val downloads: List<VoiceChangeDownload>,
    val reasons: Set<VoiceChangeReason> = setOf(VoiceChangeReason.REMOVED),
)

/** Why the card's voices moved, which picks its title and body. */
enum class VoiceChangeReason {
    /**
     * The voice was retired everywhere (#160: made from people who never
     * agreed). Also, for now, a voice an engine stopped offering because it
     * isn't that engine's language (#259: English Pocket's Rita): Max chose
     * this wording for it until he reviews the card's copy (2026-11-23).
     */
    REMOVED,

    /**
     * The voice's engine left the app (#235): Kitten, and the VITS packs that
     * needed espeak (Jenny (Dioco), the developer-only test packs). Not a
     * consent removal, so the card must not say it was one.
     */
    ENGINE,
}

/** Whether [voiceId] belonged to an engine #235 removed ([VoiceChangeReason.ENGINE]). */
internal fun leftWithItsEngine(voiceId: String): Boolean =
    engineOf(voiceId) in RetiredKitten.ENGINES || VitsVoiceCatalog.packIdOf(voiceId) in VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS

/**
 * One moved voice: the alias [aliasId] / [aliasName], or the default voice
 * when both are null, now speaks as [voiceName] ([voiceId]). When that is a
 * fallback until an engine is downloaded (#171: Javert until Pocket's newer
 * download brings Ramone), [intendedVoiceName] and [intendedEngineName] name what it
 * moves on to; null otherwise. For a voice in a VITS pack, [intendedInPack] is
 * set and [intendedEngineName] is the pack's name, often the voice's own
 * (Chaowen's pack is "Chaowen (Chinese)"), so the card says "its voice pack".
 */
data class VoiceChangeLine(
    val aliasId: String?,
    val aliasName: String?,
    val voiceId: String,
    val voiceName: String,
    val intendedVoiceName: String? = null,
    val intendedEngineName: String? = null,
    val intendedInPack: Boolean = false,
)

/**
 * An engine some [VoiceChangeLine]s need that this phone doesn't have
 * ([sizeBytes], shown before the download starts): [voiceCount] of them
 * can't speak until it's downloaded, or, when [speaksMeanwhile], all of them
 * speak with a fallback until then and move on to it after. For a VITS voice
 * it is the voice's pack ([packId]; [engineName] and [sizeBytes] are the
 * pack's): the VITS engine is only its packs, and one doesn't bring another.
 */
data class VoiceChangeDownload(
    val engine: String,
    val engineName: String,
    val sizeBytes: Long,
    val voiceCount: Int,
    val speaksMeanwhile: Boolean = false,
    val packId: String? = null,
) {
    /** What [voiceChangeDownloadKey] calls it: the pack id, else the engine name. */
    val key: String get() = packId ?: engine
}

/**
 * What [voiceId] needs on disk to speak, as the card downloads it: its voice
 * pack's id for a VITS voice (#173: Chaowen needs its pack even when the
 * engine's English pack is installed), else its engine's name.
 */
internal fun voiceChangeDownloadKey(voiceId: String): String =
    VitsVoiceCatalog.packIdOf(voiceId)?.takeIf { VoicePackCatalog.byId(it) != null } ?: engineOf(voiceId)

/**
 * The card for [moves], or null when nothing in it still applies. A move
 * stays on the card while its alias (by name) still uses the replacement, so
 * one the user has since changed, or an alias since deleted, drops off. The
 * default voice gets its own line only when no alias line names the same
 * replacement: Speak sets the default voice to the alias it applies, so the
 * two moves are usually one change.
 *
 * [installed] answers for a [voiceChangeDownloadKey]: an engine, or a VITS
 * voice's pack. A move whose replacement is on another engine and missing (the
 * "Pocket takes over" case) adds that download. One that stayed on its own
 * engine never does, even when that engine is missing: the user removed it,
 * and the voice wasn't speaking before either. A move that landed on a
 * fallback ([RetiredVoiceMove.intended], #171) asks for its intended voice's
 * download instead, when that is missing; the line names both voices. An
 * intended voice whose engine is installed but lacks that voice (an old
 * Pocket without Kathleen) asks for nothing: only a pack is a separate download.
 * Once the download is installed, start-up or the install itself moves the
 * voice on and rewrites the record.
 *
 * A hidden language's voice ([HiddenLanguages], #264) is never named or
 * offered: start-up moves nothing onto one, and a move a test build recorded
 * onto one is left off (as its intended voice, the line reads as a plain move).
 */
internal fun voiceChangeNotice(
    recorded: List<RetiredVoiceMove>,
    aliases: List<VoiceAlias>,
    defaultVoiceId: String,
    voiceName: (voiceId: String) -> String?,
    installed: (downloadKey: String) -> Boolean,
): VoiceChangeNotice? {
    val moves = recorded.filter { !HiddenLanguages.hidesVoice(it.to) }
        .map { move -> if (move.intended?.let(HiddenLanguages::hidesVoice) == true) move.copy(intended = null) else move }
    fun name(voiceId: String) = voiceName(voiceId) ?: voiceId.substringAfter(':')
    /** The download [voiceId] still needs, or null. */
    fun missing(voiceId: String): String? = voiceChangeDownloadKey(voiceId).takeIf { !installed(it) }
    /** The intended voice still to download for [move], or null. */
    fun waitingOn(move: RetiredVoiceMove): String? = move.intended?.takeIf { missing(it) != null }
    fun line(alias: VoiceAlias?, move: RetiredVoiceMove): VoiceChangeLine {
        val intended = waitingOn(move)
        return VoiceChangeLine(
            aliasId = alias?.id,
            aliasName = alias?.name,
            voiceId = move.to,
            voiceName = name(move.to),
            intendedVoiceName = intended?.let(::name),
            intendedEngineName = intended?.let { downloadName(voiceChangeDownloadKey(it)) },
            intendedInPack = intended?.let { VoicePackCatalog.byId(voiceChangeDownloadKey(it)) != null } == true,
        )
    }
    val aliasMoves = moves.filter { it.aliasName != null }.mapNotNull { move ->
        val alias = aliases.firstOrNull { it.name == move.aliasName && it.voiceId == move.to }
        alias?.let { move to line(it, move) }
    }.distinctBy { (_, line) -> line.aliasId }
    val defaultMove = moves.lastOrNull { it.aliasName == null && it.to == defaultVoiceId }
        ?.takeIf { move -> aliasMoves.none { (_, line) -> line.voiceId == move.to } }
    val shown = aliasMoves + listOfNotNull(defaultMove?.let { it to line(null, it) })
    if (shown.isEmpty()) return null

    /** The download [move] needs, or null. */
    fun needs(move: RetiredVoiceMove): String? = waitingOn(move)?.let(::voiceChangeDownloadKey)
        ?: move.to.takeIf { engineOf(it) != engineOf(move.from) }?.let(::missing)
    val downloads = shown
        .mapNotNull { (move, _) -> needs(move)?.let { it to move } }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (key, needing) ->
            val speaksMeanwhile = needing.all { waitingOn(it) != null }
            VoicePackCatalog.byId(key)?.let { pack ->
                VoiceChangeDownload(
                    pack.engine, pack.displayName, pack.archive.sizeBytes, needing.size,
                    speaksMeanwhile = speaksMeanwhile, packId = pack.id,
                )
            } ?: EngineCatalog.byName(key)?.let { descriptor ->
                VoiceChangeDownload(
                    key, descriptor.displayName, descriptor.downloadSizeBytes, needing.size,
                    speaksMeanwhile = speaksMeanwhile,
                )
            }
        }
    val reasons = shown.mapTo(LinkedHashSet()) { (move, _) ->
        when {
            leftWithItsEngine(move.from) -> VoiceChangeReason.ENGINE
            else -> VoiceChangeReason.REMOVED
        }
    }
    return VoiceChangeNotice(shown.map { it.second }, downloads, reasons)
}

/** How the card names the [voiceChangeDownloadKey] [key]: the pack's or the engine's name. */
private fun downloadName(key: String): String =
    VoicePackCatalog.byId(key)?.displayName ?: EngineCatalog.byName(key)?.displayName ?: key

private fun engineOf(voiceId: String): String = voiceId.substringBefore(':')
