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

    // -- Migration: one primary for everything, from 1.3.x or an earlier 2.0.0 ----

    @Test
    fun `an on-device primary becomes its own language's, every other starts with its first in the list`() = runTest {
        settings.setOldPrimary("ramone")
        val repo = repo(alba, karlsson, ramone, thorsten)
        // Read the same before the first start has settled it: a TTS request can come first.
        assertEquals(mapOf("de" to "karlsson", "en" to "ramone"), repo.ids())

        repo.settle()
        assertEquals(PrimaryPointers(mapOf("de" to "karlsson", "en" to "ramone"), oneLanguage = true), settings.pointers.value)
        assertEquals(mapOf("de" to "karlsson", "en" to "ramone"), repo.ids())
    }

    /** "First in the list" is the Aliases page's order: routed aliases before unrouted ones. */
    @Test
    fun `a routed alias is first in its language's list`() = runTest {
        settings.setOldPrimary("alba")
        mappings.upsert(AppAliasMapping("com.moon.reader", "thorsten", null, 0L))
        assertEquals("thorsten", repo(alba, karlsson, thorsten).ids()["de"])
    }

    /**
     * Changed by Max's ruling of 2026-12-03 22:00, one language per alias:
     * a 1.3.x cloud primary stayed primary for all the user's languages
     * (his 12-03 answer); now it keeps the phone's and a copy per other
     * language is each one's primary (his default 1), so the outcome holds.
     */
    @Test
    fun `a 1_3 cloud primary for all the user's languages becomes one alias per language`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        settings.setOldPrimary("alloy")
        val dao = FakeAliasDao(listOf(alba, alloy.copy(fallbackAliasId = "alba"), thorsten))
        val repo = fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), spokenByUser = setOf("en", "fr"))
        repo.settle()
        val byName = dao.getAll().value.associateBy { it.name }
        assertEquals("en", byName.getValue("alloy").cloudLanguage)
        val german = byName.getValue("alloy · German")
        val french = byName.getValue("alloy · French")
        assertEquals(listOf("de", "fr"), listOf(german.cloudLanguage, french.cloudLanguage))
        assertEquals(alloy.voiceId, german.voiceId)
        assertEquals("its fallback doesn't speak German: Automatic", null, german.fallbackAliasId)
        assertEquals(mapOf("de" to german.id, "en" to "alloy", "fr" to french.id), settings.pointers.value.byLanguage)
        assertTrue(settings.pointers.value.oneLanguage)
    }

    /**
     * R4 Fa L4: a settings-file reset clears the one-language flag with the
     * pointers. The split ran once per install, so it doesn't run again: the
     * copies keep their languages ("alloy · German" stayed German, where a
     * second run made it English) and no copy is made twice.
     */
    @Test
    fun `a settings reset after the split leaves every alias its language`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val marker = java.io.File(kotlin.io.path.createTempDirectory("one-language").toFile(), PrimaryAliasRepository.ONE_LANGUAGE_MARKER)
        settings.setOldPrimary("alloy")
        val dao = FakeAliasDao(listOf(alba, alloy, thorsten))
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), oneLanguageMarker = marker).settle()
        assertTrue(marker.exists())
        val split = dao.getAll().value.associate { it.name to it.cloudLanguage }
        assertEquals("de", split["alloy · German"])

        settings.pointers.value = PrimaryPointers() // the reset: empty settings
        val after = fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), oneLanguageMarker = marker)
        after.settle()
        assertEquals(split, dao.getAll().value.associate { it.name to it.cloudLanguage })
        assertTrue(settings.pointers.value.oneLanguage)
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

    /**
     * Only the user's own save or switch makes a cloud alias a primary (Max
     * 2026-09-28; 2026-12-03, with one language per alias). Changed: until
     * then a cloud alias alone on the phone became primary by itself.
     */
    @Test
    fun `a cloud alias never becomes primary by itself`() = runTest {
        val repo = repo(alloy, alba, thorsten)
        repo.settle()
        assertFalse("alloy" in repo.now().ids)
        settings.pointers.value = PrimaryPointers()
        val alone = repo(alloy)
        alone.settle()
        assertEquals(emptyMap<String, String>(), alone.ids())
    }

    @Test
    fun `a cloud alias is primary for its one language when chosen`() = runTest {
        settings.pointers.value = PrimaryPointers(oneLanguage = true) // updated already: its language stays
        val german = alloy.withLanguage("de")
        val repo = repo(alba, thorsten, german)
        repo.make("alloy", "de")
        assertEquals(mapOf("de" to "alloy", "en" to "alba"), repo.ids())
        assertEquals("de", repo.offeredLanguage(german, repo.now()))
        // A pointer for another language than its own counts as none.
        repo.make("alloy", "fr")
        assertEquals(mapOf("de" to "alloy", "en" to "alba"), repo.ids())

        assertTrue(repo.canTurnOff(german))
        assertFalse("an on-device primary can't be turned off", repo.canTurnOff(alba))
        assertTrue(repo.release("de"))
        assertEquals(mapOf("de" to "thorsten", "en" to "alba"), repo.ids())
    }

    /**
     * Review M2: an on-device primary can't be turned off, a cloud one can,
     * and then stays off: German has no primary, however often the state is
     * settled, until an on-device alias speaks it or the user turns it on.
     * No marks are needed for it since a cloud alias is never primary by itself.
     */
    @Test
    fun `a cloud primary turned off stays off`() = runTest {
        val german = alloy.withLanguage("de")
        for (others in listOf(arrayOf(alba, german), arrayOf(german))) {
            settings.pointers.value = PrimaryPointers(oneLanguage = true)
            voices = PocketVoiceCatalog.voices
            val repo = repo(*others)
            repo.make("alloy", "de")
            assertTrue(repo.canTurnOff(german))
            assertTrue(repo.release("de"))
            repeat(3) {
                assertEquals(null, repo.ids()["de"])
                repo.settle()
            }
            // An on-device alias takes the place, and its end doesn't bring the cloud back.
            val withThorsten = repo(*others, thorsten)
            withThorsten.settle()
            assertEquals("thorsten", withThorsten.ids()["de"])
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
        repo.make("alloy", "en")
        assertEquals(mapOf("en" to "alloy"), repo.ids())
        assertTrue(repo.release("en"))
        repo.settle()
        assertEquals(emptyMap<String, String>(), repo.ids())
        // Deleting it doesn't make the other cloud alias primary either (the re-check's L6).
        val after = repo(sky)
        after.settle()
        assertEquals(emptyMap<String, String>(), after.ids())
        after.make("sky", "en")
        assertEquals("the user's own tap", mapOf("en" to "sky"), after.ids())
    }

    @Test
    fun `a cloud primary can't be turned off when nothing else on the phone can speak`() = runTest {
        val repo = repo(alloy)
        repo.make("alloy", "en")
        assertFalse(repo.canTurnOff(alloy))
        assertFalse(repo.release("en"))
        assertEquals("alloy", repo.ids()["en"])
    }

    // -- One language per alias: the update (Max 2026-12-03 22:00) ---------------

    /** An early 2.0.0 install: a cloud alias primary for English, German and Japanese, routed, with a picked fallback. */
    @Test
    fun `the update gives each language of a cloud primary its own copy, once`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val nova = alloy.copy(name = "Nova", speed = 1.3f, effectId = "builtin:cave", fallbackAliasId = "alba", createdAt = 5)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "alloy", "de" to "alloy", "ja" to "alloy"))
        mappings.upsert(AppAliasMapping("com.example.chat", "alloy", null, 0L))
        val dao = FakeAliasDao(listOf(alba, nova, thorsten))
        val repo = fakePrimaryAliases(settings, dao, mappings, FakeDao(voices))
        repeat(2) { repo.settle() }
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices)).settle() // another start
        val all = dao.getAll().value
        assertEquals(setOf("alba", "Nova", "Nova · German", "Nova · Japanese", "thorsten"), all.map { it.name }.toSet())
        assertEquals(5, all.size)
        val (german, japanese) = listOf("Nova · German", "Nova · Japanese").map { n -> all.single { it.name == n } }
        for (copy in listOf(german, japanese)) {
            assertEquals(listOf(nova.voiceId, 1.3f, "builtin:cave"), listOf(copy.voiceId, copy.speed, copy.effectId))
            assertEquals(null, copy.fallbackAliasId)
        }
        assertEquals("en", all.single { it.id == "alloy" }.cloudLanguage)
        assertEquals("alba", all.single { it.id == "alloy" }.fallbackAliasId)
        assertEquals(mapOf("de" to german.id, "en" to "alloy", "ja" to japanese.id), repo.ids())
        assertEquals("routes stay on the original", listOf("alloy"), mappings.getAll().value.map { it.aliasId })
    }

    @Test
    fun `the update keeps the phone's language, else the first, and finds a taken name`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val taken = alias("other", PocketLanguages.JAPANESE.defaultVoiceId).copy(name = "alloy · Japanese")
        settings.pointers.value = PrimaryPointers(mapOf("de" to "alloy", "ja" to "alloy"))
        val dao = FakeAliasDao(listOf(alba, alloy, taken))
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), home = { "fr" }).settle()
        val all = dao.getAll().value
        assertEquals("de", all.single { it.id == "alloy" }.cloudLanguage)
        assertEquals("ja", all.single { it.name == "alloy · Japanese 2" }.cloudLanguage)
    }

    /** Primary for nothing: its one-language voice's language, else the phone's; nobody's primary by it. */
    @Test
    fun `the update gives a cloud alias primary for nothing its voice's or the phone's language`() = runTest {
        val dao = FakeAliasDao(listOf(alba, alloy, sky.copy(id = "sky")))
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), home = { "de" }).settle()
        val all = dao.getAll().value.associateBy { it.id }
        assertEquals("de", all.getValue("alloy").cloudLanguage)
        assertEquals("en", all.getValue("sky").cloudLanguage)
        assertEquals(2, dao.getAll().value.count { PrimaryAliases.isCloud(it) })
    }

    /** A run cut off after its copies but before the pointers: the next one finds them instead of making more. */
    @Test
    fun `the update finds a copy a cut-off run made`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val made = alloy.copy(id = "made", name = "alloy · German", createdAt = 1).withLanguage("de")
        settings.pointers.value = PrimaryPointers(mapOf("en" to "alloy", "de" to "alloy"))
        val dao = FakeAliasDao(listOf(alba, alloy, made))
        val repo = fakePrimaryAliases(settings, dao, mappings, FakeDao(voices))
        repo.settle()
        assertEquals(3, dao.getAll().value.size)
        assertEquals(mapOf("de" to "made", "en" to "alloy"), repo.ids())
    }

    /**
     * #325 review L8: a run cut off after its copies, resumed after the
     * phone's language changed: the copies are found by voice and language,
     * not by name (which now reads "Deutsch"), and no second set is made.
     */
    @Test
    fun `a resumed update after a phone language change makes no second set of copies`() = runTest {
        val before = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.GERMANY)
        try { resumedAfterALanguageChange() } finally { java.util.Locale.setDefault(before) }
    }

    private suspend fun resumedAfterALanguageChange() {
        val first = alloy.withLanguage("en")
        val german = alloy.copy(id = "made-de", name = "alloy · German", createdAt = 1).withLanguage("de")
        val japanese = alloy.copy(id = "made-ja", name = "alloy · Japanese", createdAt = 2).withLanguage("ja")
        settings.pointers.value = PrimaryPointers(mapOf("en" to "alloy", "de" to "alloy", "ja" to "alloy"))
        val dao = FakeAliasDao(listOf(alba, first, german, japanese))
        val repo = fakePrimaryAliases(settings, dao, mappings, FakeDao(voices), home = { "de" })
        repo.settle()
        assertEquals(3, dao.getAll().value.count { PrimaryAliases.isCloud(it) })
        assertEquals(mapOf("de" to "made-de", "en" to "alloy", "ja" to "made-ja"), repo.ids())
    }

    /**
     * #325 review N6: a first run ignores an old phonemization value on a
     * cloud alias (a build before #209 could leave "de" there): the phone's
     * language keeps the original. Only a resumed run, whose copies exist,
     * trusts the language it finds.
     */
    @Test
    fun `a first update run ignores an old phonemization value`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "alloy", "de" to "alloy"))
        val dao = FakeAliasDao(listOf(alba, alloy.copy(phonemizationLanguage = "de")))
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices)).settle()
        assertEquals("en", dao.getAll().value.single { it.id == "alloy" }.cloudLanguage)
        assertEquals("de", dao.getAll().value.single { it.name == "alloy · German" }.cloudLanguage)
    }

    /** #325 review L8: a taken copy name gets " 2" within an alias name's length. */
    @Test
    fun `a taken copy name stays a valid alias name`() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val long = alloy.copy(name = "A very long cloud alias name for the narrator")
        val copyName = fakePrimaryAliases(settings, FakeAliasDao(emptyList()), mappings, FakeDao(voices)).copyName(long.name, "de")
        val taken = alias("other", PocketLanguages.GERMAN.defaultVoiceId).copy(name = copyName)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "alloy", "de" to "alloy"))
        val dao = FakeAliasDao(listOf(alba, long, taken))
        fakePrimaryAliases(settings, dao, mappings, FakeDao(voices)).settle()
        val copy = dao.getAll().value.single { PrimaryAliases.isCloud(it) && it.id != "alloy" }
        assertTrue(copy.name, copy.name.endsWith(" 2") && VoiceAlias.isValidName(copy.name))
    }

    /** #325 review L1: on a Hindi phone the copy's name has combining marks; it is still a valid name. */
    @Test
    fun `a copy named on a Hindi phone is a valid alias name`() {
        val repo = fakePrimaryAliases(settings, FakeAliasDao(emptyList()), mappings, FakeDao(voices))
        for (language in listOf("de", "hi", "ja")) {
            val name = repo.copyName("Nova", language, java.util.Locale.forLanguageTag("hi"))
            assertTrue(name, VoiceAlias.isValidName(name))
        }
        assertTrue(VoiceAlias.isValidName("हिन्दी आवाज़"))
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
