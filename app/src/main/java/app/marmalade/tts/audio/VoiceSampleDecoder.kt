package app.marmalade.tts.audio

import android.content.Context
import android.util.Log
import app.marmalade.tts.data.VoiceSamples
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
 * Out it comes at the voice's live level: the clip's manifest gain and the
 * limiter ([VoiceSampleLevel], #330).
 */
@Singleton
class VoiceSampleDecoder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val decoder: CompressedAudioDecoder,
    private val samples: VoiceSamples,
) : SampleDecoder {

    override fun decode(asset: String): SynthAudio {
        val bytes = context.assets.open(asset).use { it.readBytes() }
        val audio = decoder.decode(bytes)
        val gainDb = samples.gainDbOf(asset)
        Log.i(TAG, "sample $asset gain=${gainDb}dB")
        return SynthAudio(VoiceSampleLevel.apply(audio.pcm, audio.sampleRate, gainDb), audio.sampleRate)
    }

    private companion object {
        const val TAG = "VoiceSampleDecoder"
    }
}
