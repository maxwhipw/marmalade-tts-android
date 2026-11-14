package app.marmalade.tts.audio

import android.content.Context
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.api.CompressedAudioDecoder
import app.marmalade.tts.playback.SampleDecoder
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decodes a voice's audition sample (#204, `assets/voice-samples/`, Ogg Opus)
 * with the platform's MediaCodec, the cloud engine's MP3 decoder: Opus decode
 * is mandatory for every Android device too. Out comes 48 kHz mono PCM, the
 * rate Opus always decodes at. A ~2 s clip took 90–165 ms on the 6a (#202).
 */
@Singleton
class VoiceSampleDecoder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val decoder: CompressedAudioDecoder,
) : SampleDecoder {

    override fun decode(asset: String): SynthAudio {
        val bytes = context.assets.open(asset).use { it.readBytes() }
        val audio = decoder.decode(bytes)
        return SynthAudio(audio.pcm, audio.sampleRate)
    }
}
