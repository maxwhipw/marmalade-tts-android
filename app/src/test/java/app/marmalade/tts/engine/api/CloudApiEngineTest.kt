package app.marmalade.tts.engine.api

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.cloud.CloudModel
import app.marmalade.tts.data.cloud.CloudProvider
import app.marmalade.tts.data.cloud.CloudProviderDirectory
import app.marmalade.tts.engine.EngineNotInstalledException
import app.marmalade.tts.engine.SkipPieces
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// -----------------------------------------------------------------------------
// Fixtures
// -----------------------------------------------------------------------------

/** DataStore that satisfies the base-class constructor; never collected. */
private object NoOpDataStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flowOf(emptyPreferences())
    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences,
    ): Preferences = emptyPreferences()
}

private class FakeKeySettings(vararg keys: Pair<String, String>) :
    SettingsRepository(NoOpDataStore) {
    val keyState = MutableStateFlow(keys.toMap().filterValues { it.isNotBlank() })
    override val cloudApiKeys: Flow<Map<String, String>> = keyState
    override fun cloudApiKeyFor(providerId: String): Flow<String> =
        keyState.map { it[providerId] ?: "" }
    override val anyCloudApiKeySet: Flow<Boolean> = keyState.map { it.isNotEmpty() }
    override fun anyCloudApiKeyStored(): Boolean = keyState.value.isNotEmpty()
    override suspend fun setCloudApiKey(providerId: String, value: String, baseUrl: String) {
        keyState.value =
            if (value.isBlank()) keyState.value - providerId
            else keyState.value + (providerId to value.trim())
    }
}

private val VENICE = CloudProvider(
    id = "venice",
    displayName = "Venice",
    baseUrl = "https://api.venice.ai/api/v1",
    keyHint = "venice.ai",
    discoverVoices = true,
    models = listOf(
        CloudModel("tts-kokoro", "Kokoro", listOf("af_heart"), sampleRate = 24_000),
        // A 48 kHz model, so the tests can prove the engine checks against
        // the model's declared rate rather than an engine-wide constant.
        CloudModel("tts-gradium-v1", "Gradium", listOf("Alice"), sampleRate = 48_000),
        // An MP3-returning model at a third rate, for the decode path.
        CloudModel(
            "tts-minimax-speech-02-hd", "MiniMax Speech-02 HD",
            listOf("InspirationalGirl"), sampleRate = 32_000,
        ),
    ),
)

private val FAKE_DIRECTORY = CloudProviderDirectory { id ->
    VENICE.takeIf { id == "venice" }
}

/** Serves a canned response and records the request. */
private class FakeHttp(private val response: () -> InputStream) : CloudSpeechHttp {
    var lastUrl: String? = null
    var lastKey: String? = null
    var lastJson: String? = null
    val allJson = mutableListOf<String>()
    override fun post(
        url: String,
        apiKey: String,
        json: String,
        onAbort: (() -> Unit) -> Unit,
    ): InputStream {
        lastUrl = url
        lastKey = apiKey
        lastJson = json
        allJson.add(json)
        return response()
    }
}

/** Build a minimal valid WAV byte stream around [samples]. */
private fun wavBytes(
    samples: ShortArray,
    sampleRate: Int = 24000,
    channels: Int = 1,
    extraChunkBeforeData: Boolean = false,
    bitsPerSample: Int = 16,
    oddChunkBeforeData: Boolean = false,
): ByteArray {
    val out = ByteArrayOutputStream()
    fun le16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
    fun le32(v: Int) { le16(v and 0xFFFF); le16((v ushr 16) and 0xFFFF) }
    out.write("RIFF".toByteArray()); le32(36 + samples.size * 2)
    out.write("WAVE".toByteArray())
    out.write("fmt ".toByteArray()); le32(16)
    le16(1); le16(channels); le32(sampleRate)
    le32(sampleRate * channels * 2); le16(channels * 2); le16(bitsPerSample)
    if (extraChunkBeforeData) {
        out.write("LIST".toByteArray()); le32(4); out.write("INFO".toByteArray())
    }
    if (oddChunkBeforeData) {
        // 3-byte chunk + the RIFF pad byte its size field doesn't count.
        out.write("junk".toByteArray()); le32(3); out.write(byteArrayOf(1, 2, 3, 0))
    }
    out.write("data".toByteArray()); le32(samples.size * 2)
    for (s in samples) le16(s.toInt() and 0xFFFF)
    return out.toByteArray()
}

