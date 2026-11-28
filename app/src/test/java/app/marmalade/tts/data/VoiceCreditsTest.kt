package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every voice a picker can offer resolves to a credit line or to a
 * deliberate none (#37). A new voice or pack that forgets its credit fails
 * here rather than shipping uncredited.
 */
class VoiceCreditsTest {

    /** The English line, as the picker renders it. */
    private fun line(voice: VoiceMeta): String? = VoiceCredits.forVoice(voice)?.let { credit ->
        credit.render("Voice donor", credit.modelBy?.let { "model by $it" })
    }

    @Test
    fun `every Pocket voice and small Pocket's have a credit`() {
        for (voice in PocketVoiceCatalog.voices + SmallPocket.voices) {
            assertNotNull(voice.id, VoiceCredits.forVoice(voice))
        }
    }

    @Test
    fun `Pocket credits follow the per-voice licence table`() {
        fun pocket(key: String) = PocketVoiceCatalog.voices.single { it.id == PocketVoiceCatalog.voiceId(key) }
        assertEquals("Alba MacKenna (Kyutai) · CC BY 4.0", line(pocket("alba")))
        assertEquals("Voice donor · CC0", line(pocket("javert")))
        for (key in PocketVoiceCatalog.KYUTAI_DONOR_VOICE_KEYS - "rita") {
            assertEquals("Voice donor · CC0", line(pocket(key)))
        }
        // Rita, a Spanish speaker, is Spanish Pocket's since #259.
        assertEquals("Voice donor · CC0", line(PocketLanguages.SPANISH.voices.single { it.id == PocketLanguages.SPANISH.voiceId("rita") }))
        // The name already reads "Jenny (Dioco)" (#64), so the line doesn't repeat it;
        // the licence is bespoke, so no licence name. (Withheld since #274, so no list offers her row.)
        assertEquals("Dioco", line(VoiceMeta(PocketVoiceCatalog.voiceId("jenny"), PocketVoiceCatalog.ENGINE, "Jenny (Dioco)", "en-IE", 24_000, "female")))
    }

    @Test
    fun `every VITS voice of every pack has a credit, and CC BY ones name their source`() {
        for (voice in VitsVoiceCatalog.voices) {
            val credit = VoiceCredits.forVoice(voice)
            assertNotNull(voice.id, credit)
            if (credit!!.license == "CC BY 4.0") assertNotNull(voice.id, credit.source)
        }
        for (pack in VoicePackCatalog.all) assertNotNull(pack.id, pack.credit)
    }

    @Test
    fun `Thorsten on Pocket German, where Kokoro German's voice went (#209), credits Thorsten Mueller`() {
        val thorsten = PocketLanguages.GERMAN.voices.single { it.id == PocketLanguages.GERMAN.voiceId("thorsten") }
        assertEquals("Thorsten-Voice (Thorsten Müller) · CC0", line(thorsten))
    }

    @Test
    fun `a Pocket key we don't ship and a cloud voice have none`() {
        val alba = PocketVoiceCatalog.voices.first()
        assertNull(VoiceCredits.forVoice(alba.copy(id = PocketVoiceCatalog.voiceId("unknown"))))
        assertNull(VoiceCredits.forVoice(alba.copy(id = "cloud-api-v1:venice:kokoro:af_sky", engine = CloudApiVoiceCatalog.ENGINE)))
    }

    @Test
    fun `render joins only the parts that exist`() {
        assertEquals("A · B", VoiceCredit(source = "A", license = "B").render("Donor", null))
        assertEquals("Donor · CC0", VoiceCredit(donor = true, license = "CC0").render("Donor", null))
        assertTrue(VoiceCredit(source = "A", modelBy = "M").render("Donor", "by M").endsWith("A · by M"))
    }
}
