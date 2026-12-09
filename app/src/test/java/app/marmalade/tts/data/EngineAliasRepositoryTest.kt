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

    /**
     * Max, q22: "named after its first voice", the voice setup's voice step
     * lists first ([EngineAliases.voiceOrder]), whatever voice Speak uses
     * (#365: #357 took the stored default first).
     */
    @Test
    fun `the engine's alias is on its first voice for the user's languages`() = runTest {
        val english = fakeEngineAliases(FakeAliasDao(), FakeDao(rows), works = { it.startsWith(en) })
        assertEquals(listOf(alba), english.ensure().map { it.voiceId })
        val french = fakeEngineAliases(FakeAliasDao(), FakeDao(rows), works = downloaded, languages = listOf(Locale.FRANCE))
        assertEquals(listOf(estelle, alba), french.ensure().map { it.voiceId })
    }

    private val smallPocket = SmallPocket.voiceId("alba")
    private val ukrainian = VitsVoiceCatalog.voiceId("uk-ukrainian_tts-medium#0")

    /** Small Pocket (developer-only, F-Droid only) and an unreleased VITS pack's voice, both on disk. */
    private fun offered(showDeveloper: Boolean, flavor: String): Set<String> = kotlinx.coroutines.runBlocking {
        val rows = listOf(voice(smallPocket, "Alba"), voice(ukrainian, "Lada", "uk-UA"))
        fakeEngineAliases(FakeAliasDao(), FakeDao(rows), showDeveloper = showDeveloper, flavor = flavor)
            .ensure().mapTo(HashSet()) { it.voiceId }
    }

    /**
     * #365 M2: an engine gets an alias only where the pickers offer its voices
     * ([isOfferedVoice], shared with [pickableVoices]): a developer engine or
     * an unreleased pack only in F-Droid developer mode, an `fdroidOnly`
     * engine never on Play, even with developer mode stored on.
     */
    @Test
    fun `no alias for an engine the pickers hide, in either flavour`() {
        assertEquals(emptySet<String>(), offered(showDeveloper = false, flavor = "fdroid"))
        assertEquals(setOf(smallPocket, ukrainian), offered(showDeveloper = true, flavor = "fdroid"))
        assertEquals(emptySet<String>(), offered(showDeveloper = false, flavor = "play"))
        assertEquals(emptySet<String>(), offered(showDeveloper = true, flavor = "play"))
    }

    /**
     * #365 L2: the delete confirmation says a fresh alias is made, and to
     * uninstall the engine on the Engines tab, only where both are true: not
     * for Kitten (a grace engine, on no Engines tab), nor for Small Pocket
     * with developer mode off (no fresh alias, not listed).
     */
    @Test
    fun `an engine's last alias carries the delete sentence only for an engine Engines lists and ensure remakes`() = runTest {
        val bella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID
        val aliases = listOf(alias("k", "Kathleen", kathleen), alias("b", "Bella", bella), alias("s", "Small", smallPocket))
        val rows = rows + voice(smallPocket, "Alba")
        val plain = fakeEngineAliases(FakeAliasDao(aliases), FakeDao(rows), graceKept = { setOf(bella) }, flavor = "fdroid")
        assertEquals(mapOf("k" to "Pocket TTS English"), plain.lastOnEngine(aliases))
        val developer = fakeEngineAliases(FakeAliasDao(aliases), FakeDao(rows), graceKept = { setOf(bella) }, showDeveloper = true, flavor = "fdroid")
        assertEquals(setOf("k", "s"), developer.lastOnEngine(aliases).keys)
    }

    /**
     * #365 L1: the Siwis stand-ins' end (which prunes the origins file to the
     * aliases it read) runs in [EngineAliasRepository.exclusive], and an
     * [EngineAliasRepository.ensure] meanwhile waits for it.
     */
    @Test
    fun `ensure waits while an exclusive block runs`() = runTest {
        val dao = FakeAliasDao()
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = downloaded)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val held = async { repo.exclusive { gate.await() } }
        runCurrent()
        val made = async { repo.ensure() }
        runCurrent()
        assertFalse(made.isCompleted)
        assertEquals(emptyList<VoiceAlias>(), dao.getAll().first())
        gate.complete(Unit)
        held.await()
        assertEquals(listOf(alba, estelle), made.await().map { it.voiceId })
    }

    @Test
    fun `a retired voice's alias counts on its replacement's engine`() = runTest {
        val bella = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID
        val dao = FakeAliasDao(listOf(alias("b", "Bella", bella)))
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = { it.startsWith(en) || it == bella }, live = { if (it == bella) kathleen else it })
        assertEquals(emptyList<VoiceAlias>(), repo.ensure())
    }

    /** A fresh install: the download made "Alba", and setup's pick edits it, again on Back and Use. */
    @Test
    fun `setup's pick gives the voice and its name to the alias the download made`() = runTest {
        val dao = FakeAliasDao()
        val repo = fakeEngineAliases(dao, FakeDao(rows), works = downloaded)
        val made = repo.ensure().single { it.voiceId == alba }
        assertEquals(made.copy(name = "Kathleen", voiceId = kathleen), repo.pick(rows[1]))
        assertEquals(made.copy(name = "Alba", voiceId = alba), repo.pick(rows[0]))
        assertEquals(2, dao.getAll().first().size)
    }

    /**
     * #365 M1: a user whose settings were reset reaches setup again with
     * aliases of their own on the engine. Each stays as it is, and the pick
     * makes a new alias beside them.
     */
    @Test
    fun `setup's pick leaves an alias the user made or changed alone, and makes a new one`() = runTest {
        val own = listOf(
            alias("w", "Work", kathleen).copy(speed = 1.4f),
            alias("n", "Alba", alba).copy(effectId = "builtin:cave"),
            alias("p", "Kathleen", kathleen).copy(sentencePauseMs = 300),
            alias("r", "Alba 2", alba),
        )
        val dao = FakeAliasDao(own)
        val picked = fakeEngineAliases(dao, FakeDao(rows), works = downloaded, routed = setOf("r")).pick(rows[0])
        assertEquals("Alba 3" to alba, picked.name to picked.voiceId)
        assertTrue(picked.id !in own.map { it.id })
        assertEquals(own + picked, dao.getAll().first())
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
