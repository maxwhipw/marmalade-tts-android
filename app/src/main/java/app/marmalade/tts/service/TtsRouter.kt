package app.marmalade.tts.service

import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The [VoiceAlias] in-app speech uses ([NarratorResolver]). Who speaks a
 * system-TTS request, an app's own alias included, is [SpeakerResolver]'s to
 * decide (#319).
 */
@Singleton
class TtsRouter @Inject constructor(
    private val aliasDao: VoiceAliasDao,
    private val primaryAliases: PrimaryAliasRepository,
) {
    /**
     * @param aliasId an alias the caller named outright (the reader, reading
     *   an article in a language the primary's voice doesn't speak); a deleted
     *   one falls through to the main alias.
     * @return null with no alias: the caller speaks the default voice, dry, at 1.0x.
     */
    suspend fun resolveAlias(aliasId: String?): VoiceAlias? =
        aliasId?.let { aliasDao.findById(it) } ?: primaryAliases.now().main
}
