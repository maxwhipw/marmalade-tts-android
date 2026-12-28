package app.marmalade.tts.data.db

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasRepository
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.VoiceLatencySource
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.service.AliasNotices
import app.marmalade.tts.ui.screen.AliasFakeInstaller
import app.marmalade.tts.ui.screen.AliasViewModel
import app.marmalade.tts.ui.screen.FakeAppAliasMappingDao
import app.marmalade.tts.ui.screen.FakeDao
import app.marmalade.tts.ui.screen.FakeDeviceProbe
import app.marmalade.tts.ui.screen.FakeEffectDao
import app.marmalade.tts.ui.screen.FakeSettings
import app.marmalade.tts.ui.screen.RecordingPlayer
import app.marmalade.tts.ui.screen.fakeEngineAliases
import app.marmalade.tts.ui.screen.fakePrimaryAliases
import app.marmalade.tts.util.MainDispatcherRule
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Alias names are unique, and two writers can want one at the same moment:
 * the user's save, and the alias made for an engine that just finished
 * installing. Whoever is second must not delete the first (#445, 4-5),
 * against a real in-memory Room database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AliasNameClashTest {

    @get:Rule
    val main = MainDispatcherRule()

    private lateinit var db: MarmaladeDb
    private lateinit var aliases: VoiceAliasDao

    private val thorsten = PocketLanguages.GERMAN.voiceId("thorsten")
    private val german = VoiceMeta(
        id = thorsten, engine = PocketLanguages.GERMAN.engine, displayName = "Thorsten", languageCode = "de-DE",
        sampleRate = 24_000, gender = null, sortOrder = 0,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), MarmaladeDb::class.java)
            .allowMainThreadQueries()
            .build()
        aliases = db.voiceAliasDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun alias(id: String, name: String, voiceId: String = thorsten, speed: Float = 1f) = VoiceAlias(
        id = id, name = name, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = speed, effectPreset = "NONE", createdAt = 0L,
    )

    private suspend fun stored() = aliases.getAll().first().associate { it.id to it.name }

    /** The user's "Thorsten" lands after [EngineAliasRepository.ensure] read the names, before it writes. */
    @Test
    fun anEnginesOwnAlias_neverDeletesOneTheUserJustSaved() = runTest {
        val users = alias("user", "Thorsten", PocketVoiceCatalog.voiceId("alba"), speed = 1.4f)
        val repo = fakeEngineAliases(
            aliases, FakeDao(listOf(german)),
            languages = listOf(Locale.GERMANY),
            // Asked as the new alias is put together, between the read and the write.
            now = { runBlocking { aliases.upsert(users) }; 1L },
        )

        repo.ensure()

        assertEquals(users, aliases.findById("user"))
        assertEquals(setOf("Thorsten", "Thorsten 2"), stored().values.toSet())
    }

    /** The other way round: the editor's Save, whose list is from before the engine's alias. */
    @Test
    fun theUsersSave_neverDeletesTheEnginesAlias() = runTest {
        aliases.upsert(alias("auto", "Thorsten"))
        val stale = object : VoiceAliasDao by aliases {
            override fun getAll() = MutableStateFlow(emptyList<VoiceAlias>())
        }
        val vm = editor(stale)
        vm.openEditor()
        vm.pickVoice(german)
        vm.onEditorNameChange("Thorsten")
        vm.onEditorSpeedChange(1.4f)

        assertTrue(vm.save())

        val rows = db.voiceAliasDao().getAll().first { it.size == 2 }
        assertEquals("Thorsten", rows.single { it.id == "auto" }.name)
        assertEquals("Thorsten 2" to 1.4f, rows.single { it.id != "auto" }.let { it.name to it.speed })
    }

    private fun editor(dao: VoiceAliasDao): AliasViewModel {
        val settings = FakeSettings(initialId = thorsten)
        return AliasViewModel(
            aliasDao = dao,
            mappingDao = FakeAppAliasMappingDao(),
            primaryAliases = fakePrimaryAliases(settings, dao),
            voiceDao = FakeDao(listOf(german)),
            settings = settings,
            installer = AliasFakeInstaller(),
            voicePaths = VoicePathResolver { null },
            deviceProbe = FakeDeviceProbe(),
            latencySource = VoiceLatencySource { flowOf(emptyMap()) },
            effectDao = FakeEffectDao(),
            synthesizer = RecordingPlayer(),
            emptyVoiceCheck = EmptyVoiceCheck.NONE,
            engineAliasUpkeep = EngineAliasUpkeep.NONE,
            engineFiles = EngineFilesSignal(),
            aliasNotices = AliasNotices.NONE,
            savedState = SavedStateHandle(),
            io = main.dispatcher,
        )
    }

    @Test
    fun renamingOntoATakenName_keepsBoth() = runTest {
        aliases.upsert(alias("a", "Nova"))
        aliases.upsert(alias("b", "Alba"))

        aliases.upsert(alias("b", "Nova"))

        assertEquals(mapOf("a" to "Nova", "b" to "Nova 2"), stored())
    }

    @Test
    fun anEdit_keepsItsRowAndName_andALongNameMakesRoomForTheNumber() = runTest {
        aliases.upsert(alias("a", "Nova"))
        aliases.upsert(alias("a", "Nova", speed = 1.5f))
        assertEquals(mapOf("a" to "Nova"), stored())
        assertEquals(1.5f, aliases.findById("a")!!.speed, 0f)

        val long = "n".repeat(VoiceAlias.MAX_NAME_LENGTH)
        aliases.upsert(alias("l1", long))
        aliases.upsert(alias("l2", long))
        assertEquals("n".repeat(VoiceAlias.MAX_NAME_LENGTH - 2) + " 2", stored()["l2"])
    }
}
