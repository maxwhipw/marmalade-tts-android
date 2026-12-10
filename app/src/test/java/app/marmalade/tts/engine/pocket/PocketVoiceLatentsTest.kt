package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** #203: the shared voice latents in the APK, and turning one into an engine's voice embedding. */
class PocketVoiceLatentsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val asset = File("src/main/assets/${PocketVoiceLatentsData.ASSET}")
    private val manifest = File("../scripts/voice-library/latents.json").readText()

    @Test
    fun `a latent times the projection is the embedding`() {
        // 2 frames x DIM, projection [DIM, 3]: only the first two latent channels are non-zero.
        val z = FloatArray(2 * PocketVoiceLatents.DIM).apply { this[0] = 1f; this[1] = -2f; this[32] = 0.5f }
        val w = FloatArray(PocketVoiceLatents.DIM * 3).apply { this[0] = 1f; this[1] = 2f; this[2] = 3f; this[3] = 4f; this[4] = 5f; this[5] = 6f }
        assertArrayEquals(floatArrayOf(1f - 8f, 2f - 10f, 3f - 12f, 0.5f, 1f, 1.5f), PocketVoiceLatents.project(z, w, 3), 1e-6f)
    }

    @Test
    fun `a voice's latent is read from its offset`() {
        val key = PocketVoiceLatentsData.voices.keys.first { PocketVoiceLatentsData.voices.getValue(it).offset > 0 }
        val at = PocketVoiceLatentsData.voices.getValue(key)
        val bytes = ByteArray((at.offset + at.frames * PocketVoiceLatents.DIM * 4).toInt())
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putFloat(at.offset.toInt(), 0.25f)
        val latent = PocketVoiceLatents.readLatent(key) { ByteArrayInputStream(bytes) }
        assertEquals(at.frames * PocketVoiceLatents.DIM, latent.size)
        assertEquals(0.25f, latent[0])
    }

    @Test
    fun `the asset holds every indexed latent exactly, as the build recorded them`() {
        assertEquals(PocketVoiceLatentsData.SIZE_BYTES, asset.length())
        val bytes = asset.readBytes()
        val recorded = Regex(""""([a-z0-9_]+)": \{\s*"offset": (\d+),\s*"frames": (\d+),\s*"sha256": "([0-9a-f]{64})"""")
            .findAll(manifest).associate { it.groupValues[1] to Triple(it.groupValues[2].toLong(), it.groupValues[3].toInt(), it.groupValues[4]) }
        assertEquals(recorded.keys, PocketVoiceLatentsData.voices.keys)
        var end = 0L
        for ((key, at) in PocketVoiceLatentsData.voices) {
            val (offset, frames, sha) = recorded.getValue(key)
            assertEquals(key, offset to frames, at.offset to at.frames)
            val n = at.frames * PocketVoiceLatents.DIM * 4
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes.copyOfRange(at.offset.toInt(), at.offset.toInt() + n))
            assertEquals(key, sha, digest.joinToString("") { "%02x".format(it) })
            end = maxOf(end, at.offset + n)
        }
        assertEquals("no bytes outside the indexed latents", asset.length(), end)
    }

    @Test
    fun `the APK's latents times each language's projection give that language's shipped embeddings`() {
        // latent-golden.json (build_latents.py): a few values of the v34 bundles' shipped
        // .emb files and the projection columns behind them.
        val golden = File("src/test/resources/pocket/latent-golden.json").readText()
        val columns = Regex(""""columns": (\d+)""").find(golden)!!.groupValues[1].toInt()
        val projections = Regex(""""(pocket-tts-[a-z]+)": (\[\[[^"]*?\]\])""").findAll(golden.substringBefore("\"embeddings\""))
            .associate { m -> m.groupValues[1] to numbers(m.groupValues[2]) }
        val rows = Regex("""\{"voice": "([a-z0-9_]+)", "engine": "(pocket-tts-[a-z]+)", "frame": (\d+), "values": \[([^\]]*)\]\}""")
            .findAll(golden).toList()
        assertTrue("golden rows: ${rows.size}", rows.size >= 18)   // 20 until #385 held Matsukaze
        for (row in rows) {
            val (key, engine, frame) = row.destructured.let { (k, e, f, _) -> Triple(k, e, f.toInt()) }
            val shipped = numbers(row.groupValues[4])
            val w = projections.getValue(engine) // [DIM][columns], flattened row-major
            val latent = PocketVoiceLatents.readLatent(key) { asset.inputStream() }
            val z = latent.copyOfRange(frame * PocketVoiceLatents.DIM, (frame + 1) * PocketVoiceLatents.DIM)
            val mine = PocketVoiceLatents.project(z, w, columns)
            val peak = shipped.maxOf { kotlin.math.abs(it) }
            for (j in 0 until columns) {
                assertEquals("$key/$engine frame $frame column $j", shipped[j], mine[j], 1e-4f * peak)
            }
        }
    }

    @Test
    fun `a voice is present with its latent and the download's projection`() {
        val dir = tmp.newFolder("pocket-tts-de")
        assertFalse(PocketVoiceLatents.has(dir, "kathleen"))
        File(dir, PocketVoiceLatents.PROJECTION).writeBytes(npy(intArrayOf(PocketVoiceLatents.DIM, 4), FloatArray(PocketVoiceLatents.DIM * 4)))
        assertTrue(PocketVoiceLatents.has(dir, "kathleen"))
        assertTrue(PocketVoiceFiles.has(dir, "kathleen"))
        assertFalse("no latent for a key the APK doesn't carry", PocketVoiceLatents.has(dir, "nobody"))
    }

    @Test
    fun `a projection is whole only with the right shape and all its data`() {
        val dir = tmp.newFolder("pocket-tts-fr")
        val file = File(dir, PocketVoiceLatents.PROJECTION)
        file.writeBytes(npy(intArrayOf(PocketVoiceLatents.DIM, 4), FloatArray(PocketVoiceLatents.DIM * 4)))
        assertTrue(PocketVoiceLatents.projectionIsWhole(dir, conditioningDim = 4))
        assertFalse("another model's width", PocketVoiceLatents.projectionIsWhole(dir, conditioningDim = 8))
        file.writeBytes(file.readBytes().copyOf(file.length().toInt() - 4))
        assertFalse("truncated", PocketVoiceLatents.projectionIsWhole(dir, conditioningDim = 4))
        file.delete()
        assertFalse("missing", PocketVoiceLatents.projectionIsWhole(dir, conditioningDim = 4))
    }

    private fun numbers(s: String): FloatArray =
        Regex("""-?\d+(\.\d+)?([eE][-+]?\d+)?""").findAll(s).map { it.value.toFloat() }.toList().toFloatArray()

    companion object {
        /** A float32 `.npy` (v1.0) of [shape], as numpy writes it. */
        fun npy(shape: IntArray, data: FloatArray): ByteArray {
            val dict = "{'descr': '<f4', 'fortran_order': False, 'shape': (${shape.joinToString(", ")}), }"
            val unpadded = 10 + dict.length + 1
            val header = dict + " ".repeat((64 - unpadded % 64) % 64) + "\n"
            val buf = ByteBuffer.allocate(10 + header.length + data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte(), 1, 0))
            buf.putShort(header.length.toShort())
            buf.put(header.toByteArray(Charsets.US_ASCII))
            data.forEach { buf.putFloat(it) }
            return buf.array()
        }
    }
}
