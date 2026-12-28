package app.marmalade.tts.reader

import app.marmalade.tts.preprocessing.RegexClasses.SPACE
import app.marmalade.tts.service.SpeakDispatcher
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import javax.inject.Inject
import javax.inject.Singleton
import net.dankito.readability4j.Readability4J
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// -----------------------------------------------------------------------------
// ArticleExtractor — raw page bytes → typed reading blocks.
//
// Two-stage, both stages jsoup:
//   1. Parse the fetched bytes (Readability4J needs a Document, and jsoup's
//      stream parser is the only thing that gets the charset right — see
//      below), drop the reference/navigation furniture Readability keeps
//      (nav/aside/footer landmarks, infoboxes, navboxes, footnote markers —
//      see removeNoise), put loose text into paragraphs (LooseText), then run
//      Readability4J over it to strip nav/ads/comments.
//   2. Re-parse Readability's cleaned HTML and walk it into typed blocks,
//      dropping the link furniture it leaves in (link lists, tag clouds and
//      the headings over them — see LinkFurniture), then run ArticleCleanup
//      over the list to drop the rest (site headers, credits, references
//      lists).
//
// The app NEVER renders the extracted HTML. The reader UI composes native
// Compose text from these blocks, which means no WebView, no page JS, no
// remote resource loading — the privacy posture the fetcher establishes
// isn't quietly undone at the render step. It also gives the playback
// pipeline exactly what it needs: an ordered list of speakable units.
//
// Text-only in v1: images are dropped, not downloaded (they live on
// third-party CDNs; skipping them keeps "we contact only the shared host"
// literally true).
//
// Every block fits in one speak request: a block longer than the service's
// per-request cap (SpeakDispatcher.MAX_TEXT_LENGTH) is split into several
// blocks of the same type, at sentence boundaries, so none of it is dropped.
// -----------------------------------------------------------------------------

/** One speakable unit of an extracted article, in document order. */
sealed class ArticleBlock {

    /** The block's text, whitespace-collapsed and trimmed. Never blank. */
    abstract val text: String

    /** `h1`–`h6`. [level] is 1–6. */
    data class Heading(val level: Int, override val text: String) : ArticleBlock()

    /** `p`. The workhorse — most of an article is these. */
    data class Paragraph(override val text: String) : ArticleBlock()

    /** `li`, from either an ordered or unordered list. */
    data class ListItem(override val text: String) : ArticleBlock()

    /** `blockquote`, flattened to its full text (nested `p`s included). */
    data class Quote(override val text: String) : ArticleBlock()
}

/** Outcome of an [ArticleExtractor.extract]. */
sealed class ExtractionResult {

    /**
     * Article extracted.
     *
     * [totalTextChars] is the sum of every surviving block's length — counted
     * after [ArticleCleanup], so it measures what will be read aloud. It is a
     * raw quality signal, nothing more: the "this is too short, offer
     * open-in-browser" threshold lives in ReaderViewModel, because how short is
     * too short depends on what the UI wants to do about it.
     */
    data class Success(
        val title: String?,
        val byline: String?,
        val blocks: List<ArticleBlock>,
        val totalTextChars: Int,
    ) : ExtractionResult()

    /** Readability found no article, or the cleaned content held no text. */
    object ExtractionFailed : ExtractionResult()
}

/**
 * Turns fetched page bytes into an ordered list of [ArticleBlock]s.
 *
 * Pure logic — no I/O, no Android dependencies — so it unit-tests against
 * inline HTML fixtures. Injected by constructor; stateless and thread-safe.
 */
@Singleton
open class ArticleExtractor @Inject constructor() {

