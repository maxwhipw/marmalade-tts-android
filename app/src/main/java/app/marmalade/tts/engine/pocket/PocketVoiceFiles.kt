package app.marmalade.tts.engine.pocket

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.SmallPocket
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Which built-in Pocket voices an install can actually speak (#44).
 *
 * A voice needs its shared latent in the APK plus the download's speaker
 * projection ([PocketVoiceLatents], engines release v35, #203). Those
 * precomputed voices are the only ones (#241): the app reads no reference
 * WAV or embedding a download carries, so a download from before v35 has no
 * voice until the user updates it. The catalog says what Pocket offers; the
 * disk and the APK say what this phone has, on every Pocket engine.
 */
internal object PocketVoiceFiles {

    /** English Pocket's fallback voice, Alba; a language with voices of its own has its own ([PocketLanguages.defaultVoiceKeyFor]). */
    val DEFAULT_KEY: String = PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfterLast(':')

    fun has(engineDir: File, key: String): Boolean = PocketVoiceLatents.has(engineDir, key)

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
     * [presentKeys] found on disk: only a voice its engine's catalog offers
     * today, with its files. A retired or withdrawn row Room still holds
     * before start-up's migration and prune have run is never offered, files
     * or not (#180's in-app twin). Shared by the in-app pickers and system
     * TTS (#45) so they list the same voices.
     */
    fun isOffered(voiceId: String, presentKeys: Set<String>): Boolean =
        voiceId in CATALOG_IDS && voiceId.substringAfter(':') in presentKeys

    private val offered = ConcurrentHashMap<String, Set<String>>()

    /**
     * The voice keys Pocket [engine] offers today: the shared voices for it
     * ([SharedVoices.forEngine]) and small Pocket's own list. A key outside
     * it isn't spoken even when its files are on disk (#175: a voice that left
     * the library may linger in an older download).
     */
    fun offeredKeys(engine: String): Set<String> = offered.getOrPut(engine) {
        when (engine) {
            SmallPocket.ENGINE -> SmallPocket.voices.mapTo(HashSet()) { it.id.substringAfter(':') }
            else -> SharedVoices.forEngine(engine).mapTo(HashSet()) { it.key }
        }
    }

    /**
     * Whether a Pocket install in [engineDir] holds a voice encoder: [bundle]
     * names one, or a `*encoder*.onnx` graph sits in the directory. No Pocket
     * engine loads such a download (#241, Max 2026-11-19: the app distributes
     * no cloning capability; #219 already held the small models to it).
     */
    fun hasEncoder(engineDir: File, bundle: PocketBundle): Boolean =
        bundle.onnxFiles.namesEncoder ||
            engineDir.listFiles().orEmpty().any { it.name.endsWith(".onnx") && "encoder" in it.name }

    private val CATALOG_IDS: Set<String> =
        (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }).mapTo(HashSet()) { it.id }
}

/**
 * Picks the voice a request is rendered with: the requested one when the
 * engine [offered] it (null: any key) and its files are present; else
 * [defaultKey]. A voice that left
 * the catalog (#175) falls back even if an older download still has its files.
 * [onFallback] runs once per missing voice, not per sentence, so a long read
 * in a missing voice logs one line.
 */
internal class PocketVoiceFallback(
    private val defaultKey: String = PocketVoiceFiles.DEFAULT_KEY,
    private val offered: Set<String>? = null,
    private val isPresent: (String) -> Boolean,
    private val onFallback: (requested: String, used: String) -> Unit,
) {
    private val reported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun keyFor(requested: String): String {
        if ((offered == null || requested in offered) && isPresent(requested)) return requested
        if (reported.add(requested)) onFallback(requested, defaultKey)
        return defaultKey
    }
}
