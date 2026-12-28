package app.marmalade.tts.playback

import app.marmalade.tts.lang.VoiceChoice
import app.marmalade.tts.playback.NarratorHarness.Companion.CLOUD_ENGINE
import app.marmalade.tts.playback.NarratorHarness.Companion.paragraph
import app.marmalade.tts.playback.NarratorHarness.Companion.voice
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Segments that render to no audio (a scene break such as "***", only emoji, a
 * script the voice can't read) between, before and instead of ones that do, at
 * the depth the app ships with ([NarratorConfig.todaysDepthOnly]). The
 * harness's preparer blanks only emoji, so [BLANK] stands for all of them.
 */
class NarratorUnspeakableTest {

    private fun TestScope.harness() = NarratorHarness(this, NarratorConfig(todaysDepthOnly = true))

    private fun NarratorHarness.done() {
        checkInvariants()
        narrator.close()
    }

    private fun share(vararg paragraphs: String) =
        OneShotRequest(paragraphs.joinToString("\n\n"), OneShotVoice.LanguageAware(), Origin.External)

    /** Open [segments] and read to the end; every one of [spoken] is heard, with no silence between them. */
    private fun NarratorHarness.readsThrough(segments: List<String>, spoken: List<Int>) {
        open(segments)
        val id = narrator.articleId()!!
        runUntil(what = "finished") { article.status == Status.Finished }
        assertEquals(spoken, heardStarts().filter { it.second.sessionId == id }.map { it.second.segment }.distinct())
        assertEquals(0.0, gapsMs(), 0.0)
        done()
    }

    // -- #408 -------------------------------------------------------------------------------

    @Test
    fun `an unspeakable paragraph between two others is passed over without a gap`() = runTest {
        harness().readsThrough(listOf(paragraph(2), BLANK, paragraph(2, fill = 'b')), spoken = listOf(0, 2))
    }

    @Test
    fun `three unspeakable paragraphs in a row are passed over without a gap`() = runTest {
        harness().readsThrough(listOf(paragraph(2), BLANK, BLANK, BLANK, paragraph(2, fill = 'b')), spoken = listOf(0, 4))
    }

    @Test
    fun `a text that opens with unspeakable paragraphs starts at the first one it can say`() = runTest {
        harness().readsThrough(listOf(BLANK, BLANK, BLANK, paragraph(2)), spoken = listOf(3))
    }

    @Test
    fun `a cloud voice passes over them too, and still prepares only one spoken paragraph ahead`() = runTest {
        val h = harness()
        h.articleVoice = voice(engine = CLOUD_ENGINE, cloud = true)
        val segs = listOf(paragraph(2), BLANK, BLANK, paragraph(2, fill = 'b'), paragraph(2, fill = 'c'))
        h.open(segs)
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.narrator.pause()
        h.run(5 * 60_000L)
        assertEquals(listOf(0, 3), segs.indices.filter { h.cloudEngine.rendersOf(segs[it]).isNotEmpty() })
        h.narrator.play()
        h.runUntil(what = "finished") { h.article.status == Status.Finished }
        assertEquals(listOf(0, 3, 4), h.heardStarts().map { it.second.segment }.distinct())
        h.done()
    }

    @Test
    fun `a share with unspeakable paragraphs inside is read to its end, and the article comes back`() = runTest {
        val h = harness()
        h.open(List(3) { paragraph(2, fill = 'a' + it) })
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        h.run(500)
        val shot = h.narrator.speakOneShot(share(paragraph(1, fill = 'q'), BLANK, BLANK, paragraph(1, fill = 'r')))
        h.runUntil(what = "the share played") { shot.outcome.isCompleted }
        assertEquals(Outcome.Played, shot.outcome.getCompleted())
        assertEquals(listOf(0, 3), h.heardStarts().filter { it.second.sessionId == shot.id }.map { it.second.segment }.distinct())
        val done = h.now()
        h.runUntil(what = "the article resumed") { h.heardStarts().any { it.first >= done && it.second.sessionId == id } }
        h.done()
    }

    @Test
    fun `a paragraph one voice couldn't say is read once the article has a voice that can`() = runTest {
        val h = harness()
        val segs = List(3) { paragraph(2, fill = 'a' + it) }
        h.cantSay = { text, v -> text == segs[1] && v.engine == NarratorHarness.ENGINE }
        h.open(segs)
        val id = h.narrator.articleId()!!
        h.runUntil(what = "passed over") { h.firstHeard(id, 2) != null }
        assertNull(h.firstHeard(id, 1))

        h.articleVoice = voice(engine = NarratorHarness.VITS_ENGINE)
        h.narrator.setArticleVoice("k", VoiceChoice.Primary, 1f)
        h.narrator.previous()
        h.runUntil(what = "it is read now") { h.firstHeard(id, 1) != null }
        assertEquals(1, h.article.index)
        h.runUntil(what = "finished") { h.article.status == Status.Finished }
        h.done()
    }

    // -- #444 3-8 ---------------------------------------------------------------------------

    @Test
    fun `an article comes back after a share of only unspeakable paragraphs`() = runTest {
        val h = harness()
        h.open(listOf(paragraph(8), paragraph(2, fill = 'b')))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        val shot = h.narrator.speakOneShot(share(BLANK, BLANK, BLANK))
        h.runUntil(what = "the share ended") { shot.outcome.isCompleted }
        assertEquals(Outcome.Played, shot.outcome.getCompleted())
        val done = h.now()
        h.runUntil(what = "the article resumed") { h.heardStarts().any { it.first >= done && it.second.sessionId == id } }
        h.done()
    }

    // -- #444 VN-1 --------------------------------------------------------------------------

    @Test
    fun `Previous goes back past unspeakable paragraphs to the one before them`() = runTest {
        val h = harness()
        h.open(listOf(paragraph(2), BLANK, BLANK, paragraph(2, fill = 'b')))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 3) != null }
        h.run(500)
        val t = h.now()
        h.narrator.previous()
        h.runUntil(what = "a paragraph heard again") { h.heardStarts().any { it.first >= t } }
        assertEquals(0, h.heardStarts().first { it.first >= t }.second.segment)
        h.done()
    }

    @Test
    fun `Previous goes back past unspeakable paragraphs not rendered since a stop`() = runTest {
        val h = harness()
        h.open(listOf(paragraph(2), BLANK, BLANK, paragraph(2, fill = 'b')))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 3) != null }
        h.narrator.stop()
        h.settle()
        val again = h.now()
        h.narrator.play()
        h.runUntil { h.firstHeard(id, 3, after = again + 1) != null }
        val t = h.now()
        h.narrator.previous()
        h.runUntil(what = "a paragraph heard again") { h.heardStarts().any { it.first > t } }
        assertEquals(0, h.heardStarts().first { it.first > t }.second.segment)
        h.done()
    }

    @Test
    fun `Previous at the first paragraph that can be said restarts it`() = runTest {
        val h = harness()
        h.open(listOf(BLANK, paragraph(2)))
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 1) != null }
        h.run(500)
        h.narrator.previous()
        h.settle()
        assertEquals(1, h.article.index)
        h.done()
    }

    // -- #416 -------------------------------------------------------------------------------

    @Test
    fun `an unspeakable share queued behind another ends, and the one behind it is heard`() = runTest {
        val h = harness()
        h.open(List(3) { paragraph(2, fill = 'a' + it) })
        val id = h.narrator.articleId()!!
        h.runUntil { h.firstHeard(id, 0) != null }
        val first = h.narrator.speakOneShot(share(paragraph(2, fill = 'q')))
        val silent = h.narrator.speakOneShot(share(BLANK))
        val third = h.narrator.speakOneShot(share(paragraph(1, fill = 'r')))
        h.runUntil(what = "all three ended") { listOf(first, silent, third).all { it.outcome.isCompleted } }
        for (shot in listOf(first, silent, third)) assertEquals(Outcome.Played, shot.outcome.getCompleted())
        assertTrue(h.firstHeard(third.id, 0) != null)
        val done = h.now()
        h.runUntil(what = "the article resumed") { h.heardStarts().any { it.first >= done && it.second.sessionId == id } }
        h.done()
    }

    @Test
    fun `an unspeakable share queued last ends too`() = runTest {
        val h = harness()
        val first = h.narrator.speakOneShot(share(paragraph(2, fill = 'q')))
        val silent = h.narrator.speakOneShot(share(BLANK, BLANK))
        h.runUntil(what = "both ended") { first.outcome.isCompleted && silent.outcome.isCompleted }
        assertEquals(Outcome.Played, silent.outcome.getCompleted())
        h.settle()
        assertNull(h.state.oneShot)
        h.done()
    }

    private companion object {
        /** Blank once prepared: nothing to say. */
        const val BLANK = "😭"
    }
}
