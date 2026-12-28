package app.marmalade.tts.reader

// -----------------------------------------------------------------------------
// SharedUrlDetector — pull the article URL out of ACTION_SEND text/plain.
//
// Apps are wildly inconsistent about what they put in EXTRA_TEXT. Chrome and
// Firefox share the bare URL (the page title goes in EXTRA_SUBJECT, which we
// don't read); others share "Page title\nhttps://…", "Page title https://…"
// or "Title https://… via @app"; and a post, message or paragraph shared as
// text may just happen to contain a link. All of them land in
// ShareIntentActivity as one plain string.
//
// Two questions about a share, two functions:
//  - findUrl: is there an article link in here at all? Only http/https counts
//    (a mailto:/ftp:/intent: string is not something the reader can fetch),
//    and the FIRST such URL wins — a title never contains a link, and in
//    prose the first link is the one the user was talking about.
//  - findLinkShare: is this share essentially just a link? That, and only
//    that, is what opens the reader; prose that contains a link is read aloud
//    as text. See findLinkShare for the rule.
// The Speak box asks a stricter third one, findBareLink: the link alone.
// -----------------------------------------------------------------------------

object SharedUrlDetector {

    /**
     * The most text a link share may carry besides its URL — room for a page
     * title (with a " | Site name" or " - Site" suffix) and a short "via @app"
     * tag. News headlines run well under this; a post or paragraph that
     * happens to contain a link runs over it.
     */
    internal const val MAX_LABEL_CHARS = 120

    /**
     * The longest URL a link share may carry. Browsers and servers stop well
     * before this; a longer share is prose (or a crafted string) and is read
     * aloud, never scanned for a link to open (#312 L14).
     */
    internal const val MAX_URL_CHARS = 8_192

    /**
     * The URL to open in the reader when [sharedText] is essentially a link,
     * or `null` when it isn't (no link at all, or prose with a link in it).
     *
     * The rule: take the first URL ([findUrl]); what is left on either side of
     * it is the label. The share is a link share when that label is
     *  - empty (a bare URL, whitespace allowed), or
     *  - short: at most [MAX_LABEL_CHARS] characters in all, and no line
     *    break inside the text before the URL nor inside the text after it.
     *
     * So "https://…", "Title\nhttps://…", "Title https://…" and
     * "Title\nhttps://…\nvia @app" all open the reader, while a paragraph, a
     * multi-line message, or a long post with a link in it is spoken.
     */
    fun findLinkShare(sharedText: String?): String? {
        // Too long to be a link and its label: prose, spoken as text.
        if (sharedText != null && sharedText.length > MAX_LABEL_CHARS + MAX_URL_CHARS) return null
        val url = findUrl(sharedText) ?: return null
        val text = sharedText.orEmpty()
        val start = text.indexOf(url)
        val before = text.substring(0, start).trim()
        val after = text.substring(start + url.length).trim()
        val isLabel = before.length + after.length <= MAX_LABEL_CHARS &&
            before.none(::isLineBreak) &&
            after.none(::isLineBreak)
        return url.takeIf { isLabel }
    }

    /**
     * The link when [text], trimmed, is one http(s) URL and nothing else, or
     * `null`. This is the Speak box's rule (#400): a title, a second link or
     * any other word means the text is spoken, so there is none of
     * [findLinkShare]'s label allowance. "www.…" without a scheme is spoken,
     * as a shared one is.
     *
     * The returned text is what a share of it carries; [findLinkShare] is what
     * takes the URL out of it (as it is, bar a closing bracket with no opener,
     * #433), and it is asked here so a box is only offered the reader when the
     * share path would open it.
     */
    fun findBareLink(text: String?): String? {
        val typed = text?.trim() ?: return null
        // Length first: the box can hold a book, and this runs on every keystroke.
        if (typed.length > MAX_URL_CHARS || !URL_PATTERN.matches(typed)) return null
        return typed.takeIf { findLinkShare(it) != null }
    }

    private fun isLineBreak(c: Char) = c == '\n' || c == '\r' || c == ' ' || c == ' '

    /**
     * Matches an http(s) URL up to the first whitespace or bracketing
     * character. Trailing sentence punctuation is glued on by this pattern
     * on purpose — [trimEnd] strips it afterwards, where
     * bracket balancing can be taken into account.
     *
     * "Whitespace" is Unicode's, not just ASCII `\s`: `\p{Z}` covers NBSP and
     * the ideographic space. CJK prose never puts a space after a link either,
     * so the CJK symbols-and-punctuation block (U+3000–U+303F: 。、「」) and the
     * fullwidth forms (U+FF00–U+FFEF: ：（）) end a URL too — none of them is a
     * legal unescaped URL character. CJK letters are NOT terminators: an IRI
     * path like `/wiki/日本` is a real link.
     *
     * An apostrophe is part of it: browsers leave one unescaped in a path
     * ("/wiki/Murphy's_law"). Whether it closes a quotation instead is
     * [withoutSentence]'s to tell.
     */
    private val URL_PATTERN = Regex(
        """https?://[^\p{Cc}\p{Z}<>"\u3000-\u303F\uFF00-\uFFEF]+""",
        RegexOption.IGNORE_CASE,
    )

