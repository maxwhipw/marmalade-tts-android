package app.marmalade.tts.engine.api

import app.marmalade.tts.audio.TextChunker
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.cloud.CloudProviderDirectory
import app.marmalade.tts.engine.EngineNotInstalledException
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.net.HttpLimits
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/**
 * Cloud API engine — synthesis over an OpenAI-compatible `/audio/speech`
 * endpoint. Nothing runs on-device: the request carries text + model +
 * voice + speed, the response is a WAV byte stream. One engine covers
 * every provider that speaks this shape (Venice, OpenAI, …): the voice id
 * names the provider + model (`cloud-api-v1:<provider>:<model>:<voice>`)
 * and [CloudProviderDirectory] supplies the provider's base URL, so adding a
 * provider is data, not code.
 *
 * Latency: with `"streaming": true` Venice sends the first audio bytes in
 * ~0.6 s while synthesis continues server-side, so [synthesizeStream]
 * emits PCM chunks as they arrive — time-to-first-audio is one network
 * round trip, independent of utterance length. Only some models actually
 * stream: measured 2026-07-24, Venice's Kokoro and Gradium send first
 * bytes well before synthesis completes, while every other model buffers
 * the whole utterance server-side (TTFB ≈ total).
 *
 * Port of the CLI's `marmalade_tts/engines/api.py`. Provider findings
 * that cost real debugging time and are easy to re-break:
 *  - `response_format` is **advisory**. Five of Venice's eleven TTS models
 *    ignore it entirely and return MP3 whether you ask for wav, pcm or
 *    flac. There is no request flag that changes this.
 *  - `content-type` is **wrong in both directions** — three models send
 *    `audio/mpeg` with a RIFF body. Only the magic-byte sniff in
 *    [WavStreamHeader.parse] is trustworthy.
 *  - Sample rates vary across models (24/32/44.1/48 kHz), which is why the
 *    rate travels per-voice rather than per-engine.
 * Models that break the wire contract are kept out by the descriptor's
 * model allowlist (see CloudProviders); the WAV header check below is the
 * backstop if one slips through.
 *
 * "Installed" means "an API key is configured"
 * ([SettingsRepository.cloudApiKeys]) — there is no bundle on disk and no
 * [app.marmalade.tts.install.EngineCatalog] entry. The key never leaves
 * the request's Authorization header and is never logged.
 */
