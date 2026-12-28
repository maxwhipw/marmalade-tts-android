package app.marmalade.tts.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** JVM unit tests for [SharedUrlDetector]. */
class SharedUrlDetectorTest {

    @Test
    fun `bare url is returned unchanged`() {
        assertEquals(
            "https://example.com/article/2026/kotlin",
            SharedUrlDetector.findUrl("https://example.com/article/2026/kotlin"),
        )
    }

    @Test
    fun `surrounding whitespace is ignored`() {
        assertEquals(
            "https://example.com/a",
            SharedUrlDetector.findUrl("  https://example.com/a\n"),
        )
    }

    @Test
    fun `title plus newline plus url is the common browser share shape`() {
        val shared = "Why Kotlin Won — Ars Technica\nhttps://arstechnica.com/why-kotlin-won"
        assertEquals("https://arstechnica.com/why-kotlin-won", SharedUrlDetector.findUrl(shared))
    }

    @Test
    fun `url embedded mid prose is found`() {
        val shared = "have a look at http://example.org/posts/42 when you get a sec"
        assertEquals("http://example.org/posts/42", SharedUrlDetector.findUrl(shared))
    }

    @Test
    fun `first http url wins`() {
        val shared = "https://first.example/one and also https://second.example/two"
        assertEquals("https://first.example/one", SharedUrlDetector.findUrl(shared))
    }

    @Test
    fun `trailing sentence punctuation is trimmed`() {
        assertEquals(
            "https://example.com/a",
            SharedUrlDetector.findUrl("Read https://example.com/a."),
        )
        assertEquals(
            "https://example.com/a",
            SharedUrlDetector.findUrl("Read https://example.com/a, then reply"),
        )
        assertEquals(
            "https://example.com/a",
            SharedUrlDetector.findUrl("(see https://example.com/a)"),
        )
    }

    @Test
    fun `balanced parentheses inside the url are kept`() {
        assertEquals(
            "https://en.wikipedia.org/wiki/Mercury_(planet)",
            SharedUrlDetector.findUrl("https://en.wikipedia.org/wiki/Mercury_(planet)"),
        )
    }

    @Test
    fun `text with no url returns null`() {
        assertNull(SharedUrlDetector.findUrl("just some text to read aloud, no link here"))
    }

    @Test
    fun `blank and null input return null`() {
        assertNull(SharedUrlDetector.findUrl(null))
        assertNull(SharedUrlDetector.findUrl("   "))
    }

    @Test
    fun `non http schemes are not urls we can fetch`() {
        assertNull(SharedUrlDetector.findUrl("ftp://example.com/file.txt"))
        assertNull(SharedUrlDetector.findUrl("mailto:someone@example.com"))
        assertNull(SharedUrlDetector.findUrl("Grab it from ftp://files.example.org/doc.pdf"))
    }

    @Test
    fun `an http url later in text still wins over an earlier non http scheme`() {
        val shared = "mirror at ftp://files.example.org/doc and https://example.com/doc"
        assertEquals("https://example.com/doc", SharedUrlDetector.findUrl(shared))
    }

    @Test
    fun `scheme with no host is rejected`() {
        assertNull(SharedUrlDetector.findUrl("https://"))
    }

    @Test
    fun `url in japanese prose ends at the ideographic full stop`() {
        assertEquals(
            "https://example.com/a",
            SharedUrlDetector.findUrl("「記事はこちら：https://example.com/a。続きは…」"),
        )
    }

    @Test
    fun `url ends at the ideographic comma and fullwidth bracket`() {
        assertEquals(
            "https://example.com/b",
            SharedUrlDetector.findUrl("（https://example.com/b）を見て"),
        )
        assertEquals(
            "https://example.com/c",
            SharedUrlDetector.findUrl("リンク https://example.com/c、それから"),
        )
    }

    @Test
    fun `unicode spaces end a url`() {
        assertEquals(
            "https://example.com/d",
            SharedUrlDetector.findUrl("see https://example.com/d now"),
        )
        assertEquals(
            "https://example.com/e",
            SharedUrlDetector.findUrl("https://example.com/e　次"),
        )
        assertEquals(
            "https://example.com/f",
            SharedUrlDetector.findUrl("https://example.com/f thin"),
        )
    }

    // -- findLinkShare: is the share essentially just a link? -----------------

    @Test
    fun `a bare url is a link share`() {
        assertEquals("https://example.com/a", SharedUrlDetector.findLinkShare("https://example.com/a"))
        assertEquals("https://example.com/a", SharedUrlDetector.findLinkShare("\n https://example.com/a \n"))
    }

