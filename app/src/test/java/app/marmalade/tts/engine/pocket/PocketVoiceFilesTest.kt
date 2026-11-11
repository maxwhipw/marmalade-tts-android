package app.marmalade.tts.engine.pocket

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #175: an embedding-only voice can't be rebuilt, so the install check reads each file's header. */
class PocketVoiceFilesTest {

    private fun emb(frames: Int, floats: Int): File =
        File.createTempFile("voice", ".emb").apply {
            deleteOnExit()
            writeBytes(ByteBuffer.allocate(4 + floats * 4).order(ByteOrder.LITTLE_ENDIAN).putInt(frames).array())
        }

    @Test
    fun `an embedding whose size matches its frame count is whole`() {
        assertTrue(PocketVoiceFiles.embIsWhole(emb(frames = 3, floats = 3 * 8), conditioningDim = 8))
    }

    @Test
    fun `a truncated, padded, empty or missing embedding is not`() {
        assertFalse("truncated", PocketVoiceFiles.embIsWhole(emb(frames = 3, floats = 3 * 8 - 1), conditioningDim = 8))
        assertFalse("padded", PocketVoiceFiles.embIsWhole(emb(frames = 3, floats = 3 * 8 + 1), conditioningDim = 8))
        assertFalse("no frames", PocketVoiceFiles.embIsWhole(emb(frames = 0, floats = 0), conditioningDim = 8))
        assertFalse("too short", PocketVoiceFiles.embIsWhole(File.createTempFile("voice", ".emb").apply { deleteOnExit(); writeText("x") }, 8))
        assertFalse("missing", PocketVoiceFiles.embIsWhole(File("/nonexistent/voice.emb"), 8))
    }
}
