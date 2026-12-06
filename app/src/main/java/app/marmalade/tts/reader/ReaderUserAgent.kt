package app.marmalade.tts.reader

import java.util.Locale

/**
 * The User-Agent the reader sends to one host, chosen per request hop (#358).
 *
 * Most sites get a Chrome-on-Android string: a default Java UA gets 403'd by a
 * large share of publishers' bot walls, which would make the feature look
 * broken rather than blocked. Wikimedia's sites get [WIKIMEDIA_NAME], the
 * app's name and a contact link, instead: their policy asks apps to name
 * themselves with a way to reach them, and their bot filter answers the
 * browser string 429 ("We suspect this request is automated") on any page
 * its front edge doesn't serve from cache, while the app's name gets 200
 * (B6 F1; #358's 6a A/B: 15 of 24 requests 429 with the browser string, 0 of
 * 24 with the bare name; #358 B's, with the link: 14 of 32 against 0 of 32).
 * Only Wikimedia gets the link: the app's own requests (cloud speech, the
 * provider list, engine downloads) keep the bare
 * [app.marmalade.tts.net.HttpLimits.USER_AGENT].
 *
 * The list only chooses a header. It is never a destination: the reader still
 * contacts only the shared URL and its redirects.
 */
internal object ReaderUserAgent {

    /** Chrome on Android, one fixed string for every user. */
    const val BROWSER =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8a) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Mobile Safari/537.36"

    /** The app's name and its public repo, for Wikimedia's sites only. */
    const val WIKIMEDIA_NAME = "MarmaladeTTS (+https://github.com/maxwhipw/marmalade-tts-android)"

    /** Wikimedia's project domains; a host matches one or any subdomain of it. */
    private val WIKIMEDIA = listOf(
        "wikipedia.org",
        "wikimedia.org",
        "wiktionary.org",
        "wikibooks.org",
        "wikiquote.org",
        "wikisource.org",
        "wikinews.org",
        "wikiversity.org",
        "wikivoyage.org",
        "wikidata.org",
        "mediawiki.org",
    )

    fun forHost(host: String): String = if (isWikimedia(host)) WIKIMEDIA_NAME else BROWSER

    /** [host] is one of [WIKIMEDIA] or ends in "." plus one: `notwikipedia.org` isn't. */
    fun isWikimedia(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).removeSuffix(".")
        return WIKIMEDIA.any { h == it || h.endsWith(".$it") }
    }
}