    @Test
    fun `title and url shapes are link shares`() {
        val url = "https://arstechnica.com/why-kotlin-won"
        for (shared in listOf(
            "Why Kotlin Won — Ars Technica\n$url",
            "Why Kotlin Won — Ars Technica $url",
            "Why Kotlin Won\n\n$url",
            "$url\nWhy Kotlin Won",
            "Why Kotlin Won $url via @feedly",
            "Why Kotlin Won\n$url\nShared via Some App",
        )) {
            assertEquals(shared, url, SharedUrlDetector.findLinkShare(shared))
        }
    }

    /** The R16 case: a post or paragraph that happens to contain a link. */
    @Test
    fun `prose containing a link is not a link share`() {
        val paragraph = "We spent the whole weekend testing the new release and honestly it is " +
            "a big step up from the last one. Full write-up here: https://example.com/review " +
            "— let me know what you think."
        assertNull(SharedUrlDetector.findLinkShare(paragraph))
    }

    @Test
    fun `a multi-line message with a link is not a link share`() {
        val message = "Saw this and thought of you\nhttps://example.com/a\nCall me later?\nx"
        assertNull(SharedUrlDetector.findLinkShare("Line one\nline two https://example.com/a"))
        assertNull(SharedUrlDetector.findLinkShare(message))
    }

    @Test
    fun `the label limit is inclusive`() {
        val url = "https://example.com/a"
        val atLimit = "t".repeat(SharedUrlDetector.MAX_LABEL_CHARS)
        assertEquals(url, SharedUrlDetector.findLinkShare("$atLimit $url"))
        assertNull(SharedUrlDetector.findLinkShare("${atLimit}t $url"))
    }

    @Test
    fun `no link means no link share`() {
        assertNull(SharedUrlDetector.findLinkShare("Just words."))
        assertNull(SharedUrlDetector.findLinkShare(null))
    }

    /** Punctuation trimmed off the URL is part of the label, not lost. */
    @Test
    fun `a link share returns the trimmed url`() {
        assertEquals("https://example.com/a", SharedUrlDetector.findLinkShare("Read this: https://example.com/a."))
    }

    @Test
    fun `cjk letters in an iri path are kept`() {
        assertEquals(
            "https://ja.wikipedia.org/wiki/日本",
            SharedUrlDetector.findUrl("https://ja.wikipedia.org/wiki/日本"),
        )
    }

    // #312 L14: one crafted share froze the share screen (quadratic bracket count).
    @Test(timeout = 5_000)
    fun `a url followed by a flood of closing brackets is trimmed in linear time`() {
        assertEquals("https://a.b/", SharedUrlDetector.findUrl("https://a.b/" + ")".repeat(300_000)))
    }

    @Test
    fun `a sentence's closing bracket comes off but the url's own stays`() {
        assertEquals(
            "https://en.wikipedia.org/wiki/Mercury_(planet)",
            SharedUrlDetector.findUrl("(see https://en.wikipedia.org/wiki/Mercury_(planet))."),
        )
        assertEquals("https://x.org/a_[b]", SharedUrlDetector.findUrl("[https://x.org/a_[b]]"))
    }

    @Test
    fun `a share too long to be a link and its label is prose`() {
        val long = "https://a.b/" + "x".repeat(SharedUrlDetector.MAX_URL_CHARS + SharedUrlDetector.MAX_LABEL_CHARS)
        assertNull(SharedUrlDetector.findLinkShare(long))
        assertEquals("https://a.b/x", SharedUrlDetector.findLinkShare("https://a.b/x"))
    }

    // -- findBareLink: is the Speak box holding only a link? (#400) -----------

    @Test
    fun `a bare link in the Speak box is a link`() {
        for (url in listOf(
            "https://example.com/a",
            "http://example.com",
            "HTTPS://Example.com/A",
            "https://example.com/a/",
            "https://example.com/search?q=marmalade&page=2#top",
            "https://en.wikipedia.org/wiki/Mercury_(planet)",
            "https://ja.wikipedia.org/wiki/日本",
        )) {
            assertEquals(url, url, SharedUrlDetector.findBareLink(url))
        }
    }

    @Test
    fun `whitespace and newlines around a bare link are ignored`() {
        assertEquals("https://example.com/a", SharedUrlDetector.findBareLink("  \n https://example.com/a \n\n"))
        assertEquals("https://example.com/a", SharedUrlDetector.findBareLink("\u00a0https://example.com/a\u3000"))
    }

    /** A link alone on its line is taken as it is (#433), so the button and the share agree. */
    @Test
    fun `a bare link ending in punctuation is still a link`() {
        assertEquals("https://example.com/a.", SharedUrlDetector.findBareLink("https://example.com/a."))
        assertEquals(
            "https://en.wikipedia.org/wiki/Washington,_D.C.",
            SharedUrlDetector.findBareLink("https://en.wikipedia.org/wiki/Washington,_D.C."),
        )
    }

    @Test
    fun `two links are spoken, not opened`() {
        assertNull(SharedUrlDetector.findBareLink("https://first.example/a https://second.example/b"))
        assertNull(SharedUrlDetector.findBareLink("https://first.example/a\nhttps://second.example/b"))
    }

