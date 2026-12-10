package app.marmalade.tts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #381 (Max, 2026-12-08, the voice-names lab): donors published under a handle or a code show a human name
 * in the app; the credits keep the published name, "Sp46 (shown as Toby)" (q3); the lists keep today's order
 * and so each language's men's fallback (q2); keys never change.
 */
class VoiceNamesTest {

    private fun shown(key: String) = SharedVoices.byKey(key)!!.displayName
    private fun keys(engine: String) = SharedVoices.forEngine(engine).map { it.key }

    @Test
    fun `the renamed voices show Max's names under their old keys`() {
        val picks = mapOf(
            "2181" to "Julien", "brokenhypocrite" to "Ethan", "dwp" to "Mitch", "midlands_bedfordshire_dialect" to "Bertram",
            "sp46" to "Toby", "youfied" to "Tyler", "ssa150803" to "Nicolas", "zerocool" to "Javier",
            "ramone" to "Lukas",   // #385 (Max, 2026-12-09)
        )
        for ((key, name) in picks) assertEquals(key, name, shown(key))
    }

    @Test
    fun `Greggy, Chujus and the others keep their names, and Robert keeps his capital`() {
        val kept = mapOf(
            "greggy" to "Greggy", "chujus" to "Chujus", "robert" to "Robert", "rita" to "Rita",
            "erick" to "Erick", "manahen" to "Manahen", "yesid" to "Yesid", "kathleen" to "Kathleen", "alba" to "Alba",
        )
        for ((key, name) in kept) assertEquals(key, name, shown(key))
    }

    @Test
    fun `each voice keeps the name it was published under`() {
        val published = mapOf(
            "2181" to "2181", "brokenhypocrite" to "BrokenHypocrite", "dwp" to "dwp",
            "midlands_bedfordshire_dialect" to "Midlands Bedfordshire Dialect", "sp46" to "Sp46", "youfied" to "Youfied",
            "ssa150803" to "SSA150803", "zerocool" to "Zerocool", "robert" to "robert", "greggy" to "Greggy", "alba" to "Alba",
            "ramone" to "floyd2026",
        )
        for ((key, name) in published) assertEquals(key, name, SharedVoices.byKey(key)!!.publishedName)
    }

    @Test
    fun `the licence screen credits the published name, with the shown one beside it`() {
        val lines = LicenseCatalog.componentFor("pocket-shared-voices-cc0-1.0")!!.copyright.joinToString("\n")
        for (credit in listOf(
            "BrokenHypocrite (shown as Ethan)", "dwp (shown as Mitch)",
            "Sp46 (shown as Toby)", "Youfied (shown as Tyler)", "Zerocool (shown as Javier)", "2181 (shown as Julien)",
            "floyd2026 (shown as Lukas)",
        )) {
            assertTrue(credit, "Unmute voice donation (Kyutai) (" in lines && credit in lines)
            assertTrue("$credit: source ", "$credit: source https://" in lines)
        }
        // A letter-case difference isn't a new name: the credit is exactly as published.
        assertTrue("robert: source https://" in lines)
        assertFalse(lines, "(shown as Robert)" in lines)
        assertFalse(lines, "Greggy (shown as" in lines)
        // Held voices (#385) ship no latent, so the licence screen doesn't credit them.
        assertFalse(lines, "SSA150803" in lines)
        assertFalse(lines, "Greggy" in lines)
        assertFalse(lines, "Bertram" in lines)
    }

    @Test
    fun `the lists keep today's order`() {
        assertEquals(
            listOf("alba", "kathleen", "ramone", "brokenhypocrite", "dwp", "robert", "sp46", "youfied"),
            keys(PocketVoiceCatalog.ENGINE),
        )
        assertEquals(listOf("estelle", "2181", "erick"), keys(PocketLanguages.FRENCH.engine))
        assertEquals(listOf("zerocool", "chujus"), keys(PocketLanguages.SPANISH.engine))
    }

    @Test
    fun `Lukas, Ramone until #385, keeps Ramone's place though his published name is floyd2026`() {
        // config.json sort_names: published names sort, and floyd2026 would put him after Mitch (dwp).
        assertEquals(2, keys(PocketVoiceCatalog.ENGINE).indexOf("ramone"))
        assertEquals("en-DE", SharedVoices.byKey("ramone")!!.accent)   // accent unchanged
    }

    @Test
    fun `the Spanish and French men's fallbacks don't move`() {
        // Javier (zerocool), Max's Spanish default (#385), is featured, so he leads Spanish and its men.
        assertEquals("zerocool", PocketLanguages.fallbackKeysFor(PocketLanguages.SPANISH.engine, "male").first())
        assertEquals("2181", PocketLanguages.fallbackKeysFor(PocketLanguages.FRENCH.engine, "male").first())
        assertEquals("alba", PocketLanguages.fallbackKeysFor(PocketVoiceCatalog.ENGINE, "male").first())
    }
}
