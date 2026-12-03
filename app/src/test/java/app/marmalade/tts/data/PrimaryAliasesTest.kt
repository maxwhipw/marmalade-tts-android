package app.marmalade.tts.data

import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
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
    private var live: (String) -> String = { it }
    private var voices: List<VoiceMeta> = emptyList()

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

        assertTrue(repo.canTurnOff(alloy))
        assertFalse("an on-device primary can't be turned off", repo.canTurnOff(alba))
        assertTrue(repo.release("de"))
        assertEquals(mapOf("de" to "thorsten", "en" to "alba"), repo.ids())
    }

    /**
     * Review M2: an on-device primary can't be turned off, a cloud one can,
     * and then stays off: German has no primary, however often the state is
     * settled, until an on-device alias speaks it or the user turns it on.
     */
    @Test
    fun `a cloud primary turned off stays off`() = runTest {
        for (others in listOf(arrayOf(alba, alloy), arrayOf(alloy))) {
            settings.pointers.value = PrimaryPointers()
            voices = PocketVoiceCatalog.voices
            val repo = repo(*others)
            repo.make("alloy", "de")
            assertTrue(repo.canTurnOff(alloy))
            assertTrue(repo.release("de"))
            repeat(3) {
                assertEquals(null, repo.ids()["de"])
                repo.settle()
            }
            // An on-device alias takes the place, and its end doesn't bring the cloud back.
            val german = repo(*others, thorsten)
            german.settle()
            assertEquals("thorsten", german.ids()["de"])
            repo.settle()
            assertEquals(null, repo.ids()["de"])
            repo.make("alloy", "de")
            assertEquals("alloy", repo.ids()["de"])
        }
    }

    /** The last one, with only an installed voice beside it: off, and no cloud alias takes over by itself. */
    @Test
    fun `turning off the only cloud primary leaves none`() = runTest {
        voices = PocketVoiceCatalog.voices
        val repo = repo(alloy, sky)
        repo.settle()
        assertEquals(setOf("en"), repo.ids().keys)
        assertTrue(repo.release("en"))
        repo.settle()
        assertEquals(emptyMap<String, String>(), repo.ids())
    }

    /** The re-check's L6: the other cloud alias must not take the place once the one turned off is deleted. */
    @Test
    fun `deleting the cloud alias turned off doesn't make another cloud alias primary`() = runTest {
        voices = PocketVoiceCatalog.voices
        val repo = repo(alloy, sky)
        repo.settle()
        assertTrue(repo.release("en"))
        val after = repo(sky)
        repeat(2) {
            assertEquals(emptyMap<String, String>(), after.ids())
            after.settle()
        }
        after.make("sky", "en")
        assertEquals("the user's own tap", mapOf("en" to "sky"), after.ids())
    }

    @Test
    fun `a cloud primary can't be turned off when nothing else on the phone can speak`() = runTest {
        val repo = repo(alloy)
        assertFalse(repo.canTurnOff(alloy))
        assertFalse(repo.release("en"))
        assertEquals("alloy", repo.ids()["en"])
    }

    /**
     * Review M3: a screen-reader grace user's Kokoro alias speaks as Siwis,
     * who is French, but was an English voice. It is English's primary: at
     * once, after start-up moved its voice to Siwis, and after a download
     * let it speak as a Pocket voice.
     */
    @Test
    fun `a grace user's English Kokoro primary stays English's`() = runTest {
        val bella = "${KokoroDirectVoiceCatalog.ENGINE}:af_bella"
        val kokoro = alias("kokoro", bella)
        val kitten = alias("kitten", KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        live = { if (it == bella) ScreenReaderGrace.SIWIS else it }
        settings.setOldPrimary("kokoro")
        val before = repo(kitten, kokoro)
        assertEquals(mapOf("en" to "kokoro"), before.ids())
        before.settle()

        val moved = repo(kitten, kokoro.copy(voiceId = ScreenReaderGrace.SIWIS))
        assertEquals(mapOf("en" to "kokoro"), moved.ids())
        moved.settle()
        assertEquals(mapOf("en" to "kokoro"), settings.pointers.value.byLanguage)

        // Pocket English arrives.
        for (now in listOf(kokoro, alias("kokoro", PocketVoiceCatalog.voiceId("kathleen")))) {
            live = { if (it == bella) PocketVoiceCatalog.voiceId("kathleen") else it }
            val later = repo(alba, kitten, now)
            later.settle()
            assertEquals("kokoro", later.ids()["en"])
        }
    }

    /** Review L4: a save and its switch landing while settle() works must not be judged by the list from before. */
    @Test
    fun `settle doesn't drop a choice made at the same moment`() = runTest {
        val dao = FakeAliasDao(listOf(alba))
        val repo = fakePrimaryAliases(settings, dao, mappings, FakeDao(emptyList()))
        repo.settle()
        settings.beforeEdit = {
            dao.upsert(ramone)
            repo.make("ramone", "en")
        }
        repo.settle()
        assertEquals(mapOf("en" to "ramone"), settings.pointers.value.byLanguage)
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
        settings, FakeAliasDao(aliases.toList()), mappings, FakeDao(voices),
        works = { working(it) }, spokenByUser = spoken, home = { home }, live = { live(it) },
    )

    private fun alias(id: String, voiceId: String) = VoiceAlias(
        id = id, name = id, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )
}
