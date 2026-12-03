package app.marmalade.tts.data

import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeAppAliasMappingDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each language's primary alias (#319): the rules, and the installs that had one primary for everything. */
class PrimaryAliasesTest {

    private val alba = alias("alba", PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
    private val ramone = alias("ramone", PocketVoiceCatalog.voiceId("ramone"))
    private val thorsten = alias("thorsten", PocketLanguages.GERMAN.defaultVoiceId)
    private val karlsson = alias("karlsson", PocketLanguages.GERMAN.voices.last().id)
    private val alloy = alias("alloy", "cloud-api-v1:openai:gpt-4o-mini-tts:alloy")
    private val sky = alias("sky", "cloud-api-v1:venice:tts-kokoro:af_sky")

    private val settings = FakeSettings(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
    private val mappings = FakeAppAliasMappingDao()
    private var working: (String) -> Boolean = { true }

    // -- Migration: one primary for everything, from 1.3.x or an earlier 1.4.0 ----

    @Test
    fun `an on-device primary becomes its own language's, every other starts with its first in the list`() = runTest {
        settings.setOldPrimary("ramone")
        val repo = repo(alba, karlsson, ramone, thorsten)
        // Read the same before the first start has settled it: a TTS request can come first.
        assertEquals(mapOf("de" to "karlsson", "en" to "ramone"), repo.ids())

        repo.settle()
        assertEquals(PrimaryPointers(mapOf("de" to "karlsson", "en" to "ramone")), settings.pointers.value)
        assertEquals(mapOf("de" to "karlsson", "en" to "ramone"), repo.ids())
    }

    /** "First in the list" is the Aliases page's order: routed aliases before unrouted ones. */
    @Test
    fun `a routed alias is first in its language's list`() = runTest {
        settings.setOldPrimary("alba")
        mappings.upsert(AppAliasMapping("com.moon.reader", "thorsten", null, 0L))
        assertEquals("thorsten", repo(alba, karlsson, thorsten).ids()["de"])
    }

    @Test
    fun `a cloud primary stays primary for all the user's languages`() = runTest {
        settings.setOldPrimary("alloy")
        val repo = repo(alba, alloy, thorsten, spoken = setOf("en", "fr"))
        repo.settle()
        assertEquals(mapOf("de" to "alloy", "en" to "alloy", "fr" to "alloy"), settings.pointers.value.byLanguage)
    }

    @Test
    fun `a one-language cloud primary becomes that language's`() = runTest {
        settings.setOldPrimary("sky")
        val repo = repo(alba, sky, thorsten)
        repo.settle()
        assertEquals(mapOf("de" to "thorsten", "en" to "sky"), settings.pointers.value.byLanguage)
    }

    /** A 1.3.x primary whose voice isn't downloaded yet: the next one reads, and the pointer waits for it. */
    @Test
    fun `an old primary with no voice keeps its place for when the voice is back`() = runTest {
        settings.setOldPrimary("ramone")
        working = { it != ramone.voiceId }
        val repo = repo(alba, ramone)
        repo.settle()

        assertEquals("ramone", settings.pointers.value.byLanguage?.get("en"))
        assertEquals("alba", repo.ids()["en"])
        assertEquals("named in the notice", ramone, repo.now().replaced["en"])

        working = { true }
        assertEquals("ramone", repo.ids()["en"])
        assertEquals(emptyMap<String, VoiceAlias>(), repo.now().replaced)
    }

    /** No primary was set (every alias empty, or never): each language's first. */
    @Test
    fun `with no old primary each language starts with its first alias`() = runTest {
        val repo = repo(alba, thorsten)
        repo.settle()
        assertEquals(mapOf("de" to "thorsten", "en" to "alba"), settings.pointers.value.byLanguage)
    }

    // -- The rules --------------------------------------------------------------------

    @Test
    fun `a second alias and an app route don't change a settled primary`() = runTest {
        repo(alba).settle()
        mappings.upsert(AppAliasMapping("com.moon.reader", "ramone", null, 0L))
        assertEquals("alba", repo(ramone, alba).ids()["en"])
    }

    @Test
    fun `a deleted primary hands on to the next working alias of the language`() = runTest {
        repo(alba, ramone, thorsten).settle()
        assertEquals(mapOf("de" to "thorsten", "en" to "ramone"), repo(ramone, thorsten).ids())
    }

    /** The head's rule: an alias since moved to another language's voice is no pointer. */
    @Test
    fun `a pointer whose alias no longer speaks the language counts as none`() = runTest {
        settings.pointers.value = PrimaryPointers(mapOf("de" to "ramone", "en" to "alba"))
        assertEquals(mapOf("de" to "thorsten", "en" to "alba"), repo(alba, ramone, thorsten).ids())
    }

    /** Only the user's own pointer sends text to a provider (Max 2026-09-28). */
    @Test
    fun `a cloud alias never becomes primary by itself beside an on-device one`() = runTest {
        val repo = repo(alloy, alba, thorsten)
        repo.settle()
        assertFalse("alloy" in repo.now().ids)
        // Alone, there is nobody else.
        settings.pointers.value = PrimaryPointers()
        assertEquals(mapOf("en" to "alloy"), repo(alloy).ids())
    }

    @Test
    fun `a cloud alias is primary for exactly the languages chosen`() = runTest {
        val repo = repo(alba, thorsten, alloy)
        repo.make("alloy", "de")
        assertEquals(mapOf("de" to "alloy", "en" to "alba"), repo.ids())
        assertEquals(setOf("de", "en"), repo.offeredLanguages(alloy, repo.now()))

        assertTrue(repo.canTurnOff(alloy, "de", repo.now()))
        assertFalse("an on-device primary can't be turned off", repo.canTurnOff(alba, "en", repo.now()))
        assertTrue(repo.release("de"))
        assertEquals(mapOf("de" to "thorsten", "en" to "alba"), repo.ids())
        assertFalse("nobody else speaks English", repo.release("en"))
    }

    @Test
    fun `an alias with no voice is primary only when its language has no working one`() = runTest {
        working = { it != alba.voiceId }
        assertEquals("ramone", repo(alba, ramone).ids()["en"])
        val alone = repo(alba)
        assertEquals("its notice still names it", "alba", alone.ids()["en"])
        alone.settle()
        assertEquals("but nothing is pinned", emptyMap<String, String>(), settings.pointers.value.byLanguage)
    }

    @Test
    fun `the main alias is the phone language's, then English's, then the first`() = runTest {
        assertEquals("thorsten", repo(alba, thorsten, home = "de").now().main?.id)
        assertEquals("alba", repo(thorsten, alba, home = "fr").now().main?.id)
        assertEquals("thorsten", repo(thorsten, home = "fr").now().main?.id)
        assertEquals(null, repo().now().main)
    }

    private suspend fun PrimaryAliasRepository.ids() = now().byLanguage.mapValues { it.value.id }

    private fun repo(vararg aliases: VoiceAlias, home: String = "en", spoken: Set<String> = emptySet()) = fakePrimaryAliases(
        settings, FakeAliasDao(aliases.toList()), mappings, FakeDao(emptyList()),
        works = { working(it) }, spokenByUser = spoken, home = { home },
    )

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id, name = id, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )
}
