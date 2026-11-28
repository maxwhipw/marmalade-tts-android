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
        // Hindi too, while it is hidden (#264).
        for (language in listOf("en", "zh", "uk", "bg", "hi", null)) {
            assertEquals(language.toString(), PocketVoiceCatalog.ENGINE, FirstVoice.engineFor(language).name)
        }
    }

    @Test
    fun `it is needed only while no engine at all is installed`() {
        assertTrue(FirstVoice.needed { false })
        assertFalse(FirstVoice.needed { it == PocketVoiceCatalog.ENGINE })
        assertFalse(FirstVoice.needed { it == PocketLanguages.JAPANESE.engine })
        // A hidden language's engine isn't (#264: Pocket Hindi from a test build).
        assertTrue(FirstVoice.needed { it == PocketLanguages.HINDI.engine })
        // A VITS voice pack alone is a voice too.
        assertFalse(FirstVoice.needed { it == VoicePackCatalog.VITS_MARMALADE_ENGINE })
    }

    @Test
    fun `the Pocket engine for a language, never English in its place, nothing for a hidden one`() {
        assertEquals(PocketVoiceCatalog.ENGINE, FirstVoice.pocketEngineFor("eng")?.name)
        assertEquals(PocketLanguages.GERMAN.engine, FirstVoice.pocketEngineFor("de")?.name)
        assertEquals(PocketLanguages.PORTUGUESE.engine, FirstVoice.pocketEngineFor("por")?.name)
        assertEquals(null, FirstVoice.pocketEngineFor("hi"))
        assertEquals(null, FirstVoice.pocketEngineFor("zho"))
        assertEquals(null, FirstVoice.pocketEngineFor("ko"))
        assertEquals(null, FirstVoice.pocketEngineFor(null))
    }

    @Test
    fun `Pocket is needed while no Pocket engine is installed, whatever else is (#267)`() {
        assertTrue(FirstVoice.pocketNeeded { false })
        assertTrue(FirstVoice.pocketNeeded { it == VoicePackCatalog.VITS_MARMALADE_ENGINE })
        assertTrue(FirstVoice.pocketNeeded { it == PocketLanguages.HINDI.engine })
        assertFalse(FirstVoice.pocketNeeded { it == PocketVoiceCatalog.ENGINE })
        assertFalse(FirstVoice.pocketNeeded { it == PocketLanguages.JAPANESE.engine })
        assertFalse(FirstVoice.pocketNeeded { it == app.marmalade.tts.data.SmallPocket.ENGINE })
        assertTrue(FirstVoice.isPocket(app.marmalade.tts.data.SmallPocket.ENGINE))
        assertFalse(FirstVoice.isPocket(VoicePackCatalog.VITS_MARMALADE_ENGINE))
    }

    /**
     * #241: after an update from 1.3.x, a Pocket download from before v35 is
     * on disk but can't speak. The state flow starts at "its directory
     * exists" (Installed); the check verifies instead, so the first voice is
     * still offered.
     */
    @Test
    fun `a Pocket download that can't speak is no voice`() = kotlinx.coroutines.test.runTest {
        val files = tempFolder.newFolder()
        File(files, "engines/${PocketVoiceCatalog.ENGINE}").mkdirs()
        val installer = object : EngineInstaller(
            filesDir = EngineFilesDir { files },
            engineHandle = { },
            httpFetcher = { throw IOException("not used") },
        ) {
            override suspend fun verify(engineName: String): InstallState =
                if (engineName == PocketVoiceCatalog.ENGINE) InstallState.Outdated("v29", "v35", usable = false) else InstallState.NotInstalled
        }
        assertEquals(InstallState.Installed, installer.state(PocketVoiceCatalog.ENGINE).value)
        val usable = FirstVoice.usableEngines(installer)
        assertEquals(emptySet<String>(), usable)
        assertTrue(FirstVoice.needed { it in usable })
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
