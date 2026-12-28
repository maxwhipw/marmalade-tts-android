package app.marmalade.tts.engine

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.engine.pocket.PocketBundle
import app.marmalade.tts.engine.pocket.PocketTokenizer
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsTest
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #142: a synthesis that passed the engine's loaded check, then queued on its
 * synth lock behind a [TtsEngine.release] (an uninstall, an update's swap),
 * ran on the state the release had cleared: the Pocket developer twin (gone
 * since #241) hit a null `bundle!!`, and Pocket deleted the voice's prepared
 * embedding as "unreadable". It must find the engine unloaded and load it
 * again; here the files are gone, so that fails with
 * [EngineNotInstalledException], and nothing on disk is touched.
 *
 * The engine can't load on the JVM (no ORT natives), so each test fakes a
 * loaded engine: a native-free [OrtEnvironment] ([ShadowOrtEnvironment]) as
 * the marker, the parsed bundle, and the synth lock swapped for a
 * [CountingMutex] so the test knows when the synthesis is queued on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(instrumentedPackages = ["ai.onnxruntime"], shadows = [ShadowOrtEnvironment::class])
class PocketReleaseRaceTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @After
    fun cleanUp() {
        File(ctx.filesDir, "engines").deleteRecursively()
    }

    @Test
    fun `a Pocket synthesis queued behind a release reloads and leaves the download alone`() {
        val engine = PocketEngine(ctx, SettingsRepository(DefaultSettings))
        val dir = layOutBundle(PocketVoiceCatalog.ENGINE)
        val projection = File(dir, PocketVoiceLatents.PROJECTION).apply {
            writeBytes(PocketVoiceLatentsTest.npy(intArrayOf(32, 1024), FloatArray(32 * 1024)))
        }
        val synthLock = fakeLoaded(engine, dir, tokenizer = true)
        // The files are mid-swap: the bundle isn't loadable, the rest stays.
        File(dir, "bundle.json").delete()

        val error = synthQueuedBehindRelease(synthLock, engine::release) {
            engine.synthesizeStream("Hello there.", PocketVoiceCatalog.DEFAULT_VOICE_ID, 1f).collect {}
        }

        assertTrue("the release-raced synthesis deleted ${projection.name}", projection.isFile)
        assertTrue("the queued synthesis failed with: $error", error is EngineNotInstalledException)
    }

    /**
     * #309 L5: a request queued behind a running render mustn't reset that
     * render's playback model (its marking delay and the audio it has queued)
     * before it gets the synth lock.
     */
    @Test
    fun `a Pocket request queued on the synth lock leaves the running render's horizon alone`() {
        val engine = PocketEngine(ctx, SettingsRepository(DefaultSettings))
        val dir = layOutBundle(PocketVoiceCatalog.ENGINE)
        File(dir, PocketVoiceLatents.PROJECTION).writeBytes(PocketVoiceLatentsTest.npy(intArrayOf(32, 1024), FloatArray(32 * 1024)))
        val synthLock = fakeLoaded(engine, dir, tokenizer = true)
        val horizon = engine.javaClass.getDeclaredField("horizon").apply { isAccessible = true }.get(engine) as PlaybackHorizon
        // The running render: it holds the lock, its audio is marked 42 ms late, 5 s of it is queued.
        runBlocking { synthLock.lock() }
        horizon.delayedBy { 42L }
        horizon.startRequest(1f)
        horizon.onEmitted(5_000)

        val queued = thread { runCatching { runBlocking { engine.synthesizeStream("Hello there.", PocketVoiceCatalog.DEFAULT_VOICE_ID, 1f).collect {} } } }
        awaitTrue("the request never queued on the synth lock") { synthLock.lockCalls.get() >= 2 }

        assertEquals("the queued request changed the render's marking delay", 42L, horizon.delayMs())
        assertTrue("the queued request dropped the render's queued audio", horizon.requestRemainingMs() > 4_000)
        // Let the queued request through; it then fails to render (no ORT on the JVM).
        synthLock.unlock()
        queued.join(10_000)
        assertFalse("the queued request is stuck", queued.isAlive)
    }

    /**
     * #443 2-5: the async warm-up holds the synth lock while it runs, and
     * release() cancelled it only once it had that lock: every release right
     * after a load waited the whole warm-up out.
     */
    @Test
    fun `a release cancels the warm-up that holds the synth lock`() {
        val engine = PocketEngine(ctx, SettingsRepository(DefaultSettings))
        val synthLock = fakeLoaded(engine, layOutBundle(PocketVoiceCatalog.ENGINE), tokenizer = false)
        runBlocking { synthLock.lock() }
        val warmup = CoroutineScope(Dispatchers.Default).launch {
            try {
                awaitCancellation()
            } finally {
                synthLock.unlock()
            }
        }
        set(engine, "warmupJob", warmup)
        val releasing = thread(isDaemon = true) { engine.release() }
        releasing.join(3_000)
        assertFalse("release() waited for the warm-up", releasing.isAlive)
    }

    /**
     * Holds [synthLock] (an utterance in progress), queues [release] on it,
     * then starts [synth], which passes the loaded check and queues behind
     * the release. Lets go once both wait; returns what [synth] threw.
     */
    private fun synthQueuedBehindRelease(
        synthLock: CountingMutex,
        release: () -> Unit,
        synth: suspend () -> Unit,
    ): Throwable? {
        runBlocking { synthLock.lock() }
        val releasing = thread { release() }
        // release() runs blocking: its thread parks once it waits on the lock.
        awaitTrue("the release never queued on the synth lock") {
            synthLock.lockCalls.get() == 2 &&
                releasing.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
        }
        var error: Throwable? = null
        val synthesizing = thread { error = runCatching { runBlocking { synth() } }.exceptionOrNull() }
        awaitTrue("the synthesis never reached the synth lock") {
            synthLock.lockCalls.get() >= 3 || !synthesizing.isAlive
        }
        assertTrue("the synthesis ended before the synth lock: $error", synthLock.lockCalls.get() >= 3)
        synthLock.unlock()
        releasing.join(10_000)
        synthesizing.join(10_000)
        assertFalse("the release is stuck", releasing.isAlive)
        assertFalse("the synthesis is stuck", synthesizing.isAlive)
        return error
    }

    private fun awaitTrue(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(message, System.currentTimeMillis() < deadline)
            Thread.sleep(5)
        }
    }

    /** A v35 bundle.json in [engine]'s install dir (the shape PocketEngineInstallCheckTest uses). */
    private fun layOutBundle(engine: String): File {
        val dir = File(ctx.filesDir, "engines/$engine").apply { mkdirs() }
        File(dir, "bundle.json").writeText(
            """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
               "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
               "speaker_projection": "speaker_proj.npy",
               "onnx_files": {"text_conditioner": "text_conditioner.onnx",
               "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
               "flow_lm_flow": "flow_lm_flow.onnx"},
               "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
        )
        return dir
    }

    /**
     * Makes [engine] look loaded from [dir]'s bundle.json and swaps its synth
     * lock for one over a [CountingMutex], which it returns.
     */
    private fun fakeLoaded(engine: TtsEngine, dir: File, tokenizer: Boolean): CountingMutex {
        set(engine, "env", unsafeAllocate(OrtEnvironment::class.java))
        set(engine, "bundle", PocketBundle.load(File(dir, "bundle.json")))
        if (tokenizer) {
            val model = File(dir, "tokenizer.model").apply { writeBytes(unkOnlyTokenizerModel()) }
            set(engine, "tokenizer", PocketTokenizer.load(model))
        }
        return CountingMutex().also { set(engine, "synthLock", SynthLock(it)) }
    }

    private fun set(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    /** An instance without running a constructor (OrtEnvironment's would call native code). */
    private fun unsafeAllocate(type: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type)!!
    }

    /** A SentencePiece model proto with the single piece `<unk>` (type UNKNOWN). */
    private fun unkOnlyTokenizerModel(): ByteArray {
        val piece = byteArrayOf(0x0A, 5) + "<unk>".toByteArray() + byteArrayOf(0x18, 2)
        return byteArrayOf(0x0A, piece.size.toByte()) + piece
    }
}

/** Settings at their defaults (Pocket reads its render mode before the synth lock). */
private object DefaultSettings : DataStore<Preferences> {
    override val data = flowOf(emptyPreferences())

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw UnsupportedOperationException("read-only")
}

/** A [Mutex] that counts calls to [lock], so a test can tell a coroutine has reached it. */
class CountingMutex(private val inner: Mutex = Mutex()) : Mutex by inner {
    val lockCalls = AtomicInteger()

    override suspend fun lock(owner: Any?) {
        lockCalls.incrementAndGet()
        inner.lock(owner)
    }
}
