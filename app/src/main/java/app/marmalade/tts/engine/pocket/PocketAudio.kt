package app.marmalade.tts.engine.pocket

import app.marmalade.tts.audio.SincResampler
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// -----------------------------------------------------------------------------
// Audio helpers for Pocket TTS voice encoding.
//
// `mimi_encoder` expects 24 kHz mono float32 PCM in [-1, 1]. Reference clips
// come at any rate (the voice library's at 16, 22.05, 32, 44.1 and 48 kHz;
// a user's own recording at whatever the phone wrote), so we need a WAV
// decoder and a resampler.
//
// Resampling: torchaudio's "kaiser_best" windowed sinc ([SincResampler.kaiserBest],
// #229), flat to 10 kHz with aliases below -140 dB. Until #229 this was a
// pair average for 2:1 and linear interpolation otherwise, which cost every
// non-24 kHz clip 1-5 dB at 6-10 kHz and folded 32/48 kHz clips' top octave
// back down; the encoder heard a duller voice than the clip.
//
// What this module does NOT do (matches the Python ground truth):
//  - No high-pass / hum filter (NekoSpeak adds one; Python doesn't).
//  - No silence trimming / VAD.
//  - No peak normalization (only divide by max when max > 1.0).
//
// What it adds to the ground truth: a clip under half a second is refused.
// See [PocketAudio.prepareReference].
// -----------------------------------------------------------------------------

data class WavPcm(val samples: FloatArray, val sampleRate: Int)

object PocketAudio {

    /**
     * Read a mono 16-bit PCM WAV file into [-1, 1] floats. Stereo WAVs
     * are silently mixed to mono (channel average).
     *
     * This is a deliberately minimal parser — handles only what we
     * actually need for the predefined-voice WAVs. Compressed formats,
     * 8/24/32-bit samples, and non-PCM extensions will throw.
     */
    fun readWav(file: File): WavPcm {
        val bytes = file.readBytes()
        require(bytes.size >= 44) { "$file: shorter than the minimum WAV header" }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte(),
        ) { "$file: not a RIFF file" }
        require(
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte(),
        ) { "$file: not a WAVE file" }

        // Walk the chunks looking for `fmt ` and `data`. We can't rely on
        // them being at fixed offsets — some WAV writers prepend `LIST`
        // or `JUNK` chunks before `fmt `.
        var pos = 12
        var sampleRate = 0
        var numChannels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        var dataOffset = -1
        var dataSize = -1
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            val chunkBodyStart = pos + 8
            when (chunkId) {
                "fmt " -> {
                    audioFormat = buf.getShort(chunkBodyStart).toInt() and 0xFFFF
                    numChannels = buf.getShort(chunkBodyStart + 2).toInt() and 0xFFFF
                    sampleRate = buf.getInt(chunkBodyStart + 4)
                    // bytes 12-15 = byte rate (ignored), 16-17 = block align (ignored)
                    bitsPerSample = buf.getShort(chunkBodyStart + 14).toInt() and 0xFFFF
                }
                "data" -> {
                    dataOffset = chunkBodyStart
                    dataSize = chunkSize
                    break
                }
            }
            pos = chunkBodyStart + chunkSize
            // WAV chunks are padded to even byte boundaries.
            if (chunkSize and 1 == 1) pos++
        }

        require(sampleRate > 0) { "$file: no fmt chunk found" }
        require(dataOffset >= 0) { "$file: no data chunk found" }
        // 1 = PCM, 0xFFFE = WAVE_FORMAT_EXTENSIBLE (treat as PCM if the
        // bitsPerSample matches our supported widths).
        require(audioFormat == 1 || audioFormat == 0xFFFE) {
            "$file: only PCM WAVs are supported (audioFormat=$audioFormat)"
        }
        require(bitsPerSample == 16) {
            "$file: only 16-bit WAVs are supported (got $bitsPerSample)"
        }
        require(numChannels in 1..2) {
            "$file: only mono or stereo supported (got $numChannels channels)"
        }

        val sampleCount = dataSize / 2
        val pcm = ShortArray(sampleCount)
        ByteBuffer.wrap(bytes, dataOffset, dataSize)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(pcm)

        // Stereo → mono by channel-average. WAV interleaves L,R,L,R...
        val monoFrames = sampleCount / numChannels
        val floats = FloatArray(monoFrames)
        when (numChannels) {
            1 -> {
                for (i in 0 until monoFrames) floats[i] = pcm[i] / 32768f
            }
            2 -> {
                for (i in 0 until monoFrames) {
                    val l = pcm[i * 2].toInt()
                    val r = pcm[i * 2 + 1].toInt()
                    floats[i] = ((l + r) / 2f) / 32768f
                }
            }
        }
        return WavPcm(samples = floats, sampleRate = sampleRate)
    }

    /**
     * Resample [pcm] from [srcRate] to [dstRate] with [SincResampler.kaiserBest].
     * If the rates match, returns the input unchanged. The output has
     * ceil(size · dstRate / srcRate) samples, as torchaudio's.
     */
    fun resample(pcm: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate == dstRate) return pcm
        return SincResampler.kaiserBest(srcRate, dstRate).process(pcm)
    }

    /**
     * Apply the Python ground-truth normalization: if any sample's
     * absolute value exceeds 1.0, divide by the max. Otherwise returns
     * [pcm] itself. Never modifies [pcm]: [resample] hands back the
     * caller's array when the rates match.
     */
    fun normalizeIfClipping(pcm: FloatArray): FloatArray {
        var max = 0f
        for (s in pcm) {
            val a = if (s < 0f) -s else s
            if (a > max) max = a
        }
        if (max <= 1f) return pcm
        val inv = 1f / max
        return FloatArray(pcm.size) { pcm[it] * inv }
    }

    /**
     * Everything `mimi_encoder`'s input goes through, in the CLI's order
     * (marmalade-tts-cli #56, `embedding`): [resample] to [dstRate],
     * [normalizeIfClipping], the [MAX_REFERENCE_SECONDS] cap, refuse a clip
     * under [MIN_REFERENCE_MS]. Never modifies [pcm].
     *
     * `scripts/pocket-bundle/make_voice_cache.py` mirrors it for the
     * voice-cache bake; change both together.
     */
    fun prepareReference(pcm: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        var out = normalizeIfClipping(resample(pcm, srcRate, dstRate))
        val cap = MAX_REFERENCE_SECONDS * dstRate
        if (out.size > cap) out = out.copyOf(cap)
        require(out.size >= dstRate * MIN_REFERENCE_MS / 1000) { "Voice sample too short (need at least half a second)" }
        return out
    }

    /** The longest reference the encoder gets; the rest is cut. */
    const val MAX_REFERENCE_SECONDS = 30

    /** The shortest reference the encoder takes. */
    const val MIN_REFERENCE_MS = 500
}
