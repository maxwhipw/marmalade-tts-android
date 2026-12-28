package app.marmalade.tts.playback

import app.marmalade.tts.playback.NarratorHarness.Companion.VITS_ENGINE
import app.marmalade.tts.playback.NarratorHarness.Companion.paragraph
import app.marmalade.tts.playback.NarratorHarness.Companion.voice
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §5.2 scenarios about sessions meeting each other and the outside world:
 * one-shots vs the article (9, 20), focus (8), failures (16), the host
 * (21) and the paused-notification time-out (§6 Q7).
 */
class NarratorSessionsTest {

    private fun article(n: Int = 3, sentences: Int = 2) = List(n) { paragraph(sentences, fill = 'a' + it) }

    private fun share(fill: Char = 'q', origin: Origin = Origin.External, paragraphs: Int = 1) = OneShotRequest(
        text = List(paragraphs) { paragraph(1, fill = fill + it) }.joinToString("\n\n"),
        voice = OneShotVoice.LanguageAware(),
        origin = origin,
    )

    private fun TestScope.harness(config: NarratorConfig = NarratorConfig()) = NarratorHarness(this, config)

    private fun NarratorHarness.done() {
        checkInvariants()
        narrator.close()
    }

    // -- 9: the P14 family -------------------------------------------------------------------

    @Test
    fun `9a - a share with nothing playing just plays`() = runTest {
        val h = harness()
        val handle = h.narrator.speakOneShot(share())
        h.runUntil { handle.outcome.isCompleted }
        assertEquals(Outcome.Played, handle.outcome.getCompleted())
        assertTrue(h.audibleMs(Track.Main) > 3_000)
        assertNull(h.state.oneShot)
        h.done()
    }

