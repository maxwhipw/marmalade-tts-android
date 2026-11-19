package app.marmalade.tts.install

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No built-in voice (#235): which engine the first-voice offer names, and when it's needed. */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstVoiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `the system language's Pocket is offered`() {
        assertEquals(PocketLanguages.GERMAN.engine, FirstVoice.engineFor("de").name)
        assertEquals(PocketLanguages.JAPANESE.engine, FirstVoice.engineFor("ja").name)
        assertEquals(PocketLanguages.PORTUGUESE.engine, FirstVoice.engineFor("pt-BR").name)
    }

    @Test
    fun `English, or a language no Pocket model speaks, gets English Pocket`() {
        for (language in listOf("en", "zh", "uk", "bg", null)) {
            assertEquals(language.toString(), PocketVoiceCatalog.ENGINE, FirstVoice.engineFor(language).name)
        }
    }

    @Test
    fun `it is needed only while no engine at all is installed`() {
        assertTrue(FirstVoice.needed { false })
        assertFalse(FirstVoice.needed { it == PocketVoiceCatalog.ENGINE })
        assertFalse(FirstVoice.needed { it == PocketLanguages.HINDI.engine })
        // The Chinese voice pack alone is a voice too.
        assertFalse(FirstVoice.needed { it == VoicePackCatalog.VITS_MARMALADE_ENGINE })
    }

    private class RecordingInstaller(filesDir: File) : EngineInstaller(
        filesDir = EngineFilesDir { filesDir },
        engineHandle = { },
        httpFetcher = { throw IOException("not used") },
    ) {
        val installs = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        override suspend fun install(
            engineName: String,
            language: String?,
            onProgress: (InstallState.Downloading) -> Unit,
        ): Result<Unit> {
            installs += engineName
            gate.await()
            return Result.success(Unit)
        }
    }

    @Test
    fun `a second tap while the first download is starting doesn't start another`() {
        val installer = RecordingInstaller(tempFolder.newFolder())
        val scope = TestScope(StandardTestDispatcher())
        val downloads = FirstVoiceDownloads(installer, scope)
        downloads.download(PocketVoiceCatalog.ENGINE)
        downloads.download(PocketVoiceCatalog.ENGINE)
        scope.runCurrent()
        assertEquals(listOf(PocketVoiceCatalog.ENGINE), installer.installs)
        installer.gate.complete(Unit)
        scope.runCurrent()
        // Finished: a new tap (a retry after a failure) starts again.
        downloads.download(PocketVoiceCatalog.ENGINE)
        scope.runCurrent()
        assertEquals(2, installer.installs.size)
    }
}
