package app.marmalade.tts.audio

import app.marmalade.tts.engine.pocket.PocketLimiter
import app.marmalade.tts.engine.pocket.PocketPcm

/**
 * Plays an audition sample (#204) at its voice's live level (#330): the
 * manifest's `gainDb` for the clip, then [PocketLimiter], the same output
 * stage live Pocket speech goes through. The clips were rendered at whatever
 * gains the app had then (the #204 set before #228's gains existed, at the
 * cloned recording's own level, 10–15 LU under live speech), so each clip
 * carries its own gain, solved by `scripts/voice-samples/render.py level`
 * through `pocketpcm.py`'s exact port of this chain to
 * `PocketVoiceGainData.TARGET_LUFS`. The clip bytes stay as encoded.
 * `VoiceSamplesTest` fails once the target moves until `level` is rerun.
 */
object VoiceSampleLevel {

    /**
     * [pcm] at [sampleRate] with [gainDb] applied and limited: at 0 dB too, as
     * `render.py level` measures it (under the ceiling that is the clip
     * within 1 LSB: PCM16 in as /32768, out as ×32767 truncated, like live speech).
     */
    fun apply(pcm: ShortArray, sampleRate: Int, gainDb: Float): ShortArray {
        val x = FloatArray(pcm.size) { pcm[it] / 32768f }
        PocketPcm.scale(x, PocketPcm.dbToLinear(gainDb))
        return PocketPcm.toPcm16(PocketLimiter(sampleRate).next(x, last = true))
    }
}
