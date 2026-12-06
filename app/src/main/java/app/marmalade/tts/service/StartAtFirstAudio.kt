package app.marmalade.tts.service

import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech

/**
 * [inner], with its `start()` held back until the first audio: an alias's
 * voice that fails before then (a cloud provider, an on-device engine that
 * won't load: q11) leaves its on-device stand-in free to start at its own
 * sample rate, which the framework can't change once started (#319).
 * Used whenever an alias speaks.
 *
 * A request that ends with no audio still closes as the framework expects:
 * [done] starts first, so it is a success with nothing to say; [error] before
 * a start is only recorded there, and its done() tells the client. A later
 * [done] then does nothing.
 */
internal class StartAtFirstAudio(private val inner: SynthesisCallback) : SynthesisCallback {

    private var declared: Triple<Int, Int, Int>? = null
    private var started = false
    private var failed = false

    override fun getMaxBufferSize(): Int = inner.maxBufferSize

    /** Declares the format; a later call, before any audio, replaces it. */
    override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
        if (started) return TextToSpeech.ERROR
        declared = Triple(sampleRateInHz, audioFormat, channelCount)
        return TextToSpeech.SUCCESS
    }

    private fun startNow(): Int {
        if (started) return TextToSpeech.SUCCESS
        val (rate, format, channels) = declared ?: return TextToSpeech.ERROR
        started = true
        return inner.start(rate, format, channels)
    }

    override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
        val start = startNow()
        return if (start == TextToSpeech.SUCCESS) inner.audioAvailable(buffer, offset, length) else start
    }

    override fun done(): Int {
        if (failed && !started) return TextToSpeech.SUCCESS // error() told the client
        if (!failed) startNow()
        return inner.done()
    }

    override fun error() = error(TextToSpeech.ERROR_SYNTHESIS)

    override fun error(errorCode: Int) {
        failed = true
        inner.error(errorCode)
        if (!started) inner.done()
    }

    override fun hasStarted(): Boolean = declared != null

    override fun hasFinished(): Boolean = inner.hasFinished()
}
