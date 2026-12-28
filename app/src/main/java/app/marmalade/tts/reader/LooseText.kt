package app.marmalade.tts.reader

import java.util.IdentityHashMap
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

// -----------------------------------------------------------------------------
// LooseText — puts text that sits loose in a container into paragraphs, before
// Readability sees the page.
//
// Many blogs and older sites write a paragraph as a <div>, or as one long run
// of text with <br><br> between the paragraphs. Readability4J copes only when
// the div holds no link: otherwise it wraps each bare piece of text in a <p>
// of its own and leaves the links and bold words between them, so "led by
// <a>Mayor Jones</a>, voted <b>against</b> it" came out as three scraps without
// the linked and the bold words (#409). Mozilla's own Readability has since
// started wrapping each run of inline content in one <p>; this does the same.
//
// It runs before Readability because afterwards the spacing around the pieces
// is lost, and because whole paragraphs are what its scoring counts.
//
// A row of links stays out of the paragraphs, so it is still dropped.
// -----------------------------------------------------------------------------

internal object LooseText {

    /** Wrap every run of loose text under [root] in a `<p>`, in place. */
    fun wrap(root: Element) {
        val shapes = IdentityHashMap<Element, Shape>()
        measure(root, shapes)
        visit(root, shapes, inLayoutTable = false, inDefinition = false)
    }

    /**
     * What the walk needs to know about an element, measured once, bottom-up,
     * so a deeply nested page isn't re-read at every level.
     */
    private class Shape(
        /** It is, or holds, something that can't sit inside a paragraph. */
        val block: Boolean,
        /** How many line breaks it amounts to, when it is nothing else: a `<br>`, or a span around some. */
        val breaks: Int,
        /** Something inside it is a block (a `<td>` is one itself, whatever it holds). */
        val holdsBlock: Boolean = false,
        val holdsTable: Boolean = false,
    )

    private fun measure(element: Element, shapes: IdentityHashMap<Element, Shape>): Shape {
        var holdsBlock = false
        var holdsTable = false
        var onlyBreaks = true
        var total = 0
        var inARow = 0
        for (node in element.childNodes()) {
            if (isBlank(node)) continue
            val shape = (node as? Element)?.let { measure(it, shapes) }
            if (shape?.holdsTable == true || node.normalName() == "table") holdsTable = true
            if (shape != null && shape.breaks > 0) {
                total += shape.breaks
                inARow += shape.breaks
                if (inARow >= PARAGRAPH_BREAKS) holdsBlock = true
            } else {
                onlyBreaks = false
                inARow = 0
                if (shape?.block == true) holdsBlock = true
            }
        }
        val tag = element.normalName()
        val shape = when {
            tag == "br" -> Shape(block = false, breaks = 1)
            tag in BLOCK_TAGS -> Shape(block = true, breaks = 0, holdsBlock, holdsTable)
            onlyBreaks && total > 0 -> Shape(block = false, breaks = total)
            else -> Shape(block = holdsBlock, breaks = 0, holdsBlock, holdsTable)
        }
        shapes[element] = shape
        return shape
    }

    private fun visit(
        element: Element,
        shapes: IdentityHashMap<Element, Shape>,
        inLayoutTable: Boolean,
        inDefinition: Boolean,
    ) {
        val tag = element.normalName()
        if (tag in LEFT_ALONE || (tag == "a" && element.hasAttr("href"))) return
        val definition = inDefinition || tag in DEFINITION_TAGS
        // An unknown or inline tag gets here only when it wraps blocks: a container.
        if (tag !in PASSED_THROUGH || (tag == "td" && inLayoutTable)) wrapRuns(element, shapes, definition)
        val layout = if (tag == "table") isLayoutTable(element, shapes) else inLayoutTable
        for (child in element.children()) {
            if (shapes[child]?.block == true) visit(child, shapes, layout, definition)
        }
    }

    /**
     * Is [table] there to lay the page out, as old sites do, rather than to
     * hold data? It says so, it holds other tables, it is a single cell, or it
     * is one row or one column whose cells hold paragraphs. A table with
     * headings of its own is data.
     */
    private fun isLayoutTable(table: Element, shapes: IdentityHashMap<Element, Shape>): Boolean {
        if (table.attr("role").lowercase() in setOf("presentation", "none")) return true
        val parts = table.children()
        val rows = (parts + parts.flatMap { it.children() }).filter { it.normalName() == "tr" }
        val cells = rows.flatMap { it.children() }
        if (parts.any { it.normalName() == "caption" } || cells.any { it.normalName() == "th" }) return false
        if (shapes[table]?.holdsTable == true || cells.size == 1) return true
        val oneWay = rows.size == 1 || rows.all { it.childrenSize() <= 1 }
        return oneWay && cells.any { shapes[it]?.holdsBlock == true }
    }

    /** What replaces some of a container's children: [nodes], inside a new [tag] or (null) as they are. */
    private class Group(val tag: String?, val nodes: List<Node>)

