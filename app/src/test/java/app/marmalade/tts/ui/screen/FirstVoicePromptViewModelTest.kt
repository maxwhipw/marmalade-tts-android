package app.marmalade.tts.ui.screen

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineFilesDir
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FirstVoiceDownloads
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.util.MainDispatcherRule
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The first-voice card (#235): shown with no engine installed, gone with one, one tap downloads. */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstVoicePromptViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val states = mutableMapOf<String, MutableStateFlow<InstallState>>()
    private fun stateOf(name: String) = states.getOrPut(name) { MutableStateFlow(InstallState.NotInstalled) }

    private class RecordingInstaller(filesDir: File) : EngineInstaller(
        filesDir = EngineFilesDir { filesDir },
        engineHandle = { },
        httpFetcher = { throw IOException("not used") },
    ) {
        val installs = mutableListOf<String>()
        override suspend fun install(
            engineName: String,
            language: String?,
            onProgress: (InstallState.Downloading) -> Unit,
        ): Result<Unit> {
            installs += engineName
            return Result.success(Unit)
        }
    }

    private fun viewModel(installer: RecordingInstaller, language: String?) = FirstVoicePromptViewModel(
        stateOf = ::stateOf,
        downloads = FirstVoiceDownloads(installer, TestScope(UnconfinedTestDispatcher())),
        systemLanguage = { language },
    )

    @Test
    fun `no engine installed shows the card for the system language's Pocket`() = runTest {
        val vm = viewModel(RecordingInstaller(tempFolder.newFolder()), "de")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.ui.collect {} }
        val ui = vm.ui.filterNotNull().first()
        assertEquals(PocketLanguages.GERMAN.engine, ui.engine.name)
        assertEquals(InstallState.NotInstalled, ui.state)
    }

    @Test
    fun `the card follows its download, then goes once the engine is installed`() = runTest {
        val vm = viewModel(RecordingInstaller(tempFolder.newFolder()), "en")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.ui.collect {} }
        val downloading = InstallState.Downloading(bytesFetched = 10, totalBytes = 100, currentFile = "bundle")
        stateOf(PocketVoiceCatalog.ENGINE).value = downloading
        assertEquals(downloading, vm.ui.filterNotNull().first { it.state is InstallState.Downloading }.state)
        stateOf(PocketVoiceCatalog.ENGINE).value = InstallState.Installed
        assertNull(vm.ui.first { it == null })
    }

    @Test
    fun `any installed engine hides it`() = runTest {
        stateOf(PocketLanguages.JAPANESE.engine).value = InstallState.Installed
        val vm = viewModel(RecordingInstaller(tempFolder.newFolder()), "en")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.ui.collect {} }
        assertNull(vm.ui.value)
    }

    @Test
    fun `one tap downloads the offered engine`() = runTest {
        val installer = RecordingInstaller(tempFolder.newFolder())
        val vm = viewModel(installer, "fr")
        vm.download()
        assertEquals(listOf(PocketLanguages.FRENCH.engine), installer.installs)
    }
}
