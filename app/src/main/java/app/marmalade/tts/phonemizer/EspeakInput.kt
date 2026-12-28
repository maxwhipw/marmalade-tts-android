package app.marmalade.tts.phonemizer

/**
 * Text as espeak-ng can safely take it (#464). The pinned version can write
 * past its buffers in three places, so none may be reached:
 *  - a control character starts a command inside espeak's text (U+0001) or its
 *    phoneme mode (U+0002), and some commands skip the length check ([withoutControls]);
 *  - a clause that fills the 800-byte buffer ends one byte after it ([pieces]);
 *  - an abbreviation of single letters ("u.s.a.") is put together in 80 bytes,
 *    whatever its length ([pieces]).
 */
internal object EspeakInput {

    /** [text] without its control characters, except white space. */
    fun withoutControls(text: String): String =
        if (text.none(::isCommand)) text else text.filterNot(::isCommand)

    private fun isCommand(c: Char): Boolean = c < ' ' && c !in '\t'..'\r'

    /**
     * [text] in the pieces espeak gets one at a time: one piece, so exactly
     * what it always got, unless a clause could fill a buffer. espeak breaks a
     * long clause itself, after the first character past [BREAK_BYTES] that is
     * no letter or digit, and for plain words that is left to it. Where its
     * count can't be known from here ([Clause.exact]) the text is cut at that
     * same place. A clause that espeak writes with many added spaces (mixed
     * letters, digits and marks) is cut sooner, at a space.
     */
    fun pieces(text: String): List<String> {
        val out = ArrayList<String>(1)
        var start = 0
        var clause = Clause()
        var space = -1 // just past the clause's last white space
        var i = 0
        while (i < text.length) {
            val c = text[i]
            clause.add(c)
            i++
            val cut = when {
                i < text.length && Character.isSurrogatePair(c, text[i]) -> -1 // never between the two
                clause.cost > MAX_COST || clause.dotted > MAX_DOTTED -> if (space > start) space else i
                clause.bytes > BREAK_BYTES && !isWordChar(c) && !clause.exact -> i
                else -> -1
            }
            if (cut > 0) {
                out += text.substring(start, cut)
                start = cut
                i = cut
                clause = Clause()
                space = -1
                continue
            }
            if (clause.bytes > BREAK_BYTES && !isWordChar(c)) {
                // espeak breaks its clause here, and its buffer starts over.
                clause = Clause()
                space = -1
                continue
            }
            if (isSpace(c)) space = i
            val next = if (clause.hasLetter && !clause.skipsMarks) clauseEnd(text, i - 1) else -1
            if (next > 0) {
                // espeak ends its clause here by itself: its buffer starts over.
                clause = Clause()
                space = -1
                i = next
            }
        }
        if (out.isEmpty()) return listOf(text)
        if (start < text.length) out += text.substring(start)
        return out
    }

    /** What espeak's buffers hold of the clause so far. */
    private class Clause {
        /** The clause in UTF-8, as espeak reads it. */
        var bytes = 0

        /** At most what it grows to: espeak adds spaces where a word may end. */
        var cost = 0

        /**
         * The bytes of a possible abbreviation: what stands before each of its
         * dots, with no word of three letters between them. Anything but ASCII
         * marks, digits and spaces counts, since espeak takes more characters
         * for letters than Java does.
         */
        var dotted = 0
        private var beforeDot = 0
        private var lettersBeforeDot = 0

        /** After an Armenian mark inside a word espeak passes over the next mark, so no clause end is sure. */
        var skipsMarks = false

        /**
         * Whether espeak's buffer surely holds just [bytes]: words, single
         * spaces and marks inside words. It drops some characters, joins
         * repeated marks, and may end the clause at a mark before a space.
         */
        var exact = true

        /** espeak ends a clause at a mark only after a letter or digit. */
        var hasLetter = false
        private var last = ' '
        private var beforeLast = ' '
        private var lastMark = false

