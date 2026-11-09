package app.marmalade.tts.audio.watermark

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.marmalade.tts.engine.EngineDevKnobs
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
 * `watermarkFirstMs=<ms>` (every stage's first window).
 */
@Singleton
class Watermark internal constructor(
    private val loadModel: () -> WatermarkModel,
    private val enabled: () -> Boolean,
    private val executor: Executor,
    private val log: (String) -> Unit,
    private val firstWindowMsOverride: () -> Int? = { null },
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        loadModel = { loadOrt(context) },
        enabled = { EngineDevKnobs.get(context.filesDir, "watermark") != "off" },
        executor = Executors.newSingleThreadExecutor { Thread(it, "watermark").apply { isDaemon = true } },
        log = { Log.e(TAG, it) },
        firstWindowMsOverride = { EngineDevKnobs.get(context.filesDir, "watermarkFirstMs")?.toIntOrNull() },
    )

    private val lock = Any()
    private var model: WatermarkModel? = null
    private var marker: Watermarker? = null

    /** A load that failed stays failed (a broken install): each window then goes out unmarked at once. */
    private var loadError: Exception? = null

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
        return WatermarkStage(
            sampleRate = sampleRate,
            mark = { window -> marker().mark(window, sampleRate) },
            executor = executor,
            minWindowFrames = sampleRate * minWindowMs / 1000,
            maxWindowFrames = sampleRate * maxWindowMs / 1000,
            firstWindowFrames = sampleRate * (firstWindowMsOverride() ?: maxWindowMs) / 1000,
            onReady = onReady,
            log = log,
        )
    }

    /** Load the generator in the background, so the first sentence doesn't wait for it. */
    fun warmUpAsync() {
        if (!enabled()) return
        executor.execute {
            try {
                marker()
            } catch (e: Exception) {
                log("watermark model failed to load: $e")
            }
        }
    }

    /** Free the generator (~60 MB); the next window loads it again. Queued behind any window being marked. */
    fun release() {
        executor.execute {
            val m = synchronized(lock) {
                marker = null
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
        } catch (e: Exception) {
            loadError = e
            throw e
        }
        model = m
        Watermarker(m).also { marker = it }
    }

    companion object {
        private const val TAG = "Watermark"

        /** Measured best on the Pixel 6a (#158): 0.14 s of CPU per second of speech, 0.22 s with one. */
        const val DEFAULT_THREADS = 2

        /** The generator in the APK: fp16 weights, fp32 compute (SHA-256 in assets/watermark/SHA256SUMS). */
        const val ASSET = "watermark/audioseal-gen16.onnx"

        private fun loadOrt(context: Context): WatermarkModel {
            val t0 = SystemClock.elapsedRealtime()
            val threads = EngineDevKnobs.get(context.filesDir, "watermarkThreads")?.toIntOrNull() ?: DEFAULT_THREADS
            val bytes = context.assets.open(ASSET).use(::readDirect)
            val model = OrtWatermarkModel(bytes, threads)
            Log.i(TAG, "loaded $ASSET (${bytes.capacity()} bytes) threads=$threads in ${SystemClock.elapsedRealtime() - t0} ms")
            return model
        }

        /** The whole stream in a direct buffer (ORT reads it from native memory; no 30 MB on the Java heap). */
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
    private val session: OrtSession = env.createSession(
        model,
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Idle pool threads must not spin against the engine's.
            addConfigEntry("session.intra_op.allow_spinning", "0")
        },
    )

    override fun watermark16k(audio: FloatArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(audio), longArrayOf(1, 1, audio.size.toLong())).use { input ->
            session.run(mapOf("audio" to input)).use { result ->
                val out = (result[0] as OnnxTensor).floatBuffer
                FloatArray(out.remaining()).also { out.get(it) }
            }
        }

    override fun close() = session.close()
}
