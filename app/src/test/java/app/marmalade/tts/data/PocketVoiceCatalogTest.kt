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
    fun `English Pocket lists its English speakers, in v27's order`() {
        val keys = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') }
        // Rita is a Spanish speaker: Spanish Pocket's since #259, and retired here onto Mary.
        assertEquals(listOf("alba", "javert", "mary", "stephen", "ramone", "jenny"), keys)
        assertEquals(SharedVoices.forEngine(PocketVoiceCatalog.ENGINE).map { it.key }, keys)
        assertEquals(keys.indices.toList(), PocketVoiceCatalog.voices.map { it.sortOrder })
    }

    @Test
    fun `every Kyutai Pocket language offers its own speakers and retires the VCTK voices onto its first woman, Marius onto its first man`() {
        val woman = mapOf("de" to "thorsten", "fr" to "estelle", "es" to "rita", "pt" to "edresson", "it" to "paola", "nl" to "nathalie")
        // Marius (a man, retired onto Alba, English's): each language's first man; Italian has none, so its default.
        val man = mapOf("de" to "thorsten", "fr" to "2181", "es" to "a96a", "pt" to "edresson", "it" to "paola", "nl" to "flemishguy")
        for (language in PocketLanguages.all.filter { it.ownVoices.isEmpty() }) {
            val keys = language.voices.map { it.id.substringAfter(':') }
            val own = VoiceLibraryData.voices.filter { it.language == language.code }.map { it.key }
            // Unless the language offers only some of them for now (#261: German, Thorsten alone).
            val only = PocketLanguages.ONLY_VOICE_KEYS[language.code]
            assertEquals(own.filter { only == null || it in only }.toSet(), keys.toSet())
            for (key in PocketVoiceCatalog.VCTK_VOICE_KEYS) {
                // Portuguese has no woman yet: its default (#259).
                assertEquals(language.voiceId(woman.getValue(language.code)), language.retiredVoices[language.voiceId(key)])
            }
            assertEquals(language.voiceId(man.getValue(language.code)), language.retiredVoices[language.voiceId("marius")])
        }
    }

    @Test
    fun `the v27 voices carry the names and genders Max gave`() {
        // Rita is Spanish Pocket's since #259.
        val byKey = (PocketVoiceCatalog.voices + PocketLanguages.SPANISH.voices).associateBy { it.id.substringAfter(':') }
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
}
