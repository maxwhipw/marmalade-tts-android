package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contracts introduced with `sortOrder` + pretty Kokoro names
 * (CATALOG_VERSION 32): ids keep the raw voice key while displayName is
 * cosmetic, and Kitten carries an explicit curated order. Kokoro itself is
 * gone (#209); `RetiredEnginesTest` checks where its ids go.
 */
class VoiceCatalogOrderingTest {

    @Test
    fun `kitten voices are in the curated best-first order`() {
        assertEquals(
            listOf("Rosie", "Bruno", "Kiki", "Hugo", "Bella", "Jasper", "Luna", "Leo"),
            KittenDirectVoiceCatalog.voices.sortedBy { it.sortOrder }.map { it.displayName },
        )
    }

    @Test
    fun `spokenName strips the flag for speech`() {
        // A cloud Kokoro's rows still carry the flag (CloudApiVoiceCatalog.voiceMeta).
        val flagged = VoiceMeta("cloud-api-v1:venice:tts-kokoro:ff_siwis", "cloud-api-v1", "🇫🇷 Siwis", "fr-FR", 24000, "female")
        assertEquals("Siwis", flagged.spokenName)

        val plain = VoiceMeta("kitten:Bella", "kitten", "Bella", "en-US", 24000, "female")
        assertEquals("Bella", plain.spokenName)
    }
}