@Singleton
class CloudApiEngine @Inject constructor(
    private val settings: SettingsRepository,
    private val providers: CloudProviderDirectory,
    private val http: CloudSpeechHttp,
    private val decoder: CompressedAudioDecoder,
) : TtsEngine {

    override val engineName: String = CloudApiVoiceCatalog.ENGINE
    /**
     * Nominal only. Unlike the on-device engines this one has no single
     * rate — each allowlisted model declares its own in the provider
     * descriptor (Venice: 24 kHz Kokoro/xAI, 48 kHz Gradium/Inworld).
     * Callers that need the real rate must read the voice row; this value
     * is the fallback for a model with no declared rate.
     */
    override val sampleRate: Int = CloudApiVoiceCatalog.SAMPLE_RATE

    /**
     * Per-request ceiling. Providers cap input at 4096 chars and reject a
     * longer request outright, so [synthesizeStream] splits the utterance
     * into sentence-packed requests of at most this size; smaller requests
     * also keep each round trip short.
     */
    override val maxInputChars: Int = 1000

    override fun isInstalled(): Boolean =
        // Sync-by-contract, and called on the main thread
        // (CheckVoiceDataActivity, the benchmark screen): answered without
        // the Keystore, whose first decrypt can retry for most of a second
        // (#308 L2).
        settings.anyCloudApiKeyStored()

    /**
     * Always warm: there is no local model to page in. The first request's
     * latency is the network round-trip, which no amount of pre-loading
     * removes — so the UI should never show a "Loading…" state for this
     * engine.
     */
    override fun isLoaded(): Boolean = true

    override fun ensureModelLoaded() {
        if (!isInstalled()) throw EngineNotInstalledException(engineName)
    }

    override fun release() {
        // Nothing held — no sessions, no file handles.
    }

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int, // unused — one block per request; see SentencePause.appliesTo
    ): SynthAudio {
        val parts = mutableListOf<SynthAudio>()
        synthesizeStream(text, voiceId, speed, phonemizationLanguage)
            .collect { parts.add(it) }
        if (parts.size == 1) return parts[0]
        val total = ShortArray(parts.sumOf { it.pcm.size })
        var offset = 0
        for (part in parts) {
            part.pcm.copyInto(total, offset)
            offset += part.pcm.size
        }
        return SynthAudio(total, parts.firstOrNull()?.sampleRate ?: sampleRate)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float, // unused — cloud voices speak at native speed, no downstream stretch
        sentencePauseMs: Int, // unused — one block per request; see SentencePause.appliesTo
    ): Flow<SynthAudio> = flow {
        val ref = CloudApiVoiceCatalog.parseVoiceId(voiceId)
            ?: throw IOException("Not a cloud voice id: $voiceId")
        val key = settings.cloudApiKeyFor(ref.providerId).first()
        if (key.isBlank()) throw EngineNotInstalledException(engineName)
        val provider = providers.providerById(ref.providerId)
            ?: throw IOException("Unknown cloud provider '${ref.providerId}' for $voiceId")
        val baseUrl = provider.baseUrl
        // The rate this model is *declared* to emit. The service already
        // committed to exactly this value in callback.start() (it reads the
        // same number out of the voice row), so this is what the response
        // must match — not the engine-wide constant, which stopped being
        // true once 48 kHz models joined the allowlist.
        val expectedRate = provider.models.firstOrNull { it.id == ref.modelId }?.sampleRate
            ?: sampleRate

        // One request per chunk, each streamed as it arrives, so a long
        // read is never rejected whole. flowOn's buffer lets the next
        // request start while the previous chunk's audio is still playing.
        for (chunk in requestChunks(text)) {
            val body = requestJson(chunk, ref.modelId, ref.voice, speed)
            abortOnCancel { onAbort ->
                http.post("$baseUrl/audio/speech", key, body, onAbort).use { rawStream ->
                    emitResponse(rawStream, expectedRate, ref.modelId)
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Runs one request so that a cancel (a system-TTS stop) aborts it.
     * Coroutine cancellation can't interrupt HttpURLConnection's blocking
     * I/O, and the service's `runBlocking` can't return until this
     * producer does, so before this the next utterance waited out the
     * response or the 60 s read timeout (#120 CORRECT-2). [block] hands its
     * abort action to `onAbort`; a sibling coroutine runs it on cancel, and
     * the blocked call then throws. That IOException is reported as the
     * cancellation it is, not as a synthesis failure.
     */
    private suspend fun abortOnCancel(block: suspend (onAbort: (() -> Unit) -> Unit) -> Unit) =
        coroutineScope {
            val abort = AtomicReference<(() -> Unit)?>()
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    abort.getAndSet(null)?.invoke()
                }
            }
            try {
                block { action ->
                    abort.set(action)
                    // Cancelled before the request registered: don't start it.
                    ensureActive()
                }
            } catch (e: IOException) {
                ensureActive()
                throw e
            } finally {
                // Done normally: the watcher must not abort a finished request.
                abort.set(null)
                watcher.cancel()
            }
        }

    /**
     * [text] as provider requests: the whole text when it fits
     * [maxInputChars] (the common case — one request, as before), else
     * sentence-packed chunks. A single sentence over the limit splits at
     * clause marks, then words, then a hard cut (unspaced CJK), so no
     * request is ever over the cap and nothing is dropped.
     */
    internal fun requestChunks(text: String): List<String> =
        TextChunker.chunk(
            text = text,
            maxChars = maxInputChars,
            sentenceOnly = true,
            allowWordSplits = false,
        ).flatMap { chunk ->
            if (chunk.length <= maxInputChars) listOf(chunk)
            else TextChunker.splitToFit(chunk) { it.length <= maxInputChars }
        }

    /** Decode one `/audio/speech` response body and emit its PCM. */
    private suspend fun FlowCollector<SynthAudio>.emitResponse(
        rawStream: InputStream,
        expectedRate: Int,
        modelId: String,
    ) {
        // Sniff the body, never the content-type header. Three Venice
        // models send `audio/mpeg` with a RIFF body and others send
        // `audio/wav` with MP3 — the header is wrong in both directions,
        // so the first four bytes are the only trustworthy signal.
        val stream = java.io.BufferedInputStream(rawStream, SNIFF_BYTES * 2)
        stream.mark(SNIFF_BYTES)
        val magic = ByteArray(SNIFF_BYTES)
        val read = stream.readNBytesCompat(magic)
        stream.reset()

        if (read >= SNIFF_BYTES && !isRiff(magic)) {
            // Compressed payload (MP3). These models never stream, so
            // the whole body is already waiting — buffer, decode, emit
            // once. See CompressedAudioDecoder for why this is a seam.
            val bytes = HttpLimits.readCapped(stream, MAX_COMPRESSED_BYTES)
            // Interruptible, so a Stop ends a decode that hangs (#309 L17).
            val decoded = kotlinx.coroutines.runInterruptible { decoder.decode(bytes) }
            if (decoded.sampleRate != expectedRate) {
                throw IOException(
                    "Cloud API decoded to unexpected rate: " +
                        "${decoded.sampleRate} Hz " +
                        "(expected $expectedRate Hz for $modelId)",
                )
            }
            emit(SynthAudio(decoded.pcm, decoded.sampleRate))
            return
        }

        val header = WavStreamHeader.parse(stream)
        // A mismatch means the descriptor's declared rate is wrong (the
        // model changed, or someone guessed the field). Fail loudly: the
        // committed rate can't be revised now, so degrading quietly would
        // play the whole utterance at the wrong pitch.
        if (header.sampleRate != expectedRate || header.channels != 1 || header.bitsPerSample != 16) {
            throw IOException(
                "Cloud API returned unexpected format: " +
                    "${header.sampleRate} Hz, ${header.channels} ch, ${header.bitsPerSample}-bit " +
                    "(expected $expectedRate Hz mono 16-bit for $modelId)",
            )
        }
        val buf = ByteArray(CHUNK_BYTES)
        var carry: Byte? = null
        var first = true
        while (true) {
            var filled = 0
            if (carry != null) {
                buf[0] = carry
                filled = 1
                carry = null
            }
            while (filled < buf.size) {
                val n = stream.read(buf, filled, buf.size - filled)
                if (n < 0) break
                filled += n
            }
            if (filled == 0) break
            if (filled % 2 != 0) {
                carry = buf[filled - 1]
                filled -= 1
            }
            // A request is whole sentences: only its first buffer starts one,
            // so only there may the Narrator resume (#11).
            if (filled > 0) {
                emit(SynthAudio(pcm16ToShorts(buf, filled), header.sampleRate, resumePoint = first))
                first = false
            }
            if (filled < buf.size) break // EOF reached mid-buffer
        }
    }

    /**
     * Hand-built JSON — org.json is a throwing stub in JVM unit tests
     * (see EffectBlockJson), and this payload is six fields.
     */
    private fun requestJson(text: String, model: String, voice: String, speed: Float): String {
        val clamped = speed.coerceIn(0.25f, 4.0f)
        return """{"model":"${escapeJson(model)}","input":"${escapeJson(text)}",""" +
            """"voice":"${escapeJson(voice)}","response_format":"wav",""" +
            """"speed":$clamped,"streaming":true}"""
    }

    companion object {
        /** ~0.68 s of 24 kHz mono PCM16 per emitted chunk. */
        private const val CHUNK_BYTES = 32 * 1024

        /** Enough to tell RIFF from anything else. */
        private const val SNIFF_BYTES = 4

        /**
         * A compressed reply is buffered whole before decoding. A request is
         * at most [maxInputChars] characters, a minute or two of speech: a few
         * MB even at 320 kbps.
         */
        private const val MAX_COMPRESSED_BYTES = 16 * 1024 * 1024

        private fun isRiff(b: ByteArray): Boolean =
            b.size >= 4 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
                b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()

        /**
         * Fill [into] from the stream, looping over short reads.
         * `InputStream.readNBytes` needs API 33; minSdk here is 28.
         */
        private fun java.io.InputStream.readNBytesCompat(into: ByteArray): Int {
            var filled = 0
            while (filled < into.size) {
                val n = read(into, filled, into.size - filled)
                if (n < 0) break
                filled += n
            }
            return filled
        }

        internal fun escapeJson(s: String): String = buildString(s.length + 8) {
            for (c in s) when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }

        internal fun pcm16ToShorts(bytes: ByteArray, length: Int): ShortArray {
            val out = ShortArray(length / 2)
            for (i in out.indices) {
                val lo = bytes[2 * i].toInt() and 0xFF
                val hi = bytes[2 * i + 1].toInt()
                out[i] = ((hi shl 8) or lo).toShort()
            }
            return out
        }
    }
}

/**
 * Minimal RIFF/WAVE header reader for a streaming response: consumes the
 * container preamble and chunk list up to (and including) the `data`
 * chunk header, leaving the stream positioned at the first PCM byte.
 *
 * Chunk sizes in a streamed WAV can be placeholders (the server doesn't
 * know the final length when it writes the header), so the caller reads
 * PCM until EOF rather than trusting `dataSize`.
 */
internal data class WavStreamHeader(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
) {
    companion object {
        fun parse(stream: InputStream): WavStreamHeader {
            val din = DataInputStream(stream)
            val riff = ByteArray(12)
            din.readFully(riff)
            if (!riff.startsWith("RIFF") || String(riff, 8, 4) != "WAVE") {
                throw IOException("Cloud API response is not a WAV stream")
            }
            var fmt: WavStreamHeader? = null
            while (true) {
                val chunkHeader = ByteArray(8)
                try {
                    din.readFully(chunkHeader)
                } catch (e: EOFException) {
                    throw IOException("WAV stream ended before a data chunk", e)
                }
                val id = String(chunkHeader, 0, 4)
                // Unsigned: a streamed placeholder size can have the top bit set.
                val size = leInt(chunkHeader, 4).toLong() and 0xFFFF_FFFFL
                // RIFF pads every odd-sized chunk with one byte that its
                // size field doesn't count; the next header starts after it.
                val pad = size and 1L
                when (id) {
                    "fmt " -> {
                        if (size !in 16L..MAX_FMT_BYTES) {
                            throw IOException("WAV fmt chunk has invalid size $size")
                        }
                        val body = ByteArray(size.toInt())
                        din.readFully(body)
                        skipFully(din, pad, id)
                        val audioFormat = leShort(body, 0)
                        if (audioFormat != 1) {
                            throw IOException("WAV stream is not PCM (format $audioFormat)")
                        }
                        fmt = WavStreamHeader(
                            sampleRate = leInt(body, 4),
                            channels = leShort(body, 2),
                            bitsPerSample = leShort(body, 14),
                        )
                    }
                    "data" -> {
                        return fmt ?: throw IOException("WAV data chunk before fmt chunk")
                    }
                    else -> skipFully(din, size + pad, id)
                }
            }
        }

        /** Largest fmt chunk we accept (WAVE_FORMAT_EXTENSIBLE is 40). */
        private const val MAX_FMT_BYTES = 64L

        /** skipNBytes needs API 34 — loop skipBytes instead. */
        private fun skipFully(din: DataInputStream, count: Long, chunkId: String) {
            var remaining = count
            while (remaining > 0) {
                val skipped = din.skipBytes(minOf(remaining, Int.MAX_VALUE.toLong()).toInt())
                if (skipped <= 0) throw IOException("WAV stream truncated in chunk $chunkId")
                remaining -= skipped
            }
        }

        private fun ByteArray.startsWith(ascii: String): Boolean =
            size >= ascii.length && ascii.indices.all { this[it] == ascii[it].code.toByte() }

        private fun leInt(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun leShort(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }
}

/**
 * Injectable seam for the synthesis POST so JVM unit tests can serve a
 * canned WAV without a network. Mirrors the installer's
 * [app.marmalade.tts.install.HttpFetcher] pattern.
 */
fun interface CloudSpeechHttp {
    /**
     * POST [json] to [url] with `Authorization: Bearer` [apiKey]; return
     * the (streaming) response body.
     *
     * Before any blocking I/O, hand [onAbort] an action that, called from
     * another thread, makes the blocked call (this one, or a read of the
     * returned stream) throw an IOException. A stop uses it.
     *
     * @throws IOException on connection failure or a non-2xx status —
     *         the message carries the HTTP code and a fixed explanation,
     *         never the provider's response body. See [explainStatus].
     */
    fun post(url: String, apiKey: String, json: String, onAbort: (() -> Unit) -> Unit): InputStream
}

/**
 * Human-readable cause for a non-2xx cloud status, built only from the
 * status code.
 *
 * **The provider's error body is deliberately discarded.** Synthesis
 * failures are logged with their exception message
 * ([app.marmalade.tts.service.MarmaladeTtsService] logs `Synthesis
 * failed` with the throwable), and providers routinely echo the offending
 * request back in validation errors — so relaying the body would pipe the
 * user's text into logcat, and from there into any bug report. The status
 * code alone distinguishes every case the user can act on.
 */
internal fun explainStatus(code: Int): String = when (code) {
    401, 403 -> "the API key was rejected — check it in Engines → Cloud voices"
    402 -> "the provider reports no remaining credit"
    404 -> "the provider does not offer this model or voice"
    413 -> "the text is too long for this provider"
    429 -> "rate limited by the provider — try again shortly"
    in 500..599 -> "the provider had a server error"
    else -> "the provider rejected the request"
}

/** The provider answered, with an error status: not a missing connection ([app.marmalade.tts.service.NetworkState]). */
class CloudHttpException(val code: Int) : IOException("Cloud API HTTP $code — ${explainStatus(code)}")

/** Production [CloudSpeechHttp] on HttpURLConnection (no extra deps). */
class UrlCloudSpeechHttp @Inject constructor() : CloudSpeechHttp {
    override fun post(
        url: String,
        apiKey: String,
        json: String,
        onAbort: (() -> Unit) -> Unit,
    ): InputStream {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            // A redirect would carry the key to wherever it points (Fa L12).
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", HttpLimits.USER_AGENT)
        }
        // disconnect() from another thread closes the socket under a
        // blocked connect, write, responseCode or read.
        onAbort(conn::disconnect)
        val code = try {
            conn.outputStream.use { it.write(json.toByteArray()) }
            conn.responseCode
        } catch (e: IOException) {
            conn.disconnect()
            throw e
        }
        if (code !in 200..299) {
            // Drain and drop the error body rather than reading it: the
            // connection is being torn down anyway, and the body is the
            // one place a provider can hand back the user's own text.
            conn.errorStream?.close()
            conn.disconnect()
            throw CloudHttpException(code)
        }
        return conn.inputStream
    }
}
