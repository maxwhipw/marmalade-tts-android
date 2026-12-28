package app.marmalade.tts.ui.intent

import android.content.Intent
import app.marmalade.tts.reader.SharedUrlDetector
import app.marmalade.tts.service.SpeakDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// -----------------------------------------------------------------------------
// Covers ShareRouting: which shares open reader mode and which keep the
// original speak-immediately trampoline behaviour.
//
// Plain JVM — Intent.ACTION_SEND and friends are compile-time string constants,
// so no Android runtime is involved.
// -----------------------------------------------------------------------------

class ShareRoutingTest {

    @Test
    fun `send with a bare url routes to the reader`() {
        val route = ShareRouting.routeFor(Intent.ACTION_SEND, "https://example.com/article")

        assertEquals(
            ShareRoute.Reader(
                url = "https://example.com/article",
                sharedText = "https://example.com/article",
            ),
            route,
        )
    }

    /** #400: the Speak box's "Open web reader" sends its link as a share. */
    @Test
    fun `whatever the Speak box calls a bare link routes to the reader`() {
        for ((typed, url) in listOf(
            " https://example.com/article\n" to "https://example.com/article",
            "https://example.com/article." to "https://example.com/article.",
        )) {
            val link = SharedUrlDetector.findBareLink(typed)!!
            assertEquals(ShareRoute.Reader(url, link), ShareRouting.routeFor(Intent.ACTION_SEND, link))
        }
    }

    @Test
    fun `send with title and url keeps the whole payload for the fallback`() {
        val shared = "Marmalade Ships\nhttps://example.com/article"

        assertEquals(
            ShareRoute.Reader(url = "https://example.com/article", sharedText = shared),
            ShareRouting.routeFor(Intent.ACTION_SEND, shared),
        )
    }

    @Test
    fun `send without a url keeps the speak behaviour`() {
        assertEquals(
            ShareRoute.Speak("Just some prose to read aloud."),
            ShareRouting.routeFor(Intent.ACTION_SEND, "Just some prose to read aloud."),
        )
    }

    @Test
    fun `blank and null shares stay on the speak path`() {
        assertEquals(ShareRoute.Speak(null), ShareRouting.routeFor(Intent.ACTION_SEND, null))
        assertEquals(ShareRoute.Speak("   "), ShareRouting.routeFor(Intent.ACTION_SEND, "   "))
    }

    /** Selected text is prose the user highlighted, not a link share. */
    @Test
    fun `process text with a url still speaks it`() {
        val selection = "See https://example.com/article for the details."

        assertEquals(
            ShareRoute.Speak(selection),
            ShareRouting.routeFor(Intent.ACTION_PROCESS_TEXT, selection),
        )
    }

    @Test
    fun `unknown action stays on the speak path`() {
        assertEquals(ShareRoute.Speak("text"), ShareRouting.routeFor(Intent.ACTION_VIEW, "text"))
    }

    /** R16: a post or paragraph that merely contains a link is read aloud. */
    @Test
    fun `send with prose around a link keeps the speak behaviour`() {
        val post = "Finally finished the long read everyone was talking about. It is worth " +
            "the hour, even the footnotes: https://example.com/article. The section on " +
            "night trains alone changed how I plan trips. Thoughts?"

        assertEquals(ShareRoute.Speak(post), ShareRouting.routeFor(Intent.ACTION_SEND, post))
    }

    @Test
    fun `a share too long to be a link is spoken, so the reader never carries more than the dispatcher's limit`() {
        // #312 L14: findLinkShare treats it as prose before scanning it.
        val long = "https://example.com/" + "a".repeat(SpeakDispatcher.MAX_TEXT_LENGTH)

        assertEquals(ShareRoute.Speak(long), ShareRouting.routeFor(Intent.ACTION_SEND, long))
        assertTrue(SharedUrlDetector.MAX_LABEL_CHARS + SharedUrlDetector.MAX_URL_CHARS <= SpeakDispatcher.MAX_TEXT_LENGTH)
    }
}
