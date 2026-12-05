package app.marmalade.tts.audio.watermark

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.marmalade.tts.engine.EngineDevKnobs
import app.marmalade.tts.engine.OrtRunAbort
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The AudioSeal watermark on all on-device speech (#163): every sample an
 * on-device engine speaks, through system TTS or the in-app Narrator, gets
 * an inaudible mark meaning "made by Marmalade TTS" (a fixed 16-bit code,
 * never a per-device or per-user ID) as the very last step before it leaves
 * the app, after speed and effects. Cloud voices aren't marked.
 *
 * The generator (`assets/watermark/`, exported by
 * tools/watermark/export_audioseal.py) loads on first use or [warmUpAsync],
 * and goes again on [release] (EngineResidency, once every engine is idle).
 * All marking runs on one thread of its own ([executor]) with
 * [DEFAULT_THREADS] ORT threads, never on a synthesis or audio thread.
 *
 * Debug builds read these knobs (`dev/engine-knobs.properties`):
 * `watermark=off` (A/B against unmarked audio), `watermarkThreads=<n>`,
 * `watermarkFirstMs=<ms>` (every stage's first window), `watermarkTrace=on` (a
 * line per window marked), `watermarkPacing=off` (engines don't allow for
 * the marking delay).
 */
@Singleton
class Watermark internal constructor(
    private val loadModel: () -> WatermarkModel,
    private val enabled: () -> Boolean,
    private val executor: Executor,
    private val log: (String) -> Unit,
    private val firstWindowMsOverride: () -> Int? = { null },
    private val info: (String) -> Unit = {},
    private val trace: () -> ((String) -> Unit)? = { null },
    private val pacingOn: () -> Boolean = { true },
) {
    /** Whether audio is marked now (the developer knob `watermark=off` turns it off). */
    fun isOn(): Boolean = enabled()

    @Inject constructor(@ApplicationContext context: Context) : this(
        loadModel = { loadOrt(context) },
        enabled = { EngineDevKnobs.get(context.filesDir, "watermark") != "off" },
        executor = Executors.newSingleThreadExecutor { Thread(it, "watermark").apply { isDaemon = true } },
        log = { Log.e(TAG, it) },
        firstWindowMsOverride = { EngineDevKnobs.get(context.filesDir, "watermarkFirstMs")?.toIntOrNull() },
        info = { Log.i(TAG, it) },
        trace = { if (EngineDevKnobs.get(context.filesDir, "watermarkTrace") == "on") ({ Log.d(TAG, it) }) else null },
        pacingOn = { EngineDevKnobs.get(context.filesDir, "watermarkPacing") != "off" },
    )

    private val lock = Any()
    /** Volatile: a stop reads it without waiting for a load holding [lock]. */
    @Volatile private var model: WatermarkModel? = null
    private var marker: Watermarker? = null

    /** A load that failed stays failed (a broken install): each window then goes out unmarked at once. */
    private var loadError: Throwable? = null

    /** The window being marked now, so a stop aborts its own run and nobody else's. */
    private val runLock = Any()
    private var markingFor: Any? = null

    /** How long audio waits to be marked on this phone, for the engines' pacing. */
    private val latency = MarkingLatency()

    /** When the loaded model became ready; audio submitted before then waited for the load, not the marker. */
    @Volatile private var readySinceNs = Long.MAX_VALUE

    /**
     * How much later than emitted marked audio is heard (ms): the measured
     * marking delay, for [app.marmalade.tts.engine.MarkingDelay]. The paths
     * that mark carry it around their render; [delayIfOn] is the in-app
     * reader's way in, checking the switch once per render.
     */
    fun delayMs(): Long = if (pacing) latency.ms() else 0L

    /** [delayMs] when marking is on, else null: nothing waits for a marker that won't run. */
    fun delayIfOn(): (() -> Long)? = if (enabled()) ::delayMs.also { pacing = pacingOn() } else null

    /** The engines allow for the delay; off only by debug knob, for A/B runs. Read once per stage or render. */
    @Volatile private var pacing = true

    /**
     * A stage marking one stream at [sampleRate]; null when marking is off
     * (debug knob only). See [WatermarkStage] for the window sizes.
     */
    fun <T> stage(
        sampleRate: Int,
        minWindowMs: Int,
        maxWindowMs: Int,
        onReady: () -> Unit = {},
    ): WatermarkStage<T>? {
        if (!enabled()) return null
        // Load now, in parallel with the engine's first render, not when the
        // first window arrives (487 ms on the 6a's first sound, #163).
        warmUpAsync()
        pacing = pacingOn()
        // Which delay the engines' pacing allowed for, for comparing runs from logcat.
        info("stage rate=$sampleRate delay=${delayMs()}ms")
        return WatermarkStage(
            sampleRate = sampleRate,
            mark = { window ->
                val m = marker()
                synchronized(runLock) { markingFor = window }
                try {
                    m.mark(window, sampleRate)
                } finally {
                    synchronized(runLock) { markingFor = null }
                }
            },
            executor = executor,
            minWindowFrames = sampleRate * minWindowMs / 1000,
            maxWindowFrames = sampleRate * maxWindowMs / 1000,
            firstWindowFrames = sampleRate * (firstWindowMsOverride()?.takeIf { it > 0 } ?: maxWindowMs) / 1000,
            onReady = onReady,
            log = log,
            onMarked = { submittedNs, readyNs ->
                if (submittedNs >= readySinceNs) latency.record((readyNs - submittedNs) / 1_000_000)
            },
            trace = trace(),
            abort = { window -> synchronized(runLock) { if (markingFor === window) model?.abort() } },
        )
    }

    /** Load the generator in the background, so the first sentence doesn't wait for it. */
    fun warmUpAsync() {
        if (!enabled()) return
        executor.execute {
            try {
                marker()
            } catch (e: Throwable) {
                log("watermark model failed to load: $e")
            }
        }
    }

    /** Free the generator (~60 MB); the next window loads it again. Queued behind any window being marked. */
    fun release() {
        executor.execute {
            val m = synchronized(lock) {
                marker = null
                readySinceNs = Long.MAX_VALUE
                model.also { model = null }
            }
            (m as? AutoCloseable)?.close()
        }
    }

    /** Only ever called on [executor]. */
    private fun marker(): Watermarker = synchronized(lock) {
        marker?.let { return it }
        loadError?.let { throw it }
        val m = try {
            loadModel()
        } catch (e: Throwable) {
            // An OutOfMemoryError too: kept, so each window doesn't try again;
            // the audio goes out unmarked, logged by the stage.
            loadError = e
            throw e
        }
        model = m
        readySinceNs = System.nanoTime()
        Watermarker(m).also { marker = it }
    }

    companion object {
        private const val TAG = "Watermark"

        /** Measured best on the Pixel 6a (#158): 0.14 s of CPU per second of speech, 0.22 s with one. */
        const val DEFAULT_THREADS = 2

        /** The generator in the APK: fp16 weights, fp32 compute (SHA-256 in tools/watermark/SHA256SUMS). */
        const val ASSET = "watermark/audioseal-gen16.onnx"

        private fun loadOrt(context: Context): WatermarkModel {
            val t0 = SystemClock.elapsedRealtime()
            val threads = EngineDevKnobs.get(context.filesDir, "watermarkThreads")?.toIntOrNull() ?: DEFAULT_THREADS
            val bytes = context.assets.open(ASSET).use(::readDirect)
            val model = OrtWatermarkModel(bytes, threads)
            Log.i(TAG, "loaded $ASSET (${bytes.capacity()} bytes) threads=$threads in ${SystemClock.elapsedRealtime() - t0} ms")
            return model
        }

        /**
         * The whole stream in a direct buffer, which ORT's createSession needs.
         * On Android a direct buffer is backed by the Java heap, so loading holds
         * the 30 MB there briefly: ORT parses the model into its own native
         * memory and nothing keeps the buffer once the session exists. (ORT could
         * read the file itself, but the asset is stored compressed and keeping it
         * uncompressed would mean touching the frozen build file.)
         */
        private fun readDirect(input: InputStream): ByteBuffer {
            var buf = ByteBuffer.allocateDirect(maxOf(input.available(), 1 shl 20)).order(ByteOrder.nativeOrder())
            val chunk = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (buf.remaining() < n) {
                    buf = ByteBuffer.allocateDirect(buf.capacity() * 2).order(ByteOrder.nativeOrder()).put(buf.flip() as ByteBuffer)
                }
                buf.put(chunk, 0, n)
            }
            buf.flip()
            return if (buf.limit() == buf.capacity()) buf else ByteBuffer.allocateDirect(buf.limit()).put(buf).also { it.flip() }
        }
    }
}

