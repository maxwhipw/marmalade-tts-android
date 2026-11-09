package app.marmalade.tts.audio.watermark

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The generator in the APK is the pinned export (tools/watermark/SHA256SUMS, #163): a changed file must change both. */
class WatermarkAssetTest {

    @Test
    fun `shipped generator matches its recorded SHA-256`() {
        val asset = File("src/main/assets/${Watermark.ASSET}")
        val sha = MessageDigest.getInstance("SHA-256").digest(asset.readBytes()).joinToString("") { "%02x".format(it) }
        val recorded = File("../tools/watermark/SHA256SUMS").readLines()
            .first { it.endsWith("  ${asset.name}") }.substringBefore(' ')
        assertEquals(recorded, sha)
    }
}
