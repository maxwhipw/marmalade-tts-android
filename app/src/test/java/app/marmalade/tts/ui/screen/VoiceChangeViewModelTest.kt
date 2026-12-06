package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceMove
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.util.MainDispatcherRule
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The voices-changed card's state (#170): shown from the record, cleared by OK, downloads through the installer. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceChangeViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val nicole = RetiredKokoro.voiceId("af_nicole")
    private val alba = PocketVoiceCatalog.voiceId("alba")

    private val reading = VoiceAlias(
        id = "id-reading",
        name = "Reading",
        engine = PocketVoiceCatalog.ENGINE,
        voiceId = alba,
        speed = 1f,
        effectPreset = "NONE",
        createdAt = 0L,
    )

    private class RecordingInstaller(filesDir: File) : EngineInstaller(
        filesDir = EngineFilesDir { filesDir },
        engineHandle = { },
        httpFetcher = { throw IOException("not used") },
    ) {
        /** Any install the card started: there must be none (#270). */
        val installs = mutableListOf<String>()
        override suspend fun install(
            engineName: String,
            language: String?,
            onProgress: (InstallState.Downloading) -> Unit,
        ): Result<Unit> {
            installs += engineName
            return Result.success(Unit)
        }
        override suspend fun installPack(
            packId: String,
            onProgress: (InstallState.Downloading) -> Unit,
        ): Result<Unit> {
            installs += "pack:$packId"
            return Result.success(Unit)
        }
    }

    private fun viewModel(settings: FakeSettings, installer: EngineInstaller) = VoiceChangeViewModel(
        settings = settings,
        aliasDao = FakeAliasDao(listOf(reading)),
        voiceDao = FakeDao(PocketVoiceCatalog.voices),
        installer = installer,
    )

    @Test
    fun `the card shows the record and OK clears it`() = runTest {
        val files = tempFolder.newFolder()
        File(files, "engines/${PocketVoiceCatalog.ENGINE}").mkdirs()
        val settings = FakeSettings(initialId = alba)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reading", nicole, alba)))
        val vm = viewModel(settings, RecordingInstaller(files))
        val ui = vm.ui.first { it != null }
        assertEquals(listOf("Alba"), ui?.notice?.lines?.map { it.voiceName })
        assertEquals(emptyList<VoiceChangeDownload>(), ui?.notice?.downloads)

        vm.dismiss()
        assertEquals(emptyList<RetiredVoiceMove>(), settings.voiceMoves.value)
        assertNull(vm.ui.first { it == null })
    }

    /** #359: whatever writes the record (a grace period's end included), 2.0.0 shows no card. */
    @Test
    fun `the card is shown nowhere in this release, though the record holds moves`() = runTest {
        assertFalse(VoiceChangeViewModel.SHOWN)
        val settings = FakeSettings(initialId = alba)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reading", nicole, alba)))
        val vm = viewModel(settings, RecordingInstaller(tempFolder.newFolder()))
        vm.ui.first { it != null }
        assertNull(vm.shown.value)
    }

    @Test
    fun `a missing engine is named, and nothing downloads from the card (#270)`() = runTest {
        val installer = RecordingInstaller(tempFolder.newFolder())
        val settings = FakeSettings(initialId = alba)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reading", nicole, alba)))
        val vm = viewModel(settings, installer)
        val ui = vm.ui.first { it != null }
        assertEquals(listOf(PocketVoiceCatalog.ENGINE), ui?.notice?.downloads?.map { it.engine })
        assertEquals(InstallState.NotInstalled, ui?.installStates?.get(PocketVoiceCatalog.ENGINE))
        // Named, never fetched: the Engines tab downloads it (#270).
        assertEquals(emptyList<String>(), installer.installs)
    }

    /**
     * #171: a record 1.3.x wrote with Kitten installed and no Pocket: the
     * voice was on Kitten's Rosie meanwhile and waits on Kathleen. (No fallback
     * is on another engine since #235; the card still reads such a record.)
     */
    @Test
    fun `a voice on a fallback is offered its intended engine, which the card watches`() = runTest {
        val files = tempFolder.newFolder()
        val rosie = RetiredKitten.voiceId("Rosie")
        val settings = FakeSettings(initialId = alba)
        settings.addRetiredVoiceMoves(
            listOf(RetiredVoiceMove("Reading", RetiredKokoro.voiceId("af_bella"), rosie, PocketVoiceCatalog.voiceId("kathleen"))),
        )
        val vm = VoiceChangeViewModel(
            settings = settings,
            aliasDao = FakeAliasDao(listOf(reading.copy(engine = RetiredKitten.ENGINE, voiceId = rosie))),
            voiceDao = FakeDao(PocketVoiceCatalog.voices),
            installer = RecordingInstaller(files),
        )

        val ui = vm.ui.first { it != null }!!
        assertEquals("Kathleen", ui.notice.lines.single().intendedVoiceName)
        assertEquals(listOf(PocketVoiceCatalog.ENGINE), ui.notice.downloads.map { it.engine })
        assertEquals(listOf(true), ui.notice.downloads.map { it.speaksMeanwhile })
        assertEquals(InstallState.NotInstalled, ui.installStates[PocketVoiceCatalog.ENGINE])
    }

    /**
     * #173: VITS installed without the pack a moved voice needs; the card names the pack, not the engine.
     * (Ukrainian: Chaowen, the case's pack until #264, is hidden with Chinese and never offered.)
     */
    @Test
    fun `a voice waiting on a missing pack is told of the pack`() = runTest {
        val files = tempFolder.newFolder()
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs").mkdirs()
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        // Skips while Ukrainian is hidden (#307): the card then neither names nor offers the pack.
        org.junit.Assume.assumeFalse(app.marmalade.tts.data.HiddenLanguages.hidesPack(pack.id))
        val lada = VitsVoiceCatalog.voiceId("${pack.id}#0")
        val settings = FakeSettings(initialId = alba)
        // A move from another engine onto Lada, which can't speak until her pack arrives (a move within VITS
        // asks for nothing: it stayed on its own engine).
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove("Reading", RetiredKokoro.voiceId("af_heart"), lada)))
        val installer = RecordingInstaller(files)
        val vm = VoiceChangeViewModel(
            settings = settings,
            aliasDao = FakeAliasDao(listOf(reading.copy(engine = VitsVoiceCatalog.ENGINE, voiceId = lada))),
            voiceDao = FakeDao(VitsVoiceCatalog.voices),
            installer = installer,
        )

        val ui = vm.ui.first { it != null }!!
        assertEquals(listOf(pack.id), ui.notice.downloads.map { it.key })
        assertEquals(listOf(pack.archive.sizeBytes), ui.notice.downloads.map { it.sizeBytes })
        assertEquals(listOf(false), ui.notice.downloads.map { it.speaksMeanwhile })
        assertNull(ui.notice.lines.single().intendedEngineName)
        assertEquals(InstallState.NotInstalled, ui.installStates[pack.id])

        assertEquals(emptyList<String>(), installer.installs)
    }

    /** #235: a 1.3.x default voice on Kitten moved to Kathleen; the card says Kitten left, not that a voice was removed. */
    @Test
    fun `a move off Kitten carries the engine reason`() = runTest {
        val files = tempFolder.newFolder()
        File(files, "engines/${PocketVoiceCatalog.ENGINE}").mkdirs()
        val kathleen = PocketVoiceCatalog.voiceId("kathleen")
        val settings = FakeSettings(initialId = kathleen)
        settings.addRetiredVoiceMoves(listOf(RetiredVoiceMove(null, RetiredKitten.voiceId("Bella"), kathleen)))
        val vm = viewModel(settings, RecordingInstaller(files))

        val ui = vm.ui.first { it != null }!!
        assertEquals(setOf(VoiceChangeReason.ENGINE), ui.notice.reasons)
        assertEquals(listOf("Kathleen"), ui.notice.lines.map { it.voiceName })
    }
}
