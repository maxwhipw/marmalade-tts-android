package app.marmalade.tts.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.NativeEngineHandle
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #446 5-3: "Keep engine loaded: Always" comes back at a process start for a
 * screen-reader user whose only voice is a kept Kitten or Kokoro one, which
 * is in no engine catalog. The production wiring, not [KeepaliveCoordinatorTest]'s fakes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeepaliveGraceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files: File = context.filesDir
    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")

    @After
    fun tearDown() {
        File(files, "engines").deleteRecursively()
        File(files, ScreenReaderGrace.STATE_FILE).delete()
    }

    /** A process start; [kept] null: start-up hasn't decided yet. */
    private fun start(kept: Set<String>?) {
        kept?.let { ScreenReaderGrace.write(files, it) }
        val settings = object : FakePreprocessSettings() {
            override val keepaliveMode: Flow<KeepaliveMode> = flowOf(KeepaliveMode.Persistent)
        }
        KeepaliveCoordinator(
            context,
            settings,
            EngineWarmup(EngineRegistry(emptyList())),
            EngineInstaller(
                { File(files, "engines") },
                object : NativeEngineHandle { override fun release(engineName: String) = Unit },
                { error("no downloads in this test") },
            ),
        ).onProcessStart()
    }

    private fun keepaliveStarted(waitMs: Long): android.content.Intent? {
        val until = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < until) {
            shadowOf(context as Application).peekNextStartedService()?.let { return it }
            Thread.sleep(20)
        }
        return null
    }

    @Test
    fun `Always comes back for a user whose only voice is a kept Kitten one`() {
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        start(kept = setOf(bella))
        assertNotNull(keepaliveStarted(5_000))
    }

    /** The first call never waits: where start-up fails before it decides, nothing would end the wait. */
    @Test
    fun `at the update's first start it comes back once start-up has kept a voice and asks again`() {
        File(files, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
        start(kept = null)
        assertNull(keepaliveStarted(500))
        ScreenReaderGrace.write(files, setOf(bella))
        assertNull("the first call is over", keepaliveStarted(1_500))
        start(kept = setOf(bella))
        assertNotNull(keepaliveStarted(5_000))
    }

    @Test
    fun `Always stays off with no voice at all`() {
        start(kept = emptySet())
        assertNull(keepaliveStarted(1_000))
    }
}
