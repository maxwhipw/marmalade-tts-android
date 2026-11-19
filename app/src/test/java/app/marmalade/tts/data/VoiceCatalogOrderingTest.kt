package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contracts introduced with `sortOrder` + pretty Kokoro names
 * (CATALOG_VERSION 32): ids keep the raw voice key while displayName is
 * cosmetic. Kokoro (#209) and Kitten (#235) are gone; `RetiredEnginesTest`
 * checks where their ids go.
 */
class VoiceCatalogOrderingTest {

    @Test
    fun `spokenName strips the flag for speech`() {
        // A cloud Kokoro's rows still carry the flag (CloudApiVoiceCatalog.voiceMeta).
        val flagged = VoiceMeta("cloud-api-v1:venice:tts-kokoro:ff_siwis", "cloud-api-v1", "🇫🇷 Siwis", "fr-FR", 24000, "female")
        assertEquals("Siwis", flagged.spokenName)

        val plain = VoiceMeta("pocket-tts-en-v2026_04:mary", "pocket-tts-en-v2026_04", "Mary", "en-US", 24000, "female")
        assertEquals("Mary", plain.spokenName)
    }
}
