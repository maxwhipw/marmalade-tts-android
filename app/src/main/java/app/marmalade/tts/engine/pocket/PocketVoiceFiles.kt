package app.marmalade.tts.engine.pocket

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.engine.PocketEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Which built-in Pocket voices an install can actually speak (#44).
 *
 * A voice needs its reference `voices/<key>.wav` or its prepared
 * `voice_cache/<key>.emb` (since #175 the shared voices ship the embedding
 * only). Downloads differ: v21 carries five of today's voices, v27 ten, the
 * #175 bundles every shared voice, and an older install keeps working
 * (Outdated) until the user updates. So the catalog says what Pocket offers;
 * the disk says what this phone has, on every Pocket engine.
 */
internal object PocketVoiceFiles {

    /** English Pocket's fallback voice, Alba; a language with voices of its own has its own ([PocketLanguages.defaultVoiceKeyFor]). */
    val DEFAULT_KEY: String = PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfterLast(':')

    fun has(engineDir: File, key: String): Boolean =
        nonEmpty(File(engineDir, "voices/$key.wav")) || nonEmpty(File(engineDir, "voice_cache/$key.emb"))

    /**
     * The offered voices present in [engineDir], by key, in catalog order:
     * English Pocket's ([PocketVoiceCatalog.voices]) unless [offered] names
     * an engine's own (#172).
     */
    fun presentKeys(
        engineDir: File,
        offered: List<String> = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') },
    ): Set<String> = offered.filterTo(LinkedHashSet()) { has(engineDir, it) }

    /**
     * Whether the Pocket voice row [voiceId] can be offered, given the keys
     * [presentKeys] found on disk: a built-in voice needs its files, any
     * other row (a clone lives elsewhere) passes. Shared by the in-app
     * pickers and system TTS (#45) so they list the same voices.
     */
    fun isOffered(voiceId: String, presentKeys: Set<String>): Boolean =
        voiceId !in CATALOG_IDS || voiceId.substringAfter(':') in presentKeys

    private val CATALOG_IDS: Set<String> =
        (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }).mapTo(HashSet()) { it.id }

    private fun nonEmpty(f: File): Boolean = f.isFile && f.length() > 0L
}

/**
 * Picks the voice a request is rendered with: the requested one when its
 * files are present (or it is a cloned voice, which lives elsewhere), else
 * [defaultKey]. [onFallback] runs once per missing voice,
 * not per sentence, so a long read in a missing voice logs one line.
 */
internal class PocketVoiceFallback(
    private val defaultKey: String = PocketVoiceFiles.DEFAULT_KEY,
    private val isPresent: (String) -> Boolean,
    private val onFallback: (requested: String, used: String) -> Unit,
) {
    private val reported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun keyFor(requested: String): String {
        if (requested.startsWith(PocketEngine.CLONED_VOICE_PREFIX) || isPresent(requested)) return requested
        if (reported.add(requested)) onFallback(requested, defaultKey)
        return defaultKey
    }
}