    /**
     * Rebuild [container]'s children with each run of inline ones in a `<p>`.
     * A run ends at a block and at two or more line breaks in a row, which go:
     * the paragraphs now say what they said.
     */
    private fun wrapRuns(container: Element, shapes: IdentityHashMap<Element, Shape>, inDefinition: Boolean) {
        val groups = ArrayList<Group>()
        val run = ArrayList<Node>()
        // Line breaks (and the space around them) not yet known to end the run.
        val pending = ArrayList<Node>()
        var breaks = 0
        var afterBreak = false

        fun endRun(atBreak: Boolean) {
            groups.add(Group(wrapperFor(run, atBreak || afterBreak, inDefinition), run.toList()))
            run.clear()
            afterBreak = atBreak
        }

        fun settleBreaks() {
            if (breaks >= PARAGRAPH_BREAKS) endRun(atBreak = true) else run.addAll(pending)
            pending.clear()
            breaks = 0
        }

        for (node in container.childNodes()) {
            val shape = (node as? Element)?.let(shapes::get)
            when {
                shape != null && shape.breaks > 0 -> {
                    pending.add(node)
                    breaks += shape.breaks
                }
                isBlank(node) -> (if (breaks > 0) pending else run).add(node)
                else -> {
                    settleBreaks()
                    if (shape?.block == true) {
                        endRun(atBreak = false)
                        groups.add(Group(null, listOf(node)))
                    } else {
                        run.add(node)
                    }
                }
            }
        }
        settleBreaks()
        endRun(atBreak = false)

        // Emptied first: moving the nodes out one by one would be quadratic.
        container.empty()
        for (group in groups) {
            val parent = group.tag?.let { container.appendElement(it) } ?: container
            group.nodes.forEach(parent::appendChild)
        }
    }

    /**
     * The tag to put around [run]: a `<p>` when it reads as text, none when it
     * has no words at all. A row of links ([isLinkRow]) goes in a `<span>`, or
     * Readability would make a paragraph of each separator, and is dropped
     * later. Not when it stands [besideBreak], as a paragraph of a `<br><br>`
     * text does, or [inDefinition], where it is the answer to a term.
     */
    private fun wrapperFor(run: List<Node>, besideBreak: Boolean, inDefinition: Boolean): String? {
        if (run.sumOf { letters(it) } == 0) return null
        if (besideBreak || inDefinition || !isLinkRow(run)) return "p"
        return if (run.any { it is TextNode && !isBlank(it) }) "span" else null
    }

    /**
     * Is [run] a row of links and not a sentence: links alone, links after a
     * short label ("Tags: boats, quay", "Filed under News | Comment"), or a
     * breadcrumb ("Home > News > The bridge")? Narrow on purpose: any word that
     * isn't linked, after a link, makes it text.
     */
    private fun isLinkRow(run: List<Node>): Boolean {
        // The unlinked text before, between and after the links.
        val between = mutableListOf(StringBuilder())
        fun read(node: Node) {
            when {
                node is TextNode -> between.last().append(node.wholeText)
                node !is Element || node.normalName() in NOT_TEXT -> Unit
                node.normalName() == "a" && letters(node) > 0 -> between.add(StringBuilder())
                else -> node.childNodes().forEach(::read)
            }
        }
        run.forEach(::read)
        val label = between.first().toString().trim()
        val rest = between.drop(1).map { it.toString().trim() }
        if (rest.isEmpty()) return false
        if (rest.dropLast(1).any { it in BREADCRUMB_ARROWS }) return true
        if (rest.any { it.any(Char::isLetterOrDigit) }) return false
        if (label.none(Char::isLetterOrDigit)) return true
        return label.length <= LINK_LABEL_MAX_CHARS &&
            (label.last() in ":：" || (rest.size > 1 && rest.none { ArticleCleanup.endsSentence(it) }))
    }

    /** Letters and digits of [node]'s text a reader would see: not a button's, a label's or a script's. */
    fun letters(node: Node): Int = when (node) {
        is TextNode -> node.wholeText.count(Char::isLetterOrDigit)
        is Element -> if (node.normalName() in NOT_TEXT) 0 else node.childNodes().sumOf(::letters)
        else -> 0
    }

    /** Kotlin's blank, not jsoup's: `<br>&nbsp;<br>` ends a paragraph too. */
    private fun isBlank(node: Node): Boolean = node is Comment || (node is TextNode && node.wholeText.isBlank())

    /** Two line breaks in a row are how a page without `<p>` ends a paragraph. */
    private const val PARAGRAPH_BREAKS = 2

    /** "Share this:", "Filed under". Longer, it may be the start of a sentence ("The members were: …"). */
    private const val LINK_LABEL_MAX_CHARS = 16

    private val BREADCRUMB_ARROWS = setOf(">", "›", "»")

    private val DEFINITION_TAGS = setOf("dt", "dd")

    /** Tags that can't sit inside a paragraph, and the media whose text is only a fallback. */
    private val BLOCK_TAGS = setOf(
        "address", "article", "aside", "blockquote", "body", "center", "dd", "details", "dialog", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hgroup",
        "hr", "li", "main", "menu", "nav", "ol", "p", "pre", "section", "summary", "table", "ul",
        "caption", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "td", "th",
        "audio", "canvas", "iframe", "object", "select", "textarea", "video",
    )

    /** Never looked into: spoken whole, or left out of the article on purpose. */
    private val LEFT_ALONE = setOf(
        "address", "blockquote", "fieldset", "figcaption", "figure", "h1", "h2", "h3", "h4", "h5", "h6", "li", "p",
        "pre", "audio", "canvas", "iframe", "object", "select", "textarea", "video",
    )

    /**
     * Only the containers inside them count; text loose in them is not a
     * paragraph. A `td` is one after all in a layout table.
     */
    private val PASSED_THROUGH = setOf(
        "header", "hgroup", "ul", "ol", "menu", "nav", "footer", "aside", "dialog", "dl",
        "table", "caption", "colgroup", "thead", "tbody", "tfoot", "tr", "td", "th",
    )

    /** Elements whose content isn't page text. */
    private val NOT_TEXT = setOf(
        "button", "input", "label", "noscript", "script", "select", "style", "textarea",
    )
}