    /** No "title and URL" allowance here: Max's rule is the link alone. */
    @Test
    fun `a link with any other word is spoken, not opened`() {
        for (typed in listOf(
            "read https://example.com/a",
            "https://example.com/a please",
            "Title\nhttps://example.com/a",
            "(https://example.com/a)",
            "\"https://example.com/a\"",
            "https://example.com/a .",
            "https://example.com/a。",
        )) {
            assertNull(typed, SharedUrlDetector.findBareLink(typed))
        }
    }

    /** Only http(s) with a scheme, as for shares: a shared "www.example.com" is spoken too. */
    @Test
    fun `www only and non http text is not a link`() {
        for (typed in listOf(
            "www.example.com",
            "example.com/a",
            "ftp://example.com/file.txt",
            "mailto:someone@example.com",
            "file:///sdcard/a.html",
            "https://",
            "http://.",
            "",
            "   \n ",
            "Just words.",
        )) {
            assertNull(typed, SharedUrlDetector.findBareLink(typed))
        }
        assertNull(SharedUrlDetector.findBareLink(null))
    }

    /** The box can hold a whole book: the check runs on every keystroke. */
    @Test(timeout = 5_000)
    fun `very long input is checked in linear time`() {
        assertNull(SharedUrlDetector.findBareLink("https://a.b/" + ")".repeat(300_000)))
        assertNull(SharedUrlDetector.findBareLink("https://a.b/x ".repeat(100_000)))
        assertNull(SharedUrlDetector.findBareLink("a".repeat(1_000_000)))
    }

    @Test
    fun `the longest link is the longest the share path opens`() {
        val atLimit = "https://a.b/" + "x".repeat(SharedUrlDetector.MAX_URL_CHARS - "https://a.b/".length)
        assertEquals(atLimit, SharedUrlDetector.findBareLink(atLimit))
        assertNull(SharedUrlDetector.findBareLink(atLimit + "x"))
    }

    /** More stray closing brackets than a share's label may hold would be read aloud, so it isn't offered. */
    @Test
    fun `a link the share path would speak is not offered`() {
        val typed = "https://a.b/" + ")".repeat(SharedUrlDetector.MAX_LABEL_CHARS + 1)
        assertNull(SharedUrlDetector.findLinkShare(typed))
        assertNull(SharedUrlDetector.findBareLink(typed))
    }

    // -- links whose last character is punctuation, or that hold an apostrophe (#433) --

    @Test
    fun `a url alone on its line is taken as it is`() {
        for (url in listOf(
            "https://en.wikipedia.org/wiki/Airplane!",
            "https://en.wikipedia.org/wiki/Washington,_D.C.",
            "https://site.example/wiki/Murphy's_law",
            "https://site.example/wiki/The_Boys'",
            "https://site.example/search?q=why?",
        )) {
            for (shared in listOf(url, " $url\n", "A film — Encyclopedia\n$url", "A film\r\n$url\r\nvia @app", "$url\nA film")) {
                assertEquals(shared, url, SharedUrlDetector.findLinkShare(shared))
            }
        }
    }

    @Test
    fun `an apostrophe inside a word of the url is kept in a line of text too`() {
        val url = "https://site.example/wiki/Murphy's_law"
        assertEquals(url, SharedUrlDetector.findLinkShare("Murphy's law $url via @app"))
        assertEquals("https://site.example/l’été", SharedUrlDetector.findUrl("lire https://site.example/l’été."))
    }

    @Test
    fun `text on the url's line still ends it at a quote or full stop`() {
        for (text in listOf(
            "'https://example.com/a'",
            "href='https://example.com/a'>",
            "it's at 'https://example.com/a', he said",
            "look: https://example.com/a!",
            "https://example.com/a. Read it",
            "https://example.com/a。",
            "https://example.com/a.」",
            "https://example.com/a's best bit",
            "(at https://example.com/a's)",
            "'https://example.com/a'and'https://example.com/b'",
        )) {
            assertEquals(text, "https://example.com/a", SharedUrlDetector.findUrl(text))
        }
    }

    /** An apostrophe is never part of a host name. */
    @Test
    fun `an apostrophe after the host ends the url in a line of text`() {
        assertEquals("https://example.com", SharedUrlDetector.findUrl("See https://example.com's new layout"))
        assertEquals("https://good.example", SharedUrlDetector.findUrl("at https://good.example'x@evil.example/ now"))
    }

    /** Closing brackets no opener explains still come off a bare url. */
    @Test
    fun `an unbalanced bracket comes off a bare url`() {
        assertEquals("https://example.com/a", SharedUrlDetector.findUrl("https://example.com/a)"))
        assertEquals("https://example.com/a_(b)!", SharedUrlDetector.findUrl("https://example.com/a_(b)!"))
    }
}