    @Test
    fun `9b - a share while the article plays interrupts it on its own track, then the article resumes from the interrupted chunk`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.heardStarts().any { it.second.sessionId == id && it.second.chunk == 1 } }
        h.run(1_000) // mid chunk 1 of segment 0
        val handle = h.narrator.speakOneShot(share())
        h.settle()
        assertEquals(Status.Paused(PausedBy.Interrupt), h.article.status)
        val t = h.now()
        h.runUntil { handle.outcome.isCompleted }
        val done = h.now()
        assertEquals(Outcome.Played, handle.outcome.getCompleted())
        assertTrue("share on its own track", h.audibleMs(Track.Interrupt) > 3_000)
        assertEquals("article silent meanwhile", 0.0, h.audibleMs(Track.Main, from = t + 10, to = done), 0.0)
        h.runUntil { h.firstHeard(id, 0, after = done) != null }
        val resumed = h.heardStarts().first { it.first >= done && it.second.sessionId == id }.second
        assertEquals("from the start of the interrupted chunk", 0 to 1, resumed.segment to resumed.chunk)
        assertTrue(h.firstHeard(id, 0, after = done)!! - done <= 20)
        assertEquals(Status.Playing, h.article.status)
        h.done()
    }

    @Test
    fun `9c - a share while the article is paused by the user replaces it, the article keeps its place`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.narrator.pause()
        h.settle()
        val handle = h.narrator.speakOneShot(share())
        h.runUntil { handle.outcome.isCompleted }
        assertEquals(Status.Idle, h.article.status)
        assertEquals(1, h.article.index)
        assertTrue(h.audibleMs(Track.Main) > 0)
        val t = h.now()
        h.narrator.play()
        h.runUntil { h.firstHeard(id, 1, after = t) != null }
        h.done()
    }

    @Test
    fun `9d - a share during a transient focus loss waits for the regain, then reads over the article`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        val handle = h.narrator.speakOneShot(share())
        h.run(3_000)
        assertFalse(handle.outcome.isCompleted)
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        assertEquals(0.0, h.audibleMs(Track.Interrupt), 0.0)
        h.narrator.onFocusChange(FocusChange.Gain)
        h.settle()
        assertEquals(Status.Paused(PausedBy.Interrupt), h.article.status)
        h.runUntil { handle.outcome.isCompleted }
        h.runUntil { h.article.status == Status.Playing }
        assertEquals(1, h.focus.requests)
        h.done()
    }

    // -- 20: queued one-shots ------------------------------------------------------------------

    @Test
    fun `20 - three queued one-shots play in order, gapless where the rate matches, rebuilt where not, one focus hold`() = runTest {
        val h = harness()
        h.oneShotVoices = { req -> if (req.text.startsWith("v")) voice(engine = VITS_ENGINE) else voice() }
        val a = h.narrator.speakOneShot(share('a'))
        val b = h.narrator.speakOneShot(share('b'))
        val c = h.narrator.speakOneShot(share('v'))
        h.runUntil { c.outcome.isCompleted }
        val ends = listOf(a, b, c).map { it.outcome.getCompleted() }
        assertEquals(listOf(Outcome.Played, Outcome.Played, Outcome.Played), ends)
        val ended = h.output.events.filter { it.second is OutputEvent.SessionEnded }.map { (it.second as OutputEvent.SessionEnded).sessionId }
        assertEquals(listOf(a.id, b.id, c.id), ended)
        val bStart = h.heardStarts().first { it.second.sessionId == b.id }.first
        val cStart = h.heardStarts().first { it.second.sessionId == c.id }.first
        assertEquals("a → b gapless", 0.0, h.gapsMs(Track.Main, to = bStart + 100), 0.0)
        assertEquals("track rebuilt once, at 22.05 kHz", listOf(22_050), h.output.rebuilds.map { it.second })
        assertTrue(h.output.rebuilds.single().first in bStart..cStart)
        assertEquals(1, h.focus.requests)
        h.done()
    }

    /** The article queued behind a one-shot on Main, then paused by the user, must not follow it. */
    @Test
    fun `9e - an article paused behind a one-shot stays silent when the one-shot ends`() = runTest {
        val h = harness()
        h.open(article(2), autoplay = false)
        val id = h.narrator.articleId()!!
        val handle = h.narrator.speakOneShot(share())
        h.narrator.playArticle()
        h.narrator.pauseArticle()
        h.settle()
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        h.runUntil { handle.outcome.isCompleted }
        h.run(5_000)
        assertEquals(Outcome.Played, handle.outcome.getCompleted())
        assertTrue("nothing of the paused article written", h.output.commands.none { (_, c) -> c is OutputCommand.Begin && c.sessionId == id })
        assertNull(h.firstHeard(id, 0))
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        // Play still starts it.
        h.narrator.playArticle()
        h.runUntil { h.firstHeard(id, 0) != null }
        h.done()
    }

    /** One-shots (an alias's or the Speak screen's EXTRA_SPEED) get system TTS's range, not the reader's. */
    @Test
    fun `a one-shot's speed is clamped to 0_25-4, not the reader's 0_5-3`() = runTest {
        val h = harness()
        h.oneShotVoices = { voice(aliasSpeed = 4f) }
        val fast = h.narrator.speakOneShot(share())
        val slow = h.narrator.speakOneShot(share(fill = 'r').copy(speed = 0.1f))
        val odd = h.narrator.speakOneShot(share(fill = 's').copy(speed = Float.NaN))
        h.runUntil(maxMs = 300_000) { odd.outcome.isCompleted }
        val tempos = h.output.commands.map { it.second }.filterIsInstance<OutputCommand.Begin>()
            .associate { it.sessionId to it.tempo }
        assertEquals(4f, tempos[fast.id])
        assertEquals(0.25f, tempos[slow.id])
        assertEquals(1f, tempos[odd.id])
        listOf(fast, slow, odd).forEach { assertEquals(Outcome.Played, it.outcome.getCompleted()) }
        h.done()
    }

    @Test
    fun `cancelling one queued one-shot leaves the others`() = runTest {
        val h = harness()
        val a = h.narrator.speakOneShot(share('a'))
        val b = h.narrator.speakOneShot(share('b'))
        val c = h.narrator.speakOneShot(share('c'))
        h.runUntil { h.heardStarts().any { it.second.sessionId == a.id } }
        h.narrator.cancelOneShot(b.id)
        h.runUntil { c.outcome.isCompleted }
        assertEquals(Outcome.Played, a.outcome.getCompleted())
        assertEquals(Outcome.Stopped, b.outcome.getCompleted())
        assertEquals(Outcome.Played, c.outcome.getCompleted())
        assertTrue(h.heardStarts().none { it.second.sessionId == b.id })
        h.done()
    }

    // -- 8: focus ------------------------------------------------------------------------------

    @Test
    fun `8a - a transient loss pauses, the regain resumes, one request for the hold`() = runTest {
        val h = harness()
        h.open(article(2))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.onFocusChange(FocusChange.LossTransientCanDuck)
        h.settle()
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        val t = h.now()
        h.run(2_000)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 10), 0.0)
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil { h.article.status == Status.Playing }
        h.runUntil { h.audibleMs(Track.Main, from = h.now() - 20) > 0 }
        assertEquals(1, h.focus.requests)
        assertTrue(h.state.focusHeld)
        h.done()
    }

    /** The GAIN for a hold that was abandoned never comes; the next hold must not wait for it. */
    @Test
    fun `8a2 - a stop during a transient loss, then play - audio is heard`() = runTest {
        val h = harness()
        h.open(article(2))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        h.narrator.stop()
        h.settle()
        assertFalse(h.state.focusHeld)
        val t = h.now()
        h.narrator.play()
        h.runUntil(what = "audio after the stop") { h.firstHeard(id, 0, after = t + 1) != null }
        assertEquals(Status.Playing, h.article.status)
        assertEquals(2, h.focus.requests)
        h.done()
    }

    @Test
    fun `8a3 - a one-shot that ends during a transient loss does not silence the next one`() = runTest {
        val h = harness()
        val first = h.narrator.speakOneShot(share())
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        h.narrator.cancelOneShot(first.id)
        h.settle()
        val t = h.now()
        val second = h.narrator.speakOneShot(share())
        h.runUntil(what = "the second one-shot heard") { h.heardStarts().any { it.first > t && it.second.sessionId == second.id } }
        h.runUntil { second.outcome.isCompleted }
        assertEquals(Outcome.Played, second.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `8b - a user pause survives a transient loss and regain`() = runTest {
        val h = harness()
        h.open(article(2))
        h.runUntil { h.article.status == Status.Playing }
        h.narrator.pause()
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.narrator.onFocusChange(FocusChange.Gain)
        h.run(1_000)
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        h.done()
    }

    /** #347 q18: Play while a call holds focus showed Playing with no sound. */
    @Test
    fun `8b2 - play during a transient loss stays paused, the regain plays it`() = runTest {
        val h = harness()
        h.open(article(2))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.pause()
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        h.narrator.play()
        h.settle()
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        val t = h.now()
        h.run(3_000)
        // The user's pause lands at the next slice.
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 10), 0.0)
        // A second tap changes nothing.
        h.narrator.togglePlayPause()
        h.settle()
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil { h.article.status == Status.Playing }
        h.runUntil(what = "audio after the regain") { h.audibleMs(Track.Main, from = h.now() - 20) > 0 }
        assertEquals(1, h.focus.requests)
        h.done()
    }

    @Test
    fun `8b3 - a transient loss before the first audio pauses the start, the regain plays it`() = runTest {
        val h = harness()
        h.open(article(2))
        val id = h.narrator.articleId()!!
        assertEquals(Status.Buffering, h.article.status)
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        h.run(3_000)
        assertNull(h.firstHeard(id, 0))
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil(what = "the first audio") { h.firstHeard(id, 0) != null }
        assertEquals(Status.Playing, h.article.status)
        h.done()
    }

    /** #347 q18: a call ringing makes Android delay the request; GAIN comes when it ends. */
    @Test
    fun `8b4 - play while a call holds focus waits paused, then plays on the gain`() = runTest {
        val h = harness()
        h.focus.grant = FocusGrant.Delayed
        h.open(article(2))
        val id = h.narrator.articleId()!!
        assertEquals(Status.Paused(PausedBy.Focus), h.article.status)
        assertTrue(h.state.focusHeld)
        h.run(5_000)
        assertNull(h.firstHeard(id, 0))
        // A share meanwhile waits too.
        val handle = h.narrator.speakOneShot(share())
        h.run(1_000)
        assertEquals(Status.Paused(PausedBy.Focus), h.state.oneShot?.status)
        assertEquals(0.0, h.audibleMs(Track.Interrupt), 0.0)
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil { handle.outcome.isCompleted }
        assertEquals(Outcome.Played, handle.outcome.getCompleted())
        h.runUntil(what = "the article after the share") { h.firstHeard(id, 0) != null }
        assertEquals(Status.Playing, h.article.status)
        assertEquals(1, h.focus.requests)
        h.done()
    }

    @Test
    fun `8b5 - a stop while focus is delayed abandons the request`() = runTest {
        val h = harness()
        h.focus.grant = FocusGrant.Delayed
        h.open(article(2))
        h.narrator.stop()
        h.settle()
        assertEquals(Status.Idle, h.article.status)
        assertFalse(h.state.focusHeld)
        assertEquals(1, h.focus.abandons)
        h.focus.grant = FocusGrant.Granted
        h.narrator.play()
        h.runUntil { h.article.status == Status.Playing }
        h.done()
    }

    @Test
    fun `8c - a permanent loss pauses and keeps the place, play re-requests focus`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.narrator.onFocusChange(FocusChange.Loss)
        h.settle()
        assertEquals(Status.Paused(PausedBy.FocusLoss), h.article.status)
        assertFalse(h.state.focusHeld)
        assertEquals(1, h.focus.abandons)
        assertEquals(1, h.article.index)
        h.run(10_000)
        h.narrator.play()
        h.runUntil { h.article.status == Status.Playing }
        assertEquals(2, h.focus.requests)
        assertEquals(1, h.article.index)
        h.done()
    }

    @Test
    fun `8d - focus denied at start fails the article and the one-shot`() = runTest {
        val h = harness()
        h.focus.grant = FocusGrant.Denied
        h.open(article(2))
        assertEquals(Status.Failed(FailureKind.FOCUS_DENIED), h.article.status)
        val handle = h.narrator.speakOneShot(share())
        h.settle()
        assertEquals(Outcome.Failed(FailureKind.FOCUS_DENIED, "audio focus denied"), handle.outcome.getCompleted())
        h.run(5_000)
        assertEquals(0, h.engine.renders.size)
        h.done()
    }

    /**
     * #309 L4: Play on an article paused by a permanent focus loss, while
     * focus is still denied (the call goes on), stops it, as any failure does. It used to leave its buffered audio
     * queued, its render running and its residency held, so the next Play
     * heard the rest of the old buffer before the block started again.
     */
    @Test
    fun `8e - play on a paused article while focus is denied drops its audio, the next play starts the block`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        // A call takes focus for good: the article pauses in place and lets focus go.
        h.narrator.onFocusChange(FocusChange.Loss)
        h.settle()
        assertEquals(Status.Paused(PausedBy.FocusLoss), h.article.status)
        h.focus.grant = FocusGrant.Denied
        h.narrator.playArticle()
        h.settle()
        assertEquals(Status.Failed(FailureKind.FOCUS_DENIED), h.article.status)
        val deniedAt = h.now()
        assertTrue(
            "the denied article's audio was left queued",
            h.output.commands.any { (t, c) -> t >= deniedAt && c is OutputCommand.Flush && c.sessionId == id },
        )
        assertTrue("the denied article still holds its engine", h.residency.held.isEmpty())

        h.run(5_000)
        h.focus.grant = FocusGrant.Granted
        h.narrator.playArticle()
        val playAt = h.now()
        h.runUntil { h.firstHeard(id, 1, after = playAt) != null }
        val epoch = h.narrator.articleEpoch()!!
        val heard = h.heardStarts().filter { it.first >= playAt && it.second.sessionId == id }
        assertTrue("old audio played after Play: $heard", heard.all { it.second.epoch == epoch })
        assertEquals("Play didn't restart the block", ChunkTag(id, epoch, 1, 0), heard.first().second)
        h.done()
    }

    @Test
    fun `a permanent loss stops one-shots`() = runTest {
        val h = harness()
        val handle = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.onFocusChange(FocusChange.Loss)
        h.settle()
        assertEquals(Outcome.Stopped, handle.outcome.getCompleted())
        h.done()
    }

    // -- 16: failures --------------------------------------------------------------------------

    @Test
    fun `16a - a render failure at block 3 fails once, nothing after it renders, play clears it`() = runTest {
        val h = harness()
        val segs = article(5)
        var broken = true
        h.engine.failWhen = { if (broken && it == segs[2]) RuntimeException("boom") else null }
        val statuses = ArrayList<Status>()
        h.open(segs)
        h.runUntil(what = "failed") {
            h.article.status.let { if (statuses.lastOrNull() != it) statuses += it; it is Status.Failed }
        }
        h.run(10_000)
        assertEquals(1, statuses.count { it is Status.Failed })
        assertTrue(h.engine.rendersOf(segs[3]).isEmpty())
        assertTrue(h.engine.rendersOf(segs[4]).isEmpty())
        assertNull("the reader shows article errors; no notice", h.state.notice)
        broken = false
        h.narrator.play()
        h.runUntil(what = "finished") { h.article.status == Status.Finished }
        h.done()
    }

    @Test
    fun `16b - an external one-shot failure posts a notice, an in-app one does not`() = runTest {
        val h = harness()
        h.engine.installed = false
        val inApp = h.narrator.speakOneShot(share(origin = Origin.InApp))
        h.runUntil { inApp.outcome.isCompleted }
        assertEquals(FailureKind.MODEL_MISSING, (inApp.outcome.getCompleted() as Outcome.Failed).kind)
        assertNull(h.state.notice)
        val external = h.narrator.speakOneShot(share(origin = Origin.External))
        h.runUntil { external.outcome.isCompleted }
        assertEquals(ErrorNotice(external.id, FailureKind.MODEL_MISSING, NarratorHarness.ENGINE), h.state.notice)
        h.done()
    }

    /** #368: nothing can speak (the resolver says no voice): a missing engine, and the notice names none. */
    @Test
    fun `16b0 - a share nothing can speak fails as a missing engine naming no engine`() = runTest {
        val h = harness()
        h.oneShotVoices = { throw NoVoiceException() }
        val external = h.narrator.speakOneShot(share(origin = Origin.External))
        h.runUntil { external.outcome.isCompleted }

        assertEquals(FailureKind.MODEL_MISSING, (external.outcome.getCompleted() as Outcome.Failed).kind)
        assertEquals(ErrorNotice(external.id, FailureKind.MODEL_MISSING, engine = null), h.state.notice)
        assertEquals(0, h.engine.renders.size)
        h.done()
    }

    /** #295: a text with nothing for the voice to say is no error, but a voice that isn't downloaded still is. */
    @Test
    fun `16b1 - text with nothing to say still fails on an engine that is not installed`() = runTest {
        val h = harness()
        val silent = share().copy(text = "😭")
        val fine = h.narrator.speakOneShot(silent)
        h.runUntil { fine.outcome.isCompleted }
        assertFalse(fine.outcome.getCompleted() is Outcome.Failed)
        h.engine.installed = false
        val missing = h.narrator.speakOneShot(silent)
        h.runUntil { missing.outcome.isCompleted }
        assertEquals(FailureKind.MODEL_MISSING, (missing.outcome.getCompleted() as Outcome.Failed).kind)
        h.done()
    }

    /** The notice lives in the Narrator, not the service: once shown it must not come back. */
    @Test
    fun `16b2 - a shown notice is cleared, a stale acknowledgement changes nothing`() = runTest {
        val h = harness()
        h.engine.installed = false
        val first = h.narrator.speakOneShot(share())
        h.runUntil { first.outcome.isCompleted }
        h.narrator.onNoticeShown(first.id + 99)
        h.settle()
        assertEquals(first.id, h.state.notice?.oneShotId)
        h.narrator.onNoticeShown(first.id)
        h.settle()
        assertNull(h.state.notice)
        h.done()
    }

    @Test
    fun `16b3 - starting a session clears an unshown notice`() = runTest {
        val h = harness()
        h.engine.installed = false
        val shot = h.narrator.speakOneShot(share())
        h.runUntil { shot.outcome.isCompleted }
        assertEquals(shot.id, h.state.notice?.oneShotId)
        h.engine.installed = true
        h.open(article(1))
        assertNull(h.state.notice)
        h.done()
    }

    /** A track the device refused or the OS parked: the session fails like a render failure. */
    @Test
    fun `16c - a failed track fails its session once, a stale report changes nothing`() = runTest {
        val h = harness()
        h.open(article(3))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        val epoch = h.narrator.articleEpoch()!!
        h.output.inject(OutputEvent.TrackFailed(Track.Main, id, epoch - 1, "stale"))
        h.settle()
        assertEquals(Status.Playing, h.article.status)
        h.output.inject(OutputEvent.TrackFailed(Track.Main, id, epoch, "parked"))
        h.settle()
        assertEquals(Status.Failed(FailureKind.FAILED), h.article.status)
        val t = h.now()
        h.run(3_000)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 10), 0.0)

        val shot = h.narrator.speakOneShot(share(origin = Origin.External))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        // A one-shot's first (and only) start is its epoch 1.
        h.output.inject(OutputEvent.TrackFailed(Track.Main, shot.id, 1, "parked"))
        h.runUntil { shot.outcome.isCompleted }
        assertEquals(FailureKind.FAILED, (shot.outcome.getCompleted() as Outcome.Failed).kind)
        assertEquals(ErrorNotice(shot.id, FailureKind.FAILED, NarratorHarness.ENGINE), h.state.notice)
        h.done()
    }

    @Test
    fun `16d - a flush that rewrites another session on the track - its stale end report is ignored`() = runTest {
        // A one-shot plays on Main with the article queued behind it. The
        // article jumps: the track is flushed and the one-shot rewritten from
        // its heard chunk. A SessionEnded the writer sent just before the
        // Flush applied must not end the rewritten one-shot early.
        val h = harness()
        h.open(article(3), autoplay = false)
        val shot = h.narrator.speakOneShot(share(origin = Origin.External))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle()
        val id = h.narrator.articleId()!!
        h.runUntil(what = "the article written behind the one-shot") {
            h.output.commands.any { (_, c) -> c is OutputCommand.Begin && c.sessionId == id }
        }
        assertTrue("the one-shot still on air", !shot.outcome.isCompleted)
        h.narrator.next()
        h.settle()
        assertTrue("the track was flushed", h.output.commands.any { (_, c) -> c is OutputCommand.Flush && c.sessionId == id })
        h.output.inject(OutputEvent.SessionEnded(Track.Main, shot.id, 1))
        h.settle()
        assertFalse("ended by a report from before the flush", shot.outcome.isCompleted)
        h.runUntil { shot.outcome.isCompleted }
        assertEquals(Outcome.Played, shot.outcome.getCompleted())
        h.done()
    }

    // -- 21: the host --------------------------------------------------------------------------

    @Test
    fun `21a - a late host - renders at once, audio only once foreground`() = runTest {
        val h = harness()
        h.foreground = false
        h.open(article(2))
        h.run(3_000)
        assertTrue("rendering started", h.engine.renders.isNotEmpty())
        assertEquals(0.0, h.audibleMs(Track.Main), 0.0)
        h.foreground = true
        h.narrator.onHostChanged(true)
        val t = h.now()
        h.runUntil { h.article.status == Status.Playing }
        assertTrue(h.now() - t <= 20)
        h.done()
    }

    @Test
    fun `21b - a host that never becomes foreground fails the session`() = runTest {
        val h = harness()
        h.foreground = false
        h.open(article(2))
        val handle = h.narrator.speakOneShot(share())
        h.run(7_000)
        assertEquals(Status.Failed(FailureKind.HOST_REFUSED), h.article.status)
        h.done()
        assertTrue(handle.outcome.isCompleted)
    }

    @Test
    fun `21c - a host demoted mid-play stops everything`() = runTest {
        val h = harness()
        h.open(article(2))
        h.runUntil { h.article.status == Status.Playing }
        h.foreground = false
        h.narrator.onHostChanged(false)
        h.settle()
        val t = h.now()
        h.run(3_000)
        assertEquals(Status.Idle, h.article.status)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 10), 0.0)
        h.done()
    }

    // -- §6 Q7: the paused notification clears after 30 min ---------------------------------------

    /** #347 q19 (Max, 2026-12-05): the article's text goes with it. */
    @Test
    fun `Q7 - an article paused for 30 minutes is stopped and forgotten, reopening starts it afresh`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.narrator.pause()
        h.run(29 * 60_000L)
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        h.run(60_000L + 10)
        assertNull(h.state.article)
        assertNull(h.narrator.articleId())
        assertFalse(h.state.focusHeld)
        assertTrue(h.residency.held.isEmpty())
        h.checkInvariants()
        h.open(article(4))
        val again = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(again, 0) != null }
        h.done()
    }

    @Test
    fun `Q7c - a stopped article keeps its place for 30 minutes, then is forgotten`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.narrator.stop()
        h.run(29 * 60_000L)
        assertEquals(Status.Idle, h.article.status)
        assertEquals(1, h.article.index)
        h.run(60_000L + 10)
        assertNull(h.state.article)
        h.done()
    }

    @Test
    fun `Q7d - a finished article is forgotten 30 minutes after its end`() = runTest {
        val h = harness()
        h.open(article(1))
        h.runUntil { h.article.status == Status.Finished }
        h.run(29 * 60_000L)
        assertEquals(Status.Finished, h.article.status)
        h.run(60_000L + 10)
        assertNull(h.state.article)
        h.done()
    }

    @Test
    fun `Q7e - reading again within the 30 minutes restarts the count`() = runTest {
        val h = harness()
        h.open(article(4, sentences = 12))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.stop()
        h.run(20 * 60_000L)
        h.narrator.play()
        h.runUntil { h.article.status == Status.Playing }
        h.narrator.pause()
        h.run(11 * 60_000L)
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        h.run(19 * 60_000L + 10)
        assertNull(h.state.article)
        h.done()
    }

    /** Fa M11: the one-shot's time-out must not set the article it interrupted speaking again. */
    @Test
    fun `Q7b - a share paused over the article for 30 minutes stops both, the article stays silent`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        val handle = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.pause()
        h.settle()
        assertEquals(Status.Paused(PausedBy.User), h.state.oneShot?.status)
        h.run(30 * 60_000L + 10)
        assertEquals(Outcome.Stopped, handle.outcome.getCompleted())
        val t = h.now()
        h.run(10_000L)
        assertEquals(Status.Idle, h.article.status)
        assertEquals("article silent after the time-out", 0.0, h.audibleMs(Track.Main, from = t), 0.0)
        assertFalse(h.state.focusHeld)
        h.checkInvariants()
        h.narrator.play()
        h.runUntil { h.heardStarts().any { it.first > t && it.second.sessionId == id } }
        h.done()
    }

    /** #417: nor may a share waiting behind it, or an article waiting behind that. */
    @Test
    fun `Q7f - a share paused for 30 minutes stops the share queued behind it too`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        val first = h.narrator.speakOneShot(share(paragraphs = 3))
        val second = h.narrator.speakOneShot(share(fill = 'u'))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.pause()
        h.settle()
        val t = h.now()
        h.run(31 * 60_000L)
        assertEquals(0.0, h.audibleMs(Track.Interrupt, from = t + 50) + h.audibleMs(Track.Main, from = t + 50), 0.0)
        assertEquals(Outcome.Stopped, first.outcome.getCompleted())
        assertEquals(Outcome.Stopped, second.outcome.getCompleted())
        assertNull(h.state.oneShot)
        assertEquals(Status.Idle, h.article.status)
        assertFalse(h.state.focusHeld)
        h.done()
    }

    @Test
    fun `Q7g - an article waiting behind a paused share stays silent when the share times out`() = runTest {
        val h = harness()
        h.open(article(4), autoplay = false)
        val shot = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle()
        h.narrator.pause()
        h.settle()
        val t = h.now()
        h.run(29 * 60_000L)
        assertEquals("it waits", Status.Buffering, h.article.status)
        h.run(2 * 60_000L)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 50), 0.0)
        assertEquals(Outcome.Stopped, shot.outcome.getCompleted())
        assertEquals(Status.Idle, h.article.status)
        h.done()
    }

    /** #444 3-11: the 30 minutes' `delay` stands still while the phone sleeps. */
    @Test
    fun `Q7h - an article paused through 31 minutes of sleep is forgotten when the screen comes on`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.narrator.pause()
        h.settle()
        h.sleptMs += 29 * 60_000L
        h.narrator.onScreenOn()
        h.settle()
        assertEquals("not yet", Status.Paused(PausedBy.User), h.article.status)
        h.sleptMs += 2 * 60_000L
        h.narrator.onScreenOn()
        h.settle()
        assertNull(h.state.article)
        assertFalse(h.state.focusHeld)
        h.done()
    }

    @Test
    fun `Q7i - the screen coming on during a long read ends nothing`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.pause()
        h.settle()
        h.narrator.play()
        h.settle()
        h.sleptMs += 31 * 60_000L
        h.narrator.onScreenOn()
        h.settle()
        assertEquals(Status.Playing, h.article.status)
        h.done()
    }

    /** The pause is the heard share's, not the older one's under it (#476), so the time-out is for all of them. */
    @Test
    fun `Q7j - a share paused over an older one stops both when it times out`() = runTest {
        val h = harness(NarratorConfig(pausedTimeoutMs = 5_000))
        h.open(article(4), autoplay = false)
        val old = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle() // waits behind the share
        val new = h.narrator.speakOneShot(share(fill = 'u', paragraphs = 4)) // so it reads over the article
        h.runUntil { h.firstHeard(new.id, 0) != null }
        h.narrator.pause()
        h.settle()
        val t = h.now()
        h.run(5_100)
        assertEquals(Outcome.Stopped, new.outcome.getCompleted())
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        h.run(5_000)
        assertEquals(0.0, h.audibleMs(Track.Interrupt, from = t + 20) + h.audibleMs(Track.Main, from = t + 20), 0.0)
        h.done()
    }

    @Test
    fun `Q7k - an article asked to play under a share stays silent when that share, paused, times out`() = runTest {
        val h = harness()
        h.open(article(4))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        val shot = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.pauseArticle()
        h.narrator.playArticle() // Playing, but silent until the share is done
        h.narrator.pause()
        h.settle()
        val t = h.now()
        h.run(31 * 60_000L)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 50), 0.0)
        assertEquals(Outcome.Stopped, shot.outcome.getCompleted())
        assertEquals(Status.Idle, h.article.status)
        h.done()
    }

    // -- 22: new speech behind a one-shot the user paused (#418) ---------------------------------

    /** A share, heard and then paused by the user; [over] an article that was playing. */
    private fun NarratorHarness.pausedShare(over: Boolean = false): OneShotHandle {
        if (over) {
            open(article(3))
            runUntil { article.status == Status.Playing }
        }
        val shot = narrator.speakOneShot(share(paragraphs = 3))
        runUntil { state.oneShot?.status == Status.Playing }
        narrator.pause()
        settle()
        assertEquals(Status.Paused(PausedBy.User), state.oneShot?.status)
        return shot
    }

    @Test
    fun `22a - new speech plays at once instead of a share the user paused, which ends as stopped`() = runTest {
        for (origin in Origin.entries) { // Speak, a preview; another share
            val h = harness()
            val old = h.pausedShare()
            val t = h.now()
            val new = h.narrator.speakOneShot(share(fill = 'u', origin = origin))
            h.settle()
            assertEquals(Outcome.Stopped, old.outcome.getCompleted())
            h.runUntil(maxMs = 5_000, what = "the new speech is heard") { h.firstHeard(new.id, 0) != null }
            h.runUntil { new.outcome.isCompleted }
            assertEquals(Outcome.Played, new.outcome.getCompleted())
            assertTrue(h.heardStarts().none { it.first > t && it.second.sessionId == old.id })
            assertNull(h.state.oneShot)
            h.done()
        }
    }

    @Test
    fun `22b - new speech plays at once over the article a paused share had interrupted, which then resumes`() = runTest {
        val h = harness()
        val old = h.pausedShare(over = true)
        val new = h.narrator.speakOneShot(share(fill = 'u'))
        h.settle()
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        assertEquals(Status.Paused(PausedBy.Interrupt), h.article.status)
        val t = h.now()
        h.runUntil(maxMs = 5_000, what = "the new speech is heard") { h.firstHeard(new.id, 0) != null }
        h.runUntil { new.outcome.isCompleted }
        assertEquals("article silent meanwhile", 0.0, h.audibleMs(Track.Main, from = t, to = h.now()), 0.0)
        h.runUntil { h.article.status == Status.Playing }
        h.done()
    }

    /** The one waiting behind the paused share would otherwise be what starts. */
    @Test
    fun `22c - a share queued behind the paused one stops with it`() = runTest {
        val h = harness()
        val old = h.narrator.speakOneShot(share(paragraphs = 3))
        val queued = h.narrator.speakOneShot(share(fill = 's'))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.pause()
        val new = h.narrator.speakOneShot(share(fill = 'u'))
        h.runUntil(maxMs = 5_000, what = "the new speech is heard") { h.firstHeard(new.id, 0) != null }
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        assertEquals(Outcome.Stopped, queued.outcome.getCompleted())
        h.runUntil { new.outcome.isCompleted }
        h.done()
    }

    @Test
    fun `22d - Play on an article plays it at once instead of a share the user paused`() = runTest {
        val ways = mapOf<String, NarratorHarness.() -> Unit>(
            "play" to { narrator.playArticle() },
            "tap a block" to { narrator.jumpTo(1, play = true) },
            "next" to { narrator.next() },
            "previous" to { narrator.previous() },
        )
        for ((way, start) in ways) {
            val h = harness()
            h.open(article(3), autoplay = false)
            val id = h.narrator.articleId()!!
            val old = h.pausedShare()
            h.start()
            h.runUntil(maxMs = 5_000, what = "the article is heard after $way") {
                h.heardStarts().any { it.second.sessionId == id }
            }
            assertEquals(way, Outcome.Stopped, old.outcome.getCompleted())
            assertEquals(Status.Playing, h.article.status)
            h.done()
        }
    }

    @Test
    fun `22e - an article opened to play is heard at once instead of a share the user paused`() = runTest {
        val h = harness()
        val old = h.pausedShare()
        h.open(article(2))
        val id = h.narrator.articleId()!!
        h.runUntil(maxMs = 5_000, what = "the article is heard") { h.firstHeard(id, 0) != null }
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `22f - Play on the article a paused share had interrupted resumes it at once`() = runTest {
        val h = harness()
        val old = h.pausedShare(over = true)
        val id = h.narrator.articleId()!!
        val t = h.now()
        h.narrator.playArticle()
        h.runUntil(maxMs = 5_000, what = "the article is heard") { h.heardStarts().any { it.first > t && it.second.sessionId == id } }
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        h.done()
    }

    /** The reader shows such an article as playing, so its Next and Previous mean "read on from there". */
    @Test
    fun `22n - Next or Previous on the article a paused share had interrupted is heard at once`() = runTest {
        for (next in listOf(true, false)) {
            val h = harness()
            val old = h.pausedShare(over = true)
            val id = h.narrator.articleId()!!
            val t = h.now()
            if (next) h.narrator.next() else h.narrator.previous()
            h.runUntil(maxMs = 5_000, what = "the article is heard, next=$next") {
                h.firstHeard(id, if (next) 1 else 0, after = t + 1) != null
            }
            assertEquals(Outcome.Stopped, old.outcome.getCompleted())
            h.done()
        }
    }

    /** A preview first stops what the app reads: the share behind a paused read mustn't start then. */
    @Test
    fun `22o - a preview's stop of a paused read lets nothing else start before the preview`() = runTest {
        val h = harness()
        val read = h.narrator.speakOneShot(share(origin = Origin.InApp, paragraphs = 3))
        val queued = h.narrator.speakOneShot(share(fill = 's'))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.pause()
        h.narrator.cancelOneShot(read.id, forNewSpeech = true)
        h.run(500)
        val preview = h.narrator.speakOneShot(share(fill = 'u', origin = Origin.InApp))
        h.runUntil(maxMs = 5_000, what = "the preview is heard") { h.firstHeard(preview.id, 0) != null }
        assertEquals(Outcome.Stopped, queued.outcome.getCompleted())
        assertNull(h.firstHeard(queued.id, 0))
        h.runUntil { preview.outcome.isCompleted }
        h.done()
    }

    @Test
    fun `22p - a preview's stop of a playing read leaves the share behind it`() = runTest {
        val h = harness()
        val read = h.narrator.speakOneShot(share(origin = Origin.InApp, paragraphs = 3))
        val queued = h.narrator.speakOneShot(share(fill = 's'))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.cancelOneShot(read.id, forNewSpeech = true)
        h.runUntil { queued.outcome.isCompleted }
        assertEquals(Outcome.Stopped, read.outcome.getCompleted())
        assertEquals(Outcome.Played, queued.outcome.getCompleted())
        h.done()
    }

    /** Already asked to play while the share was playing: its button shows Pause, a block tap means now. */
    @Test
    fun `22g - a tap on a block of an article waiting behind a paused share is heard at once`() = runTest {
        val h = harness()
        h.open(article(3), autoplay = false)
        val id = h.narrator.articleId()!!
        val old = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle()
        h.narrator.pause()
        h.narrator.jumpTo(2, play = true)
        h.runUntil(maxMs = 5_000, what = "the block is heard") { h.firstHeard(id, 2) != null }
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `22h - opening, seeking or stepping an article without playing it leaves a paused share alone`() = runTest {
        val h = harness()
        val old = h.pausedShare(over = true)
        h.narrator.pauseArticle()
        h.narrator.jumpTo(1, play = false)
        h.narrator.next() // keeps the article's pause
        h.narrator.previous()
        h.open(article(2), autoplay = false, key = "other")
        assertFalse(old.outcome.isCompleted)
        assertEquals(Status.Paused(PausedBy.User), h.state.oneShot?.status)
        h.narrator.play()
        h.runUntil { old.outcome.isCompleted }
        assertEquals(Outcome.Played, old.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `22i - a share that is playing keeps its place in front of new speech and of an article`() = runTest {
        val h = harness()
        h.open(article(1), autoplay = false)
        val id = h.narrator.articleId()!!
        val first = h.narrator.speakOneShot(share(paragraphs = 2))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        val second = h.narrator.speakOneShot(share(fill = 'u'))
        h.narrator.playArticle()
        h.runUntil { h.firstHeard(id, 0) != null }
        assertEquals(Outcome.Played, first.outcome.getCompleted())
        assertEquals(Outcome.Played, second.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `22m - new speech replaces the paused share that was heard, and an older one under it`() = runTest {
        val h = harness()
        h.open(article(1), autoplay = false)
        val old = h.narrator.speakOneShot(share(paragraphs = 3))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle()
        val heard = h.narrator.speakOneShot(share(fill = 'u', paragraphs = 3)) // over the waiting article
        h.runUntil { h.firstHeard(heard.id, 0) != null }
        h.narrator.pause() // the one heard (#476)
        val new = h.narrator.speakOneShot(share(fill = 'x'))
        h.runUntil { new.outcome.isCompleted }
        assertEquals(Outcome.Stopped, heard.outcome.getCompleted())
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        assertEquals(Outcome.Played, new.outcome.getCompleted())
        h.done()
    }

    /** A call is not the user's pause: the share carries on after it, the new speech after that. */
    @Test
    fun `22j - new speech during a call waits behind the share the call paused`() = runTest {
        val h = harness()
        val old = h.narrator.speakOneShot(share(paragraphs = 2))
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        val new = h.narrator.speakOneShot(share(fill = 'u'))
        h.run(3_000)
        assertFalse(old.outcome.isCompleted)
        assertNull(h.firstHeard(new.id, 0))
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil { new.outcome.isCompleted }
        assertEquals(Outcome.Played, old.outcome.getCompleted())
        assertEquals(Outcome.Played, new.outcome.getCompleted())
        h.done()
    }

    @Test
    fun `22k - new speech during a call replaces a share the user had paused, and plays after the call`() = runTest {
        val h = harness()
        val old = h.pausedShare()
        h.narrator.onFocusChange(FocusChange.LossTransient)
        val new = h.narrator.speakOneShot(share(fill = 'u'))
        h.run(3_000)
        assertEquals(Outcome.Stopped, old.outcome.getCompleted())
        assertNull(h.firstHeard(new.id, 0))
        h.narrator.onFocusChange(FocusChange.Gain)
        h.runUntil(maxMs = 5_000, what = "heard after the call") { h.firstHeard(new.id, 0) != null }
        assertEquals(1, h.focus.requests)
        h.runUntil { new.outcome.isCompleted }
        h.done()
    }

    /** Text with nothing in it starts no speech, so it stops none. */
    @Test
    fun `22l - blank text leaves a paused share alone`() = runTest {
        val h = harness()
        val old = h.pausedShare()
        h.narrator.speakOneShot(share().copy(text = " \n "))
        h.settle()
        assertFalse(old.outcome.isCompleted)
        h.done()
    }

    // -- a pause between the audio being written and its first sound ---------------------------------

    /** Runs until [sessionId]'s audio is at the writer, before any of it was heard. */
    private fun NarratorHarness.untilWritten(sessionId: Long) {
        runUntil(what = "written") { output.commands.any { (it.second as? OutputCommand.Begin)?.sessionId == sessionId } }
        assertNull(firstHeard(sessionId, 0))
    }

    @Test
    fun `an article paused before its first sound plays when asked again`() = runTest {
        val h = harness()
        h.open(article(2), autoplay = false)
        val id = h.narrator.articleId()!!
        val shot = h.narrator.speakOneShot(share())
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.playArticle() // written behind the share, long before it is heard
        h.untilWritten(id)
        h.narrator.pauseArticle()
        h.settle()
        h.narrator.playArticle()
        h.runUntil(what = "the share played") { shot.outcome.isCompleted }
        h.runUntil(what = "the article is heard") { h.firstHeard(id, 0) != null }
        h.runUntil(what = "finished") { h.article.status == Status.Finished }
        h.done()
    }

    @Test
    fun `a pause or a focus loss right after the start is made good by Play or the gain`() = runTest {
        for (byFocus in listOf(false, true)) {
            val h = harness()
            h.foreground = false // the writer gets nothing until the host is up
            h.open(article(2))
            val id = h.narrator.articleId()!!
            h.run(3_000)
            h.foreground = true
            h.narrator.onHostChanged(true)
            // Written in this very pass; the writer hasn't had a slice's time to play it.
            h.untilWritten(id)
            if (byFocus) h.narrator.onFocusChange(FocusChange.LossTransient) else h.narrator.pause()
            h.settle()
            if (byFocus) h.narrator.onFocusChange(FocusChange.Gain) else h.narrator.play()
            h.runUntil(what = "heard, byFocus=$byFocus") { h.firstHeard(id, 0) != null }
            h.done()
        }
    }

    // -- #476, #479: pausing what is heard --------------------------------------------

    /** Share A plays with the article waiting behind it; share B is shared over them and is heard. */
    private fun NarratorHarness.shareHeardOverAnOlderOne() {
        narrator.speakOneShot(share('q', paragraphs = 3))
        runUntil { state.oneShot?.status == Status.Playing }
        open(article(3))
        assertEquals("the article waits behind the first share", Status.Buffering, article.status)
        val b = narrator.speakOneShot(share('m', paragraphs = 3))
        runUntil(what = "the second share heard") { firstHeard(b.id, 0) != null }
        run(200)
        assertEquals("the state shows the share that is heard", b.id, state.oneShot?.id)
        assertEquals(Status.Playing, state.oneShot?.status)
    }

    @Test
    fun `23a - pause silences the share that is heard, not an older one under it`() = runTest {
        val h = harness()
        h.shareHeardOverAnOlderOne()
        val heard = h.state.oneShot!!.id
        h.narrator.pause()
        h.settle()
        val t = h.now()
        h.run(5_000)
        assertEquals("nothing is heard after the pause", 0.0, h.audibleMs(Track.Interrupt, from = t + 20) + h.audibleMs(Track.Main, from = t + 20), 0.0)
        assertEquals(Status.Paused(PausedBy.User), h.state.oneShot?.status)
        h.narrator.play()
        h.runUntil(what = "the paused share again") { h.state.oneShot?.status == Status.Playing }
        assertEquals(heard, h.state.oneShot?.id)
        h.run(500)
        assertTrue(h.audibleMs(Track.Interrupt, from = t + 5_000) > 0)
        h.narrator.stop()
        h.settle()
        h.done()
    }

    @Test
    fun `23b - headphones unplugged during a call - the read stays paused after it`() = runTest {
        val h = harness()
        h.open(article(3))
        h.runUntil { h.article.status == Status.Playing }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        h.narrator.pause(PauseReason.Unplugged)
        h.settle()
        val t = h.now()
        h.narrator.onFocusChange(FocusChange.Gain)
        h.run(5_000)
        assertEquals(Status.Paused(PausedBy.User), h.article.status)
        assertEquals(0.0, h.audibleMs(Track.Main, from = t + 20), 0.0)
        h.narrator.play()
        h.runUntil { h.article.status == Status.Playing }
        h.done()
    }

    @Test
    fun `23c - headphones unplugged during a call - a share and the article under it stay quiet`() = runTest {
        val h = harness()
        h.open(article(3))
        h.runUntil { h.article.status == Status.Playing }
        val shot = h.narrator.speakOneShot(share())
        h.runUntil { h.state.oneShot?.status == Status.Playing }
        h.narrator.onFocusChange(FocusChange.LossTransient)
        h.settle()
        h.narrator.pause(PauseReason.Unplugged)
        h.settle()
        val t = h.now()
        h.narrator.onFocusChange(FocusChange.Gain)
        h.run(5_000)
        assertEquals(Status.Paused(PausedBy.User), h.state.oneShot?.status)
        assertEquals(0.0, h.audibleMs(Track.Interrupt, from = t + 20) + h.audibleMs(Track.Main, from = t + 20), 0.0)
        h.narrator.play()
        h.runUntil { shot.outcome.isCompleted }
        assertEquals("the article follows the share, as ever", Outcome.Played, shot.outcome.getCompleted())
        h.runUntil { h.article.status == Status.Playing }
        h.done()
    }

    @Test
    fun `23d - headphones unplugged while a share plays pauses it like the button`() = runTest {
        val h = harness()
        h.shareHeardOverAnOlderOne()
        h.narrator.pause(PauseReason.Unplugged)
        h.settle()
        val t = h.now()
        h.run(5_000)
        assertEquals(0.0, h.audibleMs(Track.Interrupt, from = t + 20) + h.audibleMs(Track.Main, from = t + 20), 0.0)
        h.narrator.stop()
        h.settle()
        h.done()
    }
}
