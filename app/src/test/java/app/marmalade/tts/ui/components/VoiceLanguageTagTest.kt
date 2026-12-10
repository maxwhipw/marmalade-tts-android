package app.marmalade.tts.ui.components

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.db.VoiceMeta
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A voice row names its speaker's own variety (#382): English Pocket stamps
 * every voice `en-US`, which labelled the British and German-accented
 * speakers "English (US)".
 */
class VoiceLanguageTagTest {

    private fun englishTag(key: String): String =
        voiceLanguageTag(PocketVoiceCatalog.voices.single { it.id == PocketVoiceCatalog.voiceId(key) })

    @Test
    fun `English Pocket rows name the speaker's own variety`() {
        // Bertram, British, is held out of 2.0.0 (#385), so no list offers his row; a row like 2.0.1's would read en-GB.
        val bertram = PocketVoiceCatalog.voiceId("midlands_bedfordshire_dialect")
        assertEquals("en-GB", voiceLanguageTag(VoiceMeta(bertram, PocketVoiceCatalog.ENGINE, "Bertram", "en-US", 24_000, "male")))
        assertEquals("en-US", englishTag("kathleen"))
    }

    @Test
    fun `a tag that is no variety the app names reads as plain English`() {
        assertEquals("en", englishTag("ramone")) // en-DE: English with a German accent
        assertEquals("en", englishTag("dwp")) // plain en
        assertEquals("en", englishTag("alba")) // no tag
    }

    @Test
    fun `every English Pocket row's label has a name`() {
        val unnamed = PocketVoiceCatalog.voices.map { voiceLanguageTag(it) }.filter { languageNameResOrNull(it) == null }
        assertEquals(emptyList<String>(), unnamed)
    }

    @Test
    fun `other Pocket languages' labels are unchanged`() {
        for (language in PocketLanguages.all) {
            for (voice in language.voices) {
                assertEquals(voice.id, languageNameResOrNull(voice.languageCode), languageNameResOrNull(voiceLanguageTag(voice)))
            }
        }
    }

    @Test
    fun `a voice of another engine keeps its own code`() {
        val vits = VoiceMeta(id = "vits:x", engine = "vits-marmalade", displayName = "X", languageCode = "en-GB", sampleRate = 22050, gender = null)
        assertEquals("en-GB", voiceLanguageTag(vits))
    }
}
