package app.marmalade.tts.engine

import app.marmalade.tts.data.SentencePause

/**
 * The shared pieces of an alias's pause between sentences (#96,
 * [SentencePause]). Each engine inserts the pause itself, where its own audio
 * has a sentence end: Kitten in its existing sentence gap, Pocket and VITS
 * between their sentence chunks, Kokoro inside a piece at the period's pause
 * ([app.marmalade.tts.engine.kokoro.KokoroSentencePause]). A paragraph break
 * (a blank line) inside the request gets the paragraph pause, so a client
 * sending several paragraphs makes one engine request. The reader's segments
 * are paragraphs already: it adds the paragraph pause between them itself.
 *
 * One rule decides where the pause goes ([isSentenceBreak]), so every engine
 * agrees on what counts as the end of a sentence.
 */
object SentenceGaps {

    /** Marks that end a sentence (ASCII, the ellipsis, CJK, the danda). */
    private const val ENDERS = ".!?…。！？।॥"

    /** Closing quotes/brackets that may follow a sentence's last mark. */
    private const val CLOSERS = "\"'”’)]»」』"

    /** Opening quotes/brackets that may come before the next sentence's first letter. */
    private const val OPENERS = "\"'“‘([«「『¿¡"

    /**
     * Words that end in a period without ending the sentence ("Fig. 3",
     * "Dr. Smith"). Lower case, without the period. An initial ("J. Smith"),
     * a lower-case letter before a digit ("p. 12") and letters joined by
     * periods ("U.S.", "e.g.") count too ([isAbbreviation]). Left out: words that
     * often end a sentence ("etc.", "Inc.", "sec.") and ones that are words
     * too ("No.", "Nr."): before a number, the usual case, the digit rule in
     * [isSentenceBreak] keeps their pause out anyway.
     */
    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "mt", "gen", "col", "lt", "sgt", "capt", "rev",
        "fig", "figs", "vol", "ch", "eq", "pp", "approx", "ca", "cf", "vs", "al",
        "bzw", "sra", "dra", "mme", "mlle", "pág", "núm",
    )

    /**
     * Whether the alias's pause belongs between [before] (a piece of text a
     * chunker cut) and [after] (the text that follows it): [before] ends with
     * a sentence mark and the next sentence really starts there. Not after a
     * clause mark, a word cut, an abbreviation or an initial ("Fig. 3",
     * "Dr. Smith", "J. Smith", "the U.S. Army"), nor before a lower-case word
     * or a digit (a mid-sentence ellipsis, "“Wait!” she said", "approx. 5").
     */
    fun isSentenceBreak(before: String, after: String): Boolean {
        val head = before.trimEnd().trimEnd { it in CLOSERS }
        val last = head.lastOrNull() ?: return false
        if (last !in ENDERS) return false
        val rest = after.trimStart().trimStart { it in OPENERS }
        val next = rest.firstOrNull() ?: return false
        if (next.isLowerCase() || next.isDigit()) return false
        return !(last == '.' && isAbbreviation(head, rest))
    }

    /**
     * [head] (ending in its period, [after] the text after it from its first
     * non-space character) ends with an abbreviation, an initial or letters
     * joined by periods. "U.S." and "plan B." can end a sentence too; no
     * pause there is the lesser miss than one inside "the U.S. Army" or
     * "J. Smith". But "I" and a lower-case letter not before a digit ("did
     * I.", "Così è.", "n > k.") are words, not initials. A German day before
     * its month ("am 14. März") is an ordinal's period, not a sentence end,
     * nor is a yearless date's before lower case or a digit ("am 28.02. um
     * 10 Uhr", #138). No TextChunker split cuts at an abbreviation either
     * (planByTokens #98, chunk and clauseChunks #124).
     */
    fun isAbbreviation(head: String, after: CharSequence): Boolean {
        val next = after.firstOrNull() ?: return false
        val word = head.dropLast(1).takeLastWhile { !it.isWhitespace() }.trimStart { it in OPENERS }
        if (word.length == 1 && word[0].isLetter()) {
            return if (word[0].isUpperCase()) word != "I" else next.isDigit()
        }
        if (DOTTED.matches(word)) return true
        if (DAY.matches(word) && MONTH.containsMatchIn(after)) return true
        // "am 28.02. um 10 Uhr": a date's closing period, where the sentence goes on.
        if (DAY_MONTH.matches(word) && (next.isLowerCase() || next.isDigit())) return true
        return word.lowercase() in ABBREVIATIONS
    }

    /** Letters joined by periods, without the last one: "U.S", "e.g", "z.B". */
    private val DOTTED = Regex("(\\p{L}\\.)+\\p{L}")

    /** A day of the month as German writes it before the month, without its period. */
    private val DAY = Regex("[0-9]{1,2}")

    /** A day and month as German writes them, without the closing period: "28.02", "3.5". */
    private val DAY_MONTH = Regex("(?:0?[1-9]|[12][0-9]|3[01])\\.(?:0?[1-9]|1[0-2])")

    /**
     * A German month name, at the start ("14. März", "3. Jänner"). Its period
     * is the day's. In any language: April, August, September and November
     * are English too, so "We finished 12. April was …" loses its break, a
     * rare enough miss.
     */
    private val MONTH = Regex(
        "^(?:Januar|Jänner|Februar|März|April|Mai|Juni|Juli|August|September|Oktober|November|Dezember" +
            "|(?:Jan|Feb|Mär|Apr|Jun|Jul|Aug|Sep|Sept|Okt|Nov|Dez)\\.)(?!\\p{L})",
    )

    /** How much text after a period [isAbbreviation] needs: "September" and the character after it. */
    const val AFTER_WINDOW = 12

    /** A paragraph break: whitespace holding a blank line. */
    fun isParagraphBreak(whitespace: CharSequence): Boolean = whitespace.count { it == '\n' } >= 2

    /**
     * [text] chunked by [chunk] (given each piece of text and whether it is
     * the first), with the pause after each chunk. With a pause set, each
     * paragraph is chunked on its own and its last chunk gets the paragraph
     * pause; inside a paragraph a chunk gets the sentence pause where
     * [isSentenceBreak] says so. At Natural this is `chunk(text, true)`, every
     * pause 0, so the engine renders exactly as it always did. For engines
     * whose text preparation drops blank lines (Pocket collapses whitespace).
     */
    fun byParagraph(text: String, sentencePauseMs: Int, chunk: (String, Boolean) -> List<String>): List<Pair<String, Int>> {
        if (sentencePauseMs <= 0) return chunk(text, true).map { it to 0 }
        val paragraphMs = SentencePause.paragraphMsFor(sentencePauseMs)
        val out = ArrayList<Pair<String, Int>>()
        for (paragraph in splitParagraphs(text)) {
            val chunks = chunk(paragraph, out.isEmpty())
            for ((i, c) in chunks.withIndex()) {
                val pause = if (i < chunks.lastIndex) {
                    if (isSentenceBreak(c, chunks[i + 1])) sentencePauseMs else 0
                } else {
                    paragraphMs
                }
                out += c to pause
            }
        }
        if (out.isNotEmpty()) out[out.lastIndex] = out.last().first to 0
        return out
    }

    /**
     * Walks [source] piece by piece, in order, for engines that cut it as it
     * is (Kitten, Kokoro): [pauseAfter] says what pause follows each piece,
     * from the source text after it, a blank line included. Pieces are matched
     * on their non-whitespace characters, so a chunker's trimming and joining
     * don't matter. A piece that doesn't match (a chunker that rewrote the
     * text) gets the sentence rule alone from then on, and no paragraph pause.
     */
    class Follower(private val source: String, private val sentencePauseMs: Int) {
        private var at = 0
        private var lost = false

        /** The pause after [piece], the next piece of the source; 0 at its end. */
        fun pauseAfter(piece: String): Int {
            if (sentencePauseMs <= 0) return 0
            if (!lost && !advance(piece)) lost = true
            if (lost) return if (isSentenceBreak(piece, "A")) sentencePauseMs else 0
            var i = at
            while (i < source.length && source[i].isWhitespace()) i++
            if (i >= source.length) return 0
            if (isParagraphBreak(source.subSequence(at, i))) return SentencePause.paragraphMsFor(sentencePauseMs)
            return if (isSentenceBreak(piece, source.substring(i, minOf(source.length, i + AFTER_WINDOW)))) sentencePauseMs else 0
        }

        /** Moves past [piece] in the source; false when it isn't there. */
        private fun advance(piece: String): Boolean {
            var i = at
            for (c in piece) {
                if (c.isWhitespace()) continue
                while (i < source.length && source[i].isWhitespace()) i++
                if (i >= source.length || source[i] != c) return false
                i++
            }
            at = i
            return true
        }
    }

    /**
     * The sentence boundaries inside [text] (a piece holding several
     * sentences), in order: for each sentence mark followed by more text,
     * whether the pause belongs there ([isSentenceBreak]). Kokoro matches
     * these to the sentence marks its phonemizer kept.
     */
    fun innerBreaks(text: String): List<Boolean> {
        val out = ArrayList<Boolean>()
        for (m in INNER_BOUNDARY.findAll(text)) {
            val end = m.range.last + 1
            if (text.substring(end).isBlank()) continue
            out += isSentenceBreak(text.substring(0, end), text.substring(end))
        }
        return out
    }

    /** A sentence mark (and any closers) followed by a space, or a CJK ender / danda followed by anything. */
    private val INNER_BOUNDARY = Regex("[.!?…]+[\"'”’)\\]»」』]*(?=\\s)|[。！？।॥]+[」』”’)]*")

    /** [ms] of audio at [sampleRate], in samples. */
    fun samples(ms: Int, sampleRate: Int): Int = (sampleRate.toLong() * ms / 1000).toInt()

    /**
     * [ms] of added silence ([SynthAudio.addedSilence]). Not a resume point:
     * a resume steps back to the sentence before it.
     */
    fun silence(ms: Int, sampleRate: Int): SynthAudio {
        val n = samples(ms, sampleRate)
        return SynthAudio(ShortArray(n), sampleRate, resumePoint = false, addedSilence = n)
    }

    /** The same paragraph rule as the Narrator's shared text: blank lines, blank paragraphs dropped. */
    fun splitParagraphs(text: String): List<String> =
        text.split(PARAGRAPH_BREAK).map { it.trim() }.filter { it.isNotEmpty() }

    private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")
}
