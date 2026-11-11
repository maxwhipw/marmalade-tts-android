package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineCatalog

/**
 * What the one-time "voices changed" card says (#170): the user's voices that
 * start-up moved off a retired voice ([RetiredVoiceMove], #160) and still use
 * the replacement, plus any engine a replacement needs that isn't installed.
 */
data class VoiceChangeNotice(
    val lines: List<VoiceChangeLine>,
    val downloads: List<VoiceChangeDownload>,
)

/**
 * One moved voice: the alias [aliasId] / [aliasName], or the default voice
 * when both are null, now speaks as [voiceName] ([voiceId]). When that is a
 * fallback until an engine is downloaded (#171: Kitten's Rosie until Pocket
 * brings Mary), [intendedVoiceName] and [intendedEngineName] name what it
 * moves on to; null otherwise.
 */
data class VoiceChangeLine(
    val aliasId: String?,
    val aliasName: String?,
    val voiceId: String,
    val voiceName: String,
    val intendedVoiceName: String? = null,
    val intendedEngineName: String? = null,
)

/**
 * An engine some [VoiceChangeLine]s need that this phone doesn't have
 * ([sizeBytes], shown before the download starts): [voiceCount] of them
 * can't speak until it's downloaded, or, when [speaksMeanwhile], all of them
 * speak with a fallback until then and move on to it after.
 */
data class VoiceChangeDownload(
    val engine: String,
    val engineName: String,
    val sizeBytes: Long,
    val voiceCount: Int,
    val speaksMeanwhile: Boolean = false,
)

/**
 * The card for [moves], or null when nothing in it still applies. A move
 * stays on the card while its alias (by name) still uses the replacement, so
 * one the user has since changed, or an alias since deleted, drops off. The
 * default voice gets its own line only when no alias line names the same
 * replacement: Speak sets the default voice to the alias it applies, so the
 * two moves are usually one change.
 *
 * A move whose replacement is on another engine that [installed] says is
 * missing (the "Pocket takes over" case) adds that engine to the downloads.
 * One that stayed on its own engine never does, even when that engine is
 * missing: the user removed it, and the voice wasn't speaking before either.
 * A move that landed on a fallback ([RetiredVoiceMove.intended], #171) asks
 * for its intended voice's engine instead, when that is missing; the line
 * names both voices. Once the engine is installed, start-up or the install
 * itself moves the voice on and rewrites the record.
 */
internal fun voiceChangeNotice(
    moves: List<RetiredVoiceMove>,
    aliases: List<VoiceAlias>,
    defaultVoiceId: String,
    voiceName: (voiceId: String) -> String?,
    installed: (engine: String) -> Boolean,
): VoiceChangeNotice? {
    fun name(voiceId: String) = voiceName(voiceId) ?: voiceId.substringAfter(':')
    /** The intended voice still to download for [move], or null. */
    fun waitingOn(move: RetiredVoiceMove): String? = move.intended?.takeIf { !installed(engineOf(it)) }
    fun line(alias: VoiceAlias?, move: RetiredVoiceMove): VoiceChangeLine {
        val intended = waitingOn(move)
        return VoiceChangeLine(
            aliasId = alias?.id,
            aliasName = alias?.name,
            voiceId = move.to,
            voiceName = name(move.to),
            intendedVoiceName = intended?.let(::name),
            intendedEngineName = intended?.let { EngineCatalog.byName(engineOf(it))?.displayName ?: engineOf(it) },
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

    /** The engine [move] needs downloaded, or null. */
    fun needs(move: RetiredVoiceMove): String? = waitingOn(move)?.let(::engineOf)
        ?: engineOf(move.to).takeIf { it != engineOf(move.from) && !installed(it) }
    val downloads = shown
        .mapNotNull { (move, _) -> needs(move)?.let { it to move } }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (engine, needing) ->
            EngineCatalog.byName(engine)?.let { descriptor ->
                VoiceChangeDownload(
                    engine, descriptor.displayName, descriptor.downloadSizeBytes, needing.size,
                    speaksMeanwhile = needing.all { waitingOn(it) != null },
                )
            }
        }
    return VoiceChangeNotice(shown.map { it.second }, downloads)
}

private fun engineOf(voiceId: String): String = voiceId.substringBefore(':')