    /**
     * Extract the article from [bytes], which were fetched from [finalUrl]
     * (post-redirect — it is the base URI for relative links and the URL
     * Readability4J uses for its own resolution).
     *
     * [bytes] must be the undecoded response body. The charset comes from, in
     * order: a BOM, the `charset=` parameter of the HTTP [contentType], then
     * the document's own `<meta charset>` — the precedence browsers use, and
     * the only way an ISO-8859-1 or Shift_JIS page comes out with its accents
     * intact. jsoup applies the BOM and meta steps itself.
     */
    open fun extract(
        bytes: ByteArray,
        finalUrl: String,
        contentType: String? = null,
    ): ExtractionResult {
        return try {
            extractFrom(bytes, finalUrl, contentType)
        } catch (t: Throwable) {
            // jsoup, Readability4J and the walk all go through arbitrary
            // hostile markup. One of them blowing up (out of memory included)
            // is a failed extraction, not a crash.
            ExtractionResult.ExtractionFailed
        }
    }

    private fun extractFrom(bytes: ByteArray, finalUrl: String, contentType: String?): ExtractionResult {
        // charsetName = null → detect from BOM / meta / default UTF-8. A
        // named charset skips the meta sniff but still loses to a BOM.
        fun parse() = Jsoup.parse(ByteArrayInputStream(bytes), charsetOf(contentType), finalUrl)

        val document = parse()
        val written = articleNoscript(document) ?: return extractFrom(document, finalUrl, contentType)
        // Some blogs (Google's) write the post with a script and keep the
        // readable copy in a noscript (#453). That is the post when the page
        // gives next to nothing without it. Readers' comments aren't the post
        // either, but only an article element that is empty beside its
        // noscript shows that they are all there is.
        val writtenChars = written.text().length
        val whole = isWholeArticle(written)
        val result = extractFrom(document, finalUrl, contentType)
        val rest = if (whole) extractFrom(parse().also(::removeComments), finalUrl, contentType) else result
        if (textChars(rest) >= (if (whole) writtenChars else NEXT_TO_NO_TEXT_CHARS)) return result

        val shown = parse()
        articleNoscript(shown)?.let {
            // A quote in an image's address fails Readability4J (#448).
            it.select("img").remove()
            it.unwrap()
        }
        removeComments(shown)
        return extractFrom(shown, finalUrl, contentType).takeIf { textChars(it) > textChars(rest) } ?: result
    }

    /**
     * The `noscript` that holds the post: one in an otherwise empty article
     * element before any other, then the longest. It has an article's worth of text, so
     * it isn't an image's fallback or a paywall's line. "JavaScript is disabled
     * in this browser …" can be longer, but it names JavaScript, in any language.
     */
    private fun articleNoscript(document: Document): Element? =
        document.body().select("noscript").filter {
            val letters = noscriptLetters(it)
            letters >= ARTICLE_MIN_LETTERS && it.closest("$LANDMARK_SELECTOR, $NOISE_SELECTOR, $COMMENTS_SELECTOR") == null &&
                (letters >= NOTICE_MAX_LETTERS || !it.text().contains("javascript", ignoreCase = true))
        }.maxWithOrNull(compareBy(::isWholeArticle, ::noscriptLetters))

    /** [LooseText.letters] counts none in a `noscript`, so its children's. */
    private fun noscriptLetters(noscript: Element): Int = noscript.childNodes().sumOf(LooseText::letters)

    /** Whether the article element around [noscript] has next to no text but it, headings and readers' comments aside. */
    private fun isWholeArticle(noscript: Element): Boolean {
        val article = noscript.closest("[itemprop~=articleBody], article, main") ?: return false
        val aside = article.select("$COMMENTS_SELECTOR, h1, h2, h3, h4, h5, h6").filter { it.closest("noscript") == null }
        val counted = aside.filter { element -> element.parents().none { it in aside } }.sumOf(LooseText::letters)
        return LooseText.letters(article) - counted < BESIDE_NOSCRIPT_MAX_LETTERS
    }

    private fun removeComments(document: Document) {
        document.select(COMMENTS_SELECTOR).remove()
    }

    private fun textChars(result: ExtractionResult): Int = (result as? ExtractionResult.Success)?.totalTextChars ?: 0

