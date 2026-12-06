package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/**
 * Why a voice id can't speak on this install: the **empty** state of an alias
 * (#294, Max 2026-11-30). One definition, [emptyVoiceOf], for every surface:
 * the alias card and editor mark such an alias, "Make primary" isn't offered
 * for it, and system TTS won't load such a voice for another app.
 *
 * The reasons are separate so each can get its own words and action; #288's
 * "voice missing" after an import lands in [NoVoice] (a voice this build
 * doesn't have) or [NotDownloaded] (one it has but this phone hasn't
 * downloaded).
 */
sealed interface EmptyVoice {

    /**
     * The voice speaks a language this release hides ([HiddenLanguages]):
     * Hindi, Chinese or Ukrainian in 2.0.0, including a 1.3.x Kokoro voice whose
     * replacement is hidden. [language] is its ISO-639-1 code.
     */
    data class HiddenLanguage(val language: String) : EmptyVoice

    /**
     * The build has no such voice and nothing replaces it: an engine the app
     * doesn't know, or a voice its engine no longer offers with no
     * retirement onto another.
     */
    data object NoVoice : EmptyVoice

    /**
     * The voice exists but this phone lacks its files: its [engine] isn't
     * downloaded (or its download is too old to speak it), or for a VITS
     * voice its [packId] isn't. A download fixes it.
     */
    data class NotDownloaded(val engine: String, val packId: String? = null) : EmptyVoice
}

/**
 * Whether [voiceId] (`engine:key`, as an alias or a client stores it) can't
 * speak on the install under [filesDir], and why; null when it can.
 *
 * It judges the voice that would actually speak ([liveVoiceId]): a retired
 * voice by its replacement, and a screen-reader grace user's Kokoro voice by
 * Siwis, so a grace user's aliases are never empty while she speaks for them
 * (#266, #267). Cloud voices are never empty here (they need a key and the
 * network, which their own errors cover).
 *
 * Stat calls only, cheap enough per alias and per system-TTS request.
 */
fun emptyVoiceOf(
    voiceId: String,
    filesDir: File,
    siwisCleared: Boolean = ScreenReaderGrace.SIWIS_CLEARED,
): EmptyVoice? {
    if (CloudApiVoiceCatalog.parseVoiceId(voiceId) != null) return null
    val live = liveVoiceId(voiceId, filesDir, siwisCleared)
    HiddenLanguages.hiddenLanguageOf(live)?.let { return EmptyVoice.HiddenLanguage(it) }
    if (!isKnownVoice(live, filesDir, siwisCleared)) return EmptyVoice.NoVoice
    if (canSpeakOnDisk(filesDir, live)) return null
    val engine = live.substringBefore(':')
    return EmptyVoice.NotDownloaded(engine, VitsVoiceCatalog.packIdOf(live))
}

/**
 * The engine an empty voice's "Download" opens on Engines (Max 2026-12-02 C):
 * its engine when the voice is [EmptyVoice.NotDownloaded] and Engines lists
 * that engine ([visibleEngines], [app.marmalade.tts.install.EngineCatalog.visibleTo]);
 * otherwise null, and "Pick a voice" is offered instead (a grace engine, which
 * nothing offers for download). The alias card and editor, and the alias
 * notices (#354 U5), offer the same.
 */
fun downloadEngineFor(empty: EmptyVoice?, visibleEngines: Set<String>): String? =
    (empty as? EmptyVoice.NotDownloaded)?.engine?.takeIf { it in visibleEngines }

/** What isn't on the phone, by name: the voice pack's, else the engine's ("Pocket TTS French"). */
fun EmptyVoice.NotDownloaded.downloadName(): String =
    packId?.let { VoicePackCatalog.byId(it)?.displayName }
        ?: EngineCatalog.byName(engine)?.displayName
        ?: ScreenReaderGrace.engineDisplayName(engine)
        ?: engine

/**
 * Whether this build has [voiceId] at all, whatever is on disk: a voice its
 * Pocket engine offers, a VITS voice of a catalog pack, a screen-reader grace
 * user's kept voice.
 */
private fun isKnownVoice(voiceId: String, filesDir: File, siwisCleared: Boolean): Boolean {
    val engine = voiceId.substringBefore(':', missingDelimiterValue = "")
    val key = voiceId.substringAfter(':', missingDelimiterValue = "")
    if (engine.isEmpty() || key.isEmpty()) return false
    return when {
        PocketLanguages.isPocket(engine) || engine == SmallPocket.ENGINE -> key in PocketVoiceFiles.offeredKeys(engine)
        engine == VitsVoiceCatalog.ENGINE -> VoicePackCatalog.voiceByKey(engine, key) != null
        engine in ScreenReaderGrace.enginesFor(siwisCleared) -> ScreenReaderGrace.isKept(filesDir, voiceId, siwisCleared)
        else -> false
    }
}

/**
 * [emptyVoiceOf] on this install, injectable so view models stay off the
 * disk in tests. Bound to the app's files dir in `AppModule`.
 */
fun interface EmptyVoiceCheck {
    fun of(voiceId: String): EmptyVoice?

    companion object {
        /** Every voice speaks: for tests that don't care. */
        val NONE = EmptyVoiceCheck { null }
    }
}

/**
 * The ids of the aliases in [aliases] whose voice can't speak ([check]),
 * re-read on IO with every alias change and every [ticks] emission: the
 * alias pickers' "no voice" rows (#346 q14), which can't be picked.
 */
fun emptyAliasIds(aliases: Flow<List<VoiceAlias>>, check: EmptyVoiceCheck, ticks: Flow<*>): Flow<Set<String>> =
    combine(aliases, ticks) { rows, _ ->
        rows.filter { check.of(it.voiceId) != null }.mapTo(HashSet()) { it.id }
    }.flowOn(Dispatchers.IO)