        fun add(c: Char) {
            val size = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                else -> 3 // a surrogate too: JNI hands each over by itself
            }
            bytes += size
            if (Character.isLetter(c)) hasLetter = true
            if (c in "\u055B\u055C\u055E") skipsMarks = true
            if (c == '.') {
                dotted = if (lettersBeforeDot > 2) 0 else dotted + beforeDot
                beforeDot = 0
                lettersBeforeDot = 0
            } else if (c.code >= 0x80 || Character.isLetter(c)) {
                beforeDot += size
                if (Character.isLetter(c)) lettersBeforeDot++
            }
            if (!isKept(c) || last in CLAUSE_MARKS && !(c in 'a'..'z' || c in 'A'..'Z' || isAsciiDigit(c)) || last == '\n' && isSpace(c)) exact = false
            if (c == '\u023A' || c == '\u023E') cost++ // the only capitals whose small letter takes a byte more
            cost += size + when {
                c == '\u2026' || c == '.' && last == '.' -> ELLIPSIS_NAME
                c in '\uAC00'..'\uD7A3' -> HANGUL_PARTS
                isSpace(c) -> 0
                // A word's first letter, capital or not, unless a number is before it ("2 a").
                isSpace(last) && !lastMark && c.code <= 0x3040 && Character.isLetter(c) -> 0
                // The next ones, Latin with Latin; not "iPhone" or "PDFs", where a new word may start.
                isLetterOfWord(c) && isLetterOfWord(last) && (c.code < 0x250) == (last.code < 0x250) &&
                    if (c.isUpperCase()) last.isUpperCase() else !(last.isUpperCase() && beforeLast.isUpperCase()) -> 0
                // A number, unless it follows a word ("a 2").
                isAsciiDigit(c) && (isAsciiDigit(last) || isSpace(last) && lastMark) -> 0
                else -> ADDED_SPACES
            }
            if (!isSpace(c)) lastMark = !isLetterOfWord(c)
            beforeLast = last
            last = c
        }
    }

    /**
     * Where the next clause starts when espeak surely ends one, which has a
     * letter, at [at], else -1. Only the plain cases, true in every language:
     * a mark after a word and before white space, a full stop only when no
     * lower-case word (an abbreviation), quote or hyphen follows, nor a Roman
     * numeral is before it (an ordinal in some languages), a Hindi, Chinese or
     * Japanese mark, and a blank line.
     */
    private fun clauseEnd(text: String, at: Int): Int {
        val c = text[at]
        var next = at + 1
        while (next < text.length && isSpace(text[next])) next++
        if (c == '\n') return if ((at + 1 until next).any { text[it] == '\n' }) next else -1
        // Right after a word: of marks in a row, espeak may skip all but the first.
        if (at == 0 || next == text.length || !(isWordChar(text[at - 1]))) return -1
        if (c in NO_SPACE_NEEDED) return next
        if (next == at + 1) return -1
        return when (c) {
            ',', ';', ':', '!', '?' -> next
            '.' -> if (text[at - 1] !in ROMAN && !text[next].isLowerCase() && text[next] !in "'-") next else -1
            else -> -1
        }
    }

    /** Characters espeak copies as they are: ASCII, and Latin, Greek, Cyrillic and Devanagari letters. */
    private fun isKept(c: Char) = c in ' '..'~' || c == '\n' || c in '\u00C0'..'\u052F' && Character.isLetter(c) || c in '\u0901'..'\u0957'

    private fun isSpace(c: Char) = c == ' ' || c in '\t'..'\r'

    private fun isMark(c: Char): Boolean = when (Character.getType(c).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    private fun isWordChar(c: Char) = Character.isLetterOrDigit(c) || isMark(c)

    /** Any letter but an ideograph, which is a word by itself. */
    private fun isLetterOfWord(c: Char) = c.code <= 0x3040 && (Character.isLetter(c) || isMark(c))

    private fun isAsciiDigit(c: Char) = c in '0'..'9'

    /** Marks that end a clause whatever follows: danda, double danda, and the full-width ones. */
    private const val NO_SPACE_NEEDED = "\u0964\u0965\u3002\u3001\uFF0C\uFF01\uFF1F"

    /** Capitals espeak may read as the end of a Roman numeral. */
    private const val ROMAN = "IVXLCDM"

    private const val CLAUSE_MARKS = ".,;:!?"

    /** espeak breaks a clause at the first character past this that is no letter or digit (its 800 less 75). */
    private const val BREAK_BYTES = 725

    /** Under espeak's 800 by more than one character adds. */
    private const val MAX_COST = 780

    /** Under the abbreviation buffer's 80 by more than one letter. */
    private const val MAX_DOTTED = 60

    /** The most spaces espeak writes for one character. */
    private const val ADDED_SPACES = 2

    /** A Korean syllable becomes up to three letters of three bytes each. */
    private const val HANGUL_PARTS = 6 + ADDED_SPACES

    /** espeak may write an ellipsis out by name, from a 60-byte buffer. */
    private const val ELLIPSIS_NAME = 60
}
