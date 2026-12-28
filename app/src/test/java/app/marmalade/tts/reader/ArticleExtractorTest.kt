package app.marmalade.tts.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [ArticleExtractor] against inline HTML fixtures.
 *
 * Fixtures are padded with real sentences on purpose: Readability scores
 * candidate elements by text length and comma count, so a three-word
 * fixture gets discarded as boilerplate and tells us nothing.
 */
class ArticleExtractorTest {

    private val extractor = ArticleExtractor()

    private val BASE_URL = "https://example.com/articles/marmalade"

    private fun extract(html: String, charset: java.nio.charset.Charset = Charsets.UTF_8) =
        extractor.extract(html.toByteArray(charset), BASE_URL)

    /** Enough prose that Readability treats the containing element as content. */
    private fun filler(n: Int) = (1..n).joinToString(" ") {
        "This is filler sentence number $it, long enough to carry weight, " +
            "with commas, so the scorer keeps it."
    }

    private fun page(title: String, body: String) = """
        <html>
          <head><title>$title</title></head>
          <body>
            <nav><a href="/">Home</a><a href="/about">About</a></nav>
            <article>$body</article>
            <footer><p>Copyright example.com</p></footer>
          </body>
        </html>
    """.trimIndent()

    // -- basic shape -------------------------------------------------------

    @Test
    fun `article becomes typed blocks in document order`() {
        val html = page(
            title = "Marmalade Ships",
            body = """
                <p>${filler(3)}</p>
                <h2>The second section</h2>
                <p>${filler(3)}</p>
                <ul><li>First point, which is short.</li><li>Second point, also short.</li></ul>
                <blockquote><p>Quoted wisdom, ${filler(1)}</p></blockquote>
            """.trimIndent(),
        )

        val result = extract(html)
        assertTrue("expected Success, got $result", result is ExtractionResult.Success)
        result as ExtractionResult.Success

        assertEquals("Marmalade Ships", result.title)
        val kinds = result.blocks.map { it::class.simpleName }
        assertEquals(
            listOf("Paragraph", "Heading", "Paragraph", "ListItem", "ListItem", "Quote"),
            kinds,
        )
        assertEquals(2, (result.blocks[1] as ArticleBlock.Heading).level)
        assertEquals("The second section", result.blocks[1].text)
        assertEquals("First point, which is short.", result.blocks[3].text)
        assertEquals(result.blocks.sumOf { it.text.length }, result.totalTextChars)
    }

