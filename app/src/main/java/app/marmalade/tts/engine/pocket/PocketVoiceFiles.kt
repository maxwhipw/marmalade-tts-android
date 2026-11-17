package app.marmalade.tts.engine.pocket

import app.marmalade.tts.data.PocketDevVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.SmallPocket
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Which built-in Pocket voices an install can actually speak (#44).
 *
 * A voice needs its reference `voices/<key>.wav`, its prepared
 * `voice_cache/<key>.emb` (since #175 the shared voices ship the embedding
 * only), or, from engines release v35 (#203), its shared latent in the APK
 * plus the download's speaker projection ([PocketVoiceLatents]). Downloads
 * differ: v21 carries five of today's voices, v27 ten, the #175 bundles every
 * shared voice, v35 none of its own, and an older install keeps working
 * (Outdated) until the user updates. So the catalog says what Pocket offers;
 * the disk (and the APK) say what this phone has, on every Pocket engine.
 */
internal object PocketVoiceFiles {

    /** English Pocket's fallback voice, Alba; a language with voices of its own has its own ([PocketLanguages.defaultVoiceKeyFor]). */
    val DEFAULT_KEY: String = PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfterLast(':')

    fun has(engineDir: File, key: String): Boolean =
        nonEmpty(File(engineDir, "voices/$key.wav")) || nonEmpty(File(engineDir, "voice_cache/$key.emb")) ||
            PocketVoiceLatents.has(engineDir, key)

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
     * TTS (#45) so they list the same voices. The developer twin's rows never
     * get here: its voices follow its engine.
     */
    fun isOffered(voiceId: String, presentKeys: Set<String>): Boolean =
        voiceId in CATALOG_IDS && voiceId.substringAfter(':') in presentKeys

    private val offered = ConcurrentHashMap<String, Set<String>>()

    /**
     * The voice keys Pocket [engine] offers today: the shared voices for it
     * ([SharedVoices.forEngine]), the developer twin's and small Pocket's own
     * lists. A key outside
     * it isn't spoken even when its files are on disk (#175: a voice that left
     * the library may linger in an older download).
     */
    fun offeredKeys(engine: String): Set<String> = offered.getOrPut(engine) {
        when (engine) {
            PocketDevVoiceCatalog.ENGINE -> PocketDevVoiceCatalog.voices.mapTo(HashSet()) { it.id.substringAfter(':') }
            SmallPocket.ENGINE -> SmallPocket.voices.mapTo(HashSet()) { it.id.substringAfter(':') }
            else -> SharedVoices.forEngine(engine).mapTo(HashSet()) { it.key }
        }
    }

    /**
     * Whether a Pocket install in [engineDir] holds a voice encoder: [bundle]
     * names one, or a `*encoder*.onnx` graph sits in the directory. The small
     * English models' downloads must not (#219, Max on #174: Kyutai left
     * cloning out of them).
     */
    fun hasEncoder(engineDir: File, bundle: PocketBundle): Boolean =
        bundle.onnxFiles.mimiEncoder != null ||
            engineDir.listFiles().orEmpty().any { it.name.endsWith(".onnx") && "encoder" in it.name }

    /**
     * Whether the embedding file [emb] is whole: its frame-count header
     * matches its size (`4 + frames × conditioningDim × 4` bytes), what
     * PocketEngine's reader requires. An embedding-only voice (#175) whose
     * file fails this can't be rebuilt, so the install check calls the
     * download Corrupt and the user is offered a reinstall.
     */
    fun embIsWhole(emb: File, conditioningDim: Int): Boolean {
        val size = emb.length()
        if (!emb.isFile || size < 4L) return false
        val header = ByteArray(4)
        RandomAccessFile(emb, "r").use { it.readFully(header) }
        val frames = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
        return frames > 0 && size == 4L + frames.toLong() * conditioningDim * 4L
    }

    private val CATALOG_IDS: Set<String> =
        (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }).mapTo(HashSet()) { it.id }

    private fun nonEmpty(f: File): Boolean = f.isFile && f.length() > 0L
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
