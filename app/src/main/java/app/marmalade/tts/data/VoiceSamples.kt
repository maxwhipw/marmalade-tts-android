package app.marmalade.tts.data

import android.content.Context
import android.util.Log
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The audition samples inside the APK (#204): one short clip per voice of
 * [voices], its [PreviewLines] line rendered by the app itself at its
 * defaults, AudioSeal-marked, Opus 32 kbit/s. A preview plays the clip
 * instead of loading an engine. `scripts/voice-samples/` renders them and
 * writes [MANIFEST]; re-run it whenever a voice, a voice's weights or a
 * preview line changes (`VoiceSamplesTest` fails until then).
 */
object VoiceSampleSet {

    const val ASSET_DIR = "voice-samples"
    const val MANIFEST = "$ASSET_DIR/manifest.json"

    /**
     * Voices that get no sample, with why; they still preview live. The voices
     * Max renamed in #381 (2026-12-08) and #385 (Ramone -> Lukas, 2026-12-09): a
     * sample says the voice's name ("Hello, I'm Toby."), and theirs said the old
     * one or none (#283's English handles never had one), so they preview live
     * until `render.py emulator --only` renders them under their new names.
     * Estelle and Chujus too (#385, Max's round-2 picks, 2026-12-10): their
     * clips were rendered at temperature 0.3 and at the full gain, through the
     * limiter, which is what he turned down; they preview live, as he picked
     * them (Estelle at 0.7, Chujus at the gentler gain), until they're
     * re-rendered.
     */
    val EXCLUDED: Map<String, String> = run {
        val renamed = mapOf(
            PocketVoiceCatalog.ENGINE to listOf("brokenhypocrite", "dwp", "midlands_bedfordshire_dialect", "sp46", "youfied"),
            PocketLanguages.FRENCH.engine to listOf("2181", "ssa150803"),
            PocketLanguages.SPANISH.engine to listOf("zerocool"),
        )
        renamed.flatMap { (engine, keys) -> keys.map { "$engine:$it" to "renamed in #381; its sample isn't rendered under the new name yet" } }.toMap() +
            ("${PocketVoiceCatalog.ENGINE}:ramone" to "renamed Lukas in #385; its sample isn't rendered under the new name yet") +
            ("${PocketLanguages.FRENCH.engine}:estelle" to "locked at 0.7 in #385; its sample is a 0.3 take") +
            ("${PocketLanguages.SPANISH.engine}:chujus" to "gentler gain in #385; its sample was limited at the old gain")
    }

    /**
     * Every voice a regular user is offered in either flavor: no
     * developer-only or F-Droid-only engine (Small Pocket, #219), no
     * unreleased voice pack, minus [EXCLUDED], and no
     * Pocket voice without a latent in the APK: the voices
     * `scripts/voice-library/config.json` withholds (#203), which a v35
     * download can't speak. Those preview live, as before. Nor a hidden
     * language's voice ([HiddenLanguages], #264), which no list offers.
     */
    val voices: List<VoiceMeta> by lazy {
        val offered = EngineCatalog.all.filter { !it.developerOnly && !it.fdroidOnly }.mapTo(HashSet()) { it.name }
        val pocketVoices = (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices })
            .filter { it.id.substringAfter(':') in PocketVoiceLatentsData.voices }
        val packVoices = VitsVoiceCatalog.voices.filter { voice ->
            val pack = VitsVoiceCatalog.packIdOf(voice.id)
            pack?.let(VoicePackCatalog::byId)?.released == true
        }
        (pocketVoices + packVoices).filter { it.engine in offered && it.id !in EXCLUDED && !HiddenLanguages.hidesVoice(it.id) }
    }

    /** [voiceId]'s clip under [ASSET_DIR]: `<engine>/<key>.opus`, the key made file-safe (`#` of a pack speaker). */
    fun fileFor(voiceId: String): String {
        val engine = voiceId.substringBefore(':')
        val key = voiceId.substringAfter(':').replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "$engine/$key.opus"
    }
}

/**
 * One manifest entry: [file] under [VoiceSampleSet.ASSET_DIR] says [text] in [voiceId], played at [gainDb]
 * ([app.marmalade.tts.audio.VoiceSampleLevel], #330).
 */
data class VoiceSample(
    val voiceId: String,
    val file: String,
    val text: String,
    val sha256: String,
    val durationMs: Int,
    val gainDb: Float = 0f,
)

object VoiceSampleManifest {
    /** `{"samples": {"<voice id>": {"file", "text", "sha256", "durationMs", "gainDb"}}}`; other keys describe the render. */
    fun parse(json: String): Map<String, VoiceSample> {
        val samples = JSONObject(json).getJSONObject("samples")
        return samples.keys().asSequence().associateWith { id ->
            val o = samples.getJSONObject(id)
            VoiceSample(id, o.getString("file"), o.getString("text"), o.getString("sha256"), o.getInt("durationMs"),
                o.optDouble("gainDb", 0.0).toFloat())
        }
    }
}

/**
 * Finds a voice's sample for a preview. Only a sample of exactly the text the
 * preview would say counts: a changed line or name falls back to the live
 * preview until the samples are rendered again.
 */
@Singleton
class VoiceSamples internal constructor(private val readManifest: () -> String?) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(assetReader(context))

    private val entries: Map<String, VoiceSample> by lazy {
        val json = readManifest() ?: return@lazy emptyMap()
        runCatching { VoiceSampleManifest.parse(json) }
            .onFailure { Log.e(TAG, "unreadable ${VoiceSampleSet.MANIFEST}", it) }
            .getOrDefault(emptyMap())
    }

    /** The asset path of [voiceId]'s sample when it says [text], else null. Reads the manifest once, off the main thread. */
    suspend fun find(voiceId: String, text: String): String? = withContext(Dispatchers.IO) {
        entries[voiceId]?.takeIf { it.text == text }?.let { "${VoiceSampleSet.ASSET_DIR}/${it.file}" }
    }

    /** The playback gain of the sample at [asset] (a path [find] returned), 0 for none (#330). Blocking: off the main thread. */
    fun gainDbOf(asset: String): Float =
        entries.values.firstOrNull { "${VoiceSampleSet.ASSET_DIR}/${it.file}" == asset }?.gainDb ?: 0f

    private companion object {
        const val TAG = "VoiceSamples"

        /** The manifest in the APK, or null without one (every preview is then live). */
        fun assetReader(context: Context): () -> String? = {
            runCatching { context.assets.open(VoiceSampleSet.MANIFEST).bufferedReader().use { it.readText() } }.getOrNull()
        }
    }
}
