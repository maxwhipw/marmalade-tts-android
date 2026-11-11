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
 * when both are null, now speaks as [voiceName] ([voiceId]).
 */
data class VoiceChangeLine(
    val aliasId: String?,
    val aliasName: String?,
    val voiceId: String,
    val voiceName: String,
)

/**
 * An engine some [VoiceChangeLine]s moved onto that this phone doesn't have:
 * [voiceCount] of them can't speak until it's downloaded ([sizeBytes], shown
 * before the download starts).
 */
data class VoiceChangeDownload(
    val engine: String,
    val engineName: String,
    val sizeBytes: Long,
    val voiceCount: Int,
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
 */
internal fun voiceChangeNotice(
    moves: List<RetiredVoiceMove>,
    aliases: List<VoiceAlias>,
    defaultVoiceId: String,
    voiceName: (voiceId: String) -> String?,
    installed: (engine: String) -> Boolean,
): VoiceChangeNotice? {
    fun line(alias: VoiceAlias?, to: String) = VoiceChangeLine(
        aliasId = alias?.id,
        aliasName = alias?.name,
        voiceId = to,
        voiceName = voiceName(to) ?: to.substringAfter(':'),
    )
    val aliasMoves = moves.filter { it.aliasName != null }.mapNotNull { move ->
        val alias = aliases.firstOrNull { it.name == move.aliasName && it.voiceId == move.to }
        alias?.let { move to line(it, move.to) }
    }.distinctBy { (_, line) -> line.aliasId }
    val defaultMove = moves.lastOrNull { it.aliasName == null && it.to == defaultVoiceId }
        ?.takeIf { move -> aliasMoves.none { (_, line) -> line.voiceId == move.to } }
    val shown = aliasMoves + listOfNotNull(defaultMove?.let { it to line(null, it.to) })
    if (shown.isEmpty()) return null

    val downloads = shown
        .filter { (move, _) -> engineOf(move.from) != engineOf(move.to) && !installed(engineOf(move.to)) }
        .groupBy { (move, _) -> engineOf(move.to) }
        .mapNotNull { (engine, needing) ->
            EngineCatalog.byName(engine)?.let { descriptor ->
                VoiceChangeDownload(engine, descriptor.displayName, descriptor.downloadSizeBytes, needing.size)
            }
        }
    return VoiceChangeNotice(shown.map { it.second }, downloads)
}

private fun engineOf(voiceId: String): String = voiceId.substringBefore(':')
