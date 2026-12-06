package app.marmalade.tts.lang

import android.util.Log
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.InstalledVoiceAssets
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.data.pickableVoices
import app.marmalade.tts.data.probeInstalledVoiceAssets
import app.marmalade.tts.install.EngineInstaller
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull

/**
 * Gathers what [VoiceForLanguage.choose] needs — the text's language
 * ([LanguageRoute]), the primaries and the pickable voices — and logs the one line per decision.
 * Shared by the reader (once per article) and the share route (once per
 * shared text) so the two can't disagree; see VoiceForLanguage.kt for the rule.
 */
@Singleton
class LanguageVoiceSelector internal constructor(
    private val route: LanguageRoute,
    private val settings: SettingsRepository,
    private val primaryAliases: PrimaryAliasRepository,
    private val voiceDao: VoiceMetaDao,
    /** What is on disk; injected so the choice is testable without an installer. */
    private val probeAssets: suspend () -> InstalledVoiceAssets,
    /** Whether the main alias's voice can speak (#368); every voice speaks unless a test says otherwise. */
    private val emptyVoice: EmptyVoiceCheck = EmptyVoiceCheck.NONE,
) {

    @Inject
    constructor(
        route: LanguageRoute,
        settings: SettingsRepository,
        primaryAliases: PrimaryAliasRepository,
        voiceDao: VoiceMetaDao,
        installer: EngineInstaller,
        emptyVoice: EmptyVoiceCheck,
    ) : this(
        route = route,
        settings = settings,
        primaryAliases = primaryAliases,
        voiceDao = voiceDao,
        probeAssets = {
            probeInstalledVoiceAssets(
                installer = installer,
                anyCloudKeySet = settings.anyCloudApiKeySet.firstOrNull() == true,
            )
        },
        emptyVoice = emptyVoice,
    )

    /**
     * The voice to speak [text] in. [subject] and [logTag] only shape the log
     * line (`D/ReaderVoice: article lang=…`, `D/ShareVoice: share lang=…`).
     */
    suspend fun select(text: String, subject: String, logTag: String): VoiceChoice {
        val primaries = primaryAliases.now()
        val pickable = voiceDao.getAll().first().pickableVoices(
            assets = probeAssets(),
            showDeveloper = settings.showDeveloperEngines.firstOrNull() == true,
        )
        // Unclear text is in the phone's language (#134; Max 2026-12-03), never the
        // main alias's: that could hand it to a cloud primary of another language,
        // a cloud voice standing in (#325 review M4). With no voice for the phone's
        // language VoiceForLanguage's last step reads it, on-device.
        val mainSpeaks = primaries.main?.let { emptyVoice.of(it.voiceId) == null } ?: false
        val decision = VoiceForLanguage.choose(route.utteranceLanguage(text, primaries.home), primaries, pickable, mainSpeaks)
        Log.d(logTag, VoiceForLanguage.describe(subject, decision, primaries.main?.voiceId))
        return decision.voice
    }
}
