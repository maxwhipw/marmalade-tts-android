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

    /** Intent callers (Tasker's EXTRA_SPEED, the Speak screen) get system TTS's range, not the reader's. */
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
}