/**
 * Stand-in for MediaCodec, which has no plain-JVM implementation. Records
 * what it was handed so tests can prove the engine sniffed and dispatched
 * correctly; the decode itself is verified on-device.
 */
private class FakeDecoder(
    private val result: () -> DecodedAudio = { DecodedAudio(ShortArray(4), 24_000) },
) : CompressedAudioDecoder {
    var received: ByteArray? = null
    override fun decode(bytes: ByteArray): DecodedAudio {
        received = bytes
        return result()
    }
}

/** What Venice's MP3-returning models actually put on the wire. */
private val ID3_HEADER = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x00)

/** Fails the test if the engine tries to decode — WAV must never route here. */
private val REJECTING_DECODER = CompressedAudioDecoder {
    fail("WAV response must not go through the decoder")
    throw AssertionError()
}

private fun engine(
    key: String = "test-key",
    http: CloudSpeechHttp = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(10))) },
    decoder: CompressedAudioDecoder = REJECTING_DECODER,
) = CloudApiEngine(FakeKeySettings("venice" to key), FAKE_DIRECTORY, http, decoder)

// -----------------------------------------------------------------------------
// Tests
// -----------------------------------------------------------------------------

class CloudApiEngineTest {

    private val voiceId = CloudApiVoiceCatalog.voiceId("venice", "tts-kokoro", "af_heart")

    @Test
    fun `synthesize returns decoded PCM and sends expected request`() = runTest {
        val samples = ShortArray(1000) { (it * 3 - 200).toShort() }
        val http = FakeHttp { ByteArrayInputStream(wavBytes(samples)) }
        val audio = engine(http = http).synthesize("hello there", voiceId, 1.5f)

        assertEquals(24000, audio.sampleRate)
        assertTrue(audio.pcm.contentEquals(samples))
        assertEquals("${VENICE.baseUrl}/audio/speech", http.lastUrl)
        assertEquals("test-key", http.lastKey)
        val json = http.lastJson!!
        assertTrue(json.contains("\"model\":\"tts-kokoro\""))
        assertTrue(json.contains("\"input\":\"hello there\""))
        assertTrue(json.contains("\"voice\":\"af_heart\""))
        assertTrue(json.contains("\"speed\":1.5"))
        assertTrue(json.contains("\"streaming\":true"))
        assertTrue(json.contains("\"response_format\":\"wav\""))
    }

