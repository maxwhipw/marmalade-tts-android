package app.marmalade.tts.ui.intent

import android.content.Intent
import app.marmalade.tts.reader.SharedUrlDetector

// -----------------------------------------------------------------------------
// ShareRouting — the one decision ShareIntentActivity makes.
//
// Split out from the activity so it can be unit-tested on the JVM: the
// activity itself is a trampoline whose only other job is talking to the
// Android framework.
//
// The rule is deliberately narrow. ACTION_SEND whose text is essentially just
// a link (SharedUrlDetector.findLinkShare: a URL, optionally with a short
// title) is a "here's a page" share, which is what reader mode is for.
// Everything else — a share with no link, prose or a post that merely
// contains one, and every ACTION_PROCESS_TEXT selection (that's text the user
// highlighted, not a link share) — keeps the original speak-it-now behaviour.
// -----------------------------------------------------------------------------

/** Where an incoming share intent should go. */
internal sealed interface ShareRoute {

    /** A link share: open reader mode on [url], carrying [sharedText] for fallback. */
    data class Reader(val url: String, val sharedText: String) : ShareRoute

    /** Everything else: speak [text] via the existing dispatcher path. */
    data class Speak(val text: String?) : ShareRoute
}

internal object ShareRouting {

    /**
     * Decide what to do with a share. [action] and [text] come straight off
     * the intent; both may be null.
     */
    fun routeFor(action: String?, text: String?): ShareRoute {
        if (action == Intent.ACTION_SEND) {
            val url = SharedUrlDetector.findLinkShare(text)
            if (url != null) {
                return ShareRoute.Reader(
                    url = url,
                    // Rides along as a navigation argument: bounded, because
                    // findLinkShare only accepts a share up to
                    // MAX_LABEL_CHARS + MAX_URL_CHARS, under the speak path's
                    // MAX_TEXT_LENGTH (#312 L14; ShareRoutingTest checks).
                    sharedText = text.orEmpty(),
                )
            }
        }
        return ShareRoute.Speak(text)
    }
}