    private fun extractFrom(document: Document, finalUrl: String, contentType: String?): ExtractionResult {
        // Before Readability, not after: its cleaned HTML has lost the
        // class names these rules key on.
        removeNoise(document)
        // Not a plain-text page, nor a body that is one text and no element:
        // there is no markup to make sense of.
        if (!isPlainText(contentType) && document.body().childrenSize() > 0) LooseText.wrap(document.body())
        val article = Readability4J(finalUrl, document).parse()

        val cleanedHtml = article.contentWithDocumentsCharsetOrUtf8
        if (cleanedHtml.isNullOrBlank()) return ExtractionResult.ExtractionFailed

        val title = article.title?.let(::normalise)?.takeIf { it.isNotEmpty() }
        val byline = article.byline?.let(::normalise)?.takeIf { it.isNotEmpty() }

        val walked = mutableListOf<LinkFurniture.Walked>()
        collectBlocks(Jsoup.parse(cleanedHtml, finalUrl).body(), walked)
        // extract → link furniture → title echo → junk filters → split →
        // count. The count comes last on purpose: it is the short-extraction
        // signal, so it has to describe what will be spoken, not what
        // Readability handed over.
        val blocks = ArticleCleanup.clean(LinkFurniture.drop(walked), title)
            .flatMap(::splitOversized)

        if (blocks.isEmpty()) return ExtractionResult.ExtractionFailed
        return ExtractionResult.Success(
            title = title,
            byline = byline,
            blocks = blocks,
            totalTextChars = blocks.sumOf { it.text.length },
        )
    }

    /**
     * Remove what is page furniture wherever it appears, before Readability
     * sees the page:
     *
     * - **Page landmarks that are never the article** ([LANDMARK_SELECTOR]):
     *   `nav`, `aside`, `footer`, `dialog` and their ARIA roles. Readability
     *   keeps them when it settles on a wrapper around the whole page — a
     *   news site's section menu arrived as seven one-word list items above
     *   the headline, its breadcrumb and consent modal after the body. An
     *   `aside` costs the occasional callout box; that trade is deliberate.
     * - **Reference and navigation boxes** by class name ([NOISE_SELECTOR]):
     *   infoboxes (a Wikipedia taxobox arrived as blocks like "C. ×
     *   aurantium", ", 1753", "List" and a long synonym list), navboxes,
     *   sidebars, hatnotes, edit links, reference lists; and Blogger's image
     *   captions (`tr-caption`, a table cell), left out like a `figcaption`.
     * - **Footnote markers**: `sup.reference`, and any superscript whose whole
     *   text is one bracketed marker — "[1]", "[a]", "[note 3]", "[citation
     *   needed]" — so "…and Mexico.[1]" isn't read out. Gone from the display
     *   too: the references they point at are cut by ArticleCleanup and the
     *   native reader can't follow them, so they would only dangle there.
     *   Bracketed text that isn't a lone superscript ("arr[1]" in prose) is
     *   left alone.
     * - **What isn't page text**: `template`, `datalist`, an icon's title in an
     *   `svg`.
     * - **`noscript`**: Readability drops them all too, but first looks each
     *   one's image up by its raw address, and a quote in that address fails
     *   the whole page (#448). One that holds the article itself is unwrapped
     *   before this ([articleNoscript], #453).
     * - **The one form around a whole page** loses its tag, not its content
     *   ([unwrapPageForm]).
     *
     * Tag-, role- and class-name based rather than site-specific; the
     * MediaWiki names cover every wiki running it, not just Wikipedia.
     */
    private fun removeNoise(document: Document) {
        document.select(LANDMARK_SELECTOR).remove()
        document.select(NOISE_SELECTOR).remove()
        document.select("sup")
            .filter { FOOTNOTE_MARKER.matches(normalise(it.text())) }
            .forEach { it.remove() }
        document.select("noscript, template, datalist, svg").remove()
        unwrapPageForm(document)
    }