    @Test
    fun `legacy 2-part voice id still resolves to venice kokoro`() = runTest {
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(4))) }
        engine(http = http).synthesize("x", "cloud-api-v1:af_sky", 1.0f)
        assertEquals("${VENICE.baseUrl}/audio/speech", http.lastUrl)
        assertTrue(http.lastJson!!.contains("\"model\":\"tts-kokoro\""))
        assertTrue(http.lastJson!!.contains("\"voice\":\"af_sky\""))
    }

    @Test
    fun `unknown provider fails loudly without a request`() = runTest {
        val http = FakeHttp { fail("no request expected"); throw AssertionError() }
        val eng = CloudApiEngine(
            FakeKeySettings("venice" to "k", "nope" to "k2"),
            FAKE_DIRECTORY,
            http,
            REJECTING_DECODER,
        )
        try {
            eng.synthesize("x", CloudApiVoiceCatalog.voiceId("nope", "m", "v"), 1.0f)
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("nope"))
        }
        assertNull(http.lastUrl)
    }

    @Test
    fun `speed is clamped to provider range`() = runTest {
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(4))) }
        engine(http = http).synthesize("x", voiceId, 9.0f)
        assertTrue(http.lastJson!!.contains("\"speed\":4.0"))
    }

    @Test
    fun `stream emits multiple chunks for long audio`() = runTest {
        // 3 × 32 KiB chunk size → at least 3 emissions.
        val samples = ShortArray(3 * 16 * 1024 + 123) { it.toShort() }
        val http = FakeHttp { ByteArrayInputStream(wavBytes(samples)) }
        val chunks = engine(http = http)
            .synthesizeStream("long text", voiceId, 1.0f).toList()

        assertTrue("expected >1 chunk, got ${chunks.size}", chunks.size > 1)
        val joined = ShortArray(chunks.sumOf { it.pcm.size })
        var off = 0
        for (c in chunks) { c.pcm.copyInto(joined, off); off += c.pcm.size }
        assertTrue(joined.contentEquals(samples))
        // Network buffers cut mid-word: only the request's first is a place to resume.
        assertEquals(listOf(true) + List(chunks.size - 1) { false }, chunks.map { it.resumePoint })
    }

    @Test
    fun `extra riff chunks before data are skipped`() = runTest {
        val samples = ShortArray(64) { it.toShort() }
        val http = FakeHttp {
            ByteArrayInputStream(wavBytes(samples, extraChunkBeforeData = true))
        }
        val audio = engine(http = http).synthesize("x", voiceId, 1.0f)
        assertTrue(audio.pcm.contentEquals(samples))
    }

    @Test
    fun `odd-sized chunks skip their riff pad byte`() = runTest {
        val samples = ShortArray(64) { (it * 5).toShort() }
        val http = FakeHttp {
            ByteArrayInputStream(wavBytes(samples, oddChunkBeforeData = true))
        }
        val audio = engine(http = http).synthesize("x", voiceId, 1.0f)
        assertTrue(audio.pcm.contentEquals(samples))
    }

    @Test
    fun `non-16-bit pcm fails loudly`() = runTest {
        // 8-bit bytes read as PCM16 would play as loud noise at half length.
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(8), bitsPerSample = 8)) }
        try {
            engine(http = http).synthesize("x", voiceId, 1.0f)
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("8-bit"))
        }
    }

    @Test
    fun `long text is split into capped requests whose audio streams in order`() = runTest {
        // >4096 chars used to go out as ONE request, which providers reject
        // outright — the whole utterance failed.
        val sentence = "This sentence is about sixty characters long, give or take. "
        val text = sentence.repeat(80).trim()
        var n = 0
        val http = FakeHttp {
            n++
            ByteArrayInputStream(wavBytes(ShortArray(4) { n.toShort() }))
        }
        val eng = engine(http = http)
        val chunks = eng.synthesizeStream(text, voiceId, 1.0f).toList()

        assertTrue("expected several requests, got ${http.allJson.size}", http.allJson.size > 4)
        val inputs = http.allJson.map {
            it.substringAfter("\"input\":\"").substringBefore("\",\"voice\"")
        }
        assertTrue(inputs.all { it.length <= eng.maxInputChars })
        assertEquals(text, inputs.joinToString(" "))
        // One emission per request, in request order, each starting a sentence.
        assertEquals((1..http.allJson.size).toList(), chunks.map { it.pcm[0].toInt() })
        assertTrue(chunks.all { it.resumePoint })
    }

    /** #420: the reader goes on in a text it was interrupted in; what was heard isn't paid for again. */
    @Test
    fun `requests before the place to go on at are not sent again`() = runTest {
        val text = "This sentence is about sixty characters long, give or take. ".repeat(80).trim()
        val first = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(4))) }
        val place = engine(http = first).synthesizeStream(text, voiceId, 1.0f).toList()[2].piece!!
        val second = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(4))) }
        val rest = withContext(SkipPieces(place)) { engine(http = second).synthesizeStream(text, voiceId, 1.0f).toList() }
        assertEquals(first.allJson.drop(2), second.allJson)
        assertEquals("pieces are still counted from the text's start", place, rest.first().piece)
    }

    @Test
    fun `short text is still a single request`() {
        assertEquals(listOf("Hello there. How are you?"), engine().requestChunks("Hello there. How are you?"))
    }

    @Test
    fun `an unspaced oversize sentence is hard-split without dropping text`() {
        val eng = engine()
        val text = "中".repeat(2500) + "。"
        val chunks = eng.requestChunks(text)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= eng.maxInputChars })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun `missing provider key throws EngineNotInstalled before any request`() = runTest {
        val http = FakeHttp { fail("no request expected"); throw AssertionError() }
        try {
            engine(key = "", http = http).synthesize("x", voiceId, 1.0f)
            fail("expected EngineNotInstalledException")
        } catch (_: EngineNotInstalledException) {
        }
        assertNull(http.lastUrl)
    }

    @Test
    fun `unexpected sample rate fails loudly`() = runTest {
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(8), sampleRate = 44100)) }
        try {
            engine(http = http).synthesize("x", voiceId, 1.0f)
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("44100"))
        }
    }

    @Test
    fun `a 48 kHz model accepts 48 kHz audio`() = runTest {
        // Regression guard for the bug this replaced: the engine used to
        // compare against a hardcoded 24000, so Gradium — fast, streaming,
        // native WAV — was rejected purely for being 48 kHz.
        val gradium = CloudApiVoiceCatalog.voiceId("venice", "tts-gradium-v1", "Alice")
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(8), sampleRate = 48000)) }
        val audio = engine(http = http).synthesize("x", gradium, 1.0f)
        assertEquals(48000, audio.sampleRate)
    }

    @Test
    fun `the rate check is per model not per engine`() = runTest {
        // 24 kHz is correct for Kokoro but wrong for Gradium. If the check
        // ever regresses to an engine-wide constant this passes silently and
        // system TTS plays the utterance at half speed.
        val gradium = CloudApiVoiceCatalog.voiceId("venice", "tts-gradium-v1", "Alice")
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(8), sampleRate = 24000)) }
        try {
            engine(http = http).synthesize("x", gradium, 1.0f)
            fail("expected IOException — 24 kHz is not Gradium's declared rate")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("48000"))
        }
    }

    @Test
    fun `undecodable response fails loudly`() = runTest {
        // A non-RIFF body now goes to the decoder, which is what real
        // MediaCodec does with a JSON error body: no audio track, throw.
        val http = FakeHttp { ByteArrayInputStream("{\"error\":\"nope\"}".toByteArray()) }
        val decoder = CompressedAudioDecoder { throw IOException("no audio track") }
        try {
            engine(http = http, decoder = decoder).synthesize("x", voiceId, 1.0f)
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("no audio track", e.message)
        }
    }

    @Test
    fun `mp3 response is decoded rather than rejected`() = runTest {
        // The reported bug: InspirationalGirl (tts-minimax-speech-02-hd)
        // returns MP3 with an ID3v2.4 header no matter what response_format
        // asks for, and the engine used to throw "not a WAV stream".
        val minimax = CloudApiVoiceCatalog.voiceId(
            "venice", "tts-minimax-speech-02-hd", "InspirationalGirl",
        )
        val body = ID3_HEADER + ByteArray(64)
        val pcm = ShortArray(800) { (it * 7).toShort() }
        val decoder = FakeDecoder { DecodedAudio(pcm, 32_000) }

        val audio = engine(http = FakeHttp { ByteArrayInputStream(body) }, decoder = decoder)
            .synthesize("x", minimax, 1.0f)

        assertEquals(32_000, audio.sampleRate)
        assertEquals(pcm.size, audio.pcm.size)
        // The decoder must receive the whole body including the ID3 header —
        // the sniff peeks, it must not consume.
        assertEquals(body.size, decoder.received!!.size)
    }

    @Test
    fun `a decoded rate that contradicts the descriptor fails loudly`() = runTest {
        // Same invariant as the WAV path: the service already committed to
        // the declared rate in callback.start(), so a surprise here would be
        // an inaudible pitch shift rather than an error.
        val minimax = CloudApiVoiceCatalog.voiceId(
            "venice", "tts-minimax-speech-02-hd", "InspirationalGirl",
        )
        val decoder = CompressedAudioDecoder { DecodedAudio(ShortArray(8), 44_100) }
        try {
            engine(
                http = FakeHttp { ByteArrayInputStream(ID3_HEADER + ByteArray(16)) },
                decoder = decoder,
            ).synthesize("x", minimax, 1.0f)
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("44100"))
            assertTrue(e.message!!.contains("32000"))
        }
    }

    @Test
    fun `isInstalled reflects any key presence`() {
        assertTrue(engine(key = "k").isInstalled())
        assertTrue(!engine(key = "").isInstalled())
    }

    @Test
    fun `json escaping handles quotes newlines and control chars`() {
        assertEquals(
            "say \\\"hi\\\"\\nline2\\ttab",
            CloudApiEngine.escapeJson("say \"hi\"\nline2\ttab"),
        )
        assertEquals("\\u0001", CloudApiEngine.escapeJson("\u0001"))
        assertEquals("back\\\\slash", CloudApiEngine.escapeJson("back\\slash"))
    }

    // ── #473, #475, #484: a reply has limits ────────────────────────────────

    private suspend fun failureOf(engine: CloudApiEngine): Throwable? =
        runCatching { engine.synthesizeStream("x", voiceId, 1f).collect {} }.exceptionOrNull()

    /** A WAV reply's header, then [rest]. */
    private fun wavThen(rest: InputStream): InputStream =
        SequenceInputStream(ByteArrayInputStream(wavBytes(ShortArray(0))), rest)

    /** [count] zero bytes, each read waiting [waitMs]. */
    private class Trickle(private var count: Long, private val waitMs: Long = 0, private val atOnce: Int = Int.MAX_VALUE) : InputStream() {
        override fun read(): Int = if (count-- > 0) 0 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (count <= 0) return -1
            if (waitMs > 0) Thread.sleep(waitMs)
            val n = minOf(len.toLong(), count, atOnce.toLong()).toInt()
            count -= n
            return n
        }
    }

    /** The reader and the service catch exceptions; an Error would end the process that serves system TTS. */
    @Test
    fun `a reply too large for memory is a failed reply`() = runBlocking {
        val failed = failureOf(engine(http = FakeHttp { ByteArrayInputStream(ID3_HEADER) }, decoder = { throw OutOfMemoryError("pcm") }))
        assertTrue("$failed", failed is IOException)
    }

    @Test
    fun `a WAV reply that never ends fails`() = runBlocking {
        val hour = 3_600L * 24_000 * 2
        val failed = failureOf(engine(http = FakeHttp { wavThen(Trickle(hour)) }))
        assertTrue("$failed", failed is IOException)
    }

    @Test
    fun `a WAV reply with endless chunks before its audio fails`() = runBlocking {
        val junk = "junk".toByteArray() + byteArrayOf(0, 0, 0, 64) // 1 GB
        val head = wavBytes(ShortArray(0)).copyOf(36) // without its data chunk
        val source = Trickle(1L shl 30)
        val failed = failureOf(engine(http = FakeHttp { SequenceInputStream(ByteArrayInputStream(head + junk), source) }))
        assertTrue("$failed", failed is IOException && "too much" in failed.message!!)
    }

    /** 1000 Chinese characters (about four a second) at the slowest speed: nothing real is longer. */
    @Test
    fun `the longest real reply is heard whole`() = runBlocking {
        var heard = 0L
        engine(http = FakeHttp { wavThen(Trickle(1_000L * 24_000 * 2)) }).synthesizeStream("x", voiceId, 1f).collect { heard += it.pcm.size }
        assertEquals(1_000L * 24_000, heard)
    }

    /** What a decode holds goes on in buffers, the first of them the place to resume. */
    @Test
    fun `decoded audio is sent on in parts`() = runBlocking {
        val pcm = ShortArray(40_000) { it.toShort() }
        val parts = engine(http = FakeHttp { ByteArrayInputStream(ID3_HEADER) }, decoder = { DecodedAudio(pcm, 24_000) })
            .synthesizeStream("x", voiceId, 1f).toList()
        assertEquals(listOf(true, false, false), parts.map { it.resumePoint })
        assertTrue(parts.flatMap { it.pcm.asList() }.toShortArray().contentEquals(pcm))
    }

    @Test
    fun `a reply that only trickles in fails`() = runBlocking {
        val limits = ReplyLimits(firstAudioMs = 200, compressedMs = 400, wavMs = 600)
        val bodies = listOf(
            wavBytes(ShortArray(0)).copyOf(20), // no audio yet
            wavBytes(ShortArray(0)),
            ID3_HEADER,
        )
        for (body in bodies) {
            val http = FakeHttp { SequenceInputStream(ByteArrayInputStream(body), Trickle(10_000, waitMs = 20, atOnce = 1)) }
            val started = System.nanoTime()
            val failed = failureOf(engine(http = http).also { it.limits = limits })
            assertTrue("$failed", failed is IOException && "took longer" in failed.message!!)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        }
    }

    /** The limits count waiting for the network, not a listener who paused. */
    @Test
    fun `a paused listener uses up none of a reply's time`() = runBlocking {
        // More than the engine reads ahead (16 MB), so its reader waits for the listener too.
        val samples = 12_000_000
        val local = engine(http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(samples))) })
        local.limits = ReplyLimits(firstAudioMs = 700, wavMs = 700)
        val (heard, failed) = local.pausedAfterTheFirstChunk("hello there") { delay(1_000) }
        assertNull("$failed", failed)
        assertEquals(samples, heard)
    }

    @Test
    fun `an answer that never gets past its headers fails`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    val out = server.accept().getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\n".toByteArray())
                    while (true) {
                        out.write("X-More: 1\r\n".toByteArray())
                        out.flush()
                        Thread.sleep(20)
                    }
                }
            }
            val local = VENICE.copy(baseUrl = "http://127.0.0.1:${server.localPort}/v1")
            val engine = CloudApiEngine(FakeKeySettings("venice" to "k"), { local }, UrlCloudSpeechHttp(), REJECTING_DECODER)
            engine.limits = ReplyLimits(answerMs = 300)
            val failed = withTimeout(5_000) { failureOf(engine) }
            assertTrue("$failed", failed is IOException && "didn't answer" in failed.message!!)
        }
    }

    // ── #120 CORRECT-2: a stop must abort the HTTP request ──────────────

    @Test
    fun `a stop aborts a request whose server has not answered yet`() =
        assertStopIsPrompt(StallingServer(sendPartialBody = false))

    @Test
    fun `a stop aborts a response body that stalls mid-stream`() =
        assertStopIsPrompt(StallingServer(sendPartialBody = true))

    // ── #414: a reply is read whole while the listener is paused ──────────

    /** The reader's pause: the first chunk is taken, then nothing until [resume]. */
    private suspend fun CloudApiEngine.pausedAfterTheFirstChunk(text: String, resume: suspend () -> Unit): Pair<Int, Throwable?> {
        var samples = 0
        var paused = false
        val failed = runCatching {
            // The renderer's own buffer (SegmentRenderer.ENGINE_AHEAD_CHUNKS).
            synthesizeStream(text, voiceId, 1f).buffer(8).collect {
                samples += it.pcm.size
                if (!paused) {
                    paused = true
                    resume()
                }
            }
        }.exceptionOrNull()
        return samples to failed
    }

    private fun localEngine(server: ReplyServer): CloudApiEngine {
        val local = VENICE.copy(baseUrl = server.baseUrl)
        return CloudApiEngine(FakeKeySettings("venice" to "test-key"), { id -> local.takeIf { id == "venice" } }, UrlCloudSpeechHttp(), REJECTING_DECODER)
    }

    @Test
    fun `a paused read keeps the whole reply though the server gives up on a slow client`() = runBlocking {
        // More than the sockets hold (Linux: up to ~10 MB), less than the engine reads ahead.
        val samples = 7_000_000
        ReplyServer(samples, dropIfNotTakenInMs = 3_000).use { server ->
            val (heard, failed) = localEngine(server).pausedAfterTheFirstChunk("hello there") {
                assertTrue("the server never finished", server.finished.await(20, TimeUnit.SECONDS))
            }
            assertNull("the read failed after the pause: $failed", failed)
            assertEquals(samples, heard)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun `a reply cut off mid-way plays what arrived, then fails, with no second request`() = runBlocking {
        ReplyServer(1_000_000, dropAfterSamples = 600_000).use { server ->
            var stillThere = false
            val (heard, failed) = localEngine(server).pausedAfterTheFirstChunk("hello there") {
                assertTrue(server.finished.await(20, TimeUnit.SECONDS))
                delay(300) // the failure is known, but the listener isn't there yet
                stillThere = true
            }
            assertTrue("the failure ended the read before the listener got to it", stillThere)
            assertTrue("a cut-off reply must fail: $failed", failed is IOException)
            assertTrue("only $heard samples of the 600000 that arrived", heard > 400_000)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun `a server that goes quiet mid-reply doesn't hold a stop up, paused or not`() = runBlocking {
        for (pause in listOf(true, false)) {
            ReplyServer(1_000_000, quietAfterSamples = 300_000).use { server ->
                val took = CountDownLatch(1)
                val job = launch(Dispatchers.Default) {
                    localEngine(server).synthesizeStream("hello there", voiceId, 1f).buffer(8).collect {
                        took.countDown()
                        if (pause) awaitCancellation()
                    }
                }
                assertTrue(took.await(5, TimeUnit.SECONDS))
                delay(300)
                job.cancel()
                assertTrue("stop waited (paused: $pause)", withTimeoutOrNull(2_000) { job.join() } != null)
                assertTrue("the request is still open after a stop (paused: $pause)", server.clientGone())
            }
        }
    }

    /** Reading ahead must not send, and bill, the next request before the listener is through the one before. */
    @Test
    fun `the next request waits for the listener to finish the one before`() = runBlocking {
        val text = "This sentence is about sixty characters long, give or take. ".repeat(40).trim()
        val http = FakeHttp { ByteArrayInputStream(wavBytes(ShortArray(1_000_000))) }
        val (_, failed) = engine(http = http).pausedAfterTheFirstChunk(text) {
            delay(500)
            assertEquals(1, http.allJson.size)
        }
        assertNull(failed)
        assertEquals(engine().requestChunks(text).size, http.allJson.size)
    }

    /**
     * #459: audio of one request waited to be taken under the job of an earlier,
     * finished one, and the read ended as if stopped. A race of nanoseconds
     * between two threads, so: many short replies, a listener that takes each
     * at a slightly different moment and no buffer between. Old code: about 100
     * of these 2000 reads.
     */
    @Test
    fun `a read of many requests never ends on a finished one`() = runBlocking {
        val text = "This sentence is about sixty characters long, give or take. ".repeat(800).trim()
        val wav = wavBytes(ShortArray(100))
        val requests = engine().requestChunks(text).size
        withContext(Dispatchers.IO) {
            repeat(4) { lane ->
                launch {
                    val random = Random(lane)
                    val engine = engine(http = { _, _, _, _ -> ByteArrayInputStream(wav) })
                    repeat(500) {
                        var heard = 0
                        val failed = runCatching {
                            engine.synthesizeStream(text, voiceId, 1f).buffer(Channel.RENDEZVOUS).collect {
                                heard++
                                val until = System.nanoTime() + random.nextInt(20_000)
                                while (System.nanoTime() < until) Thread.onSpinWait()
                            }
                        }.exceptionOrNull()
                        if (failed != null) throw AssertionError("ended after $heard of $requests requests", failed)
                        assertEquals(requests, heard)
                    }
                }
            }
        }
    }

    /**
     * Cancels a collection blocked on [server] and asserts the collector's
     * job ends promptly. The system-TTS service's runBlocking can't return
     * until it does, so before the fix the next utterance waited out the
     * 60 s read timeout.
     */
    private fun assertStopIsPrompt(server: StallingServer) = runBlocking {
        server.use {
            val local = VENICE.copy(baseUrl = server.baseUrl)
            val engine = CloudApiEngine(
                FakeKeySettings("venice" to "test-key"),
                { id -> local.takeIf { id == "venice" } },
                UrlCloudSpeechHttp(),
                REJECTING_DECODER,
            )
            val job = launch(Dispatchers.Default) {
                engine.synthesizeStream("hello there", voiceId, 1f).collect {}
            }
            assertTrue("request never reached the server", server.stalled.await(5, TimeUnit.SECONDS))
            // Let the client settle into its blocking read.
            delay(200)
            job.cancel()
            val stopped = withTimeoutOrNull(2_000) { job.join() } != null
            assertTrue("stop waited on the stalled HTTP read", stopped)
        }
    }
}

class CloudApiVoiceCatalogTest {

    @Test
    fun `voice id round-trips through parse`() {
        val id = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "alloy")
        val ref = CloudApiVoiceCatalog.parseVoiceId(id)!!
        assertEquals("openai", ref.providerId)
        assertEquals("tts-1", ref.modelId)
        assertEquals("alloy", ref.voice)
    }

    @Test
    fun `legacy 2-part id parses to venice kokoro`() {
        val ref = CloudApiVoiceCatalog.parseVoiceId("cloud-api-v1:af_heart")!!
        assertEquals("venice", ref.providerId)
        assertEquals("tts-kokoro", ref.modelId)
        assertEquals("af_heart", ref.voice)
    }

    @Test
    fun `other engines' ids parse to null`() {
        assertNull(CloudApiVoiceCatalog.parseVoiceId("kokoro-direct-v1_0:af_heart"))
        assertNull(CloudApiVoiceCatalog.parseVoiceId("cloud-api-v1:a:b:c:d"))
    }

    @Test
    fun `voiceMeta derives language and gender for kokoro-style keys only`() {
        val model = VENICE.models.first { it.id == "tts-kokoro" }
        val kokoro = CloudApiVoiceCatalog.voiceMeta(VENICE, model, "jf_alpha")
        assertEquals("ja-JP", kokoro.languageCode)
        assertEquals("female", kokoro.gender)

        // OpenAI-style names must not hit the prefix heuristics —
        // "ballad" would read as en-GB and "echo" as es-ES.
        val ballad = CloudApiVoiceCatalog.voiceMeta(VENICE, model, "ballad")
        assertEquals("en-US", ballad.languageCode)
        assertNull(ballad.gender)
    }

    @Test
    fun `voiceMeta carries the model's sample rate into the row`() {
        // The row is what MarmaladeTtsService reads to decide what rate to
        // commit in callback.start(), so a model's rate has to survive the
        // trip into Room rather than being flattened to the engine default.
        val gradium = VENICE.models.first { it.id == "tts-gradium-v1" }
        assertEquals(48_000, CloudApiVoiceCatalog.voiceMeta(VENICE, gradium, "Alice").sampleRate)

        val kokoro = VENICE.models.first { it.id == "tts-kokoro" }
        assertEquals(24_000, CloudApiVoiceCatalog.voiceMeta(VENICE, kokoro, "af_heart").sampleRate)
    }
}

/**
 * One-connection HTTP server on loopback that reads the request and then
 * stalls: before the status line, or after the headers and the start of a
 * WAV body. [close] drops the socket, which also frees a client a test
 * failed to abort.
 */
private class StallingServer(private val sendPartialBody: Boolean) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val baseUrl = "http://127.0.0.1:${server.localPort}/api/v1"
    val stalled = CountDownLatch(1)
    @Volatile private var client: Socket? = null

    private val acceptor = thread(isDaemon = true) {
        runCatching {
            val socket = server.accept().also { client = it }
            val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            var contentLength = 0
            while (true) {
                val line = input.readLine() ?: return@runCatching
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(':').trim().toInt()
                }
            }
            repeat(contentLength) { input.read() }
            if (sendPartialBody) {
                val out = socket.getOutputStream()
                out.write(
                    "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1),
                )
                out.write(wavBytes(ShortArray(100)))
                out.flush()
            }
            stalled.countDown()
        }
    }

    override fun close() {
        runCatching { client?.close() }
        server.close()
        acceptor.join(1_000)
    }
}

