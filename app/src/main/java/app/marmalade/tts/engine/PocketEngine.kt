package app.marmalade.tts.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import app.marmalade.tts.audio.TextChunker
import app.marmalade.tts.data.PocketLanguage
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.engine.pocket.NpyReader
import app.marmalade.tts.engine.pocket.PocketBiquad
import app.marmalade.tts.engine.pocket.PocketBundle
import app.marmalade.tts.engine.pocket.PocketChunkFade
import app.marmalade.tts.engine.pocket.PocketEosGate
import app.marmalade.tts.engine.pocket.PocketLanguageText
import app.marmalade.tts.engine.pocket.PocketLimiter
import app.marmalade.tts.engine.pocket.PocketLineBreaks
import app.marmalade.tts.engine.pocket.PocketShelf
import app.marmalade.tts.engine.pocket.PocketVoiceEq
import app.marmalade.tts.engine.pocket.PocketTemperature
import app.marmalade.tts.engine.pocket.PocketStates
import app.marmalade.tts.engine.pocket.PocketTokenSplit
import app.marmalade.tts.engine.pocket.PocketTokenizer
import app.marmalade.tts.engine.pocket.PocketInitStates
import app.marmalade.tts.engine.pocket.PocketCacheShapes
import app.marmalade.tts.engine.pocket.PocketMimiBatch
import app.marmalade.tts.engine.pocket.PocketPcm
import app.marmalade.tts.engine.pocket.PocketSessionPlan
import app.marmalade.tts.engine.pocket.PocketSliceBank
import app.marmalade.tts.engine.pocket.PocketSliceClock
import app.marmalade.tts.engine.pocket.PocketStreamPlan
import app.marmalade.tts.engine.pocket.PocketStateCarry
import app.marmalade.tts.engine.pocket.StateFrame
import app.marmalade.tts.engine.pocket.PocketTimes
import app.marmalade.tts.engine.pocket.PocketVoiceFallback
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.engine.pocket.PocketVoiceTemperatureData
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pocket TTS engine — Kyutai Labs' Latent Space Diffusion TTS running
 * directly on `com.microsoft.onnxruntime:onnxruntime-android`.
 *
 * v0.3.0-alpha.2 lit up real synthesis with the LSD
 * pipeline:
 *
 *   text → tokenize → text_conditioner → text_embeddings [1,T,1024]
 *   voice → the APK's shared latent × the download's speaker projection
 *               → voice_emb [1,V,1024] (#203; precomputed, nothing on the
 *               phone turns audio into a voice, #241)
 *
 *   flow_lm phase 1 (voice cond):  sequence=[1,0,32]  +  text_embeds=BOS++voice_emb
 *               (its state cached per voice, #15 "C")
 *   flow_lm phase 2 (text cond):   sequence=[1,0,32]  +  text_embeds=text_embeds
 *   flow_lm phase 3 (autoregressive, per latent frame):
 *      sequence=[1,1,32] (NaN→BOS first step, then previous latent)
 *      → conditioning [1,1024] + eos_logit [1,1]
 *      → Euler-integrated flow_lm_flow: x_{t+1} = x_t + flow(c,s,t,x)·(1/steps)
 *      → emit latent, check EOS
 *   mimi_decoder, a slice of latents at a time while the AR loop runs
 *      (#15 "E", [streamChunks]) → float PCM @ 24 kHz → PCM16
 *
 * The app carries no voice-cloning capability (#241, Max 2026-11-19): no
 * voice encoder runs and no code turns audio into a voice. It speaks only the
 * precomputed voices in the APK ([PocketVoiceLatents]); a download that holds
 * an encoder, or lacks the speaker projection (anything before engines
 * release v35), is refused. Making a voice stays an in-house tool
 * (`scripts/voice-library`).
 *
 * Why a separate class from the other direct engines: different model
 * topology (4 graphs vs 1) and a stateful streaming codec. The shared
 * surface is [TtsEngine] — same contract Synthesizer + the two TTS services
 * route through.
 *
 * Thread-safety: model loading is gated by a coroutine [Mutex]; every ORT
 * run is under the [SynthLock], so concurrent requests take turns and
 * release() never closes a session mid-run. A render may hand the lock to
 * another caller between two mini-chunks ([LockedRender], #309 H1). Within
 * one request the decoder runs on a second coroutine, on its own state.
 */
@Singleton
open class PocketEngine(
    private val ctx: Context,
    private val settingsRepository: app.marmalade.tts.data.SettingsRepository,
    /**
     * English Pocket ([ENGINE_NAME]) or one of the language engines
     * ([app.marmalade.tts.data.PocketLanguages], #68, built by
     * [PocketLanguageEngines]): the same code over another bundle directory.
     * A language's differences live in its bundle.json (tokenizer, character
     * rewrites, semicolons), never in a branch on the name.
     */
    override val engineName: String,
) : TtsEngine {

    @Inject
    constructor(
        @ApplicationContext ctx: Context,
        settingsRepository: app.marmalade.tts.data.SettingsRepository,
    ) : this(ctx, settingsRepository, ENGINE_NAME)

    /** The language engine's language; null for English Pocket. */
    private val language: PocketLanguage? = PocketLanguages.byEngine(engineName)

    override val sampleRate: Int
        get() = bundle?.sampleRate ?: PocketVoiceCatalog.SAMPLE_RATE

    /**
     * Pocket handles its own chunking internally via [chunkPocketByTokens],
     * which is sentence-aware and token-aware (vs the Synthesizer's outer
     * char-based [app.marmalade.tts.audio.TextChunker], which would have
     * to guess at tokenizer behavior). We advertise no limit so the
     * Synthesizer hands us the full input string in one call.
     */
    override val maxInputChars: Int = Int.MAX_VALUE

    /**
     * Pocket's four ONNX graphs are autoregressive and expose no speed
     * input — nothing in the pipeline can change the rate. The services
     * time-stretch the output instead; see [TtsEngine.supportsNativeSpeed].
     */
    override val supportsNativeSpeed: Boolean = false

    private val engineDir: File get() = File(ctx.filesDir, "engines/$engineName")

    /**
     * A request for a voice the installed download lacks (v21 has five of
     * v27's ten), or one the catalog no longer offers (#175), speaks with the
     * default voice instead of failing (#44).
     */
    private val voiceFallback = PocketVoiceFallback(
        defaultKey = PocketLanguages.defaultVoiceKeyFor(engineName),
        offered = PocketVoiceFiles.offeredKeys(engineName),
        isPresent = { PocketVoiceFiles.has(engineDir, it) },
    ) { requested, used ->
        Log.w(TAG, "voice '$requested' is not in the installed Pocket download; speaking with '$used' (updating Pocket adds it)")
    }

    private val loadLock = Mutex()

    /**
     * Held by everything that runs an ORT session, and by [release]. A render
     * holds it across its mini-chunks but lets go between two of them when its
     * consumer stops taking audio or another caller waits ([LockedRender], #309 H1).
     */
    private val synthLock = SynthLock()

    /**
     * Raised by [release] so an in-flight synth (which holds [synthLock]
     * while it renders) aborts at its next per-frame check instead
     * of making release wait out the full AR loop.
     */
    private val releaseRequested = java.util.concurrent.atomic.AtomicInteger(0)

    /** Counts releases (under [synthLock] or the failed load's loadLock), so a render that let go of the lock can tell it was released meanwhile. */
    @Volatile private var releases = 0

    // -- live state (null while not loaded) ----------------------------------

    @Volatile private var env: OrtEnvironment? = null
    private var bundle: PocketBundle? = null
    private var tokenizer: PocketTokenizer? = null

    private var textCondSession: OrtSession? = null

    /** The download's speaker projection, `[32, conditioningDim]`, read on the first shared-latent voice (#203). */
    private var speakerProjection: FloatArray? = null
    private var mimiDecoderSession: OrtSession? = null
    private var flowLmMainSession: OrtSession? = null
    private var flowLmFlowSession: OrtSession? = null

    /**
     * mimi_decoder's init state (56 slots), taken at load from
     * [PocketInitStates.shared] (one copy for every Pocket engine, #181).
     * Every chunk's decode starts from it through a [PocketStateCarry]; ORT
     * only reads graph inputs, so it is never refilled (#15 "A").
     */
    private var mimiState: PocketStates? = null

    /**
     * mimi state shapes to initialise from: the bundle's manifest, or ring
     * buffers resized for a decoder with a symbolic ring axis (#15 "F"; debug
     * knob `pocket.mimiCap`).
     */
    private var mimiManifest: List<PocketBundle.StateSpec> = emptyList()

    /**
     * The flow_lm init states chunks start from (read-only and shared, like
     * [mimiState]), by KV-cache length: one entry for the shipped graph, one
     * per voice-sized length for a graph with a symbolic cache axis.
     */
    private val flowInitStates = HashMap<Int, PocketStates>()

    /**
     * #15 "F": flow_lm_main's cache axis is symbolic (a `*_dyncache`
     * export), so each voice gets a cache just long enough for its prompt
     * plus one chunk ([PocketCacheShapes.flowLenFor]) instead of 1000 rows
     * that every AR step copies. The shipped graph is fixed at 1000.
     */
    private var flowCacheDynamic = false
    private var flowCacheLenKnob: Int? = null

    /**
     * #15 "C": flow_lm's state right after the voice prompt (phase 1), for
     * the last voice used, so later chunks skip re-running the prompt. Phase
     * 1 has no randomness, so starting from it is exact. One voice only
     * (~49 MB native with the shipped 1000-row cache). Touched under [synthLock].
     */
    private var voicePrompt: VoicePrompt? = null

    private class VoicePrompt(val embedding: FloatArray, val cacheLen: Int?, val frame: StateFrame)

    /**
     * Latent frames per mimi_decoder run (#15 "D"): consecutive batches no
     * larger than [PocketMimiBatch.maxExactBatch], so every frame decodes
     * exactly as it would alone. Debug knob `pocket.decode` = a smaller
     * frame count.
     */
    private var decodeBatch = 0

    /**
     * #15 "E": audio is decoded and sent in slices while the AR loop runs
     * ([streamChunks]). [STREAM_OVERLAP] (the default) decodes on a second
     * thread, so the decoder's time hides behind the next frames' AR steps;
     * debug knob `pocket.stream=inline` decodes on the AR thread instead.
     */
    private var streamMode = STREAM_OVERLAP

    /** Debug knob `pocket.decodeSafety`: [PocketSliceClock]'s decode safety factor ("G"). */
    private var decodeSafety = PocketSliceClock.DECODE_SAFETY

    /** The decoder's measured cost per slice size, for the first-sound hold (decoder thread only). */
    private val decodeCost = SliceCost()

    /**
     * Chunk mode (#54, [RenderMode]): how much sent audio is still ahead of
     * the listener.
     */
    private val horizon = PlaybackHorizon()

    /** Only the render that last took [synthLock] writes [horizon] (#309 review). */
    private val horizonTurns = HorizonTurns(horizon)

    /** Audio per text token (EWMA), to estimate a request's length for the hold. */
    @Volatile private var streamMsPerToken = DEFAULT_MS_PER_TOKEN

    /** The AR loop's ms per frame in the last streamed request (#15 "E"), the next one's first guess. */
    @Volatile private var streamArMsPerFrame = DEFAULT_AR_MS_PER_FRAME

    /** Debug knob `pocket.ortProfile`: requests left before ORT's profiler is closed. */
    private var profileRequestsLeft = 0

    /** Debug knob `pocket.seed`: reseeds the noise at each request, for bit-exact A/B checks. */
    private var seed: Long? = null

    /** Debug knob `pocket.outputStage=off`: skip the voice's gain, EQ and the limiter (#233), to check them against the roster's port. */
    private var outputStage = true

    /** Debug knob `pocket.eq=off`: skip only the voice's EQ (#237), to check it against the roster's port. */
    private var voiceEq = true

    /** [PocketEosGate]'s confirmation level: the language's ([PocketEosGate.confirmLogitFor]) or debug knob `pocket.eosConfirm` (-4 = the pre-#101 rule). */
    private var eosConfirm = PocketEosGate.CONFIRM_LOGIT

    /** Debug knob `pocket.eosTrace`: log every AR frame's EOS logit, per chunk (#101). */
    private var eosTrace = false

    /** Debug knob `temperature`: overrides every voice's locked temperature ([PocketTemperature], #232). */
    private var temperatureKnob: Float? = null

    /**
     * The request's starting-noise std, from its voice's temperature
     * ([temperatureFor]). Set under [synthLock] at the start of each
     * request, and again when a render takes the lock back (#309 H1), and
     * read by [runFlowEuler] under the same lock.
     */
    private var noiseStd: Float = sqrt(PocketTemperature.DEFAULT)

    /** `[1, 1, 1024]` learned embedding prepended to the voice prompt. */
    private var bosBeforeVoice: FloatArray? = null

    /** In-memory cache of voice embeddings. */
    private val voiceEmbeddings: ConcurrentHashMap<String, FloatArray> = ConcurrentHashMap()

    /**
     * P-D: async warmup. The engine reports "loaded" as soon as its sessions
     * are ready, and the warmup (~1-2 s, a real 2-frame AR step + mimi
     * decode) runs in the gap between the Speak screen's eager preload and
     * the Speak tap. Tracked so a release can cancel it mid-flight.
     */
    private val warmupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var warmupJob: Job? = null

    override fun isInstalled(): Boolean {
        if (!engineDir.isDirectory) return false
        // Always-present, variant-independent files.
        for (name in REQUIRED_NON_ONNX_FILES) {
            if (!File(engineDir, name).isFile) return false
        }
        // ONNX filenames vary per bundle variant — read them from bundle.json
        // and verify each one exists. Parse failures fall through to false.
        val bundleSpec = runCatching {
            PocketBundle.load(File(engineDir, "bundle.json"))
        }.getOrNull() ?: return false
        val onnxFiles = bundleSpec.onnxFiles
        // No voice encoder may be on the phone (#241; v35 has none, #203).
        if (PocketVoiceFiles.hasEncoder(engineDir, bundleSpec)) return false
        val requiredOnnx = listOf(
            onnxFiles.textConditioner,
            onnxFiles.mimiDecoder,
            onnxFiles.flowLmMain,
            onnxFiles.flowLmFlow,
        )
        for (name in requiredOnnx) {
            if (!File(engineDir, name).isFile) return false
        }
        // The voices are the APK's shared latents times the download's speaker
        // projection: a download without it (before v35) speaks nothing
        // (#241) until updated. Only the default voice is required; a request
        // for a voice with no latent speaks with it ([voiceToRender], #44).
        return PocketVoiceLatents.has(engineDir, PocketLanguages.defaultVoiceKeyFor(engineName))
    }

    /**
     * The offered voices this install can speak, by key ([PocketVoiceFiles]).
     * System TTS lists only these, so no client is offered a voice that
     * would come out as the default one.
     */
    fun installedVoiceKeys(): Set<String> =
        language?.let { PocketVoiceFiles.presentKeys(engineDir, it.voiceKeys) } ?: PocketVoiceFiles.presentKeys(engineDir)

    /**
     * The voice key [voiceId] renders with: itself (its replacement if it was
     * retired: on this engine, [PocketLanguage.retiredVoices] or a voice of
     * another language, [SharedVoices.ownLanguageRetirements] (#259; Small
     * Pocket's, [SmallPocket.retiredVoices]); else
     * everywhere, [PocketVoiceCatalog.liveVoiceKey]), or the default voice when
     * those files are absent.
     */
    internal fun voiceToRender(voiceId: String): String {
        val key = voiceId.substringAfter(':', voiceId)
        val here = languageRetirements["$engineName:$key"]?.substringAfter(':')
        return voiceFallback.keyFor(here ?: PocketVoiceCatalog.liveVoiceKey(key))
    }

    /**
     * The temperature the voice key [voiceName] ([voiceToRender]'s answer)
     * samples at: its lock, the default, or the debug knob
     * ([PocketTemperature], #232).
     */
    internal fun temperatureFor(
        voiceName: String,
        locks: Map<String, Float> = PocketVoiceTemperatureData.byVoice,
    ): PocketTemperature.Choice = PocketTemperature.forVoice(voiceName, temperatureKnob, locks)

    // Keyed by voice id, so one map serves every engine: Small Pocket's ids come from its own table (#259: its
    // `pocket-tts-en-small:rita` → Kathleen, as English Pocket's). SharedVoices.retiredVoices: a voice that left
    // the library (#269: `…en:mary` → Kathleen, not the missing-voice Alba) even before start-up moved its alias.
    private val languageRetirements: Map<String, String> =
        language?.retiredVoices.orEmpty() + SharedVoices.ownLanguageRetirements + SharedVoices.retiredVoices +
            SmallPocket.retiredVoices

    /**
     * [env] is `doLoad`'s publish-last marker — the same field
     * [ensureModelLoaded]'s unlocked fast path treats as "fully loaded".
     */
    override fun isLoaded(): Boolean = env != null

    override fun ensureModelLoaded() {
        // ensureModelLoaded is declared non-suspend by TtsEngine to keep
        // the system-TTS callback path simple. We bridge to the suspend
        // loadLock by running blocking on Dispatchers.IO inside synth's
        // own coroutine. The volatile field check makes the hot path
        // zero-cost after first load.
        if (env != null) return
        kotlinx.coroutines.runBlocking { ensureLoadedSuspending() }
    }

    private suspend fun ensureLoadedSuspending() {
        if (env != null) return
        loadLock.withLock {
            if (env != null) return
            if (!isInstalled()) throw EngineNotInstalledException(engineName)
            Log.i(TAG, "Loading Pocket TTS bundle from $engineDir …")
            val t0 = System.currentTimeMillis()
            val threadCount = EngineThreads.forLoad(ctx.filesDir, TAG)
            try {
                doLoad(threadCount)
                val elapsed = System.currentTimeMillis() - t0
                Log.i(TAG, "Pocket TTS loaded in ${elapsed} ms")
            } catch (t: Throwable) {
                // Best-effort cleanup so a half-loaded engine doesn't
                // leak across retries.
                releaseInternal()
                throw IllegalStateException("Failed to load Pocket TTS: ${t.message}", t)
            }
        }
    }

    private fun doLoad(intraOpThreads: Int) {
        // Build everything against the local [ort]; publish to [env] only
        // at the END. ensureModelLoaded's unlocked fast path treats
        // env != null as "fully loaded", so an early publish let a
        // concurrent first synth see a half-loaded engine ("bundle
        // missing after load").
        val ort = OrtEnvironment.getEnvironment()
        bundle = PocketBundle.load(File(engineDir, "bundle.json"))
        check(!PocketVoiceFiles.hasEncoder(engineDir, bundle!!)) {
            "$engineName's download holds a voice encoder; it must not (#241)"
        }
        tokenizer = PocketTokenizer.load(File(engineDir, "tokenizer.model"))

        // bos_before_voice.npy: shape [1,1,1024] float32. Stash the flat
        // 1024-d vector — we'll concat along the time axis when needed.
        val npy = NpyReader.readFloat32(File(engineDir, "bos_before_voice.npy"))
        check(npy.data.size == bundle!!.conditioningDim) {
            "bos_before_voice.npy has ${npy.data.size} floats; expected ${bundle!!.conditioningDim}"
        }
        bosBeforeVoice = npy.data

        // ORT SessionOptions. Thread count is per-device — see
        // CpuClusterDetector for the autodetect heuristic. Empirical
        // calibration on Pixel 8a (Tensor G3):
        //   intra-op=1:  ~155 ms/frame
        //   intra-op=4:  ~99 ms/frame
        //   intra-op=6:  ~80 ms/frame  (NekoSpeak default for Tensor G3)
        // Tensor G3 = 1×X3 + 4×A715 + 4×A510. The autodetect picks the 4
        // A715s: a screen-off reader can't use the X3 (see
        // CpuClusterDetector; #13 "C"). Pocket on the 8a, B1 set, screen
        // off: RTF 2.12 with 4 threads vs 2.22 with 5. Snapdragon Gen 2/3
        // and Exynos 2400 have different topologies — the detector
        // handles each. [EngineThreads] logs the count it picked.
        // flow_lm_flow (a small matmul, P-Q) and mimi_decoder (running
        // alongside the AR loop, #15) get half the threads, at least 2.
        // Per-graph settings and their debug A/B knobs: [PocketSessionPlan].
        val knob = { key: String -> EngineDevKnobs.get(ctx.filesDir, key) }
        val plan = PocketSessionPlan.resolve(intraOpThreads, knob)
        profileRequestsLeft = knob("pocket.ortProfile")?.toIntOrNull() ?: 0
        val profileDir = if (profileRequestsLeft > 0) File(ctx.filesDir, "bench/ortprof").apply { mkdirs() } else null
        seed = knob("pocket.seed")?.toLongOrNull()
        outputStage = knob("pocket.outputStage") != "off"
        voiceEq = knob("pocket.eq") != "off"
        temperatureKnob = PocketTemperature.override(knob(PocketTemperature.KNOB))
        eosConfirm = knob("pocket.eosConfirm")?.toFloatOrNull()
            ?: PocketEosGate.confirmLogitFor(language?.endsOnFirstEos == true, bundle!!.eosThreshold)
        eosTrace = knob("pocket.eosTrace") == "true"
        flowCacheLenKnob = knob("pocket.cacheLen")?.toIntOrNull()
        val mimiCapKnob = knob("pocket.mimiCap")?.toIntOrNull()
        streamMode = if (knob("pocket.stream") == "inline") STREAM_INLINE else STREAM_OVERLAP
        decodeSafety = knob("pocket.decodeSafety")?.toDoubleOrNull() ?: PocketSliceClock.DECODE_SAFETY
        val decodeKnob = knob("pocket.decode")

        val files = bundle!!.onnxFiles
        val voices = "shared latents (${PocketVoiceLatentsData.voices.size} in the APK) × ${PocketVoiceLatents.PROJECTION}"
        Log.i(TAG, "Loading Pocket bundle $engineName (language=${bundle!!.language}, quantization=${bundle!!.quantizationVariant}, voices=$voices): " +
            "text_cond=${files.textConditioner}, " +
            "mimi_dec=${files.mimiDecoder}, flow_main=${files.flowLmMain}, " +
            "flow_flow=${files.flowLmFlow}, width=${bundle!!.conditioningDim} flowCond=${bundle!!.flowConditioningDim} " +
            "eos>${bundle!!.eosThreshold} from frame ${bundle!!.minFramesBeforeEos}")
        fun logPlan() = Log.i(TAG, "session plan: " + plan.entries.joinToString(" ") { (g, c) ->
            "$g=${c.threads}t${if (c.xnnpack) "+xnn" else ""}${if (c.spin) "+spin" else ""}"
        } + (if (profileDir != null) " ortProfile=$profileRequestsLeft" else "") +
            (seed?.let { " seed=$it" } ?: "") + (if (outputStage) "" else " outputStage=off") + (if (voiceEq) "" else " eq=off") + " decode=$decodeBatch stream=$streamMode safety=$decodeSafety" +
            " cacheLen=${flowCacheLenKnob ?: if (flowCacheDynamic) "per-voice" else "1000"}" +
            " mimiCap=${PocketMimiBatch.ringCapacity(mimiManifest, bundle!!.mimiRingAxis)} eosConfirm=$eosConfirm" +
            (if (eosTrace) " eosTrace" else ""))
        fun session(graph: String, fileName: String): OrtSession {
            // ORT copies the options into the native session at creation, so
            // they're closed right after — otherwise every keepalive
            // evict/reload leaked the native OrtSessionOptions.
            return buildPocketSessionOptions(plan.getValue(graph), graph, profileDir).use { opts ->
                createSession(ort, opts, fileName)
            }
        }
        // Debug knob `pocket.file.<graph>`: load another file from the engine
        // dir (#15 "F": model-file prototypes sideloaded beside the bundle).
        fun file(graph: String, default: String) = knob("pocket.file.$graph") ?: default
        textCondSession = session("text", file("text", files.textConditioner))
        mimiDecoderSession = session("dec", file("dec", files.mimiDecoder))
        flowLmMainSession = session("main", file("main", files.flowLmMain))
        flowLmFlowSession = session("flow", file("flow", files.flowLmFlow))

        // #15 "F": graphs exported with a symbolic cache axis take shorter
        // caches (a cache's declared shape has -1 there; the shipped ones say 1000).
        fun dynamic(session: OrtSession, manifest: List<PocketBundle.StateSpec>, axis: Int) =
            manifest.firstOrNull { it.shape.size == 5 && !it.path.startsWith("encoder") }?.let { spec ->
                ((session.inputInfo[spec.inputName]?.info as? ai.onnxruntime.TensorInfo)?.shape?.getOrNull(axis) ?: 0L) < 0L
            } ?: false
        flowCacheDynamic = dynamic(flowLmMainSession!!, bundle!!.flowLmStateManifest, 2)
        val ringAxis = bundle!!.mimiRingAxis
        val mimiCap = mimiCapKnob
            ?: if (dynamic(mimiDecoderSession!!, bundle!!.mimiStateManifest, ringAxis)) PocketCacheShapes.DYNAMIC_MIMI_CAPACITY else null
        mimiManifest = mimiCap?.let { PocketCacheShapes.mimi(bundle!!.mimiStateManifest, it, ringAxis) } ?: bundle!!.mimiStateManifest
        val exact = PocketMimiBatch.maxExactBatch(PocketMimiBatch.ringCapacity(mimiManifest, ringAxis))
        decodeBatch = (decodeKnob?.toIntOrNull() ?: exact).coerceIn(1, exact)
        logPlan()

        mimiState = PocketInitStates.shared.acquire(mimiManifest)

        // Publish only after every field a sibling caller's synth path
        // touches is non-null. Warmup launches after the publish because
        // warmupSynth reads [env] itself.
        env = ort

        // P-D: warmup runs async, so a Speak tap that lands first waits
        // briefly on synthLock instead of on the whole load. A render that got
        // the lock first warms the graphs itself, so the warmup skips rather
        // than wait (#309 review): queued, it would count as a waiter and make
        // that render hand the lock over at its first chunk boundary.
        warmupJob = warmupScope.launch {
            if (!synthLock.tryLock()) {
                Log.d(TAG, "warmup skipped: a render holds the synth lock")
                return@launch
            }
            try {
                warmupSynth()
            } finally {
                synthLock.unlock()
            }
        }
    }

    /**
     * One graph's OrtSession.SessionOptions ([PocketSessionPlan] decides
     * threads, XNNPACK and spinning per graph). [profileDir] non-null turns
     * on ORT's per-node profiler for the `pocket.ortProfile` debug knob.
     */
    private fun buildPocketSessionOptions(
        cfg: app.marmalade.tts.engine.pocket.PocketGraphConfig,
        label: String,
        profileDir: File?,
    ): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(cfg.threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Memory-pattern optimization: disabling it tanks RTF. (Its
            // interaction with output pinning, P-V, caused a chunk-boundary
            // glitch; pinning was reverted and later removed, #15.)
            setMemoryPatternOptimization(true)
            // P-T: flip [VERBOSE_ORT_DIAGNOSTIC] to true and run one synth to
            // capture node placement in logcat (filter `adb logcat -s onnxruntime`).
            // Confirms which ops fall back to CPU EP (looking for
            // `DynamicQuantizeLinear`, fused `Attention`, anything tagged
            // "fallback to CPU EP" / "Node placed on"). Flip back to false after
            // capture — VERBOSE per-run logging swamps logcat.
            if (VERBOSE_ORT_DIAGNOSTIC) {
                setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_VERBOSE)
                setSessionLogVerbosityLevel(0)
                Log.w(TAG, "ORT verbose diagnostic ENABLED for $label — disable after capture")
            }
            if (profileDir != null) enableProfiling(File(profileDir, label).absolutePath)
            // Spinning keeps the intra-op threads hot between the many
            // short calls of the AR loop instead of paying a wake-up each.
            // XNNPACK has its own pthread pool, and spinning ORT threads
            // fight it for cores (ORT warns about it).
            addConfigEntry("session.intra_op.allow_spinning", if (cfg.spin) "1" else "0")
            // XNNPACK execution provider. ORT falls back to the CPU EP for
            // any op XNNPACK doesn't support (flow_lm_main's MatMulInteger
            // among them). Wrapped because XNNPACK is optional in some
            // onnxruntime-android builds; without it the CPU EP runs alone.
            if (cfg.xnnpack) {
                try {
                    addXnnpack(mapOf("intra_op_num_threads" to cfg.threads.toString()))
                } catch (t: Throwable) {
                    Log.w(TAG, "XNNPACK EP unavailable for $label; using CPU EP only", t)
                }
            }
        }
    }

    /** Debug knob `pocket.ortProfile`: close every session's profile and log where it went. */
    private fun endOrtProfiling() {
        for ((name, s) in listOf(
            "text" to textCondSession, "dec" to mimiDecoderSession,
            "main" to flowLmMainSession, "flow" to flowLmFlowSession,
        )) {
            runCatching { s?.endProfiling() }
                .onSuccess { Log.i(PERF_TAG, "pocket ortProfile $name=$it") }
                .onFailure { Log.w(TAG, "endProfiling($name) failed: ${it.message}") }
        }
    }

    /**
     * Run a tiny throwaway synth at the end of [doLoad] to amortize
     * ORT's first-inference JIT/kernel-compile cost. Without this,
     * the first user-triggered synth pays an extra ~500 ms before any
     * audio comes back. With this, that cost is folded into engine
     * load (which the user already waits for once per process).
     *
     * What we warm up:
     *   - the default voice's embedding ([embeddingForVoice]: its shared latent × the speaker projection)
     *   - text_conditioner + flow_lm_main + flow_lm_flow (via 2 AR steps)
     *   - mimi_decoder (via [runMimiDecoder])
     *
     * Failures here are non-fatal — the engine still loads, just
     * without warm caches. Logged so we know if a build silently
     * regressed warmup.
     */
    private suspend fun warmupSynth() {
        val tStart = System.currentTimeMillis()
        // A release waits for the synth lock this holds: its cancel aborts the
        // prefill (most of the warm-up, ~0.6 s on a 6a) or the decode, and
        // between runs the warm-up gives up by itself (#443).
        fun released() = (releaseRequested.get() > 0).also { if (it) Log.d(TAG, "warmup dropped: the engine is being released") }
        try {
            if (released()) return
            val bundle = bundle ?: return
            val tokenizer = tokenizer ?: return
            val voiceName = voiceToRender(PocketLanguages.defaultVoiceKeyFor(engineName))
            val voiceEmb = embeddingForVoice(voiceName)
            val preprocessed = modelText(preprocessForPocket("Hi.", bundle), bundle)
            val tokens = tokenizer.encode(preprocessed)
            val phases = ArrayList<PhaseSpan>(2)
            var started: ArSession? = null
            val ar = try {
                abortableInference(engineName, { OrtRunAbort() }) { abort ->
                    startArSession(bundle, voiceEmb, tokens, preprocessed, phases = phases, abort = abort).also { started = it }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                started?.carry?.close() // cancelled just as the prefill finished
                throw c
            }
            for (p in phases) {
                Log.d(PERF_TAG, "pocket warmup prefill ${p.name}=${p.ms}ms${p.detail?.let { " ($it)" } ?: ""}")
            }
            val latents = ArrayList<FloatArray>(3)
            try {
                repeat(2) {
                    if (released()) return
                    val step = stepAr(ar) ?: return@repeat
                    latents.add(step.latent)
                }
            } finally {
                ar.carry.close()
            }
            if (released()) return
            if (latents.isNotEmpty()) {
                val flat = FloatArray(latents.size * bundle.latentDim)
                var pos = 0
                for (l in latents) {
                    System.arraycopy(l, 0, flat, pos, bundle.latentDim)
                    pos += bundle.latentDim
                }
                runMimiDecoder(bundle, flat, mimiState ?: return)
            }
            Log.i(TAG, "Pocket warmup synth completed in ${System.currentTimeMillis() - tStart} ms")
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Pocket warmup failed (non-fatal): ${t.message}")
        }
    }

    /**
     * Load an ONNX session by path, on every ABI. ORT reads the file and
     * parses it into memory of its own; `createSession(ByteArray)` parses the
     * same bytes but needs the whole file in one Java array first (76 MB for
     * `flow_lm_main`), which a 32-bit phone's heap limit may not hold (#413).
     */
    private fun createSession(
        ort: OrtEnvironment,
        opts: OrtSession.SessionOptions,
        fileName: String,
    ): OrtSession = ort.createSession(File(engineDir, fileName).absolutePath, opts)

    /**
     * Synthesize the full input as one merged PCM buffer. Delegates to
     * [synthesizeStream] + concat — the streaming path chunks input
     * internally via [TextChunker] to respect Pocket's 50-token-per-
     * AR-session limit. Going through it from `synthesize` too means
     * anyone passing full text in one call gets correct behaviour
     * without needing to know the chunking rules.
     */
    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): SynthAudio = withContext(Dispatchers.Default) {
        // Pocket does its own phonemization upstream of ORT; the
        // phonemization-language knob doesn't apply.
        val parts = ArrayList<ShortArray>()
        var sampleRate = 0
        synthesizeStream(
            text, voiceId, speed, phonemizationLanguage,
            sentencePauseMs = sentencePauseMs,
        ).collect { chunk ->
            parts.add(chunk.pcm)
            sampleRate = chunk.sampleRate
        }
        if (parts.isEmpty()) {
            return@withContext SynthAudio(
                pcm = ShortArray(0),
                sampleRate = bundle?.sampleRate ?: PocketVoiceCatalog.SAMPLE_RATE,
            )
        }
        val total = parts.sumOf { it.size }
        val merged = ShortArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, merged, pos, p.size)
            pos += p.size
        }
        SynthAudio(pcm = merged, sampleRate = sampleRate)
    }

    /**
     * Render [text] chunk by chunk (sentence-sized mini-chunks of at most
     * [PocketBundle.maxTokenPerChunk] tokens; each starts from fresh
     * flow_lm and mimi state, matching upstream's `_decode_audio_worker`),
     * sending audio in slices as it is decoded ([streamChunks], #15 "E").
     * The whole-chunk pipeline with its adaptive K-chunk pre-roll
     * (alpha.7) was removed in #15: streaming started sound 5× sooner on
     * the 6a and never ran dry.
     */
    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = channelFlow {
        // Marked audio is heard later than emitted (#163): the horizon allows for it.
        val markingDelay = MarkingDelay.of(coroutineContext)
        // TTFA diagnostic: split the load wait from the first render, so a
        // cold start's load + warmup shows up apart from synthesis.
        val streamStartNs = System.nanoTime()
        val (bundle, tokenizer) = loadedForPlanning()
        val loadWaitMs = (System.nanoTime() - streamStartNs) / 1_000_000

        // `speed` is deliberately unused: the AR graphs have no speed input.
        // The services time-stretch instead — see [supportsNativeSpeed].

        val voiceName = voiceToRender(voiceId)

        // Chunking as Kokoro had it (#209 removed it): sentence-only splits, never
        // mid-word, pack tiny adjacent sentences via `minChars` so a 5-char
        // "Yes." doesn't waste an AR session as its own chunk. Pocket used
        // to chunk by tokens (cap 25), which produced orphan fragments
        // ("Outside,") when a long sentence got comma-split — every
        // chunk boundary breaks Pocket's prosody seed, so it sounded
        // choppy. Post-process pass below enforces the model's hard
        // token limit on the rare 255-char chunk that exceeds it.
        // The alias's pause between sentences (#96): with one set, each
        // paragraph is prepared and chunked on its own (the preprocessing
        // collapses blank lines), and each outer chunk carries the pause that
        // follows it. At Natural this is the one plan it always was.
        val outerPlan = SentenceGaps.byParagraph(text.trim(), sentencePauseMs) { paragraph, _ ->
            pocketOuterChunks(preprocessForPocket(paragraph, bundle), sentencePauseMs, language?.shortOpeningsApart == true)
        }
        val outerChunks = outerPlan.map { it.first }
        val miniChunks = ArrayList<String>(outerChunks.size)
        // The pause follows an outer chunk's last mini-chunk.
        val pauseAfter = ArrayList<Int>(outerChunks.size)
        for ((oi, chunk) in outerChunks.withIndex()) {
            // A chunk with nothing the model can read (Hindi "!!!") has nothing to say.
            if (modelText(chunk, bundle).isBlank()) continue
            val tokenCount = tokenizer.encode(modelText(chunk, bundle)).size
            val before = miniChunks.size
            if (tokenCount <= bundle.maxTokenPerChunk) {
                miniChunks.add(chunk)
            } else {
                // Safety net: a single sentence packs more tokens than the
                // model can handle. Fall back to the old token-aware
                // sub-splitter (commas → words) for this chunk only.
                Log.d(TAG, "outer chunk has $tokenCount tokens > ${bundle.maxTokenPerChunk}; sub-splitting")
                miniChunks.addAll(chunkPocketByTokens(chunk, tokenizer, bundle, bundle.maxTokenPerChunk))
            }
            for (i in before until miniChunks.size) pauseAfter.add(if (i == miniChunks.size - 1) outerPlan[oi].second else 0)
        }
        // Heard before this render's paragraph was interrupted (#420).
        val skipped = SkipPieces.count(coroutineContext, miniChunks)
        val places = miniChunks.indices.map { TextPiece.of(miniChunks, it) }.drop(skipped)
        miniChunks.subList(0, skipped).clear()
        pauseAfter.subList(0, skipped).clear()
        if (miniChunks.isEmpty()) return@channelFlow
        Log.d(TAG, "synthesizeStream: ${miniChunks.size} mini-chunk(s) from ${outerChunks.size} outer chunk(s)")
        for ((i, c) in miniChunks.withIndex()) {
            Log.d(TAG, "  chunk[$i] (${c.length} chars): \"${c.take(80)}${if (c.length > 80) "…" else ""}\"")
        }
        val pace = RenderMode.paceFor(engineName, settingsRepository, ctx.filesDir, playbackRate, pieces = miniChunks.size)

        // Everything that touches an ORT session runs under synthLock, and the
        // decoder coroutine ([streamChunks]) is a child of streamChunks' own
        // scope, so when the AR loop throws (Stop's ensureActive, the release
        // check) the scope cancels and then WAITS for an in-flight decode
        // before the lock is let go: otherwise release() could close
        // mimi_decoder mid-run() (native SIGSEGV).
        // A release can run while this waits on the lock (an uninstall, an
        // update's swap): lockLoaded then loads the engine again, and the
        // render uses that load's bundle (#142).
        // The render never suspends on its consumer while holding the lock
        // (#309 H1): its audio goes out through [LockedRender], and between
        // mini-chunks it lets go of the lock when the consumer has stopped
        // taking audio (the reader's permit closed, the article paused) or
        // another caller waits (TalkBack on this engine, release()). That is
        // safe because each mini-chunk starts from fresh flow_lm and mimi
        // state; what the gap can change is re-checked when it takes the lock
        // back: after a release it loads the engine again and goes on with the
        // same model (it fails if a different one came in), and another
        // request's reset of the engine's fields is undone.
        val turn = horizonTurns.turn(markingDelay, pace::rate)
        val render = LockedRender<SynthAudio>(this, channel, synthLock) { a ->
            turn.emitted((a.pcm.size * 1000.0 / a.sampleRate / pace.rate()).toLong())
        }
        try {
            render.lockLoaded({ ensureLoadedSuspending() }, { env != null })
            var releasesSeen = releases
            // Under the lock (#309 L5): a request queued behind a render mustn't reset the running one's horizon.
            turn.take()
            val loaded = this@PocketEngine.bundle ?: error("bundle missing after load")
            var voiceEmb = embeddingForVoice(voiceName)
            seed?.let { random.setSeed(it) }
            val temperature = temperatureFor(voiceName)
            noiseStd = temperature.noiseStd
            Log.d(TAG, "request temperature=${temperature.temperature} (${temperature.source.label})")
            // #228: the voice's level on this engine, from the voice roster.
            val gainDb = PocketPcm.gainDbFor(engineName, voiceName)
            // #237: its tone fix, if it has one (a high shelf, before the limiter).
            val shelf = if (voiceEq) PocketVoiceEq.shelfFor(engineName, voiceName) else null
            Log.d(TAG, "request voice=$voiceName gain=${gainDb}dB" + (shelf?.let { " eq=highshelf ${it.freqHz}Hz ${it.gainDb}dB s=${it.slope}" } ?: ""))
            val retaken: suspend () -> Unit = {
                if (releases != releasesSeen) {
                    // #309 review: released while this render let go of the lock (an
                    // update's swap, a reinstall, during a paused read). The next
                    // mini-chunk starts from fresh state anyway, so load again and go on,
                    // rather than fail the article on resume. Holding synthLock while
                    // taking loadLock is release()'s own order, so it can't deadlock.
                    ensureLoadedSuspending()
                    check(this@PocketEngine.bundle == loaded) { "Pocket engine replaced by a different model mid-synthesis" }
                    voiceEmb = embeddingForVoice(voiceName)
                    releasesSeen = releases
                    Log.i(TAG, "engine released while a render waited for its consumer: loaded again, continuing")
                }
                noiseStd = temperature.noiseStd
                turn.take()
            }
            streamChunks(
                render, retaken, turn, loaded, { voiceEmb }, miniChunks, playbackRate, pace, streamStartNs, loadWaitMs,
                pauseAfter, PocketPcm.dbToLinear(gainDb), shelf, places,
            )
            if (profileRequestsLeft > 0 && --profileRequestsLeft == 0) endOrtProfiling()
        } catch (t: Throwable) {
            render.failed(t)
        } finally {
            render.unlock()
        }
        render.finish()
    }.flowOn(Dispatchers.Default)

    /**
     * One slice of latent frames for the decoder. A chunk's [last] job may
     * have no frames (the slice before it took them all); it just ends the
     * chunk's decode.
     */
    internal class DecodeJob(
        val chunk: Int,
        val slice: Int,
        /** The slice's index in the request's [PocketSliceClock], or -1 for an empty job. */
        val clockIndex: Int,
        val latents: FloatArray,
        val frames: Int,
        val last: Boolean,
        val chunkStartNs: Long,
        /** Frames in the whole chunk (set on its last job). */
        val chunkFrames: Int,
    )

    /**
     * The decoder side of [streamChunks]: one mimi state per chunk, decoded
     * a slice at a time (exact: every slice is within the ring limit,
     * [PocketMimiBatch]). Used by one thread at a time. [onDecoded] gets
     * each slice's audio and decode time. A slice's last 40 ms go out with
     * the next one, and the chunk's last 40 ms fade out ([PocketChunkFade],
     * #223), so an empty last job carries that tail (null only for a chunk
     * with no frames). Then the voice's gain and [PocketLimiter] (#233), one
     * per request: its 5 ms look-ahead comes out of each slice too, and goes
     * out on the chunk's last job.
     */
    private inner class SliceDecoder(
        private val bundle: PocketBundle,
        private val gain: Float,
        shelf: PocketShelf?,
        private val places: List<TextPiece>,
        private val onDecoded: suspend (SynthAudio?, DecodeJob, Double) -> Unit,
    ) {
        private var carry: PocketStateCarry? = null
        private var times = PocketTimes()
        private var chunkDecodeNs = 0L
        private val fade = PocketChunkFade(bundle.sampleRate * PocketChunkFade.FADE_MS / 1000)
        private val limiter = PocketLimiter(bundle.sampleRate)
        private val eq = shelf?.let { PocketBiquad.highShelf(bundle.sampleRate, it) }

        suspend fun decode(job: DecodeJob) {
            if (job.slice == 0) {
                close()
                times = PocketTimes()
                chunkDecodeNs = 0L
                fade.reset()
            }
            var pcm = FloatArray(0)
            var decodeNs = 0L
            if (job.frames > 0) {
                val c = carry ?: PocketStateCarry(
                    // Read per chunk, not kept: a reload between chunks (#309 review) replaces it.
                    PocketStateCarry.bindSlots(
                        env ?: error("ORT env missing"), bundle.mimiStateManifest,
                        mimiState ?: error("mimi state missing — engine not loaded?"),
                    ),
                ).also { carry = it }
                val t0 = System.nanoTime()
                pcm = decodeMimiChunk(bundle, job.latents, job.frames, c, times)
                decodeNs = System.nanoTime() - t0
                chunkDecodeNs += decodeNs
                times.decodedFrames += job.frames
                Log.d(PERF_TAG, "pocket slice chunk=${job.chunk} slice=${job.slice} frames=${job.frames} decode=${decodeNs / 1_000_000}ms")
            }
            // An empty last job still sends the chunk's held-back tail, faded (#223).
            val faded = fade.next(pcm, job.last)
            // #233, #237: gain, the voice's EQ, then the limiter; EQ and limiter carry state across slices and chunks.
            val out = if (outputStage) {
                PocketPcm.scale(faded, gain)
                eq?.process(faded)
                limiter.next(faded, job.last)
            } else {
                faded
            }
            val audio = if (out.isEmpty()) null else SynthAudio(
                PocketPcm.toPcm16(out), bundle.sampleRate, resumePoint = job.slice == 0, piece = places[job.chunk],
            )
            if (job.last) {
                Log.d(PERF_TAG, times.decodeLine(job.chunk, chunkDecodeNs / 1_000_000))
                close()
            }
            onDecoded(audio, job, decodeNs / 1e6)
        }

        fun close() {
            carry?.close()
            carry = null
        }
    }

    /**
     * #15 "E" — streamed render. Each chunk's latent frames go to the
     * decoder in slices as the AR loop produces them, cut by deadline
     * ([PocketSliceClock]: the first after 6 frames, each later one before
     * playback could run dry), and each decoded slice is sent at once, or
     * held in a [PocketSliceBank] when a render slower than playback needs
     * a head start ([PocketStreamPlan.holdMs]). In chunk mode (#54, decided
     * per mini-chunk by [pace], at the speed it will be heard at) a
     * [PieceGate] in front of the bank holds the mini-chunk's slices until
     * the rest of it can't run dry ([PocketStreamPlan.chunkRest]), or until
     * it is fully decoded, so a wait falls between sentences. The cut rule
     * and the first-sound bank keep [playbackRate], the request's; only the
     * gate follows a speed change mid-request. With [STREAM_OVERLAP] the
     * decoder runs on its own coroutine, overlapping the AR steps; the
     * decoder's coroutine is a child of this scope, so a cancelled render
     * still waits for a decode in flight before [synthLock] is released
     * (same rule as the whole-chunk pipeline).
     *
     * Audio goes to [render], never straight into the flow (#309 H1). Between
     * two mini-chunks, when [LockedRender.shouldHandOver] says so, it waits for
     * the decoder to finish the chunk (nothing then runs under the lock), lets
     * go of the lock until the consumer has taken the audio, and calls
     * [retaken] once it has the lock back.
     */
    private suspend fun streamChunks(
        render: LockedRender<SynthAudio>,
        retaken: suspend () -> Unit,
        /** This render's turn at [horizon] ([HorizonTurns]). */
        turn: HorizonTurns.Turn,
        bundle: PocketBundle,
        /** The voice's embedding, read per mini-chunk: [retaken] reads it again after a reload. */
        voiceEmb: () -> FloatArray,
        miniChunks: List<String>,
        playbackRate: Float,
        pace: RequestPace,
        streamStartNs: Long,
        loadWaitMs: Long,
        /** Per mini-chunk: the ms of silence that follow it, an alias's pause (#96). */
        pauseAfter: List<Int>,
        /** The voice's output gain, linear ([PocketPcm.gainDbFor], #228). */
        gain: Float,
        /** The voice's high shelf ([PocketVoiceEq], #237), or null. */
        shelf: PocketShelf?,
        /** Per mini-chunk: its place in the text. */
        places: List<TextPiece>,
    ) = coroutineScope {
        val tokenizer = tokenizer ?: error("tokenizer missing")
        val chunkTokens = miniChunks.map { tokenizer.encode(modelText(preprocessForPocket(it, bundle), bundle)).size }
        val bank = PocketSliceBank<SynthAudio>()
        val bankLock = Mutex()
        val frameMs = 1000.0 / bundle.frameRate
        val overlap = streamMode == STREAM_OVERLAP
        val rate = playbackRate.coerceAtLeast(0.01f)
        val playedFrameMs = frameMs / rate
        // Chunk mode (#54): the gate sits in front of the bank. Each chunk's
        // AR progress is the AR thread's, read by the decoder: a job's channel
        // hand-off makes it at least as fresh as that job. chunkRest already
        // charges one slow decode per piece, so the gate adds none.
        var gateChunk = 0
        val gate = PieceGate<SynthAudio>(slowSlice = null, rate = pace::rate, delayMs = horizon::delayMs) { heldMs, slices, rest ->
            Log.d(PERF_TAG, "pocket chunk-mode release chunk=$gateChunk held=${heldMs}ms slices=$slices rest=$rest")
        }
        val generated = IntArray(miniChunks.size)
        val finished = BooleanArray(miniChunks.size)
        var decodedInChunk = 0
        var firstSent = false
        suspend fun send(audio: List<SynthAudio>) {
            for (a in audio) {
                if (!firstSent) {
                    firstSent = true
                    val ttfa = (System.nanoTime() - streamStartNs) / 1_000_000
                    Log.d(PERF_TAG, "pocket TTFA=${ttfa}ms (loadWait=${loadWaitMs}ms + producePath=${ttfa - loadWaitMs}ms) stream=$streamMode")
                }
                Log.d(PERF_TAG, "pocket send audio=${a.pcm.size * 1000L / a.sampleRate}ms")
                render.put(a)
            }
        }
        // The AR loop's pace (ms per step, not the prefill, not an inline
        // decode): last request's until this one has two frames.
        var arMs = streamArMsPerFrame
        var lastFrameNs = 0L
        var firstFrameNs = 0L
        var stepsTimed = 0
        // Chunk 0's voice prompt (phase 1) when it wasn't cached: later chunks
        // never pay it, so the hold's per-chunk prefill leaves it out.
        var chunk0PromptMs = 0L
        // Until a slice has been decoded, assume decoding costs what the AR step does.
        val decodeMs = { n: Int -> if (decodeCost.isEmpty) n * arMs else decodeCost.ms(n) }
        val clock = PocketSliceClock(decodeBatch, playedFrameMs, decodeMs, overlap, decodeSafety)
        // System TTS measures the render for the next request's chunk mode (#404).
        val meter = coroutineContext[RenderMeter]
        var chunk0Frames = 0
        var holdTimer: Job? = null
        val decoder = SliceDecoder(bundle, gain, shelf, places) { audio, job, ms ->
            val nowMs = System.nanoTime() / 1e6
            if (job.clockIndex >= 0) clock.decoded(job.clockIndex, nowMs)
            if (job.frames > 0) decodeCost.add(job.frames, ms)
            if (job.slice == 0) decodedInChunk = 0
            meter?.decoded(job, nowMs, frameMs)
            decodedInChunk += job.frames
            if (audio != null && bank.releaseAtMs == null) {
                // First slice of the request: hold the first sound if the
                // render can't keep up with playback (never at 1x on the 6a).
                val framesPerToken = streamMsPerToken / frameMs
                val estFrames = chunkTokens.mapIndexed { i, tokens ->
                    val est = (tokens * framesPerToken).toInt()
                    if (i == 0) maxOf(est, chunk0Frames + 1) else est
                }
                // arMs, firstFrameNs, chunk0Frames and chunk0PromptMs are the AR
                // thread's, read here unsynchronised: all were written before
                // this slice was submitted, and a stale arMs only skews one
                // estimate (benign).
                val prefillMs = (firstFrameNs - job.chunkStartNs) / 1e6 - arMs - chunk0PromptMs
                val holdMs = PocketStreamPlan.holdMs(
                    estFrames, decodeBatch, arMs, prefillMs, decodeMs, overlap, playedFrameMs, decodeSafety,
                ).coerceAtMost(STREAM_HOLD_CAP_MS)
                clock.holdMs = holdMs
                bank.releaseAtMs = nowMs.toLong() + holdMs.toLong()
                Log.d(
                    PERF_TAG,
                    "pocket hold=${holdMs.toLong()}ms ar=${"%.1f".format(arMs)}ms/f " +
                        "dec(6)=${decodeMs(6).toLong()} dec(46)=${decodeMs(46).toLong()}ms " +
                        "estFrames=$estFrames rate=$playbackRate",
                )
                if (holdMs > 0) {
                    holdTimer = launch {
                        kotlinx.coroutines.delay(holdMs.toLong())
                        bankLock.withLock { send(bank.flush()) }
                    }
                }
            }
            if (job.last && job.chunkFrames > 0) {
                val audioMs = job.chunkFrames * frameMs
                val rtf = (System.nanoTime() - job.chunkStartNs) / 1e6 / audioMs
                streamMsPerToken = 0.5 * streamMsPerToken + 0.5 * (audioMs / chunkTokens[job.chunk].coerceAtLeast(1))
                Log.d(PERF_TAG, "pocket chunk=${job.chunk} rtf=${"%.2f".format(rtf)} audio=${audioMs.toLong()}ms")
            }
            bankLock.withLock {
                val sendMs = System.nanoTime() / 1_000_000
                if (job.slice == 0) {
                    val mode = pace.pieceMode()
                    horizon.follow(mode.playbackRate)
                    gate.startPiece(mode.chunk)
                    gateChunk = job.chunk
                }
                if (audio != null) {
                    val sliceMs = audio.pcm.size * 1000.0 / audio.sampleRate
                    val released = gate.offer(audio, sliceMs, sendMs, horizon.requestRemainingMs().toDouble()) {
                        if (job.last) {
                            emptyList()
                        } else {
                            PocketStreamPlan.chunkRest(
                                estFrames = PocketStreamPlan.chunkEstFrames(chunkTokens[job.chunk], streamMsPerToken, frameMs),
                                generatedFrames = generated[job.chunk],
                                decodedFrames = decodedInChunk,
                                finished = finished[job.chunk],
                                sliceFrames = minOf(maxOf(job.frames, PocketSliceClock.MIN_SLICE_FRAMES), maxOf(decodeBatch, 1)),
                                arMsPerFrame = arMs,
                                decodeMs = decodeMs,
                                overlap = overlap,
                                frameMs = frameMs,
                                decodeSafety = decodeSafety,
                            )
                        }
                    }
                    for (a in released) send(bank.offer(a, sendMs))
                }
                if (job.last) for (a in gate.endPiece(sendMs)) send(bank.offer(a, sendMs))
                // After the sentence's last slice, so a chunk-mode gate never holds it.
                if (job.last && pauseAfter[job.chunk] > 0) {
                    send(bank.offer(SentenceGaps.silence(pauseAfter[job.chunk], bundle.sampleRate), sendMs))
                }
            }
        }
        // Bounded, so the AR loop waits when the decoder falls behind. A
        // consumer that stops taking audio (the Narrator's read-ahead permit)
        // stops the render at the next chunk boundary instead ([render]).
        val jobs = Channel<DecodeJob>(DECODE_QUEUE)
        // Chunks whose last job has been decoded: a hand-over waits for the chunk before it.
        val chunksDecoded = MutableStateFlow(0)
        suspend fun decode(job: DecodeJob) {
            decoder.decode(job)
            if (job.last) chunksDecoded.update { it + 1 }
        }
        val worker = if (overlap) {
            launch(Dispatchers.Default) {
                try {
                    for (job in jobs) {
                        // A queued job is received without suspending, so it
                        // would not see the AR side's failure on its own.
                        ensureActive()
                        decode(job)
                    }
                } finally {
                    decoder.close()
                }
            }
        } else {
            null
        }
        suspend fun submit(job: DecodeJob) = if (worker != null) jobs.send(job) else decode(job)
        try {
            for ((idx, miniChunk) in miniChunks.withIndex()) {
                if (idx > 0) {
                    val backedUp = render.backedUp
                    render.boundary(
                        idle = {
                            // #309 H1: no ORT run of this render may be in flight while another caller holds the lock.
                            chunksDecoded.first { it >= idx }
                            Log.d(PERF_TAG, "pocket hand-over before chunk=$idx backedUp=$backedUp")
                        },
                        retaken = {
                            retaken()
                            Log.d(PERF_TAG, "pocket retook the lock before chunk=$idx")
                        },
                    )
                }
                val chunkStartNs = System.nanoTime()
                var slice = 0
                var chunkFrames = 0
                val pending = ArrayList<FloatArray>(decodeBatch)
                suspend fun cut(last: Boolean) {
                    val n = pending.size
                    val flat = FloatArray(n * bundle.latentDim)
                    for (i in 0 until n) System.arraycopy(pending[i], 0, flat, i * bundle.latentDim, bundle.latentDim)
                    pending.clear()
                    val t0 = System.nanoTime()
                    val index = if (n > 0) clock.submitted(n, t0 / 1e6).first else -1
                    if (last) finished[idx] = true
                    submit(DecodeJob(idx, slice++, index, flat, n, last, chunkStartNs, if (last) chunkFrames else 0))
                }
                val onPrompt = { ms: Long -> if (idx == 0) chunk0PromptMs = ms }
                generateChunkLatents(bundle, voiceEmb(), miniChunk, idx, onPrompt) { latent ->
                    val nowNs = System.nanoTime()
                    if (chunkFrames > 0) {
                        val interval = (nowNs - lastFrameNs) / 1e6
                        arMs = if (stepsTimed++ == 0) interval else 0.8 * arMs + 0.2 * interval
                    }
                    if (firstFrameNs == 0L) firstFrameNs = nowNs
                    if (idx == 0) chunk0Frames++
                    chunkFrames++
                    generated[idx] = chunkFrames
                    pending.add(latent)
                    if (clock.shouldCut(pending.size, nowNs / 1e6, arMs)) cut(last = false)
                    lastFrameNs = System.nanoTime()
                }
                cut(last = true)
            }
            jobs.close()
            worker?.join()
            bankLock.withLock { send(bank.flush()) }
            streamArMsPerFrame = arMs
        } catch (t: Throwable) {
            // Cancelled or failed: what this stream sent has been cut off.
            turn.clear()
            throw t
        } finally {
            // A render shorter than its hold ends here, not when the timer fires.
            holdTimer?.cancel()
            jobs.close()
            if (worker == null) decoder.close()
        }
    }

    /**
     * AR loop for one mini-chunk: each latent frame goes to [onLatent] as
     * it is generated. Uses `flow_lm_main` + `flow_lm_flow` only, so it can
     * run while `mimi_decoder` decodes earlier frames on another thread.
     */
    private suspend fun generateChunkLatents(
        bundle: PocketBundle,
        voiceEmb: FloatArray,
        miniChunk: String,
        chunkIdx: Int,
        /** Time spent running the voice prompt (0 when cached). */
        onPrompt: (Long) -> Unit,
        onLatent: suspend (FloatArray) -> Unit,
    ) {
        val tokenizer = tokenizer ?: error("tokenizer missing")
        val preprocessed = modelText(preprocessForPocket(miniChunk, bundle), bundle)
        val tokens = tokenizer.encode(preprocessed)
        if (tokens.size > bundle.maxTokenPerChunk) {
            Log.w(
                TAG,
                "Mini-chunk has ${tokens.size} tokens (cap ${bundle.maxTokenPerChunk}); " +
                    "chunker should have prevented this — output may skip words.",
            )
        }

        // P-AM.1: time the per-chunk prefill (phase 1 voice cond + phase 2
        // text cond) so logcat shows prefill vs AR-loop share directly.
        val phases = ArrayList<PhaseSpan>(2)
        val ar = startArSession(bundle, voiceEmb, tokens, preprocessed, phases = phases)
        for (p in phases) {
            Log.d(PERF_TAG, "pocket chunk=$chunkIdx prefill ${p.name}=${p.ms}ms${p.detail?.let { " ($it)" } ?: ""}")
        }
        val prompt = phases.first()
        onPrompt(if (prompt.detail == "cached") 0L else prompt.ms)
        try {
            arLoop(ar, miniChunk, chunkIdx, onLatent)
        } finally {
            ar.carry.close()
        }
    }

    /** [generateChunkLatents]' frame loop, from a primed [ar]. */
    private suspend fun arLoop(
        ar: ArSession,
        miniChunk: String,
        chunkIdx: Int,
        onLatent: suspend (FloatArray) -> Unit,
    ) {
        var frames = 0
        // P-AD diagnostics: track latent magnitude + EOS so a glitchy chunk's
        // logcat distinguishes the two leading theories (per adversarial
        // review): (1) EOS-failure → over-generation (eosFired=false,
        // frames==maxFrames); (2) bad noise draw → AR divergence (peakLatentAbs
        // blows up / nonFinite=true). The corruption persists across a whole
        // chunk because the AR loop feeds previousLatent=nextLatent forward.
        var peakLatentAbs = 0f
        var sawNonFinite = false
        val loopStartNs = System.nanoTime()
        while (true) {
            // Cooperative cancellation. The AR step is a non-suspend ORT
            // native call (~50–100 ms on Pixel 8a depending on EP/thread
            // count); without this check, a Stop tap couldn't take effect
            // until the current mini-chunk finished its full AR loop.
            coroutineContext.ensureActive()
            check(releaseRequested.get() == 0) { "Pocket engine released mid-synthesis" }
            val step = stepAr(ar) ?: break
            for (v in step.latent) {
                if (!v.isFinite()) { sawNonFinite = true; continue }
                val a = if (v < 0f) -v else v
                if (a > peakLatentAbs) peakLatentAbs = a
            }
            frames++
            onLatent(step.latent)
        }

        Log.d(PERF_TAG, ar.times.arLine(chunkIdx, (System.nanoTime() - loopStartNs) / 1_000_000))

        // Per-chunk summary. WARN on the two failure signatures; INFO otherwise.
        // A length, never the text: info and warn survive into release builds.
        val summary = "Pocket chunk $chunkIdx: frames=$frames/${ar.maxFrames} " +
            "eosFired=${ar.eos.firedAt >= 0}@${ar.eos.firedAt} ignored=${ar.eos.rejected.size} " +
            "peakLatentAbs=${"%.2f".format(peakLatentAbs)} nonFinite=$sawNonFinite " +
            "chars=${miniChunk.length}"
        ar.eosLogits?.let { Log.d(TAG, "EOS trace chunk $chunkIdx: $it") }
        if (ar.eos.firedAt < 0 || sawNonFinite) {
            Log.w(TAG, "SUSPECT $summary")
        } else {
            Log.i(TAG, summary)
        }
    }

    /**
     * Token-aware sentence chunker for Pocket. Mirrors upstream
     * `split_into_best_sentences` (tts_model.py:978):
     *
     *  1. Apply [preprocessForPocket] (uppercase, trailing period,
     *     whitespace norm) to the whole input.
     *  2. Split on sentence boundaries `[.!?]` followed by whitespace.
     *  3. Any sentence exceeding [maxTokens] sub-splits on `,;:`.
     *  4. Any sub-segment still exceeding [maxTokens] falls through to
     *     greedy word packing ([PocketTokenSplit.byWords]; a single word
     *     over the limit is cut into pieces).
     *  5. Greedy bin-pack consecutive segments into chunks ≤ maxTokens.
     *
     * Returns a list of textual chunks (each safe to feed to
     * [generateChunkLatents] without exceeding [PocketBundle.maxTokenPerChunk]).
     */
    private fun chunkPocketByTokens(
        text: String,
        tokenizer: PocketTokenizer,
        bundle: PocketBundle,
        maxTokens: Int,
    ): List<String> {
        val preprocessed = preprocessForPocket(text.trim(), bundle)
        if (preprocessed.isEmpty()) return emptyList()

        // Step 1: split into sentences.
        val sentences = SENTENCE_SPLIT_REGEX.split(preprocessed)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return emptyList()

        // Every count is of the text as [generateChunkLatents] encodes it:
        // preprocessForPocket capitalises it and may append a `.`, one more
        // token, so a chunk measured raw could still go over the limit there.
        val chunkTokens = { chunk: String -> tokenizer.encode(modelText(preprocessForPocket(chunk, bundle), bundle)).size }

        // Step 2: refine — sub-split oversized sentences.
        val segments = ArrayList<String>(sentences.size * 2)
        for (s in sentences) {
            if (chunkTokens(s) <= maxTokens) {
                segments.add(s)
                continue
            }
            val parts = COMMA_SPLIT_REGEX.split(s)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (parts.size > 1) {
                for (p in parts) {
                    if (chunkTokens(p) <= maxTokens) {
                        segments.add(p)
                    } else {
                        segments.addAll(PocketTokenSplit.byWords(p, maxTokens, chunkTokens))
                    }
                }
            } else {
                segments.addAll(PocketTokenSplit.byWords(s, maxTokens, chunkTokens))
            }
        }

        // Step 3: greedy bin-pack into chunks (none the model would read as nothing).
        return PocketTokenSplit.pack(segments.filter { modelText(it, bundle).isNotBlank() }, maxTokens, chunkTokens)
    }

    /**
     * The bundle and tokenizer, loaded, for planning the request's chunks. A
     * release can land between the load and these unlocked reads (an
     * update's swap, an uninstall): load again rather than fail the request
     * (C L6); the render itself re-checks under the lock ([LockedRender.lockLoaded]).
     */
    private suspend fun loadedForPlanning(): Pair<PocketBundle, PocketTokenizer> {
        repeat(PLANNING_LOAD_TRIES) {
            ensureLoadedSuspending()
            val b = bundle
            val t = tokenizer
            if (b != null && t != null) return b to t
            Log.i(TAG, "engine released right after loading: loading again")
        }
        error("bundle missing after load")
    }

    override fun release() {
        try {
            // Closing a session another thread is mid-run() on is a native
            // SIGSEGV, so release must exclude BOTH a concurrent load
            // (loadLock) and a concurrent synth (synthLock). A rendering
            // synthesizeStream holds synthLock, so we first raise
            // [releaseRequested] — the AR loop's per-frame check aborts the
            // synth within ~one frame — then take synthLock → loadLock and
            // close. That lock order can't deadlock: a render that loads the
            // engine again while it holds synthLock takes them in the same
            // order, and a load never waits on synthLock (the warm-up it
            // starts only tries it).
            // A count, not a flag (Fa L24): two releases at once must not let
            // the first one's end clear the second one's request.
            releaseRequested.incrementAndGet()
            // The warm-up holds synthLock too (#443): the cancel aborts its
            // prefill or decode, the flag ends it between runs.
            warmupJob?.cancel()
            try {
                kotlinx.coroutines.runBlocking {
                    synthLock.withLock { loadLock.withLock { releaseInternal() } }
                }
            } finally {
                releaseRequested.decrementAndGet()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "release() ignored failure: ${t.message}")
        }
    }

    private fun releaseInternal() {
        // One that hasn't started yet (it runs only under synthLock, held here).
        warmupJob?.cancel()
        warmupJob = null
        listOf(
            textCondSession,
            mimiDecoderSession,
            flowLmMainSession,
            flowLmFlowSession,
        ).forEach { s ->
            try { s?.close() } catch (_: Throwable) {}
        }
        textCondSession = null
        speakerProjection = null
        mimiDecoderSession = null
        flowLmMainSession = null
        flowLmFlowSession = null
        bundle = null
        tokenizer = null
        bosBeforeVoice = null
        // The init states are MB-scale direct buffers (on the Java heap, see
        // PocketInitStates) shared with the other Pocket engines; handing
        // them back is what frees them once the last engine lets go (this
        // @Singleton outlives the engine's files).
        mimiState?.let(PocketInitStates.shared::release)
        mimiState = null
        voicePrompt?.frame?.release()
        voicePrompt = null
        flowInitStates.values.forEach(PocketInitStates.shared::release)
        flowInitStates.clear()
        voiceEmbeddings.clear()
        releases++
        // OrtEnvironment is process-scoped; don't close it.
        env = null
    }

    // -- voice embedding cache -----------------------------------------------

    /**
     * [voiceName]'s voice embedding (`[V, conditioningDim]`, flat): its shared
     * latent in the APK times the download's speaker projection (#203), kept in
     * memory once made. These precomputed voices are the only ones there are
     * (#241): a voice with no latent can't be spoken.
     */
    private fun embeddingForVoice(voiceName: String): FloatArray {
        voiceEmbeddings[voiceName]?.let { return it }
        check(PocketVoiceLatents.has(engineDir, voiceName)) { "$engineName has no voice '$voiceName'" }
        val t0 = System.nanoTime()
        val dim = bundle!!.conditioningDim
        val w = speakerProjection
            ?: PocketVoiceLatents.readProjection(File(engineDir, PocketVoiceLatents.PROJECTION), dim).also { speakerProjection = it }
        val latent = PocketVoiceLatents.readLatent(voiceName) { ctx.assets.open(PocketVoiceLatentsData.ASSET) }
        val embedding = PocketVoiceLatents.project(latent, w, dim)
        Log.i(TAG, "voice $voiceName: shared latent × speaker projection, ${embedding.size / dim} frames, " +
            "${(System.nanoTime() - t0) / 1_000_000} ms")
        voiceEmbeddings[voiceName] = embedding
        return embedding
    }

    // -- flow LM pipeline ----------------------------------------------------

    /**
     * Live state of an in-flight autoregressive synthesis. Held across
     * many [stepAr] calls; not safe to share between synths.
     *
     * Carved out of the old monolithic `runFlowLm` so the AR loop can
     * be driven frame-by-frame from `synthesizeStream`'s flow builder
     * (the batched `synthesize` collects that same stream).
     */
    private class ArSession(
        val bundle: PocketBundle,
        val ort: OrtEnvironment,
        val main: OrtSession,
        val flow: OrtSession,
        /** flow_lm state (#15 "A"); the caller closes it when the loop ends. */
        val carry: PocketStateCarry,
        val maxFrames: Int,
        val eos: PocketEosGate,
        var previousLatent: FloatArray,
        var frameIdx: Int = 0,
        var done: Boolean = false,
        /** Every frame's EOS logit, with the `pocket.eosTrace` knob. */
        val eosLogits: StringBuilder? = null,
        val times: PocketTimes = PocketTimes(),
    ) {
        /**
         * Reusable buffers for the inner flow_lm_flow Euler loop. Pre-
         * allocated once at session start so [runFlowEuler] doesn't
         * `allocateDirect` 4 buffers per Euler step per frame. Layout:
         *   - cBuf    : conditioning vector (flowConditioningDim floats,
         *               written once per frame, read by every Euler step)
         *   - sBuf, tBuf : scalar timestep boundaries (1 float each)
         *   - xBuf    : current x vector (latentDim floats, updated each step)
         *   - flowOut : output read scratch (latentDim floats)
         *
         * Native order direct buffers ⇒ zero-copy at ORT's JNI layer.
         */
        val flowScratch: FlowEulerScratch = FlowEulerScratch(
            latentDim = bundle.latentDim,
            conditioningDim = bundle.flowConditioningDim,
        )

    }

    /**
     * Per-Euler-loop scratch buffers (see [ArSession.flowScratch]).
     * Lives for the AR session lifetime so the inner loop never allocates.
     */
    private class FlowEulerScratch(latentDim: Int, conditioningDim: Int) {
        val cBuf: java.nio.ByteBuffer = java.nio.ByteBuffer
            .allocateDirect(conditioningDim * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        val cFloatBuf: java.nio.FloatBuffer = cBuf.asFloatBuffer()

        val sBuf: java.nio.ByteBuffer = java.nio.ByteBuffer
            .allocateDirect(4).order(java.nio.ByteOrder.nativeOrder())
        val sFloatBuf: java.nio.FloatBuffer = sBuf.asFloatBuffer()

        val tBuf: java.nio.ByteBuffer = java.nio.ByteBuffer
            .allocateDirect(4).order(java.nio.ByteOrder.nativeOrder())
        val tFloatBuf: java.nio.FloatBuffer = tBuf.asFloatBuffer()

        val xBuf: java.nio.ByteBuffer = java.nio.ByteBuffer
            .allocateDirect(latentDim * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        val xFloatBuf: java.nio.FloatBuffer = xBuf.asFloatBuffer()

        /** Reusable read-out array — flow_lm_flow output bytes copied here per step. */
        val flowOut: FloatArray = FloatArray(latentDim)
    }

    private data class ArStepResult(val latent: FloatArray, val eosLogit: Float)

    /**
     * Run phase 1 (voice conditioning) and phase 2 (text conditioning),
     * leaving the flow_lm state primed for the autoregressive loop.
     * Returns the live AR session whose `carry` holds the post-priming
     * state ready for [stepAr] calls.
     *
     * [phases], when non-null, receives a timing span per conditioning
     * phase (P-AM.1 — logged by callers under [PERF_TAG]). [abort], when
     * given, can end the conditioning runs early.
     */
    private fun startArSession(
        bundle: PocketBundle,
        voiceEmbedding: FloatArray,
        tokens: IntArray,
        originalText: String,
        phases: MutableList<PhaseSpan>?,
        abort: OrtRunAbort? = null,
    ): ArSession {
        val ort = env ?: error("ORT env missing")
        val main = flowLmMainSession ?: error("flow_lm_main session missing")
        val flow = flowLmFlowSession ?: error("flow_lm_flow session missing")
        val textCond = textCondSession ?: error("text_conditioner session missing")

        // Zero-copy (#15 "A"): every chunk starts from the engine-level init
        // state, which ORT only ever reads, so it is never refilled.
        // The voice prompt's state is cached by embedding identity (#15 "C").
        // A symbolic cache axis (#15 "F") is sized for the voice prompt plus
        // the largest normal chunk, so one cached prompt serves every chunk.
        val promptRows = voiceEmbedding.size / bundle.conditioningDim + if (bundle.insertBosBeforeVoice) 1 else 0
        val sizingTokens = maxOf(tokens.size, bundle.maxTokenPerChunk)
        val cacheLen = flowCacheLenKnob ?: if (flowCacheDynamic) {
            PocketCacheShapes.flowLenFor(promptRows, sizingTokens, estimateMaxFrames(bundle, sizingTokens))
        } else {
            null
        }
        val manifest = cacheLen?.let { PocketCacheShapes.flowLm(bundle.flowLmStateManifest, it) } ?: bundle.flowLmStateManifest
        val cachedPrompt = voicePrompt
            ?.takeIf { it.embedding === voiceEmbedding && it.cacheLen == cacheLen }?.frame
        val carry = if (cachedPrompt != null) {
            PocketStateCarry(cachedPrompt.retain())
        } else {
            val init = flowInitStates.getOrPut(cacheLen ?: 0) { PocketInitStates.shared.acquire(manifest) }
            PocketStateCarry(PocketStateCarry.bindSlots(ort, bundle.flowLmStateManifest, init))
        }
        try {
            // PHASE 1: voice conditioning.
            // text_embeddings = bos_before_voice ++ voice_embedding, shape [1, V+1, conditioningDim]
            val phase1Start = System.currentTimeMillis()
            if (cachedPrompt == null) {
                val bos = bosBeforeVoice ?: error("bos_before_voice missing")
                val voiceFrames = voiceEmbedding.size / bundle.conditioningDim
                val totalFrames = voiceFrames + if (bundle.insertBosBeforeVoice) 1 else 0
                val concat = FloatArray(totalFrames * bundle.conditioningDim)
                run {
                    var pos = 0
                    if (bundle.insertBosBeforeVoice) {
                        System.arraycopy(bos, 0, concat, pos, bos.size)
                        pos += bos.size
                    }
                    System.arraycopy(voiceEmbedding, 0, concat, pos, voiceEmbedding.size)
                }
                runFlowLmMain(
                    session = main,
                    bundle = bundle,
                    ort = ort,
                    carry = carry,
                    sequenceData = FloatArray(0),
                    sequenceShape = longArrayOf(1, 0, bundle.latentDim.toLong()),
                    textEmbedsData = concat,
                    textEmbedsShape = longArrayOf(1, totalFrames.toLong(), bundle.conditioningDim.toLong()),
                    captureConditioning = false,
                    abort = abort,
                )
                run {
                    voicePrompt?.frame?.release()
                    voicePrompt = VoicePrompt(voiceEmbedding, cacheLen, carry.snapshot())
                }
            }
            phases?.add(
                PhaseSpan(
                    "flow-lm phase 1 (voice cond)",
                    System.currentTimeMillis() - phase1Start,
                    detail = if (cachedPrompt != null) "cached" else null,
                ),
            )

            // PHASE 2: text conditioning.
            val phase2Start = System.currentTimeMillis()
            val tcStart = System.currentTimeMillis()
            val textEmbeds = runTextConditioner(textCond, tokens, bundle, ort)
            val tcMs = System.currentTimeMillis() - tcStart
            runFlowLmMain(
                session = main,
                bundle = bundle,
                ort = ort,
                carry = carry,
                sequenceData = FloatArray(0),
                sequenceShape = longArrayOf(1, 0, bundle.latentDim.toLong()),
                textEmbedsData = textEmbeds,
                textEmbedsShape = longArrayOf(1, tokens.size.toLong(), bundle.conditioningDim.toLong()),
                captureConditioning = false,
                abort = abort,
            )
            phases?.add(
                PhaseSpan(
                    "flow-lm phase 2 (text cond)",
                    System.currentTimeMillis() - phase2Start,
                    detail = "incl. text_conditioner $tcMs ms",
                ),
            )
        } catch (t: Throwable) {
            carry.close()
            throw t
        }

        val estimate = estimateMaxFrames(bundle, tokens.size)
        val cacheRows = cacheLen ?: PocketCacheShapes.flowRows(bundle.flowLmStateManifest)
        val maxFrames = PocketCacheShapes.frameBudget(estimate, cacheRows, promptRows, tokens.size)
        if (maxFrames < estimate) {
            Log.w(TAG, "Frame cap $estimate cut to $maxFrames: flow cache $cacheRows rows, prompt $promptRows, tokens ${tokens.size}")
        }
        return ArSession(
            bundle = bundle,
            ort = ort,
            main = main,
            flow = flow,
            carry = carry,
            maxFrames = maxFrames,
            eos = PocketEosGate(framesAfterEosFor(bundle, originalText), eosConfirm, bundle.eosThreshold, bundle.minFramesBeforeEos),
            previousLatent = FloatArray(bundle.latentDim) { Float.NaN },
            eosLogits = if (eosTrace) StringBuilder() else null,
        )
    }

    /**
     * Advance the AR session by one frame. Returns the new latent +
     * the raw EOS logit. Returns `null` when the session is done (max
     * frames hit, or [PocketEosGate] ended the chunk).
     *
     * Updates [ar] in place: increments frameIdx, updates state +
     * previousLatent, feeds the logit to [ArSession.eos].
     */
    private fun stepAr(ar: ArSession): ArStepResult? {
        if (ar.done || ar.frameIdx >= ar.maxFrames) return null
        val frame = ar.frameIdx
        // P-Z REVERTED: persistent seq/text scratch buffers caused
        // chunk-boundary glitches (same symptom as the original P-X #2
        // attempt). Going back to fresh per-frame directFloatTensor —
        // the eliminated allocations are tiny (128 bytes each) and the
        // bigger accumulation problem is already solved by P-Y.
        val capture = runFlowLmMain(
            session = ar.main,
            bundle = ar.bundle,
            ort = ar.ort,
            carry = ar.carry,
            sequenceData = ar.previousLatent,
            sequenceShape = longArrayOf(1, 1, ar.bundle.latentDim.toLong()),
            textEmbedsData = FloatArray(0),
            textEmbedsShape = longArrayOf(1, 0, ar.bundle.conditioningDim.toLong()),
            captureConditioning = true,
            times = ar.times,
        )!! // captureConditioning=true guarantees non-null
        val flowStartNs = System.nanoTime()
        val nextLatent = runFlowEuler(ar.flow, ar.ort, capture.conditioning, ar.flowScratch, ar.bundle.latentDim)
        ar.times.flowNs += System.nanoTime() - flowStartNs
        ar.times.frames++
        ar.previousLatent = nextLatent
        ar.frameIdx++

        ar.eosLogits?.append(if (frame == 0) "" else ",")?.append("%.2f".format(java.util.Locale.ROOT, capture.eosLogit))
        val rejectedBefore = ar.eos.rejected.size
        val wasFired = ar.eos.firedAt >= 0
        ar.done = ar.eos.onFrame(frame, capture.eosLogit)
        if (ar.eos.rejected.size > rejectedBefore) {
            val (at, peak) = ar.eos.rejected.last()
            Log.d(TAG, "EOS candidate at frame $at ignored: peak logit $peak < $eosConfirm")
        }
        if (!wasFired && ar.eos.firedAt >= 0) {
            Log.d(TAG, "EOS at frame ${ar.eos.firedAt} (confirmed at frame $frame, logit=${capture.eosLogit})")
        }
        return ArStepResult(nextLatent, capture.eosLogit)
    }

    /** Result of a `flow_lm_main` call when phase 3 captures the value outputs. */
    private data class FlowLmCapture(val conditioning: FloatArray, val eosLogit: Float)

    /**
     * Run `text_conditioner(tokens)` and return the flat embeddings
     * (shape `[T, conditioningDim]`). Tokenizer output is an int64
     * tensor; the conditioner is a plain embedding lookup.
     */
    private fun runTextConditioner(
        session: OrtSession,
        tokens: IntArray,
        bundle: PocketBundle,
        ort: OrtEnvironment,
    ): FloatArray {
        val tokensLong = LongArray(tokens.size) { tokens[it].toLong() }
        val tokT = directLongTensor(
            ort, tokensLong, longArrayOf(1, tokens.size.toLong()),
        )
        try {
            session.run(mapOf("token_ids" to tokT)).use { result ->
                val out = result.get("embeddings").orElseThrow {
                    IllegalStateException("text_conditioner did not return 'embeddings'")
                } as OnnxTensor
                val flat = FloatArray(tokens.size * bundle.conditioningDim)
                out.floatBuffer.get(flat)
                return flat
            }
        } finally {
            tokT.close()
        }
    }

    /**
     * Run flow_lm_main once (#15 "A", zero-copy): the state tensors come
     * from [carry] and the run's state outputs become its next frame, so no
     * state byte is copied in Java. Phases 1 + 2 and the AR step build
     * `sequence` and `text_embeddings` per call (their shapes differ).
     *
     * @param captureConditioning when true, returns the `conditioning`
     *   and `eos_logit` outputs (phase 3 needs them). When false (phases
     *   1 + 2) returns null.
     */
    private fun runFlowLmMain(
        session: OrtSession,
        bundle: PocketBundle,
        ort: OrtEnvironment,
        carry: PocketStateCarry,
        sequenceData: FloatArray,
        sequenceShape: LongArray,
        textEmbedsData: FloatArray,
        textEmbedsShape: LongArray,
        captureConditioning: Boolean,
        times: PocketTimes? = null,
        abort: OrtRunAbort? = null,
    ): FlowLmCapture? {
        val seqT = directFloatTensor(ort, sequenceData, sequenceShape)
        val textT = directFloatTensor(ort, textEmbedsData, textEmbedsShape)
        try {
            val bindStartNs = System.nanoTime()
            val inputs = LinkedHashMap<String, OnnxTensor>(bundle.flowLmStateManifest.size + 2)
            inputs["sequence"] = seqT
            inputs["text_embeddings"] = textT
            carry.bind(bundle.flowLmStateManifest, inputs)
            val runStartNs = System.nanoTime()
            val result = if (abort == null) session.run(inputs) else session.run(inputs, abort.options)
            val runEndNs = System.nanoTime()
            val capture = try {
                if (captureConditioning) readCapture(result, bundle) else null
            } catch (t: Throwable) {
                result.close()
                throw t
            }
            carry.advance(bundle.flowLmStateManifest, result)
            if (times != null) {
                times.mainNs += runEndNs - runStartNs
                times.mainStateNs += (runStartNs - bindStartNs) + (System.nanoTime() - runEndNs)
            }
            return capture
        } finally {
            seqT.close()
            textT.close()
        }
    }

    private fun readCapture(result: OrtSession.Result, bundle: PocketBundle): FlowLmCapture {
        val condTensor = result.get("conditioning").orElseThrow {
            IllegalStateException("flow_lm_main did not return 'conditioning'")
        } as OnnxTensor
        val cond = FloatArray(bundle.flowConditioningDim)
        condTensor.floatBuffer.get(cond)
        val eosTensor = result.get("eos_logit").orElseThrow {
            IllegalStateException("flow_lm_main did not return 'eos_logit'")
        } as OnnxTensor
        return FlowLmCapture(conditioning = cond, eosLogit = eosTensor.floatBuffer.get(0))
    }

    /**
     * Euler-integrated flow matching. Walks `x` from random noise toward
     * the conditioning target across [LSD_DECODE_STEPS] flow-net calls.
     *
     * Python's default is `steps=1` (LSD training collapses the
     * trajectory into one step). NekoSpeak uses 20 by default. v0.3.0-
     * alpha.2 ships 1 to match the upstream contract and minimise the
     * per-frame ORT calls; we can bump it after listening tests if 1
     * step shows artefacts.
     */
    private fun runFlowEuler(
        session: OrtSession,
        ort: OrtEnvironment,
        conditioning: FloatArray,
        scratch: FlowEulerScratch,
        latentDim: Int,
    ): FloatArray {
        // x_0 = random normal scaled by sqrt(temperature), optionally
        // truncated to ±NOISE_CLAMP_ABS (matches upstream's `noise_clamp`
        // parameter — see constant docstring). `current` is the returned
        // latent — caller holds a reference, so it must stay a per-call
        // allocation (the next stepAr call will overwrite
        // ar.previousLatent and drop our reference).
        val noiseStd = this.noiseStd
        val clamp = NOISE_CLAMP_ABS
        val current = FloatArray(latentDim) {
            var x = random.nextGaussian().toFloat() * noiseStd
            // Rejection sample (trunc_normal_ semantics). Rate ~3e-4 at
            // std=0.837 (temperature 0.7, the slider's top), ~4e-8 at the
            // default 0.3, clamp=3 — the inner loop almost never re-runs.
            while (x > clamp || x < -clamp) {
                x = random.nextGaussian().toFloat() * noiseStd
            }
            x
        }
        val steps = LSD_DECODE_STEPS
        val dt = 1f / steps

        // Write conditioning into the scratch's persistent direct buffer.
        // Rewind first so put() lands at offset 0.
        scratch.cFloatBuf.rewind()
        scratch.cFloatBuf.put(conditioning)
        scratch.cFloatBuf.rewind()
        val cTensor = OnnxTensor.createTensor(
            ort, scratch.cFloatBuf, longArrayOf(1, conditioning.size.toLong()),
        )

        try {
            for (j in 0 until steps) {
                val s = j.toFloat() / steps
                val t = (j + 1).toFloat() / steps

                // Refill the scratch buffers in place (no allocations).
                scratch.sFloatBuf.rewind()
                scratch.sFloatBuf.put(s)
                scratch.sFloatBuf.rewind()

                scratch.tFloatBuf.rewind()
                scratch.tFloatBuf.put(t)
                scratch.tFloatBuf.rewind()

                scratch.xFloatBuf.rewind()
                scratch.xFloatBuf.put(current)
                scratch.xFloatBuf.rewind()

                OnnxTensor.createTensor(ort, scratch.sFloatBuf, longArrayOf(1, 1)).use { sT ->
                    OnnxTensor.createTensor(ort, scratch.tFloatBuf, longArrayOf(1, 1)).use { tT ->
                        OnnxTensor.createTensor(ort, scratch.xFloatBuf, longArrayOf(1, latentDim.toLong())).use { xT ->
                            val inputs = mapOf("c" to cTensor, "s" to sT, "t" to tT, "x" to xT)
                            session.run(inputs).use { result ->
                                val flowOut = result.get("flow_dir").orElseThrow {
                                    IllegalStateException("flow_lm_flow did not return 'flow_dir'")
                                } as OnnxTensor
                                // Copy into scratch's persistent FloatArray; integrate into current.
                                flowOut.floatBuffer.get(scratch.flowOut)
                                for (k in 0 until latentDim) current[k] += scratch.flowOut[k] * dt
                            }
                        }
                    }
                }
            }
        } finally {
            cTensor.close()
        }
        return current
    }

    /**
     * One ORT run that a cancelled render aborts instead of waiting out
     * ([abortableInference], #309 L1): a Stop or a TalkBack swipe used to wait
     * for a decoder slice in flight (up to ~1 s for 46 frames on a 6a) before
     * the lock was let go. The run's [OrtSession.Result] must be closed or
     * handed to a [PocketStateCarry] (which closes it) even when the render was
     * cancelled after the run finished: [abortableInference] then throws.
     *
     * Of a render's runs only the decoder's use it (the warm-up's prefill is
     * abortable too, #443). Each call costs a RunOptions and a
     * watcher coroutine, ~0.3-0.6 ms on the 6a: nothing beside an 80 ms+
     * slice, but 10-20% of the AR loop's 3 ms flow step, which runs every
     * frame and already checks for cancellation between frames.
     */
    private suspend fun abortableRun(run: (OrtSession.RunOptions) -> OrtSession.Result): OrtSession.Result {
        var result: OrtSession.Result? = null
        try {
            return abortableInference(engineName, { OrtRunAbort() }) { abort -> run(abort.options).also { result = it } }
        } catch (c: kotlinx.coroutines.CancellationException) {
            result?.close()
            throw c
        }
    }

    // -- mimi decoder --------------------------------------------------------

    /**
     * Decode [numFrames] latent frames through mimi_decoder, advancing
     * [carry] (zero-copy, #15 "A": the run's state outputs become the next
     * run's inputs).
     */
    private suspend fun decodeMimiChunk(
        bundle: PocketBundle,
        latents: FloatArray,
        numFrames: Int,
        carry: PocketStateCarry,
        times: PocketTimes?,
    ): FloatArray {
        val ort = env ?: error("ORT env missing")
        val session = mimiDecoderSession ?: error("mimi decoder session missing")
        val bindStartNs = System.nanoTime()
        val latT = directFloatTensor(
            ort, latents,
            longArrayOf(1, numFrames.toLong(), bundle.latentDim.toLong()),
        )
        try {
            val inputs = LinkedHashMap<String, OnnxTensor>(bundle.mimiStateManifest.size + 1)
            inputs["latent"] = latT
            carry.bind(bundle.mimiStateManifest, inputs)
            val out = FloatArray(numFrames * bundle.samplesPerFrame)
            val runStartNs = System.nanoTime()
            val result = abortableRun { session.run(inputs, it) }
            val runEndNs = System.nanoTime()
            try {
                val audioTensor = result.get("audio_frame").orElseThrow {
                    IllegalStateException("mimi_decoder did not return 'audio_frame'")
                } as OnnxTensor
                audioTensor.floatBuffer.get(out)
            } catch (t: Throwable) {
                result.close()
                throw t
            }
            carry.advance(bundle.mimiStateManifest, result)
            if (times != null) {
                times.decodeRunNs += runEndNs - runStartNs; times.decodeRuns++
                times.decodeStateNs += (runStartNs - bindStartNs) + (System.nanoTime() - runEndNs)
            }
            return out
        } finally {
            latT.close()
        }
    }

    /**
     * Decode [latents] whole, from [mimiState] (the warmup's decode; the
     * streamed render decodes slice by slice in [streamChunks]).
     */
    private suspend fun runMimiDecoder(
        bundle: PocketBundle,
        latents: FloatArray,
        mimiState: PocketStates,
    ): FloatArray {
        if (latents.isEmpty()) return FloatArray(0)
        val numFrames = latents.size / bundle.latentDim
        val dim = bundle.latentDim
        val spf = bundle.samplesPerFrame
        val pcm = FloatArray(numFrames * spf)

        // [mimiState] is only the init source, never written (#15 "A").
        val carry = PocketStateCarry(PocketStateCarry.bindSlots(env ?: error("ORT env missing"), bundle.mimiStateManifest, mimiState))
        try {
            // #15 "D": consecutive exact batches, nothing decoded twice.
            for (range in PocketMimiBatch.batches(numFrames, decodeBatch)) {
                val n = range.last - range.first + 1
                val part = latents.copyOfRange(range.first * dim, (range.last + 1) * dim)
                val out = decodeMimiChunk(bundle, part, n, carry, times = null)
                System.arraycopy(out, 0, pcm, range.first * spf, out.size)
            }
        } finally {
            carry.close()
        }
        return pcm
    }

    // -- helpers -------------------------------------------------------------

    /**
     * Pocket's text preprocessing pre-tokenizer. Mirrors Python's
     * `prepare_text_prompt`: trim, collapse internal whitespace,
     * optionally swap `;`→`,`, capitalize the first letter, append `.`
     * if the input ends in an alphanumeric char, optionally prepend
     * 8 spaces for <5-word inputs.
     */
    private fun preprocessForPocket(raw: String, bundle: PocketBundle): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        // #68 — a language engine first spells out numbers in its language and
        // applies its bundle's character rewrites (before the fold below, which
        // would turn the en dash the rewrites map to a comma into a hyphen).
        language?.let { s = PocketLanguageText.prepare(s, it.code, bundle.replaceCharacters).trim() }
        if (s.isEmpty()) return s
        // P-AG — fold smart punctuation to ASCII BEFORE tokenizing. The
        // bundled SentencePiece vocab has exactly one apostrophe piece: a
        // straight `'` (U+0027). Mobile keyboards autocorrect to a curly
        // apostrophe (U+2019), which NFKC does NOT fold, so a contraction
        // like "that's" byte-falls-back on the curly char → the model
        // renders the OOV bytes as a stumble/pause. Normalising here makes
        // contractions tokenize via the real `'` piece. Correctly-typed
        // ASCII text is unaffected.
        s = normalizeSmartPunctuation(s)
        // P-AM — line breaks read as sentence pauses (see [PocketLineBreaks]).
        // Android-input robustness — upstream `prepare_text_prompt` collapses
        // newlines to spaces.
        s = PocketLineBreaks.apply(s)
        // Collapse remaining runs of whitespace (tabs/multi-spaces) to single spaces.
        s = s.replace(Regex("\\s+"), " ")
        if (bundle.removeSemicolons) s = s.replace(';', ',')
        // Capitalize first letter (matches Python), unless the bundle says not to (Japanese).
        if (bundle.capitalizeFirstLetter) s = s[0].uppercaseChar() + s.substring(1)
        // Append `.` if last char is alphanumeric, unless the bundle says not to
        // (Hindi, whose model never saw punctuation).
        if (bundle.appendTerminalPunctuation && s.last().isLetterOrDigit()) s += "."
        // Short-input padding (only fires if the bundle requests it).
        if (bundle.padWithSpacesForShortInputs) {
            val wordCount = s.split(' ').count { it.isNotEmpty() }
            if (wordCount < 5) s = "        $s"
        }
        return s
    }

    /**
     * [preprocessed] (a chunk of [preprocessForPocket]'s output) as the
     * tokenizer gets it: a language's last rewrites, the ones that must wait
     * until the text is chunked ([PocketLanguageText.forModel], #172: Hindi
     * drops its punctuation, Japanese turns 。 into `.`). Unchanged for
     * English and Kyutai's languages.
     */
    private fun modelText(preprocessed: String, bundle: PocketBundle): String =
        language?.let { PocketLanguageText.forModel(preprocessed, it.code, bundle.replaceCharacters) } ?: preprocessed

    /**
     * Fold the common smart-punctuation characters (curly quotes, dashes,
     * ellipsis) to their ASCII equivalents. See [preprocessForPocket] for
     * why this matters — the bundle's SentencePiece vocab only has straight
     * ASCII punctuation pieces, and NFKC doesn't perform these mappings, so
     * un-normalised smart characters byte-fall-back and the model renders
     * them as stumbles/pauses.
     */
    private fun normalizeSmartPunctuation(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(
                when (ch) {
                    '‘', '’', '‚', '‛', '′', 'ʼ' -> '\''
                    '“', '”', '„', '‟', '″' -> '"'
                    '–', '—', '‒', '―' -> '-'
                    ' ', ' ', ' ' -> ' '
                    else -> ch
                },
            )
        }
        // Ellipsis → single sentence-terminating dot.
        return sb.toString().replace('…', '.')
    }

    /**
     * Estimate a generous safety cap on the number of generated frames.
     * Mirrors Python's `_estimate_max_gen_len` heuristic: speech ≈ 1
     * frame per 3-character token, padded by 2 seconds.
     */
    private fun estimateMaxFrames(bundle: PocketBundle, numTokens: Int): Int {
        val seconds = numTokens / 3.0 + 2.0
        val frames = Math.ceil(seconds * bundle.frameRate).toInt()
        return frames.coerceAtMost(MAX_FRAMES_HARD_CAP)
    }

    /**
     * Per the Python ground truth (`prepare_text_prompt`,
     * `tts_model.py:913-926` + `:622`): use **word count** to decide
     * 3 (≤4 words) or 1 (longer), then add 2 for safety. We
     * previously used token count which gave 5/3 instead of 3/1 —
     * generated 2 extra surplus frames per utterance, which surfaces
     * as ~160 ms of trailing silence / low-confidence audio per
     * chunk. Matters audibly when streaming back-to-back chunks of a
     * long input.
     */
    private fun framesAfterEosFor(bundle: PocketBundle, originalText: String): Int {
        bundle.modelRecommendedFramesAfterEos?.let { return it + 2 }
        val wordCount = originalText.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        val base = if (wordCount <= 4) 3 else 1
        return base + 2
    }

    /**
     * Create a float OnnxTensor backed by a fresh direct ByteBuffer (native
     * byte order) rather than `FloatBuffer.wrap(heapArr)`. Heap-wrapped
     * buffers force ORT's JNI layer to memcpy heap → native memory on every
     * call; direct buffers skip that copy. For per-AR-frame inputs the
     * difference adds up (~50 MB/s of memcpy traffic at ~12.5 fps).
     *
     * The buffer is owned by the returned tensor's lifecycle — callers
     * close the tensor as usual; the underlying direct memory is then
     * eligible for GC. We don't reuse the buffer across calls because the
     * shapes vary per call site (phase 1 has T_text = V+1; phase 2 has
     * T_text = tokens; AR has T_seq = 1, T_text = 0).
     */
    private fun directFloatTensor(
        ort: OrtEnvironment,
        data: FloatArray,
        shape: LongArray,
    ): OnnxTensor {
        // ORT requires a non-null buffer even for 0-element shapes; allocate
        // a 1-float dummy in that case (the shape masks it out).
        val byteCount = (if (data.isEmpty()) 1 else data.size) * 4
        val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).asFloatBuffer()
        if (data.isNotEmpty()) {
            buf.put(data)
            buf.rewind()
        }
        return OnnxTensor.createTensor(ort, buf, shape)
    }

    /** Long-tensor sibling of [directFloatTensor] — used by `runTextConditioner` for token IDs. */
    private fun directLongTensor(
        ort: OrtEnvironment,
        data: LongArray,
        shape: LongArray,
    ): OnnxTensor {
        val byteCount = (if (data.isEmpty()) 1 else data.size) * 8
        val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).asLongBuffer()
        if (data.isNotEmpty()) {
            buf.put(data)
            buf.rewind()
        }
        return OnnxTensor.createTensor(ort, buf, shape)
    }

    companion object {
        private const val TAG = "PocketEngine"
        /** Logcat tag for the P-A streaming perf diagnostic — `adb logcat -s StreamPerf`. */
        private const val PERF_TAG = "StreamPerf"
        const val ENGINE_NAME = "pocket-tts-en-v2026_04"

        /** Loads [loadedForPlanning] tries; a release landing in every gap means the engine is going away. */
        private const val PLANNING_LOAD_TRIES = 3

        /**
         * Files that exist in every Pocket bundle regardless of variant.
         * The four ONNX filenames are variant-specific (declared in bundle.json's
         * `onnx_files` block) and checked separately in [isInstalled].
         */
        private val REQUIRED_NON_ONNX_FILES = listOf(
            "tokenizer.model",
            "bos_before_voice.npy",
            "bundle.json",
        )

        /**
         * P-T diagnostic toggle. When true, every Pocket session gets
         * VERBOSE ORT logging (level 0). Captures kernel placement at
         * session-create so we can see which ops escape XNNPACK. Flip back
         * to false after capture — VERBOSE logging during inference is a
         * firehose. Inspect with `adb logcat -s onnxruntime`.
         */
        private const val VERBOSE_ORT_DIAGNOSTIC = false

        // The exported mimi_decoder is not window-invariant: a batch longer
        // than its attention ring holds overflows it and corrupts the batch's
        // early frames (the old "distorted first word"). History: P-X (one
        // whole-chunk batch) glitched; P-AI decoded a per-frame ramp then
        // batches; P-AL (alpha.12) re-decoded 64-frame batches behind an
        // 8-frame per-frame lead-in, which still corrupted frames 8–26 of long
        // sentences. #15 "D" found the cause, a 1000-slot ring at 16 decoder
        // steps per frame, and every slice now fits it
        // ([PocketMimiBatch.maxExactBatch], [decodeMimiChunk]). The earlier
        // mask-the-symptom knobs (MIMI_COLD_START_TRIM_MS P-AA, warm-prime
        // MIMI_WARMUP_FRAMES P-AF, a never-wired CHUNK_FADE_IN_MS P-AB) were
        // all removed once the real cause was found.

        /**
         * Euler integration steps for flow_lm_flow. **Upstream ships 1** —
         * LSD (Lagrangian Self-Distillation) trains the flow to collapse the
         * diffusion trajectory into a single step, so 1 is the quality floor,
         * not a corner cut.
         *
         * History: P-AC.D (2026-05) bumped 1 → 4 to mask the intermittent
         * chunk-start artefact (frame 0's BOS-substituted conditioning + a
         * single Euler step could land off-manifold → ~1 degraded word). BUT
         * that artefact was later ROOT-CAUSED (P-AC/P-AL, 2026-06) to the mimi
         * decoder not being window-invariant (fixed by exact decode batches,
         * #15 "D"). So the reason for 4 is superseded — reverted to upstream's
         * 1 to reclaim ~3× of the per-frame flow_lm_flow work (a real RTF
         * win). If a frame-0 artefact returns, that's a separate conditioning
         * bug to fix at the source, not a reason to re-inflate steps.
         */
        private const val LSD_DECODE_STEPS = 1

        /**
         * P-AC.C — absolute bound applied to each component of the
         * initial noise vector in [runFlowEuler]. Matches upstream's
         * `noise_clamp` parameter (kyutai-labs/pocket-tts flow_lm.py
         * lines 101–110), which routes to `torch.nn.init.trunc_normal_(
         * mean=0, std=sqrt(temp), a=-noise_clamp, b=noise_clamp)`.
         *
         * Upstream's default is `None` (no clamp). We apply 3.0 to
         * truncate fat-tail noise draws, the leading hypothesis for the
         * intermittent chunk-start artefact (every chunk starts a fresh
         * AR session whose frame 0 is BOS-substituted; with
         * LSD_DECODE_STEPS=1 the single Euler step preserves most of
         * the initial noise, so a tail draw projects to an off-manifold
         * latent that mimi decodes into ~1 word of degraded audio).
         *
         * With std≈0.837 and clamp=3.0 the rejection rate per scalar is
         * ~3e-4 — perceptually free on good draws, eliminates the bad
         * draws. Set to a large value (e.g. 100f) to effectively
         * disable the clamp without removing the code path.
         */
        private const val NOISE_CLAMP_ABS = 3.0f

        const val STREAM_INLINE = "inline"
        const val STREAM_OVERLAP = "overlap"

        /**
         * Longest first-sound hold (#15 "E"): a render slower than real time
         * would otherwise hold a long request for most of its render.
         */
        private const val STREAM_HOLD_CAP_MS = 3_000.0

        /** Slices the AR loop may queue for the decoder before it waits ([streamChunks]). */
        private const val DECODE_QUEUE = 2

        /** Starting guess for audio per Pocket token (#15 "E"); refined per chunk. */
        private const val DEFAULT_MS_PER_TOKEN = 110.0

        /** Starting guess for the AR loop's ms per frame (#15 "E"; ~35 on a Pixel 6a). */
        private const val DEFAULT_AR_MS_PER_FRAME = 60.0

        /** Belt-and-braces ceiling. Should never trip under normal use. */
        private const val MAX_FRAMES_HARD_CAP = 500

        // -- chunking knobs (synthesizeStream) -----------------------------
        //
        // Pocket adopted KokoroDirect's chunking discipline (sentence-only,
        // char-bound, minChars-merge; Kokoro later moved to token-sized
        // plans and was removed in #209). An older
        // token-based bin-pack produced orphan fragments ("Outside,")
        // whenever a sentence got comma-split, which broke Pocket's per-chunk
        // prosody seed and sounded choppy; the main path now uses
        // [TextChunker.chunk] with those params, and the rare oversized-sentence
        // fallback ([chunkPocketByTokens]) caps at bundle.maxTokenPerChunk.

        /** Sentence-boundary cap (Kokoro's former character cap). */
        private const val POCKET_MAX_CHARS_PER_CHUNK = 255

        /**
         * Pocket's sentence chunks of [preprocessed] text. At Natural this is
         * the pre-#96 plan exactly. With a pause, tiny chunks still merge
         * across clause marks (an abbreviation is no boundary at all, #124),
         * never across a real sentence end ([SentenceGaps.isSentenceBreak]),
         * so each sentence gets its pause.
         *
         * With [shortOpeningsApart] (#195, set per language:
         * [PocketLanguage.shortOpeningsApart]), a sentence of at most
         * [SHORT_OPENING_WORDS] words that would start a chunk ("Bonjour.",
         * "Bom dia.") is a chunk of its own: merged into the next sentence,
         * the French model often skipped it, and the Portuguese one often
         * stopped right after it (#101).
         */
        internal fun pocketOuterChunks(
            preprocessed: String,
            sentencePauseMs: Int,
            shortOpeningsApart: Boolean,
        ): List<String> = TextChunker.chunk(
            text = preprocessed,
            maxChars = POCKET_MAX_CHARS_PER_CHUNK,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = POCKET_MIN_CHARS_PER_CHUNK,
            keepApart = { chunk, next ->
                (sentencePauseMs > 0 && SentenceGaps.isSentenceBreak(chunk, next)) ||
                    (shortOpeningsApart && isShortOpening(chunk, next))
            },
        )

        /**
         * [chunk] (a chunk so far) is one short sentence that really ends
         * before [next]: at most [SHORT_OPENING_WORDS] words, not an
         * abbreviation ("Dr. Smith") or a clause mark ("Note: this").
         */
        private fun isShortOpening(chunk: String, next: String): Boolean =
            chunk.split(' ').count { w -> w.any { it.isLetterOrDigit() } } <= SHORT_OPENING_WORDS &&
                SentenceGaps.isSentenceBreak(chunk, next)

        /** Longest opening sentence [pocketOuterChunks] keeps apart (#195). */
        private const val SHORT_OPENING_WORDS = 2

        /**
         * Tiny-sentence merge threshold. Lower than Kokoro's former 80
         * because Pocket runs sub-realtime: merging two ~70-char sentences
         * into a single ~150-char chunk doubles the AR loop's wall-clock
         * for that chunk, which exceeds the prior chunk's audio duration
         * and starves the consumer (audible gap). Set to 40 so sentences
         * 40+ chars emit alone — keeps per-chunk size variance low. Truly
         * tiny sentences ("Yes.") still merge.
         */
        private const val POCKET_MIN_CHARS_PER_CHUNK = 40

        /**
         * Sentence boundary: `.`, `!`, or `?` followed by whitespace; the CJK
         * enders and the danda (#172) need none, as in [TextChunker].
         */
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?])\\s+|(?<=[。！？])\\s*|(?<=[।॥])\\s*")

        /** Sub-sentence boundary: `,`, `;`, or `:` followed by whitespace, or 、，；： with or without. */
        private val COMMA_SPLIT_REGEX = Regex("(?<=[,;:])\\s+|(?<=[、，；：])\\s*")

        // Noise source for the flow/Euler sampler (nextGaussian() per Euler
        // step). A companion singleton, shared by every Pocket engine in the
        // process, and each engine has its own synthLock, so renders on two
        // engines draw from it in turn (java.util.Random is thread-safe), as
        // two renders on one engine do when they hand its lock over between
        // mini-chunks (#309 H1). Its seed is the default, so output differs
        // run to run; the debug knob `pocket.seed` reseeds it per request,
        // which is bit-exact only while nothing else renders.
        private val random: java.util.Random = java.util.Random()
    }
}