    /**
     * Readability removes every `form` with all it holds. Older site software
     * (WebForms, SharePoint) puts the whole page in one, or the article, and
     * such a page always failed as "no article" (#431). A form is unwrapped
     * when it holds an `article` or `main`, when next to nothing is outside it,
     * or when most of the text and the page's `h1` are inside; and only with an
     * article's worth of text in it. So a search, comment, sign-in or cookie
     * consent form still goes.
     */
    private fun unwrapPageForm(document: Document) {
        val forms = document.select("form")
        if (forms.isEmpty()) return
        val pageLetters = LooseText.letters(document.body())
        for (form in forms) {
            val letters = LooseText.letters(form)
            if (letters < ARTICLE_MIN_LETTERS) continue
            val outside = pageLetters - letters
            val isPage = outside < ARTICLE_MIN_LETTERS ||
                form.selectFirst("article, main") != null ||
                (letters > outside && form.selectFirst("h1") != null)
            if (isPage) form.unwrap()
        }
    }

    /**
     * Walk [parent]'s children top-down, emitting a block for each
     * block-level element and recursing into everything else.
     *
     * The "don't descend into what you emitted" rule is what stops a
     * `<blockquote><p>…</p></blockquote>` appearing twice — once as a Quote
     * and again as a Paragraph. Readability's output is full of such
     * nesting, so this is not a theoretical case.
     *
     * Text still loose here, with no block wrapper, is dropped: [LooseText] has
     * put what reads as text into paragraphs, and left out what doesn't.
     *
     * Link lists and loose rows of links ([LinkFurniture]) are not walked;
     * each leaves a [LinkFurniture.Walked.Removed] marker in their place.
     */
    private fun collectBlocks(parent: Element, out: MutableList<LinkFurniture.Walked>) {
        for (child in parent.children()) {
            if (child.normalName() in LIST_TAGS && LinkFurniture.isLinkList(child)) {
                out.add(LinkFurniture.Walked.Removed)
                continue
            }
            val block = blockFor(child)
            when {
                block != null -> out.add(LinkFurniture.walked(block, child))
                LinkFurniture.isLooseLinkRow(child) -> out.add(LinkFurniture.Walked.Removed)
                else -> collectBlocks(child, out)
            }
        }
    }

    /**
     * Build a block for [element] if its tag is one we speak, else `null`
     * (meaning "recurse into it"). Blank blocks return `null` too — an empty
     * `<p>` is a spacer, not something to read aloud — which also makes the
     * walker descend into it, harmlessly, since it has no text.
     */
    private fun blockFor(element: Element): ArticleBlock? {
        val tag = element.normalName()
        // The tag first: reading a wrapper's text at every level re-reads the page.
        if (tag !in SPOKEN_TAGS) return null
        val text = normalise(element.text())
        if (text.isEmpty()) return null
        return when (tag) {
            "h1", "h2", "h3", "h4", "h5", "h6" ->
                ArticleBlock.Heading(level = tag[1].digitToInt(), text = text)
            "li" -> ArticleBlock.ListItem(text)
            "blockquote" -> ArticleBlock.Quote(text)
            else -> ArticleBlock.Paragraph(text)
        }
    }

    /**
     * Collapse every run of whitespace — including the non-breaking spaces
     * jsoup's `text()` preserves — to a single space, and trim.
     */
    private fun normalise(s: String): String =
        s.replace('\u00A0', ' ').replace(WHITESPACE, " ").trim()

    /**
     * [block] as one or more blocks of the same type, each short enough for a
     * single speak request. The reader speaks one request per block, and the
     * service would silently cut anything past [MAX_BLOCK_CHARS].
     */
    private fun splitOversized(block: ArticleBlock): List<ArticleBlock> {
        if (block.text.length <= MAX_BLOCK_CHARS) return listOf(block)
        return splitText(block.text, MAX_BLOCK_CHARS).map { part ->
            when (block) {
                is ArticleBlock.Heading -> block.copy(text = part)
                is ArticleBlock.Paragraph -> block.copy(text = part)
                is ArticleBlock.ListItem -> block.copy(text = part)
                is ArticleBlock.Quote -> block.copy(text = part)
            }
        }
    }

    companion object {
        private val WHITESPACE = Regex("[$SPACE]+")

        private val LIST_TAGS = setOf("ul", "ol", "dl")

        /** The tags [blockFor] makes a block of. */
        private val SPOKEN_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "li", "blockquote")

        /** Letters and digits a form or `noscript` must hold to be the article: a few sentences. */
        private const val ARTICLE_MIN_LETTERS = 250

