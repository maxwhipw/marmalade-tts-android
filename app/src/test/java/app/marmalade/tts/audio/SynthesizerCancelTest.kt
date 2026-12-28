package app.marmalade.tts.audio

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.playback.NarratorHarness
import app.marmalade.tts.playback.Outcome
import app.marmalade.tts.service.EngineResidency
import app.marmalade.tts.service.KeepaliveMode
import app.marmalade.tts.service.MarmaladeSynthService
import app.marmalade.tts.service.PreviewCompletions
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #421: with two in-app requests in flight, a stop reaches the one of the screen it was pressed on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SynthesizerCancelTest {

    private val intents = mutableListOf<Intent>()
    private val sent = mutableListOf<Long>()
    private val stopped = mutableListOf<Long>()

    /** Of [stopped], those stopped to make way for a preview (#418). */
    private val madeWay = mutableListOf<Long>()

    private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun startForegroundService(service: Intent): ComponentName? {
            intents += service
            sent += service.getLongExtra(MarmaladeSynthService.EXTRA_REQUEST_ID, 0)
            return null
        }

        override fun startService(service: Intent): ComponentName? {
            assertEquals(MarmaladeSynthService.ACTION_STOP_REQUEST, service.action)
            stopped += service.getLongExtra(MarmaladeSynthService.EXTRA_REQUEST_ID, 0)
            if (service.getBooleanExtra(MarmaladeSynthService.EXTRA_FOR_NEW_SPEECH, false)) madeWay += stopped.last()
            return null
        }
    }

    private val completions = PreviewCompletions()
    private val requests = InAppRequests()

    /** A client of its own, as each ViewModel gets. */
    private fun client() = Synthesizer(
        context,
        EngineRegistry(emptyList()),
        EngineResidency(releasers = emptyMap(), keepaliveMode = { KeepaliveMode.Smart }, clock = { 0L }),
        completions,
        requests,
    )

    /** Runs [block] with a Speak read and an effect preview behind it in flight; both end after it. */
    private fun withReadAndPreview(block: suspend (speak: Synthesizer, editor: Synthesizer, read: Long, preview: Long) -> Unit) = runBlocking {
        val speak = client()
        val editor = client()
        val reading = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { speak.speak("a long read", "voice") }
        val previewing = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { editor.speak("a preview", "voice") }
        block(speak, editor, sent[0], sent[1])
        reading.cancelAndJoin()
        previewing.cancelAndJoin()
    }

    @Test
    fun `Stop on Speak stops the read, with a preview queued behind it and after that ended`() {
        withReadAndPreview { speak, _, read, _ ->
            speak.cancel()
            assertEquals(listOf(read), stopped)
        }
        sent.clear()
        stopped.clear()
        withReadAndPreview { speak, _, read, preview ->
            completions.post(preview, null)
            speak.cancel()
            assertEquals(listOf(read), stopped)
        }
    }

    @Test
    fun `stopping the preview leaves the read`() = withReadAndPreview { _, editor, _, preview ->
        editor.cancel()
        editor.cancel()
        assertEquals(listOf(preview), stopped)
        assertEquals("a plain stop", emptyList<Long>(), madeWay)
    }

    @Test
    fun `cancelAll stops both`() = withReadAndPreview { _, editor, read, preview ->
        editor.cancelAll()
        assertEquals(setOf(read, preview), stopped.toSet())
        assertEquals("they make way for new speech", stopped, madeWay)
    }

    /** Two screens, two clients, one Narrator behind them: one voice at a time, and Stop reaches the right one. */
    @Test
    fun `requests of two screens are never heard at once, and stopping the read leaves the preview`() = runTest {
        val narrator = NarratorHarness(this)
        val speak = client()
        val editor = client()
        backgroundScope.launch(Dispatchers.Unconfined) { speak.speak(NarratorHarness.paragraph(4), "voice") }
        backgroundScope.launch(Dispatchers.Unconfined) { editor.speak(NarratorHarness.paragraph(1, fill = 'b'), "voice") }
        val (read, preview) = intents.map { narrator.narrator.speakOneShot(MarmaladeSynthService().parseRequest(it)!!.request) }
        narrator.runUntil { narrator.firstHeard(read.id, 0) != null }
        narrator.run(2_000)

        speak.cancel()
        assertEquals(listOf(sent[0]), stopped)
        narrator.narrator.cancelOneShot(read.id)
        narrator.runUntil(what = "the preview played") { preview.outcome.isCompleted }

        assertEquals(Outcome.Stopped, read.outcome.getCompleted())
        assertEquals(Outcome.Played, preview.outcome.getCompleted())
        val audible = narrator.output.timeline.filter { it.audibleMs > 0 }
        assertTrue("two voices at once", audible.groupBy { it.atMs }.values.all { it.size == 1 })
        assertEquals(listOf(read.id, preview.id), audible.mapNotNull { it.tag?.sessionId }.distinct())
        narrator.checkInvariants()
        narrator.narrator.close()
    }

    @Test
    fun `a caller that goes away stops its own request, not the newest`() = runBlocking {
        val reading = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { client().speak("a long read", "voice") }
        val previewing = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { client().speak("a preview", "voice") }
        reading.cancelAndJoin()
        assertEquals(listOf(sent[0]), stopped)
        previewing.cancelAndJoin()
    }
}
