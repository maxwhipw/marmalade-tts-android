package app.marmalade.tts.audio

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.service.EngineResidency
import app.marmalade.tts.service.KeepaliveMode
import app.marmalade.tts.service.PreviewCompletions
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #318: a text too long for an intent goes through a cache file; with storage full that write crashed the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SynthesizerLargeTextTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `a full disk fails the speak instead of throwing, and leaves no file`() = runBlocking {
        // /dev/full answers every write with ENOSPC, as a full disk does.
        val full = File("/dev/full")
        assumeTrue(full.exists())
        val cache = tmp.newFolder()
        val textFile = File(cache, "speak-1.txt")
        Files.createSymbolicLink(textFile.toPath(), full.toPath())
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getCacheDir(): File = cache
        }
        val synthesizer = Synthesizer(
            context,
            EngineRegistry(emptyList()),
            EngineResidency(releasers = emptyMap(), keepaliveMode = { KeepaliveMode.Smart }, clock = { 0L }),
            PreviewCompletions(),
        )

        val result = synthesizer.speak("word ".repeat(200_000), "voice", 1f, emptyList(), null, 0)

        val error = result.exceptionOrNull()
        assertTrue("$error", error is SynthesizerException.SynthesisFailed)
        assertEquals("No space left on device", error?.message)
        assertFalse(Files.exists(textFile.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
}
