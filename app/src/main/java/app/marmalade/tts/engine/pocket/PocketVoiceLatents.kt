package app.marmalade.tts.engine.pocket

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where a voice's latent sits in the APK's latents asset ([PocketVoiceLatentsData]). */
internal data class PocketVoiceLatent(val offset: Long, val frames: Int)

/**
 * Pocket voices as shared latents in the APK (#203, #202's option A).
 *
 * Every Pocket language's `mimi_encoder` is one graph ending in a bias-free
 * `MatMul(latent, W)`, W the language's `[32, 1024]` speaker projection. So a
 * voice's embedding in any language is one shared `[frames, 32]` latent times
 * that language's W: the APK carries each voice's latent once
 * ([PocketVoiceLatentsData.ASSET], generated with the key index by
 * `scripts/voice-library/build_latents.py`, which checks latent × W against
 * every language's embedding), and a language download carries only its W
 * ([PROJECTION]). Nothing on the phone runs the encoder, and a voice change
 * is an app update, never a new download.
 *
 * A download from before engines release v35 has no [PROJECTION] and speaks
 * no voice until updated (#241: these precomputed voices are the only ones).
 */
internal object PocketVoiceLatents {

    const val DIM: Int = 32

    /** A download's speaker projection: float32 `[DIM, conditioningDim]`, row-major. */
    const val PROJECTION: String = "speaker_proj.npy"

    /**
     * The voices with a latent in the APK. Only tests change it, to model a
     * voice this build carries no latent for (a withheld one, a default
     * voice whose donor left): a download can no longer lack a single voice.
     */
    internal var keys: Set<String> = PocketVoiceLatentsData.voices.keys

    /** Whether [key] has a shared latent and [engineDir] the projection that makes it this engine's voice. */
    fun has(engineDir: File, key: String): Boolean =
        key in keys && File(engineDir, PROJECTION).let { it.isFile && it.length() > 0L }

    /**
     * Whether [engineDir]'s projection is whole: a readable float32 `.npy` of
     * shape `[DIM, conditioningDim]`. A damaged one leaves every voice
     * unspeakable, so the install check calls the download Corrupt.
     */
    fun projectionIsWhole(engineDir: File, conditioningDim: Int): Boolean =
        runCatching { readProjection(File(engineDir, PROJECTION), conditioningDim) }.isSuccess

    fun readProjection(file: File, conditioningDim: Int): FloatArray {
        val npy = NpyReader.readFloat32(file)
        require(npy.shape.toList() == listOf(DIM, conditioningDim)) {
            "$file: shape ${npy.shape.toList()}, expected [$DIM, $conditioningDim]"
        }
        return npy.data
    }

    /** [key]'s latent, flat `[frames, DIM]`, read from the asset stream [open] returns. */
    fun readLatent(key: String, open: () -> InputStream): FloatArray {
        val at = PocketVoiceLatentsData.voices[key] ?: error("no shared latent for voice '$key'")
        val bytes = ByteArray(at.frames * DIM * 4)
        open().use { stream ->
            var skip = at.offset
            while (skip > 0) {
                val n = stream.skip(skip)
                if (n <= 0) {
                    check(stream.read() >= 0) { "latents asset ends before voice '$key'" }
                    skip--
                } else {
                    skip -= n
                }
            }
            DataInputStream(stream).readFully(bytes)
        }
        val out = FloatArray(at.frames * DIM)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        return out
    }

    /** `[frames, out]` flat: the latent [z] (`[frames, DIM]`) times [w] (`[DIM, out]`), both row-major. */
    fun project(z: FloatArray, w: FloatArray, out: Int): FloatArray {
        require(z.size % DIM == 0 && w.size == DIM * out) { "latent ${z.size} / projection ${w.size} don't fit $DIM × $out" }
        val frames = z.size / DIM
        val e = FloatArray(frames * out)
        for (f in 0 until frames) {
            val eo = f * out
            for (k in 0 until DIM) {
                val a = z[f * DIM + k]
                val wo = k * out
                for (j in 0 until out) e[eo + j] += a * w[wo + j]
            }
        }
        return e
    }
}
