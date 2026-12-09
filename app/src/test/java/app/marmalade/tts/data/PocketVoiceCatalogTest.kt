package app.marmalade.tts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #19: Marius retired onto Alba. #160: the VCTK voices retired onto Mary, Kathleen since #269.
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
    fun `the English defaults are Alba for men and Kathleen for women, each its gender's first (#269)`() {
        assertEquals(PocketVoiceCatalog.voiceId("alba"), PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertEquals(PocketVoiceCatalog.DEFAULT_VOICE_ID, PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertEquals("kathleen", PocketVoiceCatalog.ENGLISH_WOMEN_DEFAULT_KEY)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_KEY, PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "male").first())
        assertEquals(PocketVoiceCatalog.ENGLISH_WOMEN_DEFAULT_KEY, PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "female").first())
        assertTrue(PocketVoiceCatalog.voiceId(PocketVoiceCatalog.ENGLISH_WOMEN_DEFAULT_KEY) in offered)
    }

    @Test
    fun `the default voice is offered and not a VCTK voice`() {
        assertTrue(PocketVoiceCatalog.DEFAULT_VOICE_ID in offered)
        assertFalse(PocketVoiceCatalog.DEFAULT_VOICE_ID.substringAfter(':') in PocketVoiceCatalog.VCTK_VOICE_KEYS)
    }

    @Test
    fun `the VCTK voices are not offered and retire onto Kathleen`() {
        assertEquals(setOf("azelma", "eponine", "fantine"), PocketVoiceCatalog.VCTK_VOICE_KEYS)
        for (key in PocketVoiceCatalog.VCTK_VOICE_KEYS) {
            val id = PocketVoiceCatalog.voiceId(key)
            assertFalse(id in offered)
            assertEquals(PocketVoiceCatalog.voiceId("kathleen"), PocketVoiceCatalog.retiredVoices[id])
            assertEquals(null, PocketVoiceCatalog.creditFor(key))
        }
    }

    @Test
    fun `English Pocket lists its English speakers, in v27's order`() {
        val keys = PocketVoiceCatalog.voices.map { it.id.substringAfter(':') }
        // Rita is a Spanish speaker: Spanish Pocket's since #259, and retired here onto Kathleen.
        // Mary and Stephen left in #269; Kathleen takes Mary's place. Jenny (#274) and Javert (#276) are withheld.
        // #283's seven follow, in library order, but Greggy (held, #385).
        assertEquals(listOf("alba", "kathleen", "ramone", "brokenhypocrite", "dwp", "midlands_bedfordshire_dialect", "robert", "sp46", "youfied"), keys)
        assertEquals(SharedVoices.forEngine(PocketVoiceCatalog.ENGINE).map { it.key }, keys)
        assertEquals(keys.indices.toList(), PocketVoiceCatalog.voices.map { it.sortOrder })
    }

    @Test
    fun `every Kyutai Pocket language offers its own speakers and retires the VCTK voices onto its first woman, Marius onto its first man`() {
        val woman = mapOf("de" to "thorsten", "fr" to "estelle", "es" to "rita", "pt" to "cadu", "it" to "paola", "nl" to "nathalie")
        // Marius (a man, retired onto Alba, English's): each language's first man; Italian and Dutch (#385) have none, so their default.
        val man = mapOf("de" to "thorsten", "fr" to "2181", "es" to "chujus", "pt" to "cadu", "it" to "paola", "nl" to "alex")
        for (language in PocketLanguages.all.filter { it.ownVoices.isEmpty() }) {
            val keys = language.voices.map { it.id.substringAfter(':') }
            // Not the withheld ones (#274: the voices Max hasn't cleared).
            val own = VoiceLibraryData.voices.filter { it.language == language.code && it.key !in VoiceLibraryData.withheld }.map { it.key }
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
            Triple("rita", "Rita", "female"),
            Triple("ramone", "Lukas", "male"),   // Ramone until #385
        )) {
            assertEquals(name, byKey.getValue(key).displayName)
            assertEquals(gender, byKey.getValue(key).gender)
        }
        // The Jenny (Dioco) licence: "Jenny", and "Jenny (Dioco)" where practical. Withheld since #274, so no row.
        assertEquals("Jenny (Dioco)", PocketVoiceCatalog.displayNameFor("jenny"))
        assertEquals("female", SharedVoices.byKey("jenny")!!.gender)
    }
}