    @Test
    fun `whitespace is collapsed and blank blocks are dropped`() {
        val html = page(
            title = "Whitespace",
            body = """
                <p>   Spread    over
                       several   lines.   ${filler(2)}</p>
                <p></p>
                <p>   </p>
                <p>${filler(2)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertEquals(2, result.blocks.size)
        assertTrue(result.blocks[0].text.startsWith("Spread over several lines."))
        assertFalse(result.blocks.any { it.text.isBlank() })
    }

    // -- the two extraction gotchas Spike A found --------------------------

    @Test
    fun `a first paragraph echoing the title is dropped`() {
        val html = page(
            title = "Why Kotlin Won",
            body = """
                <p>Why Kotlin Won</p>
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertEquals("Why Kotlin Won", result.title)
        assertFalse(
            "title echo should not survive as a block",
            result.blocks.any { it.text == "Why Kotlin Won" },
        )
        assertEquals(2, result.blocks.size)
    }

    @Test
    fun `a near-duplicate title echo with trailing publisher chrome is dropped`() {
        val html = page(
            title = "Why Kotlin Won",
            body = """
                <h1>Why Kotlin Won!</h1>
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertEquals(2, result.blocks.size)
        assertTrue(result.blocks.all { it is ArticleBlock.Paragraph })
    }

    @Test
    fun `a genuine first paragraph is not mistaken for the title`() {
        val html = page(
            title = "Why Kotlin Won",
            body = """
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertEquals(2, result.blocks.size)
    }

    @Test
    fun `a blockquote wrapping paragraphs emits one quote, not duplicates`() {
        val html = page(
            title = "Quoting",
            body = """
                <p>${filler(3)}</p>
                <blockquote>
                  <p>The first quoted line, which runs on for a while.</p>
                  <p>The second quoted line, which also runs on.</p>
                </blockquote>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        val quotes = result.blocks.filterIsInstance<ArticleBlock.Quote>()
        assertEquals(1, quotes.size)
        assertTrue(quotes[0].text.contains("The first quoted line"))
        assertTrue(quotes[0].text.contains("The second quoted line"))
        // The nested <p>s must not also appear as standalone paragraphs.
        assertFalse(
            result.blocks.filterIsInstance<ArticleBlock.Paragraph>()
                .any { it.text.contains("quoted line") },
        )
    }

    @Test
    fun `a title echo with a publisher suffix on the title is dropped`() {
        val html = page(
            title = "Why Kotlin Won | Ars Technica",
            body = """
                <p>Why Kotlin Won</p>
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertFalse(
            "echo behind a site suffix should not survive: ${result.blocks}",
            result.blocks.any { it.text == "Why Kotlin Won" },
        )
        assertEquals(2, result.blocks.size)
    }

    @Test
    fun `junk filtering happens before the character count`() {
        val html = page(
            title = "Counting",
            body = """
                <p>marmalade</p>
                <p>${filler(3)}</p>
                <p>Credit: Sony Pictures</p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )

        val result = extract(html) as ExtractionResult.Success
        assertEquals(2, result.blocks.size)
        assertEquals(result.blocks.sumOf { it.text.length }, result.totalTextChars)
    }

    // -- charset -----------------------------------------------------------

    @Test
    fun `charset is honoured from the meta tag in the raw bytes`() {
        val html = """
            <html>
              <head>
                <meta charset="ISO-8859-1">
                <title>Café Culture</title>
              </head>
              <body><article>
                <p>Le café était très chaud, ${filler(3)}</p>
                <p>${filler(3)}</p>
              </article></body>
            </html>
        """.trimIndent()

        val result = extract(html, Charsets.ISO_8859_1) as ExtractionResult.Success
        val joined = result.blocks.joinToString(" ") { it.text }
        assertTrue("accents mangled: $joined", joined.contains("Le café était très chaud"))
        assertFalse("replacement char present: $joined", joined.contains('�'))
    }

    /** A latin-1 page whose only charset signal is the HTTP header. */
    private val latin1NoMeta = """
        <html>
          <head><title>Café Culture</title></head>
          <body><article>
            <p>Le café était très chaud, ${filler(3)}</p>
            <p>${filler(3)}</p>
          </article></body>
        </html>
    """.trimIndent()

    @Test
    fun `charset is honoured from the http content type`() {
        val result = extractor.extract(
            latin1NoMeta.toByteArray(Charsets.ISO_8859_1),
            BASE_URL,
            contentType = "text/html; charset=ISO-8859-1",
        ) as ExtractionResult.Success
        val joined = result.blocks.joinToString(" ") { it.text }
        assertTrue("accents mangled: $joined", joined.contains("Le café était très chaud"))
    }

    @Test
    fun `a byte order mark beats the http content type`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val result = extractor.extract(
            bom + latin1NoMeta.toByteArray(Charsets.UTF_8),
            BASE_URL,
            contentType = "text/html; charset=ISO-8859-1",
        ) as ExtractionResult.Success
        val joined = result.blocks.joinToString(" ") { it.text }
        assertTrue("BOM ignored: $joined", joined.contains("Le café était très chaud"))
    }

    @Test
    fun `charsetOf reads the charset parameter`() {
        assertEquals("ISO-8859-1", ArticleExtractor.charsetOf("text/html; charset=ISO-8859-1"))
        assertEquals("utf-8", ArticleExtractor.charsetOf("text/html;Charset=\"utf-8\""))
        assertEquals(
            "Shift_JIS",
            ArticleExtractor.charsetOf("text/html; foo=bar; charset=Shift_JIS"),
        )
    }

    @Test
    fun `charsetOf ignores missing, unknown and malformed charsets`() {
        assertNull(ArticleExtractor.charsetOf(null))
        assertNull(ArticleExtractor.charsetOf("text/html"))
        assertNull(ArticleExtractor.charsetOf("text/html; charset="))
        assertNull(ArticleExtractor.charsetOf("text/html; charset=no-such-charset"))
        assertNull(ArticleExtractor.charsetOf("text/html; charset=bad name!"))
    }

    // -- oversized blocks --------------------------------------------------

    @Test
    fun `a paragraph over the speak cap is split at sentences and nothing is lost`() {
        val sentence = "This sentence is one of very many in an enormous paragraph. "
        val huge = sentence.repeat(ArticleExtractor.MAX_BLOCK_CHARS / sentence.length * 2 + 3)
            .trim()
        val html = page(title = "Long", body = "<p>$huge</p>")

        val result = extract(html) as ExtractionResult.Success

        assertTrue("expected a split, got ${result.blocks.size}", result.blocks.size >= 3)
        assertTrue(result.blocks.all { it is ArticleBlock.Paragraph })
        assertTrue(result.blocks.all { it.text.length <= ArticleExtractor.MAX_BLOCK_CHARS })
        assertTrue(
            "every piece should end on a sentence",
            result.blocks.all { it.text.endsWith(".") },
        )
        assertEquals(huge, result.blocks.joinToString(" ") { it.text })
    }

    @Test
    fun `splitText falls back to spaces, then to a hard cut`() {
        assertEquals(
            listOf("aaa bbb", "ccc"),
            ArticleExtractor.splitText("aaa bbb ccc", max = 8),
        )
        assertEquals(
            listOf("abcd", "efgh", "ij"),
            ArticleExtractor.splitText("abcdefghij", max = 4),
        )
    }

    @Test
    fun `splitText breaks after cjk full stops without needing a space`() {
        assertEquals(
            listOf("一二三。", "四五六。", "七八"),
            ArticleExtractor.splitText("一二三。四五六。七八", max = 5),
        )
    }

    @Test
    fun `splitText breaks after a Hindi danda`() {
        assertEquals(
            listOf("पहला वाक्य।", "दूसरा वाक्य॥", "तीसरा"),
            ArticleExtractor.splitText("पहला वाक्य। दूसरा वाक्य॥ तीसरा", max = 14),
        )
    }

    @Test
    fun `splitText leaves text under the cap alone`() {
        assertEquals(listOf("Short. Text."), ArticleExtractor.splitText("Short. Text.", max = 50))
    }

    // -- reference / navigation furniture ------------------------------------

    /**
     * The shape of a Wikipedia article (Seville orange, emulator run
     * 2026-09-28): an infobox whose cells became spoken blocks ("C. ×
     * aurantium", ", 1753", "List", a synonym list), a hatnote, heading edit
     * links, citation superscripts, and a navbox at the bottom.
     */
    private val wikiPage = page(
        title = "Bitter orange",
        body = """
            <div class="hatnote">For the tree used as rootstock, see Trifoliate orange.</div>
            <table class="infobox biota">
              <tr><th>Bitter orange</th></tr>
              <tr><td><p><i>C. × aurantium</i></p></td></tr>
              <tr><td><p>, 1753</p></td></tr>
              <tr><td><div class="collapsible">List</div>
                <ul><li>Citrus bigaradia Loisel.</li><li>Citrus vulgaris Risso</li></ul></td></tr>
            </table>
            <p>The bitter orange is a hybrid citrus tree.<sup class="reference"><a href="#cite_note-1">[1]</a></sup> ${filler(3)}</p>
            <h2>Production<span class="mw-editsection"><span>[</span><a href="/edit">edit</a><span>]</span></span></h2>
            <p>${filler(2)} Brazil grew the most, followed by China and Mexico.<sup class="reference"><a href="#cite_note-2">[2]</a></sup></p>
            <p>${filler(2)} It was first described in 1753.<sup class="noprint Inline-Template">[<i><a href="/wiki/Citation_needed"><span>citation needed</span></a></i>]</sup></p>
            <table class="navbox"><tr><td><ul><li>Citron</li><li>Pomelo</li><li>Mandarin orange</li></ul></td></tr></table>
        """.trimIndent(),
    )

    @Test
    fun `infoboxes, navboxes and hatnotes are not read out`() {
        val result = extract(wikiPage) as ExtractionResult.Success
        val texts = result.blocks.map { it.text }

        for (furniture in listOf("aurantium", "bigaradia", "Trifoliate", "Pomelo")) {
            assertTrue("'$furniture' leaked into $texts", texts.none { furniture in it })
        }
        assertFalse(texts.any { it == ", 1753" || it == "List" || it == "Bitter orange" })
        assertTrue(texts.first().startsWith("The bitter orange is a hybrid citrus tree. This"))
    }

    @Test
    fun `citation markers and edit links are stripped`() {
        val result = extract(wikiPage) as ExtractionResult.Success
        val texts = result.blocks.map { it.text }

        assertTrue("$texts", texts.none { "[1]" in it || "[2]" in it || "citation needed" in it })
        assertTrue("$texts", texts.any { it.endsWith("followed by China and Mexico.") })
        assertTrue("$texts", texts.any { it.endsWith("It was first described in 1753.") })
        assertTrue("${result.blocks}", ArticleBlock.Heading(2, "Production") in result.blocks)
    }

    @Test
    fun `only a lone bracketed superscript counts as a footnote marker`() {
        val html = page(
            title = "Arrays",
            body = """
                <p>${filler(3)} Read arr[1] before writing it.<sup><a href="#fn3">[3]</a></sup></p>
                <p>${filler(3)} The room is 12 m<sup>2</sup> and the list [a] stays.</p>
            """.trimIndent(),
        )
        val texts = (extract(html) as ExtractionResult.Success).blocks.map { it.text }

        assertTrue(texts.any { it.endsWith("Read arr[1] before writing it.") })
        assertTrue(texts.any { it.endsWith("The room is 12 m2 and the list [a] stays.") })
    }

    // -- page landmarks and link furniture ----------------------------------

    /**
     * The shape of a news page whose full body sits behind a login (a
     * national broadcaster's site, device run 2026-10-03; text made up here):
     * a title, a date line and a two-sentence teaser, surrounded by a section
     * menu, a keyword tag cloud, "read next" / "in depth" link lists, a
     * sidebar of duplicated widget headings, a breadcrumb, a consent modal
     * and a footer. Readability settles on a wrapper around most of it.
     */
    private fun linkFurnitureItem(n: Int, headline: String) =
        """<li><a href="/news/$n"><div><div><img src="/img/$n.jpg" alt="$headline"></div>""" +
            """<div><p>$headline</p><p>3 October 16:0$n</p></div></div></a></li>"""

    private val newsPage = """
        <html>
          <head><title>Harbour festival returns after six years, and the town is ready | Example News</title></head>
          <body>
            <dialog aria-label="Menu"><div><ul></ul></div></dialog>
            <div>
              <header><div><button><span>Menu</span></button></div></header>
              <div>
                <nav><div><a href="/news">News</a><ul>
                  <li><a href="/latest">Latest</a></li><li><a href="/society">Society</a></li>
                  <li><a href="/politics">Politics</a></li><li><a href="/business">Business</a></li>
                  <li><a href="/world">World</a></li><li><a href="/science">Science &amp; culture</a></li>
                  <li><a href="/sport">Sport</a></li><li><a href="/living">Living</a></li>
                  <li><a href="/depth">In depth</a></li><li><a href="/regions">Regions</a></li>
                  <li><a href="/video">Video &amp; shows</a></li>
                </ul></div></nav>
                <main><div><div>
                  <div>
                    <div><div>
                      <h1>Harbour festival returns after six years</h1>
                      <div><div><time>3 October 2026 5:02</time><button><span>Share</span></button></div>
                        <a href="/topics/harbour">Harbour</a></div>
                    </div></div>
                    <p>The harbour festival opens on Saturday for the first time in six years, and organisers expect boats from all along the coast to join the…</p>
                    <div><h3>Key words</h3><div><a href="/t/harbour">Harbour</a><a href="/t/festivals">Festivals</a></div></div>
                  </div>
                  <div><h2>Read next</h2><ul>
                    ${linkFurnitureItem(1, "Council votes to repaint the old lighthouse in its original colours")}
                    ${linkFurnitureItem(2, "Ferry timetable changes for the winter season announced")}
                    ${linkFurnitureItem(3, "Local bakery wins a regional prize for its seaweed bread")}
                    ${linkFurnitureItem(4, "School choir to sing at the opening of the new library")}
                  </ul></div>
                  <div><h2>In depth</h2><div><ul>
                    ${linkFurnitureItem(5, "Why the fishing fleet keeps shrinking")}
                    ${linkFurnitureItem(6, "The family that has kept the tide tables for a century")}
                    ${linkFurnitureItem(7, "What a quieter harbour sounds like at night")}
                  </ul><span><a href="/depth">More in-depth stories</a></span></div></div>
                  <div>
                    <div><div><h2>Latest video</h2></div><div><h2>Latest video</h2></div>
                      <span><a href="/video">Watch the videos</a></span></div>
                    <div><h2>Weather</h2><h2>Weather</h2><span><a href="/weather">Check the forecast</a></span></div>
                    <div><h2>Latest news</h2><h2>Latest news</h2><ul>
                      ${linkFurnitureItem(8, "Road closed after a landslip near the quarry")}
                      ${linkFurnitureItem(9, "Rowing club celebrates its fiftieth year")}
                    </ul><span><a href="/latest">All the latest news</a></span></div>
                  </div>
                </div></div></main>
                <nav aria-label="Breadcrumb"><ol>
                  <li><a href="/">Example News home</a></li><li><a href="/world">World news list</a></li>
                  <li>Harbour festival returns after six years</li>
                </ol></nav>
              </div>
              <dialog>
                <h2>Before you continue</h2>
                <p>Example News is free for everyone to read, but some services need an account, and you can read more about how we use your data on our policy pages before you continue.</p>
                <h3>Services you can use</h3><p>Live streams of every programme</p>
                <p>Tick the box to continue</p>
              </dialog>
              <footer><p>Copyright Example News. All rights reserved.</p></footer>
            </div>
          </body>
        </html>
    """.trimIndent()

    @Test
    fun `nav, footer and dialog landmarks are never read out`() {
        val texts = (extract(newsPage) as ExtractionResult.Success).blocks.map { it.text }

        for (chrome in listOf("Sport", "Regions", "Video & shows", "World news list")) {
            assertFalse("menu item '$chrome' leaked into $texts", chrome in texts)
        }
        assertTrue("$texts", texts.none { "Before you continue" in it || "Tick the box" in it })
        assertTrue("$texts", texts.none { "Copyright" in it })
        // The article itself survives: headline, date line, teaser.
        assertEquals("Harbour festival returns after six years", texts[0])
        assertEquals("3 October 2026 5:02", texts[1])
        assertTrue("$texts", texts[2].startsWith("The harbour festival opens on Saturday"))
    }

    @Test
    fun `link lists, tag clouds and the widget headings over them are not read out`() {
        val result = extract(newsPage) as ExtractionResult.Success

        assertEquals(
            listOf(
                ArticleBlock.Heading(1, "Harbour festival returns after six years"),
                ArticleBlock.Paragraph("3 October 2026 5:02"),
            ),
            result.blocks.take(2),
        )
        assertTrue(result.blocks[2].text.startsWith("The harbour festival opens on Saturday"))
        assertEquals("${result.blocks}", 3, result.blocks.size)
    }

    @Test
    fun `a paragraph with inline links and a plain bulleted list are kept`() {
        val html = page(
            title = "Festival guide",
            body = """
                <p>${filler(2)}</p>
                <p>The <a href="/council">town council</a> said on <a href="/tuesday">Tuesday</a> that the <a href="/quay">old quay</a> will be closed to cars for the whole weekend.</p>
                <h2>What to bring</h2>
                <ul><li>A warm coat, because the wind off the water is cold.</li><li>Cash for the food stalls.</li><li>Ear plugs for the fireworks.</li></ul>
                <h2>Where to eat</h2>
                <ul><li><a href="/bakery">The bakery on Quay Street</a>, open from seven until late.</li><li><a href="/cafe">The harbour café</a>, which serves soup and fresh bread all day.</li></ul>
                <p>${filler(2)}</p>
            """.trimIndent(),
        )
        val result = extract(html) as ExtractionResult.Success
        val texts = result.blocks.map { it.text }

        assertTrue(texts.any { it.startsWith("The town council said on Tuesday that the old quay") })
        assertTrue(ArticleBlock.Heading(2, "What to bring") in result.blocks)
        assertTrue(ArticleBlock.ListItem("Cash for the food stalls.") in result.blocks)
        assertTrue(ArticleBlock.Heading(2, "Where to eat") in result.blocks)
        assertEquals("$texts", 5, result.blocks.count { it is ArticleBlock.ListItem })
    }

    @Test
    fun `a list of links that a paragraph introduces with a colon is kept`() {
        val html = page(
            title = "Twin towns",
            body = """
                <p>${filler(3)}</p>
                <p>The town is twinned with:</p>
                <ul><li><a href="/a">Portwenn</a></li><li><a href="/b">Saltmarsh</a></li><li><a href="/c">Gullhaven</a></li></ul>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )
        val texts = (extract(html) as ExtractionResult.Success).blocks.map { it.text }

        assertTrue("$texts", texts.containsAll(listOf("Portwenn", "Saltmarsh", "Gullhaven")))
    }

    @Test
    fun `a related-links box mid-article goes, heading and all, and the article continues`() {
        val html = page(
            title = "Harbour",
            body = """
                <h2>The quay</h2>
                <p>${filler(3)}</p>
                <div><h3>Related</h3><ul>
                  <li><a href="/r/1">Lighthouse to be repainted in its original colours</a></li>
                  <li><a href="/r/2">Ferry timetable changes for winter</a> 2 days ago</li>
                </ul></div>
                <h2>The boats</h2>
                <p>${filler(3)}</p>
                <p><a href="/home">Home</a></p><p><a href="/news">News</a></p><p><a href="/sport">Sport</a></p>
                <p><a href="/t/boats">Boats</a> · <a href="/t/harbour">Harbour</a></p>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )
        val result = extract(html) as ExtractionResult.Success
        val texts = result.blocks.map { it.text }

        assertTrue("$texts", texts.none { "Lighthouse" in it || "Ferry" in it || it == "Related" })
        assertTrue("$texts", texts.none { it in listOf("Home", "News", "Sport") || "Boats ·" in it })
        assertEquals(
            listOf("Heading", "Paragraph", "Heading", "Paragraph", "Paragraph"),
            result.blocks.map { it::class.simpleName },
        )
    }

    @Test
    fun `a related-posts heading over a link list still ends the article`() {
        val html = page(
            title = "Harbour",
            body = """
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
                <h2>Related posts</h2>
                <ul><li><a href="/r/1">Lighthouse to be repainted</a></li><li><a href="/r/2">Ferry times change</a></li></ul>
                <h2>Comments</h2>
                <p>Great piece, thanks for writing it, I learned a lot about the harbour today.</p>
            """.trimIndent(),
        )
        val texts = (extract(html) as ExtractionResult.Success).blocks.map { it.text }

        assertEquals("$texts", 3, texts.size)
        assertTrue(texts.all { it.startsWith("This is filler sentence") })
    }

    @Test
    fun `aside and navigation or complementary roles inside the article are dropped`() {
        val html = page(
            title = "Landmarks",
            body = """
                <p>${filler(3)}</p>
                <aside><p>Sponsored: a word from our partners, who make fine boats.</p></aside>
                <div role="complementary"><p>Related: another story you might enjoy reading.</p></div>
                <div role="navigation"><p>Previous page, next page, back to the top.</p></div>
                <p>${filler(3)}</p>
            """.trimIndent(),
        )
        val texts = (extract(html) as ExtractionResult.Success).blocks.map { it.text }

        assertEquals("$texts", 2, texts.size)
        assertTrue(texts.all { it.startsWith("This is filler sentence") })
    }

    // -- text loose in a div (#409) ------------------------------------------

    private fun texts(html: String) = (extract(html) as ExtractionResult.Success).blocks.map { it.text }

    private fun assertBlock(expected: String, texts: List<String>) =
        assertTrue("missing '$expected' in $texts", expected in texts)

    @Test
    fun `a div paragraph with a link and bold words is one whole sentence`() {
        val texts = texts(
            page(
                title = "Council",
                body = """
                    <div>${filler(3)}</div>
                    <div>The council, led by <a href="/jones">Mayor Jones</a>, voted <b>against</b> the plan on Tuesday.</div>
                    <div>${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertBlock("The council, led by Mayor Jones, voted against the plan on Tuesday.", texts)
        assertEquals("$texts", 3, texts.size)
    }

    @Test
    fun `a div opening the article keeps its linked words`() {
        val texts = texts(
            page(
                title = "Council",
                body = """
                    <div>The council, led by <a href="/jones">Mayor Jones</a>, voted <b>against</b> the plan on Tuesday.</div>
                    <div>${filler(3)}</div>
                    <div>${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertEquals("The council, led by Mayor Jones, voted against the plan on Tuesday.", texts.first())
    }

    @Test
    fun `a br br post keeps every linked and bold word, the first paragraph included`() {
        val texts = texts(
            page(
                title = "Post",
                body = """
                    <div class="post-body">The <b>old</b> quay, says <a href="/a">the harbour office</a>, will stay shut. ${filler(1)}<br><br>
                    A <i>second</i> thing, says <a href="/b">the mayor</a>, is the ferry.<br/>It still runs. ${filler(1)}<br />&nbsp;<br />
                    ${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertEquals("$texts", 3, texts.size)
        assertTrue("$texts", texts[0].startsWith("The old quay, says the harbour office, will stay shut. This is"))
        assertTrue("$texts", texts[1].startsWith("A second thing, says the mayor, is the ferry. It still runs. This is"))
    }

    @Test
    fun `nested spans, and line breaks wrapped in them, are read as paragraphs`() {
        val texts = texts(
            page(
                title = "Post",
                body = """
                    <div><span style="font-size: large"><span>The ferry <span><a href="/f">to the island</a></span> is <b><i>not</i></b> running.</span></span><span><br></span><span><br></span><span>It <a href="/r">resumes</a> in May, weather permitting. ${filler(1)}</span></div>
                    <div><span>One long line, ${filler(1)}<br><br>Two, with <a href="/x">a link</a>, ${filler(1)}</span></div>
                    <div>${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertEquals("$texts", 5, texts.size)
        assertEquals("The ferry to the island is not running.", texts[0])
        assertTrue("$texts", texts[1].startsWith("It resumes in May, weather permitting."))
        assertTrue("$texts", texts[2].startsWith("One long line, This is"))
        assertTrue("$texts", texts[3].startsWith("Two, with a link, This is"))
    }

    @Test
    fun `loose text between blocks of one div is kept whole, in order`() {
        val texts = texts(
            page(
                title = "Mixed",
                body = """
                    <div>
                      <p>${filler(3)}</p>
                      Loose words, with <a href="/x">a link</a> and <em>stress</em>, follow the paragraph.
                      <h2>Section</h2>
                      <a href="/y">Linked first</a>, then plain words that end the sentence.
                      <p>${filler(3)}</p>
                    </div>
                """.trimIndent(),
            ),
        )
        assertEquals(
            listOf(
                "Loose words, with a link and stress, follow the paragraph.",
                "Section",
                "Linked first, then plain words that end the sentence.",
            ),
            texts.subList(1, 4),
        )
        assertEquals("$texts", 5, texts.size)
    }

    @Test
    fun `rows of links in divs are still dropped`() {
        val html = page(
            title = "Harbour",
            body = """
                <div>${filler(3)}</div>
                <div><a href="/more">More harbour stories</a></div>
                <div><a href="/t/boats">Boats</a> <a href="/t/quay">Quay</a></div>
                <div><a href="/t/fish">Fish</a> | <a href="/t/nets">Nets</a> &middot; <a href="/t/crew">Crew</a></div>
                <div>» <a href="/next">Next page</a></div>
                <div>Related: <a href="/r/1">Harbour wall collapses after the storm</a></div>
                <div>Share this: <a href="/s/f">Facebook</a> <a href="/s/m">Email</a></div>
                <div>Tags: <a href="/t/boats">boats</a>, <a href="/t/quay">quay</a>.</div>
                <div>Read more: <a href="/r/2">Will the ferry fares rise?</a></div>
                <div>Filed under <a href="/c/news">News</a> | <a href="/c#respond">Leave a comment</a></div>
                <div><a href="/">Home</a> &gt; <a href="/news">News</a> &gt; <a href="/news/local">Local</a> &gt; The bridge that closed for repairs in the spring</div>
                <div><svg><title>Clock icon</title></svg><template>Hello {{name}}</template></div>
                <div><span><a href="/t/tide">Tide</a></span></div>
                <div>${filler(3)}</div>
            """.trimIndent(),
        )
        val texts = texts(html)
        assertEquals("$texts", 2, texts.size)
        assertTrue("$texts", texts.all { it.startsWith("This is filler sentence") })
    }

    // -- pages wrapped in one form (#431) -------------------------------------

    /** WebForms and older SharePoint put the whole page in one form. */
    @Test
    fun `a page wrapped in one form is read, without its controls`() {
        val html = """
            <html><head><title>Bridge closed for repairs</title></head><body>
              <form method="post" action="./story.aspx" id="aspnetForm">
                <div class="aspNetHidden"><input type="hidden" name="__VIEWSTATE" value="abc"></div>
                <div id="top"><input type="text" name="q"><input type="submit" value="Search"></div>
                <div id="content">
                  <h1>Bridge closed for repairs</h1>
                  <p>The old bridge, which carries the coast road, is closed. ${filler(2)}</p>
                  <p>${filler(3)}</p>
                </div>
              </form>
            </body></html>
        """.trimIndent()
        val texts = texts(html)
        assertTrue("$texts", texts.any { it.startsWith("The old bridge, which carries the coast road, is closed.") })
        assertEquals("$texts", 2, texts.size)
    }

    @Test
    fun `a form around only the article is read, not the furniture beside it`() {
        val menu = (1..12).joinToString("") { "<p>Department $it of the town, with its own page and opening hours.</p>" }
        val html = """
            <html><head><title>Bridge closed</title></head><body>
              <div id="menu">$menu</div>
              <form action="./story.aspx"><article>
                <p>The old bridge, which carries the coast road, is closed. ${filler(2)}</p>
                <p>${filler(3)}</p>
              </article></form>
            </body></html>
        """.trimIndent()
        val texts = texts(html)
        assertTrue("$texts", texts.any { it.startsWith("The old bridge, which carries the coast road, is closed.") })
    }

    @Test
    fun `search, newsletter and comment forms are still dropped`() {
        val html = page(
            title = "Harbour",
            body = """
                <p>${filler(3)}</p>
                <form action="/news"><h3>Our newsletter</h3><p>Get the harbour news every Friday, free of charge, in your inbox.</p><input name="mail"></form>
                <p>${filler(3)}</p>
                <form action="/comment"><h2>Leave a reply</h2><p>Your address will not be published, and required fields are marked.</p><textarea></textarea></form>
            """.trimIndent(),
        )
        val texts = texts(html)
        assertEquals("$texts", 2, texts.size)
    }

    @Test
    fun `a sentence that is mostly a link is kept`() {
        val texts = texts(
            page(
                title = "Council",
                body = """
                    <div>${filler(3)}</div>
                    <div>Read <a href="/s">the council's full statement on the harbour wall</a>.</div>
                    <div><a href="/m">Mayor Jones and the harbour master</a> said:</div>
                    <div>${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertEquals("$texts", 4, texts.size)
        assertBlock("Read the council's full statement on the harbour wall.", texts)
        assertBlock("Mayor Jones and the harbour master said:", texts)
    }

    /** Text that isn't a finished sentence is still text: no word of it may go missing. */
    @Test
    fun `loose text with links is kept when it ends without a full stop`() {
        val texts = texts(
            page(
                title = "Steps",
                body = """
                    <div>${filler(3)}
                      <h2>Step 1</h2>Download <a href="/i">the installer package</a> and do not run it yet
                      <h2>Step 2</h2>Run <a href="/s">the setup program as an administrator</a>
                      <h2>The vote</h2>The council, led by <a href="/j">the former mayor Jones</a>, voted against
                      <ul><li>the new bridge, which would cost too much</li></ul>
                      <h2>The quay</h2>The quay is shut, says <a href="/o">the harbour office</a>.<sup><a href="#1">1</a></sup>
                      <p>${filler(3)}</p>
                    </div>
                """.trimIndent(),
            ),
        )
        assertBlock("Download the installer package and do not run it yet", texts)
        assertBlock("Run the setup program as an administrator", texts)
        assertBlock("The council, led by the former mayor Jones, voted against", texts)
        assertBlock("The quay is shut, says the harbour office.1", texts)
    }

    @Test
    fun `a long cookie consent form beside the article is still dropped`() {
        val html = page(
            title = "Harbour",
            body = """
                <p>${filler(3)}</p>
                <p>${filler(3)}</p>
                <form action="/consent"><h2>Cookies</h2><p>We and our partners store data on your device. ${filler(5)}</p><button>Accept</button></form>
            """.trimIndent(),
        )
        val texts = texts(html)
        assertEquals("$texts", 2, texts.size)
    }

    /** Nothing but a sign-in form is still "no article", not its field labels read out. */
    @Test
    fun `a sign-in page is still no article`() {
        val countries = (1..80).joinToString("") { "<option>Country number $it</option>" }
        val html = """
            <html><head><title>Sign in</title></head><body><form action="/login">
              <h1>Sign in</h1><p>Use your library card to sign in.</p>
              <label>Card number</label><input name="card"><select>$countries</select><button>Sign in</button>
            </form></body></html>
        """.trimIndent()
        assertEquals(ExtractionResult.ExtractionFailed, extract(html))
    }

    // -- markup that broke the parse (#448) ------------------------------------

    @Test
    fun `a noscript image with a quote in its address does not fail the page`() {
        for (quote in listOf("'", "&quot;")) {
            val html = page(
                title = "Town hall",
                body = """
                    <p>${filler(3)}</p>
                    <noscript><img src="/img/mayor${quote}s-office.jpg"></noscript>
                    <p>${filler(3)}</p>
                """.trimIndent(),
            )
            assertEquals(quote, 2, texts(html).size)
        }
    }

    // -- an article inside a noscript (#453) -------------------------------------

    @Test
    fun `a post kept in a noscript is read when the page has nothing else`() {
        val html = """
            <html><head><title>Testing on the toilet</title></head><body>
              <noscript><img src="/count.gif"></noscript>
              <div class="post"><h2>Testing on the toilet</h2><div class="post-body">
                <script type="text/template"><p>${filler(3)}</p></script>
                <noscript><p>${filler(3)}</p><img src="/a'b.png"><p>${filler(4)}</p></noscript>
              </div></div>
              <div id="comments"><h4>2 comments :</h4><p>Nice post, thanks.</p></div>
            </body></html>
        """.trimIndent()
        val texts = texts(html)
        assertTrue("$texts", filler(3).trim() in texts && filler(4).trim() in texts)
    }

    /** The comments count as text, so the page wasn't empty and only they were read. */
    @Test
    fun `a post kept in a noscript is read without its many comments`() {
        val comments = "<div id=\"comments\"><ol>" + (1..20).joinToString("") { "<li><p>Reader $it says: ${filler(2)}</p></li>" } + "</ol></div>"
        val post = "<noscript><p>${filler(3)}</p><p>${filler(4)}</p></noscript>"
        val teaser = "<noscript><p>${filler(3).replace("filler", "teaser")}</p></noscript>"
        for (body in listOf(
            "<div itemprop=\"articleBody\">$post</div>$comments",
            "<article><h2>Harbour</h2><span>3 May</span>$post$comments</article>",
            "<main><h1>Harbour</h1>$post$comments</main>",
            "<article>$teaser</article><article>$post$comments</article>",
        )) {
            val texts = texts("<html><head><title>Harbour</title></head><body>$body</body></html>")
            assertEquals("$texts", listOf(filler(3), filler(4)), texts.filter { it != "Harbour" && it != "3 May" })
        }
    }

    /** A page that shows its article stays as it is, whatever its noscripts hold. */
    @Test
    fun `a noscript in a card or full of headings leaves the article as it was`() {
        val headings = (1..8).joinToString("") { "<h3>A heading of the hidden copy, number $it, that goes on for a good while</h3><p>Text.</p>" }
        fun result(noscript: String, around: (String, String) -> String) =
            extract("<html><head><title>Harbour</title></head><body>${around("<p>${filler(5)}</p><p>${filler(4)}</p>", noscript)}</body></html>")
        for (around in listOf<(String, String) -> String>(
            { post, noscript -> "<div>$post</div><article class=\"card\">$noscript</article>" },
            { post, noscript -> "<article>$post$noscript</article>" },
        )) {
            for (inside in listOf("<p>${filler(3)}</p>", headings)) {
                assertEquals(result("", around), result("<noscript>$inside</noscript>", around))
            }
        }
    }

    @Test
    fun `a longer noscript that is a menu or a notice does not hide the post`() {
        val post = "<article><noscript><p>${filler(3)}</p><p>${filler(4)}</p></noscript></article>"
        for (other in listOf(
            "<noscript><p>JavaScript is off in this browser. ${filler(5)}</p></noscript>",
            "<nav><noscript><p>${filler(8)}</p></noscript></nav>",
            "<div><noscript><p>${filler(8)}</p></noscript></div>",
        )) {
            assertEquals(listOf(filler(3), filler(4)), texts("<html><head><title>Harbour</title></head><body>$other$post</body></html>"))
        }
    }

    @Test
    fun `a short notice in a noscript is not the article, however empty the article is`() {
        val notice = "<noscript><p>Please enable JavaScript to read this story. Subscribers can sign in.</p></noscript>"
        val body = "<article>$notice</article><div><p>${filler(3)}</p><p>${filler(4)}</p></div>"
        val texts = texts("<html><head><title>Harbour</title></head><body>$body</body></html>")
        assertEquals("$texts", listOf(filler(3), filler(4)), texts)
    }

    @Test
    fun `a noscript beside a readable page is left out`() {
        val body = "<p>${filler(3)}</p><p>${filler(3)}</p>"
        val plain = extract(page(title = "Harbour", body = body))
        val notice = "<noscript><p>Our menu needs a script. ${filler(8)}</p></noscript>"
        assertEquals(plain, extract(page(title = "Harbour", body = notice + body)))
        assertEquals(plain, extract(page(title = "Harbour", body = body + notice)))
    }

    @Test
    fun `a page that only asks for JavaScript is still no article`() {
        val html = """
            <html><head><title>App</title></head><body>
              <noscript><p>You need to enable JavaScript to run this app.</p></noscript><div id="root"></div>
            </body></html>
        """.trimIndent()
        assertEquals(ExtractionResult.ExtractionFailed, extract(html))
        assertEquals(ExtractionResult.ExtractionFailed, extract(html.replace("this app.", "this app. ${filler(4)}")))
    }

    // -- definition lists and other loose text (#436) --------------------------

    @Test
    fun `a definition list is read, terms and definitions in order`() {
        val texts = texts(
            page(
                title = "Glossary",
                body = """
                    <p>${filler(3)}</p>
                    <dl>
                      <dt>Neap tide</dt><dd>The <a href="/tide">tide</a> with the smallest range, a week after the spring tide.</dd>
                      <dt><b>Slack water</b></dt><dd><p>The short time when the tide turns.</p></dd>
                    </dl>
                    <p>${filler(3)}</p>
                """.trimIndent(),
            ),
        )
        assertEquals(
            listOf(
                "Neap tide",
                "The tide with the smallest range, a week after the spring tide.",
                "Slack water",
                "The short time when the tide turns.",
            ),
            texts.subList(1, 5),
        )
    }

    @Test
    fun `a definition that is only links is read, a menu written as a definition list is not`() {
        val texts = texts(
            page(
                title = "Film",
                body = """
                    <p>${filler(3)}</p>
                    <dl><dt>Director of the film</dt><dd><a href="/r">Jane Roe</a></dd>
                      <dt>Actors in the film</dt><dd><a href="/a">Ann Poe</a>, <a href="/b">Bob Coe</a></dd><dt>Year</dt><dd>1980</dd>
                      <dt>Music of the film</dt><dd><div><a href="/m">Max Doe</a></div></dd></dl>
                    <p>${filler(3)}</p>
                    <dl><dt><a href="/n">News</a></dt><dd><a href="/n/l">Local</a></dd><dt><a href="/s">Sport</a></dt></dl>
                    <p>${filler(3)}</p>
                """.trimIndent(),
            ),
        )
        assertEquals(
            listOf(
                "Director of the film", "Jane Roe", "Actors in the film", "Ann Poe, Bob Coe",
                "Year", "1980", "Music of the film", "Max Doe",
            ),
            texts.subList(1, 9),
        )
        assertEquals("$texts", 11, texts.size)
    }

    @Test
    fun `text loose in a section or the article itself is read`() {
        val texts = texts(
            page(
                title = "Loose",
                body = """
                    Loose in the article, with <a href="/x">a link</a> in it.
                    <p>${filler(3)}</p>
                    <section><span>Loose in a section, in a span.</span></section>
                    <section>${filler(2)}</section>
                """.trimIndent(),
            ),
        )
        assertEquals("Loose in the article, with a link in it.", texts.first())
        assertBlock("Loose in a section, in a span.", texts)
        assertEquals("$texts", 4, texts.size)
    }

    /** Old sites lay the whole page out in a table: its cell is a container, not data. */
    @Test
    fun `text in a layout table's cell is read, br br paragraphs included`() {
        val html = """
            <html><head><title>Essay</title></head><body><table><tr valign="top"><td width="435"><font size="2">
              It began with a boat, and <a href="/b">a borrowed oar</a>. ${filler(1)}<br><br>
              Then came the <i>second</i> boat. ${filler(2)}<br><br>${filler(3)}
            </font></td></tr></table></body></html>
        """.trimIndent()
        val texts = texts(html)
        assertEquals("$texts", 3, texts.size)
        assertTrue("$texts", texts[0].startsWith("It began with a boat, and a borrowed oar. This is"))
        assertTrue("$texts", texts[1].startsWith("Then came the second boat. This is"))
    }

    @Test
    fun `an image's caption is left out, in a figure or in Blogger's caption table`() {
        val texts = texts(
            page(
                title = "Boats",
                body = """
                    <div>${filler(3)}</div>
                    <table class="tr-caption-container"><tr><td><a href="/b.jpg"><img src="/b.jpg"></a></td></tr>
                    <tr><td class="tr-caption">Boats at <a href="/q">the quay</a> in May.</td></tr></table>
                    <figure><img src="/c.jpg"><figcaption>The <b>old</b> ferry, <a href="/f">moored</a>.</figcaption></figure>
                    <div>${filler(3)}</div>
                """.trimIndent(),
            ),
        )
        assertEquals("$texts", 2, texts.size)
    }

    @Test
    fun `a layout table that holds a data table still lays the page out`() {
        val html = """
            <html><head><title>Essay</title></head><body><table><tr><td>
              It began with a boat, and <a href="/b">a borrowed oar</a>. ${filler(1)}<br><br>${filler(3)}
              <table><tr><th>Day</th></tr><tr><td>Monday, <b>calm</b></td></tr></table>
            </td></tr></table></body></html>
        """.trimIndent()
        val texts = texts(html)
        assertTrue("$texts", texts[0].startsWith("It began with a boat, and a borrowed oar. This is"))
        assertTrue("$texts", texts.none { "Monday" in it })
    }

    /** Whether tables of figures are read out is still undecided: nothing changes for them. */
    @Test
    fun `a data table's cells are still left out`() {
        val texts = texts(
            page(
                title = "Tides",
                body = """
                    <p>${filler(3)}</p>
                    <table><tr><th>Day</th><th>High water</th></tr><tr><td>Monday</td><td>Six <b>twenty</b></td></tr></table>
                    <table><tr><td>Tuesday six forty, with a high water of four metres.</td></tr><tr><td>Wednesday seven, with <b>a lower one</b>.</td></tr></table>
                    <p>${filler(3)}</p>
                """.trimIndent(),
            ),
        )
        assertEquals("$texts", 2, texts.size)
    }

    /** So are plain-text pages. */
    @Test
    fun `a plain text page is still not an article`() {
        val text = (filler(4) + "\n\n" + filler(4)).toByteArray()
        assertEquals(
            ExtractionResult.ExtractionFailed,
            extractor.extract(text, BASE_URL, contentType = "text/plain; charset=utf-8"),
        )
    }

    // -- failure modes -----------------------------------------------------

    @Test
    fun `empty input fails extraction`() {
        assertEquals(ExtractionResult.ExtractionFailed, extractor.extract(ByteArray(0), BASE_URL))
    }

    @Test
    fun `binary garbage fails extraction rather than throwing`() {
        val garbage = ByteArray(512) { (it * 31 % 256 - 128).toByte() }
        assertEquals(ExtractionResult.ExtractionFailed, extractor.extract(garbage, BASE_URL))
    }

    @Test
    fun `a page with no text content fails extraction`() {
        val html = "<html><head><title>Nothing</title></head><body><div></div></body></html>"
        assertEquals(ExtractionResult.ExtractionFailed, extract(html))
    }
}
