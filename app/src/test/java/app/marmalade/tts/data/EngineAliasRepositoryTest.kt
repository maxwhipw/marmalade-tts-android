package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.ui.screen.FakeAliasDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.fakeEngineAliases
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Making each downloaded engine's alias (#357, [EngineAliasRepository]). */
class EngineAliasRepositoryTest {

    private val en = PocketVoiceCatalog.ENGINE
    private val alba = PocketVoiceCatalog.voiceId("alba")
    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")
    private val estelle = PocketLanguages.FRENCH.voiceId("estelle")
    private val thorsten = PocketLanguages.GERMAN.voiceId("thorsten")

    private fun voice(id: String, name: String, language: String = "en-US", sortOrder: Int = 0) = VoiceMeta(
        id = id, engine = id.substringBefore(':'), displayName = name, languageCode = language,
        sampleRate = 24_000, gender = null, sortOrder = sortOrder,
    )

    private val rows = listOf(
        voice(alba, "Alba", sortOrder = 0),
        voice(kathleen, "Kathleen", sortOrder = 1),
        voice(estelle, "Estelle", "fr-FR"),
        voice(thorsten, "Thorsten", "de-DE"),
    )

    private fun alias(id: String, name: String, voiceId: String) = VoiceAlias(
        id = id, name = name, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    /** English and French downloaded; German not. */
    private val downloaded = { v: String -> !v.startsWith(PocketLanguages.GERMAN.engine) }

    @Test
    fun `each downloaded engine with no alias gets one on its first voice, named after it`() = runTest {
        val dao = FakeAliasDao()
        val made = fakeEngineAliases(dao, FakeDao(rows), works = downloaded).ensure()
        assertEquals(listOf("Alba" to alba, "Estelle" to estelle), made.map { it.name to it.voiceId })
        assertEquals(made, dao.getAll().first())
        assertTrue(made.all { it.speed == 1f && it.effectId == null })
    }

    @Test
    fun `an engine that already has a working alias gets none, and a second run makes nothing`() = runTest {
        val dao = FakeAliasDao(listOf(alias("n", "Narrator", kathleen)))
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = downloaded)
        assertEquals(listOf(estelle), repo.ensure().map { it.voiceId })
        assertEquals(emptyList<VoiceAlias>(), repo.ensure())
    }

    @Test
    fun `an alias with no voice doesn't cover its engine, and a name clash gets a number`() = runTest {
        // "Alba" names a cloud alias; the English alias "Old" is on a voice no longer offered.
        val nova = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova")
        val dead = PocketVoiceCatalog.voiceId("withdrawn")
        val dao = FakeAliasDao(listOf(alias("c", "Alba", nova), alias("o", "Old", dead)))
        val made = fakeEngineAliases(dao, FakeDao(rows), works = { downloaded(it) && it != dead }).ensure()
        assertEquals(listOf("Alba 2" to alba, "Estelle" to estelle), made.map { it.name to it.voiceId })
    }

    @Test
    fun `nothing while the grace period is undecided`() = runTest {
        val dao = FakeAliasDao()
        assertEquals(emptyList<VoiceAlias>(), fakeEngineAliases(dao, FakeDao(rows), graceKept = { null }).ensure())
    }

    @Test
    fun `a grace user's kept Siwis gets the Kokoro alias, though the voice table lacks her`() = runTest {
        val dao = FakeAliasDao()
        val repo = fakeEngineAliases(
            dao, FakeDao(emptyList()),
            works = { it == ScreenReaderGrace.SIWIS },
            graceKept = { setOf(ScreenReaderGrace.SIWIS) },
        )
        assertEquals(listOf(ScreenReaderGrace.SIWIS), repo.ensure().map { it.voiceId })
    }

    @Test
    fun `the stored default voice is the engine's alias, else the user's language comes first`() = runTest {
        val withDefault = fakeEngineAliases(FakeAliasDao(), FakeDao(rows), works = { it.startsWith(en) }, storedDefault = kathleen)
        assertEquals(listOf(kathleen), withDefault.ensure().map { it.voiceId })
        val french = fakeEngineAliases(FakeAliasDao(), FakeDao(rows), works = downloaded, languages = listOf(Locale.FRANCE))
        assertEquals(listOf(estelle, alba), french.ensure().map { it.voiceId })
    }

    @Test
    fun `a retired voice's alias counts on its replacement's engine`() = runTest {
        val bella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID
        val dao = FakeAliasDao(listOf(alias("b", "Bella", bella)))
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = { it.startsWith(en) || it == bella }, live = { if (it == bella) kathleen else it })
        assertEquals(emptyList<VoiceAlias>(), repo.ensure())
        assertEquals(setOf("b"), repo.protectedIds(dao.getAll().first()))
    }

    @Test
    fun `setup's pick gives the voice and its name to the engine's alias, a name the user gave stays`() = runTest {
        val dao = FakeAliasDao(listOf(alias("a", "Alba", alba), alias("j", "Mon français", estelle)))
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = downloaded)
        val picked = repo.pick(rows[1])
        assertEquals(alias("a", "Kathleen", kathleen), picked)
        val french = repo.pick(voice(PocketLanguages.FRENCH.voiceId("erick"), "Erick", "fr-FR"))
        assertEquals("Mon français", french.name)
        assertEquals(listOf("a", "j"), dao.getAll().first().map { it.id })
    }

    @Test
    fun `setup's pick makes the alias when the engine has none`() = runTest {
        val dao = FakeAliasDao()
        val picked = fakeEngineAliases(dao, FakeDao(rows)).pick(rows[1])
        assertEquals("Kathleen" to kathleen, picked.name to picked.voiceId)
        assertEquals(listOf(picked), dao.getAll().first())
    }

    @Test
    fun `readers wait for start-up's aliases, at most the timeout, and the main thread's read never does`() = runTest {
        var onMain = false
        val dao = FakeAliasDao()
        val settings = FakeSettings(alba)
        val engineAliases = fakeEngineAliases(dao, FakeDao(rows), works = downloaded)
        val primaries = PrimaryAliasRepository(
            settings, dao, app.marmalade.tts.ui.screen.FakeAppAliasMappingDao(), FakeDao(rows),
            app.marmalade.tts.install.EngineFilesSignal(), works = downloaded, live = { it }, home = { "en" },
            spokenByUser = { emptySet() }, engineAliasesReady = { engineAliases.awaitStartup(1_000) },
            onMainThread = { onMain },
        )
        onMain = true
        assertEquals(emptyList<VoiceAlias>(), primaries.stored.first().aliases)
        onMain = false
        val read = async { primaries.stored.first().aliases }
        runCurrent()
        assertFalse(read.isCompleted)
        engineAliases.ensure()
        engineAliases.startupDone()
        assertEquals(listOf("Alba", "Estelle"), read.await().map { it.name })

        // Never done: the read goes on without them after the timeout.
        val late = fakeEngineAliases(FakeAliasDao())
        val waiting = async { late.awaitStartup(1_000) }
        advanceTimeBy(999)
        assertFalse(waiting.isCompleted)
        advanceTimeBy(2)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun `fake primaries need no start-up`() = runTest {
        // The default for tests: nothing to wait for.
        assertEquals(emptyList<VoiceAlias>(), fakePrimaryAliases(FakeSettings(alba), FakeAliasDao()).stored.first().aliases)
    }
}