/**
 * One-connection HTTP server on loopback that answers with a WAV of
 * [samples], its length declared as `Content-Length`, and
 *  - resets the connection when the client hasn't taken all of it within
 *    [dropIfNotTakenInMs] (a server's own limit on a slow client),
 *  - or after [dropAfterSamples],
 *  - or sends nothing more after [quietAfterSamples] and keeps the connection
 *    (no length then: the JVM's own disconnect() waits for a blocked read of a
 *    reply with one, which Android's doesn't).
 */
private class ReplyServer(
    samples: Int,
    private val dropIfNotTakenInMs: Long? = null,
    private val dropAfterSamples: Int? = null,
    private val quietAfterSamples: Int? = null,
) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val baseUrl = "http://127.0.0.1:${server.localPort}/api/v1"
    val requests = AtomicInteger()

    /** All of the reply is out, or the connection was reset. */
    val finished = CountDownLatch(1)
    @Volatile private var client: Socket? = null
    private val body = wavBytes(ShortArray(samples) { 1 })

    private val acceptor = thread(isDaemon = true) {
        runCatching {
            while (true) serve(server.accept().also { client = it })
        }
    }

    private fun serve(socket: Socket) {
        requests.incrementAndGet()
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
        repeat(Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)!!.groupValues[1].toInt()) { input.read() }
        dropIfNotTakenInMs?.let { ms ->
            thread(isDaemon = true) { if (!finished.await(ms, TimeUnit.MILLISECONDS)) reset(socket) }
        }
        val length = if (quietAfterSamples != null) "" else "Content-Length: ${body.size}\r\n"
        runCatching {
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\n$length\r\n".toByteArray(Charsets.ISO_8859_1))
            out.write(body, 0, (dropAfterSamples ?: quietAfterSamples)?.let { it * 2 } ?: body.size)
            out.flush()
            if (dropAfterSamples != null) Thread.sleep(300) // let the client take what was sent before the reset
        }
        if (quietAfterSamples != null) return
        if (dropAfterSamples != null) reset(socket)
        finished.countDown()
    }

    private fun reset(socket: Socket) {
        runCatching { socket.setSoLinger(true, 0) }
        runCatching { socket.close() }
        finished.countDown()
    }

    /** Whether the client closed its connection (read returns the end, or an error). */
    fun clientGone(): Boolean {
        val socket = client ?: return true
        socket.soTimeout = 2_000
        return try {
            socket.getInputStream().read() < 0
        } catch (e: java.net.SocketTimeoutException) {
            false
        } catch (e: IOException) {
            true
        }
    }

    override fun close() {
        runCatching { client?.close() }
        server.close()
        acceptor.join(1_000)
    }
}
