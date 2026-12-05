package app.marmalade.tts.service

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import android.util.Log

/**
 * [inner] for #327's line ([NoVoiceLine]), which a screen reader must never
 * get as an error (Max 2026-12-04: "Still no error reported to TalkBack"; an
 * error also makes TalkBack drop the item's later parts, #295). A failure
 * ends as a success with whatever audio came: started if it wasn't, then
 * done once.
 */
internal class NeverAnError(private val inner: SynthesisCallback) : SynthesisCallback {

    private var started = false
    private var finished = false

    override fun getMaxBufferSize(): Int = inner.maxBufferSize

    override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int =
        inner.start(sampleRateInHz, audioFormat, channelCount).also { if (it == TextToSpeech.SUCCESS) started = true }

    override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int = inner.audioAvailable(buffer, offset, length)

    override fun done(): Int {
        if (finished) return TextToSpeech.SUCCESS
        finished = true
        return inner.done()
    }

    override fun error() = error(TextToSpeech.ERROR_SYNTHESIS)

    override fun error(errorCode: Int) {
        // A client's stop takes this path too (its audio is rejected), not only a failure.
        Log.w(TAG, "the no-voice line ended early ($errorCode, a stop or a failure): closing it quietly")
        if (!started) start(QUIET_RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
        done()
    }

    override fun hasStarted(): Boolean = inner.hasStarted()

    override fun hasFinished(): Boolean = finished || inner.hasFinished()

    private companion object {
        const val TAG = "NeverAnError"

        /** The rate a line that never got audio declares. */
        const val QUIET_RATE = 24_000
    }
}
