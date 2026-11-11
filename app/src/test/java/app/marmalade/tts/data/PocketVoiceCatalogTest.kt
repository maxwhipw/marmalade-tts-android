package app.marmalade.tts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #19: Marius retired onto Alba. #160: the VCTK voices retired onto Mary.
 * Issue #38: the v27 voices; the developer twin keeps its v10 archive's voices.
 */
class PocketVoiceCatalogTest {

    private val offered = PocketVoiceCatalog.voices.map { it.id }.toSet()

    @Test
    fun `marius is no longer offered and retires onto alba`() {
        val marius = PocketVoiceCatalog.voiceId("marius")
        assertFalse(marius in offered)
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, PocketVoiceCatalog.retiredVoices[marius])
    }

    @Test
    fun `retired voices are never offered and always land on an offered voice`() {
        for ((from, to) in PocketVoiceCatalog.retiredVoices) {
            assertFalse("$from is retired but still offered", from in offered)
            assertTrue("$from retires onto $to, which isn't offered", to in offered)
        }
    }

    @Test
    fun `the default voice is offered and not a VCTK voice`() {
        assertTrue(PocketVoiceCatalog.DEFAULT_VOICE_ID in offered)
        assertFalse(PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':') in PocketVoiceCatalog.VCTK_VOICE_KEYS)
    }

    @Test
    fun `the VCTK voices are not offered and retire onto Mary`() {
        assertEquals(setOf("azelma", "eponine", "fantine"), PocketVoiceCatalog.VCTK_VOICE_KEYS)
        for (key in PocketVoiceCatalog.VCTK_VOICE_KEYS) {
            val id = PocketVoiceCatalog.voiceId(key)
            assertFalse(id in offered)
            assertEquals(PocketVoiceCatalog.voiceId("mary"), PocketVoiceCatalog.retiredVoices[id])
            assertEquals(null, PocketVoiceCatalog.creditFor(key))
        }
    }

    @Test
    fun `the offered list is v27's other seven voices in bundle order`() {
        assertEquals(
            listOf("alba", "javert", "mary", "rita", "stephen", "ramone", "jenny")
                .map(PocketVoiceCatalog::voiceId),
            PocketVoiceCatalog.voices.map { it.id },
        )
    }

    @Test
    fun `every Kyutai Pocket language offers the same seven and retires the VCTK voices onto its own Mary`() {
        for (language in PocketLanguages.all.filter { it.ownVoices.isEmpty() }) {
            assertEquals(
                PocketVoiceCatalog.voices.map { language.voiceId(it.id.substringAfter(':')) },
                language.voices.map { it.id },
            )
            for (key in PocketVoiceCatalog.VCTK_VOICE_KEYS) {
                assertEquals(language.voiceId("mary"), language.retiredVoices[language.voiceId(key)])
            }
        }
    }

    @Test
    fun `the v27 voices carry the names and genders Max gave`() {
        val byKey = PocketVoiceCatalog.voices.associateBy { it.id.substringAfter(':') }
        for ((key, name, gender) in listOf(
            Triple("mary", "Mary", "female"),
            Triple("rita", "Rita", "female"),
            Triple("stephen", "Stephen", "male"),
            Triple("ramone", "Ramone", "male"),
            // The Jenny (Dioco) licence: "Jenny", and "Jenny (Dioco)" where practical.
            Triple("jenny", "Jenny (Dioco)", "female"),
        )) {
            assertEquals(name, byKey.getValue(key).displayName)
            assertEquals(gender, byKey.getValue(key).gender)
        }
    }

    @Test
    fun `the developer twin lists only the offered voices its v10 archive holds`() {
        assertEquals(
            listOf("alba", "javert").map(PocketDevVoiceCatalog::voiceId),
            PocketDevVoiceCatalog.voices.map { it.id },
        )
    }

    @Test
    fun `the developer twin retires the VCTK voices onto its own Alba, having no Mary`() {
        for (key in PocketVoiceCatalog.VCTK_VOICE_KEYS) {
            assertEquals(
                PocketDevVoiceCatalog.voiceId("alba"),
                PocketDevVoiceCatalog.retiredVoices[PocketDevVoiceCatalog.voiceId(key)],
            )
        }
    }
}