/** The generator on ONNX Runtime: `audio` [1, 1, T] at 16 kHz in, `watermark` [1, 1, T] out. */
internal class OrtWatermarkModel(model: ByteBuffer, threads: Int) : WatermarkModel, AutoCloseable {

    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        // Idle pool threads must not spin against the engine's.
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }
    private val session: OrtSession = env.createSession(model, options)

    /** The run in flight; [abort] terminates it. Set, cleared and closed under [runLock], so a terminate never meets a closed handle. */
    private val runLock = Any()
    private var running: OrtRunAbort? = null

    override fun watermark16k(audio: FloatArray): FloatArray {
        val abort = OrtRunAbort()
        synchronized(runLock) { running = abort }
        try {
            return OnnxTensor.createTensor(env, FloatBuffer.wrap(audio), longArrayOf(1, 1, audio.size.toLong())).use { input ->
                session.run(mapOf("audio" to input), abort.options).use { result ->
                    val out = (result[0] as OnnxTensor).floatBuffer
                    FloatArray(out.remaining()).also { out.get(it) }
                }
            }
        } finally {
            synchronized(runLock) {
                running = null
                abort.close()
            }
        }
    }

    override fun abort() {
        synchronized(runLock) { running?.terminate() }
    }

    override fun close() {
        session.close()
        options.close()
    }
}
