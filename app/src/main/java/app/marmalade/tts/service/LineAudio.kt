package app.marmalade.tts.service

import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import app.marmalade.tts.audio.EffectBlock

/**
 * #327's no-voice line, kept as it was played (review N1): every unreadable
 * item a screen reader swipes to says it, so the same few seconds of audio
 * would be rendered, or sent to a cloud provider, on each swipe. One
 * process's memory only, a handful of lines; the audio is what the client
 * got, watermark included. Whatever else changes how a line renders (an
 * engine's text rules, the voice rows an install writes, the primaries)
 * clears it ([Cache.clear], re-check F4); a new such setting must too.
 */
internal class LineAudio(private val format: Triple<Int, Int, Int>, private val pcm: ByteArray) {

    /**
     * Who said which line, how: the voice, its speed (the client's rate in
     * it), effect, pause and reading language, the words, and whether it was
     * marked.
     */
    data class Key(
        val voiceId: String,
        val speed: Float,
        val effectBlocks: List<EffectBlock>,
        val sentencePauseMs: Int,
        val phonemizationLanguage: String?,
        val text: String,
        val marked: Boolean,
    )

    /** Plays it again into [callback]: start, the audio in the client's buffer size, done. */
    fun replay(callback: SynthesisCallback) {
        val (rate, encoding, channels) = format
        if (callback.start(rate, encoding, channels) != TextToSpeech.SUCCESS) return
        val step = callback.maxBufferSize.coerceAtLeast(2)
        var at = 0
        while (at < pcm.size) {
            val n = minOf(step, pcm.size - at)
            if (callback.audioAvailable(pcm, at, n) != TextToSpeech.SUCCESS) break
            at += n
        }
        callback.done()
    }

    /** [inner], keeping what passes through: [audio] is it, unless an error came. */
    class Recorder(private val inner: SynthesisCallback) : SynthesisCallback by inner {
        private var format: Triple<Int, Int, Int>? = null
        private val pcm = java.io.ByteArrayOutputStream()
        private var failed = false

        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
            // A later start (a stand-in's) replaces the format, and only the last voice's audio counts.
            format = Triple(sampleRateInHz, audioFormat, channelCount)
            pcm.reset()
            return inner.start(sampleRateInHz, audioFormat, channelCount)
        }

        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int =
            inner.audioAvailable(buffer, offset, length).also { if (it == TextToSpeech.SUCCESS) pcm.write(buffer, offset, length) else failed = true }

        override fun error() { failed = true; inner.error() }

        override fun error(errorCode: Int) { failed = true; inner.error(errorCode) }

        fun audio(): LineAudio? {
            val f = format ?: return null
            return if (failed || pcm.size() == 0) null else LineAudio(f, pcm.toByteArray())
        }
    }

    /** The last [MAX] lines played, the oldest dropped first. */
    class Cache {
        private val map = object : LinkedHashMap<Key, LineAudio>(MAX, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, LineAudio>?) = size > MAX
        }

        @Synchronized operator fun get(key: Key): LineAudio? = map[key]

        @Synchronized operator fun set(key: Key, audio: LineAudio) { map[key] = audio }

        @Synchronized fun clear() = map.clear()

        private companion object {
            const val MAX = 8
        }
    }
}
