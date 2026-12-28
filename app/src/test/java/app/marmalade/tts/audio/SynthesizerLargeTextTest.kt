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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
            InAppRequests(),
        )

        val result = synthesizer.speak("word ".repeat(200_000), "voice", 1f, emptyList(), null, 0)

        val error = result.exceptionOrNull()
        assertTrue("$error", error is SynthesizerException.SynthesisFailed)
        assertEquals("No space left on device", error?.message)
        assertFalse(Files.exists(textFile.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    private class RecordingContext(base: Context, private val cache: File, private val refuseStart: Boolean = false) :
        ContextWrapper(base) {
        val foregroundStarts = mutableListOf<android.content.Intent>()
        val starts = mutableListOf<android.content.Intent>()
        override fun getCacheDir(): File = cache
        override fun startForegroundService(service: android.content.Intent): android.content.ComponentName? {
            if (refuseStart) throw IllegalStateException("refused")
            foregroundStarts += service
            return null
        }
        override fun startService(service: android.content.Intent): android.content.ComponentName? {
            starts += service
            return null
        }
    }

    private fun synthesizer(context: Context) = Synthesizer(
        context,
        EngineRegistry(emptyList()),
        EngineResidency(releasers = emptyMap(), keepaliveMode = { KeepaliveMode.Smart }, clock = { 0L }),
        PreviewCompletions(),
        InAppRequests(),
    )

    /** Fa L11: the file holds the user's text; a refused start left it in the cache. */
    @Test
    fun `a refused start deletes the text file`() = runBlocking {
        val cache = tmp.newFolder()
        val context = RecordingContext(ApplicationProvider.getApplicationContext(), cache, refuseStart = true)

        val result = synthesizer(context).speak("word ".repeat(20_000), "voice", 1f, emptyList(), null, 0)

        assertTrue(result.exceptionOrNull() is SynthesizerException.SynthesisFailed)
        assertEquals(emptyList<String>(), cache.list()!!.toList())
    }

    /** B L2: a Stop while the large text was being written found no request, and the text then played. */
    @Test
    fun `a stop during the text file write sends nothing and leaves no file`() = runBlocking {
        val cache = tmp.newFolder()
        // A FIFO stands in for a slow write: writing blocks until something reads it.
        val fifo = File(tmp.root, "slow-write")
        assumeTrue(ProcessBuilder("mkfifo", fifo.absolutePath).start().waitFor() == 0)
        Files.createSymbolicLink(File(cache, "speak-1.txt").toPath(), fifo.toPath())
        val context = RecordingContext(ApplicationProvider.getApplicationContext(), cache)
        val synthesizer = synthesizer(context)

        val speak = async(Dispatchers.Default) {
            synthesizer.speak("word ".repeat(20_000), "voice", 1f, emptyList(), null, 0)
        }
        Thread.sleep(300) // the write is now blocked on the FIFO
        synthesizer.cancel()
        // Drain the FIFO so the write finishes.
        val reader = Thread { fifo.inputStream().use { it.readBytes() } }.apply { start() }
        val result = speak.await()
        reader.join(5_000)

        assertTrue("$result", result.isSuccess)
        assertTrue("nothing sent: ${context.foregroundStarts}", context.foregroundStarts.isEmpty())
        assertEquals(emptyList<String>(), cache.list()!!.toList())
    }
}