    /** Punctuation that, in a line of text, belongs to the sentence and not to the URL before it. */
    private const val TRAILING_PUNCTUATION = ".,;:!?\"'…"

    /** Closing brackets, stripped only when the URL has no matching opener. */
    private val CLOSING_BRACKETS = mapOf(')' to '(', ']' to '[', '}' to '{')

    /**
     * Returns the first http/https URL in [sharedText], or `null` when there
     * isn't one. A URL with the line to itself is what a browser shares, and is
     * taken as it is: "…/wiki/Airplane!" is another article than
     * "…/wiki/Airplane" (#433). When text shares its line, trailing sentence
     * punctuation comes off ("see https://example.com/a." →
     * "https://example.com/a"). Either way closing brackets it has no opener
     * for come off, and nothing else changes — no normalisation, no scheme
     * rewriting.
     */
    fun findUrl(sharedText: String?): String? {
        if (sharedText.isNullOrBlank()) return null
        for (match in URL_PATTERN.findAll(sharedText)) {
            val trimmed = if (hasLineToItself(sharedText, match.range)) {
                trimEnd(match.value, punctuation = "")
            } else {
                val quoted = sharedText.getOrNull(match.range.first - 1) == '\''
                trimEnd(withoutSentence(match.value, quoted), TRAILING_PUNCTUATION)
            }
            // A bare "https://" (or "http://.") survives the regex but has no
            // host — keep scanning rather than handing the fetcher garbage.
            if (hasHost(trimmed)) return trimmed
        }
        return null
    }

    /** Is there nothing but space on [range]'s line of [text] besides it? */
    private fun hasLineToItself(text: String, range: IntRange): Boolean {
        var before = range.first - 1
        while (before >= 0 && !isLineBreak(text[before]) && text[before].isWhitespace()) before--
        if (before >= 0 && !isLineBreak(text[before])) return false
        var after = range.last + 1
        while (after < text.length && !isLineBreak(text[after]) && text[after].isWhitespace()) after++
        return after == text.length || isLineBreak(text[after])
    }

    /**
     * [url] up to an apostrophe that belongs to the sentence around it: any
     * when the URL is [quoted], one in the host ("example.com's new look"), and
     * in the path one that isn't inside a word or is a possessive at the end
     * ("…/a's best bit"). "…/Murphy's_law" is kept whole.
     */
    private fun withoutSentence(url: String, quoted: Boolean): String {
        val path = url.indexOf('/', startIndex = url.indexOf("://") + 3).let { if (it < 0) url.length else it }
        val end = url.indices.firstOrNull { i ->
            url[i] == '\'' && (quoted || i < path || !isInsideWord(url, i))
        }
        return if (end == null) url else url.substring(0, end)
    }

    private fun isInsideWord(url: String, i: Int): Boolean {
        val next = url.getOrNull(i + 1) ?: return false
        if (!url[i - 1].isLetterOrDigit() || !next.isLetterOrDigit()) return false
        val possessive = next == 's' && (i + 2 until url.length).all { url[it] in TRAILING_PUNCTUATION || url[it] in CLOSING_BRACKETS }
        return !possessive
    }

    /**
     * Strip characters that a human's sentence contributed rather than the
     * URL: any of [punctuation], and *unbalanced* closing brackets.
     * Wikipedia-style URLs legitimately end in `)` — e.g.
     * `…/Mercury_(planet)` — so a closing bracket only comes off when the
     * URL contains no matching opener.
     *
     * Linear: the brackets are counted once and the counts kept as closers
     * come off (#312 L14: re-counting the body for each trailing `)` made a
     * URL followed by 300k of them freeze the share screen).
     */
    private fun trimEnd(url: String, punctuation: String): String {
        val counts = HashMap<Char, Int>()
        for (c in url) if (c in CLOSING_BRACKETS || c in CLOSING_BRACKETS.values) counts[c] = (counts[c] ?: 0) + 1
        var end = url.length
        while (end > 0) {
            val c = url[end - 1]
            val drop = when {
                c in punctuation -> true
                // In the body before this closer: openers (never dropped), and the other closers.
                c in CLOSING_BRACKETS -> (counts[CLOSING_BRACKETS.getValue(c)] ?: 0) <= counts.getValue(c) - 1
                else -> false
            }
            if (!drop) break
            if (c in CLOSING_BRACKETS) counts[c] = counts.getValue(c) - 1
            end--
        }
        return url.substring(0, end)
    }

    /** True when something follows the `scheme://` prefix. */
    private fun hasHost(url: String): Boolean {
        val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
        val host = afterScheme.takeWhile { it != '/' && it != '?' && it != '#' }
        return host.isNotEmpty() && host.any { it.isLetterOrDigit() }
    }
}
