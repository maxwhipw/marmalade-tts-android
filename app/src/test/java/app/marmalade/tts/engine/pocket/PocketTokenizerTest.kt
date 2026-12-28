package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PocketTokenizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** `<unk>`, the word boundary `▁`, then the 256 byte pieces `<0x00>`…`<0xFF>`. */
    private fun byteFallbackModel(): PocketTokenizer {
        val out = java.io.ByteArrayOutputStream()
        fun piece(text: String, type: Int) {
            val str = text.toByteArray(Charsets.UTF_8)
            val body = byteArrayOf(0x0A, str.size.toByte()) + str + byteArrayOf(0x18, type.toByte())
            out.write(byteArrayOf(0x0A, body.size.toByte()))
            out.write(body)
        }
        piece("<unk>", 2)
        piece("▁", 1)
        for (b in 0..255) piece("<0x%02X>".format(b), 6)
        val file = tempFolder.newFile("tokenizer.model").apply { writeBytes(out.toByteArray()) }
        return PocketTokenizer.load(file)
    }

    /** Ids of the byte pieces for [text]'s UTF-8 bytes (`<0xXX>` is id 2 + XX). */
    private fun byteIds(text: String): IntArray =
        text.toByteArray(Charsets.UTF_8).map { 2 + (it.toInt() and 0xFF) }.toIntArray()

    /** C L5: a character outside the BMP fell back one UTF-16 char at a time, as "??". */
    @Test
    fun `a character outside the BMP falls back to its own UTF-8 bytes`() {
        val tokenizer = byteFallbackModel()
        for (text in listOf("𠮷", "𩸽", "a😀b")) {
            assertArrayEquals(text, intArrayOf(1) + byteIds(text), tokenizer.encode(text))
        }
    }

    /** #443 2-9: the control pieces score 0, above any real piece, so text spelling one always became it. */
    @Test
    fun `text that spells a control or byte piece stays text`() {
        val tokenizer = byteFallbackModel()
        for (text in listOf("<unk>", "a<0x41>b")) {
            assertArrayEquals(text, intArrayOf(1) + byteIds(text), tokenizer.encode(text))
        }
    }
}
