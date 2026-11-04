package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.util.MainDispatcherRule
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [EnginesViewModel] over the real installer and a temp `files/` dir.
 * Robolectric because the VM reads the system locales for its
 * recommendation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class EnginesViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `the pack count drops when the engine is uninstalled`() = runTest(timeout = 10.seconds) {
        val filesDir = tempFolder.newFolder("files")
        val pack = VoicePackCatalog.EN_JENNY_DIOCO_MEDIUM
        File(filesDir, "engines/${pack.engine}/packs/${pack.id}").apply {
            mkdirs()
            File(this, "model.onnx").writeBytes(ByteArray(1_100_000))
            File(this, "model.onnx.json").writeText("{}")
        }
        val installer = EngineInstaller(EngineFilesDir { filesDir }, { }, { throw java.io.IOException("not used") })
        val vm = EnginesViewModel(
            installer,
            FakeSettings(initialId = KittenDirectVoiceCatalog.DEFAULT_VOICE_ID),
            FakeDeviceProbe(),
            RuntimeEnvironment.getApplication(),
        )
        backgroundScope.launch { vm.packSummaries.collect {} }
        vm.refresh()
        vm.packSummaries.first { it[pack.engine]?.installedCount == 1 }

        vm.uninstall(pack.engine)
        vm.installStates.first { it[pack.engine] == InstallState.NotInstalled }

        assertEquals(
            "the card's pack count after the uninstall",
            0,
            vm.packSummaries.value[pack.engine]?.installedCount,
        )
    }
}
