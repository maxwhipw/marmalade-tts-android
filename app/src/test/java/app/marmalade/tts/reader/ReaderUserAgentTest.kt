package app.marmalade.tts.reader

import app.marmalade.tts.net.HttpLimits
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderUserAgentTest {

    @Test
    fun `wikimedia hosts and their subdomains get the app's name with its contact link`() {
        listOf(
            "en.wikipedia.org",
            "en.m.wikipedia.org",
            "wikipedia.org",
            "EN.WikiPedia.ORG",
            "en.wikipedia.org.",
            "commons.wikimedia.org",
            "upload.wikimedia.org",
            "fr.wiktionary.org",
            "de.wikibooks.org",
            "en.wikiquote.org",
            "la.wikisource.org",
            "en.wikinews.org",
            "en.wikiversity.org",
            "en.wikivoyage.org",
            "www.wikidata.org",
            "www.mediawiki.org",
        ).forEach {
            assertEquals(
                it,
                "MarmaladeTTS (+https://github.com/maxwhipw/marmalade-tts-android)",
                ReaderUserAgent.forHost(it),
            )
        }
    }

    @Test
    fun `the app's own requests keep the bare name, without the link`() {
        assertEquals("MarmaladeTTS", HttpLimits.USER_AGENT)
    }

    @Test
    fun `look-alikes and every other site get the browser string`() {
        listOf(
            "notwikipedia.org",
            "wikipedia.org.evil.com",
            "en.wikipedia.org.example.com",
            "wikipedia.com",
            "wikipedia.org-mirror.net",
            "fakewikimedia.org",
            "example.com",
            "www.bbc.co.uk",
            "",
        ).forEach { assertEquals(it, ReaderUserAgent.BROWSER, ReaderUserAgent.forHost(it)) }
    }
}