        /** Fewer characters than this read from a page is next to nothing: a date, a byline, "Post a comment". */
        private const val NEXT_TO_NO_TEXT_CHARS = 250

        /** A `noscript` about JavaScript is a notice up to this length, an article above it. */
        private const val NOTICE_MAX_LETTERS = 1000

        /** An article element with fewer letters than this beside its `noscript` has only a date, a byline, a share button. */
        private const val BESIDE_NOSCRIPT_MAX_LETTERS = 100

        /** Readers' comments, as Blogger, WordPress and Disqus mark them. */
        private const val COMMENTS_SELECTOR =
            "#comments, .comments, .comments-area, .comments-section, .comment-section, .post-comments, " +
                ".comment-list, #disqus_thread, #respond, [itemprop=comment]"

        /** Page landmarks removed before extraction — see [removeNoise]. */
        private const val LANDMARK_SELECTOR =
            "nav, aside, footer, dialog, [role=navigation], [role=complementary]"

        /** Reference/navigation furniture removed before extraction — see [removeNoise]. */
        private const val NOISE_SELECTOR =
            ".infobox, .navbox, .vertical-navbox, .sidebar, .hatnote, " +
                ".mw-editsection, sup.reference, .reflist, ol.references, .tr-caption"

        /**
         * A superscript that is nothing but a footnote/editorial marker:
         * "[1]", "[12]", "[a]", "[note 3]", "[nb 1]", "[citation needed]",
         * "[clarification needed]", "[who?]".
         */
        private val FOOTNOTE_MARKER =
            Regex("""\[(?:[0-9]{1,3}|[a-z]|(?:note|nb|n) ?[0-9]{1,3}|[a-z][a-z ]{0,30}(?: needed|\?))]""")

        /** Longest block text the extractor emits — one speak request's worth. */
        internal const val MAX_BLOCK_CHARS = SpeakDispatcher.MAX_TEXT_LENGTH

        /**
         * A place a sentence ends: after `.!?…` (optionally followed by a
         * closing quote or bracket) and before whitespace, or straight after
         * CJK full-width terminators, which take no space.
         */
        private val SENTENCE_BREAK = Regex("(?<=[.!?…।॥]['\"’”“‘)\\]]?)[$SPACE]|(?<=[。！？])")

        /**
         * Split [text] into pieces of at most [max] chars, preferring the last
         * sentence end that fits, then the last space, and only as a last
         * resort cutting mid-word. Pieces are trimmed; nothing else is lost.
         */
        internal fun splitText(text: String, max: Int): List<String> {
            val pieces = mutableListOf<String>()
            var rest = text
            while (rest.length > max) {
                // max + 1 so a break sitting right after a full-length piece
                // (the space at index max) still counts.
                val window = rest.substring(0, max + 1)
                val cut = SENTENCE_BREAK.findAll(window)
                    .map { it.range.first }
                    .lastOrNull { it in 1..max }
                    ?: window.lastIndexOf(' ').takeIf { it in 1..max }
                    // Never leave half a surrogate pair on either side.
                    ?: if (Character.isHighSurrogate(rest[max - 1])) max - 1 else max
                pieces += rest.substring(0, cut).trim()
                rest = rest.substring(cut).trim()
            }
            if (rest.isNotEmpty()) pieces += rest
            return pieces
        }

        private fun isPlainText(contentType: String?): Boolean =
            contentType?.substringBefore(';')?.trim().equals("text/plain", ignoreCase = true)

        /**
         * The `charset=` parameter of an HTTP Content-Type, or null when there
         * isn't one or the JVM can't decode it (null lets jsoup fall back to
         * the page's own `<meta charset>`).
         */
        internal fun charsetOf(contentType: String?): String? {
            val name = contentType?.split(';')
                ?.drop(1)
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
                ?.trim('"', '\'')
                ?.takeIf { it.isNotEmpty() }
                ?: return null
            return try {
                name.takeIf { Charset.isSupported(it) }
            } catch (e: IllegalArgumentException) {
                // IllegalCharsetNameException — a header full of junk.
                null
            }
        }
    }
}
