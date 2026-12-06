package app.marmalade.tts.playback

import app.marmalade.tts.playback.NarratorHarness.Companion.paragraph
import app.marmalade.tts.playback.NarratorHarness.Companion.voice
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #369: keep-warm ("Engine stays loaded for the next 10 minutes") starts or
 * extends only when an on-device engine actually renders: once per start,
 * at its first chunk. A request with no voice, a render that fails before
 * any audio, a cloud voice and a voice preview's sample load nothing.
 */
class NarratorKeepaliveTest {

    private fun share(fill: Char = 'q') = OneShotRequest(
        text = paragraph(1, fill = fill),
        voice = OneShotVoice.LanguageAware(),
        origin = Origin.External,
    )

    private fun TestScope.harness() = NarratorHarness(this)

    private fun NarratorHarness.played(request: OneShotRequest = share()): Outcome {
        val handle = narrator.speakOneShot(request)
        runUntil { handle.outcome.isCompleted }
        return handle.outcome.getCompleted()
    }

    private fun NarratorHarness.done() {
        checkInvariants()
        narrator.close()
    }

    @Test
    fun `a share nothing can speak keeps nothing warm`() = runTest {
        val h = harness()
        h.oneShotVoices = { throw NoVoiceException() }
        assertTrue(h.played() is Outcome.Failed)
        assertEquals(0, h.keepaliveStarts)
        h.done()
    }

    @Test
    fun `a render that fails before any audio keeps nothing warm`() = runTest {
        val h = harness()
        h.engine.installed = false
        assertEquals(FailureKind.MODEL_MISSING, (h.played() as Outcome.Failed).kind)
        assertEquals(0, h.keepaliveStarts)
        h.done()
    }

    @Test
    fun `a cloud voice keeps no on-device engine warm`() = runTest {
        val h = harness()
        h.oneShotVoices = { voice(engine = NarratorHarness.CLOUD_ENGINE, cloud = true) }
        assertEquals(Outcome.Played, h.played())
        assertEquals(0, h.keepaliveStarts)
        h.done()
    }

    @Test
    fun `a voice preview's sample keeps nothing warm`() = runTest {
        val h = harness()
        h.oneShotVoices = { voice(sample = "voice-samples/pocket-tts-en-v2026_04/alba.opus") }
        assertEquals(Outcome.Played, h.played())
        assertEquals(0, h.keepaliveStarts)
        h.done()
    }

    @Test
    fun `an on-device share keeps warm once, when the engine's first audio arrives`() = runTest {
        val h = harness()
        h.narrator.speakOneShot(share())
        h.settle()
        assertEquals("not at the start, before the engine rendered", 0, h.keepaliveStarts)
        h.runUntil(what = "first chunk") { h.engine.renders.any { it.endMs >= 0 } }
        h.settle()
        assertEquals(1, h.keepaliveStarts)
        h.runUntil(what = "done") { h.state.oneShot == null }
        assertEquals("once per start, not per chunk", 1, h.keepaliveStarts)
        h.done()
    }

    @Test
    fun `each start of an article keeps warm again`() = runTest {
        val h = harness()
        h.open(List(2) { paragraph(2, fill = 'a' + it) })
        h.runUntil(what = "finished") { h.article.status == Status.Finished }
        assertEquals(1, h.keepaliveStarts)
        h.narrator.play()
        h.runUntil(what = "finished again") { h.article.status == Status.Finished }
        assertEquals(2, h.keepaliveStarts)
        h.done()
    }
}
