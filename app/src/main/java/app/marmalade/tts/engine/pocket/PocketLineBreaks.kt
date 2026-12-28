package app.marmalade.tts.engine.pocket

import app.marmalade.tts.preprocessing.LineEnds

/**
 * P-AM: a line break in Pocket's input reads as a sentence pause, so a title
 * line followed by a paragraph doesn't run together. A line that already ends
 * in punctuation ([LineEnds]: any script's marks, optionally followed by
 * closing quotes or brackets) keeps it and gets a space; any other line end gets `". "`. Without the
 * punctuation check "a,\nb" read as "a,. b" and `"hi."\nNext` as `"hi.". Next`.
 * The marmalade-tts CLI uses the same rule, with fewer marks.
 */
object PocketLineBreaks {

    private val LINE_BREAK = Regex("([${LineEnds.MARKS}]${LineEnds.CLOSED})?[ \\t\\r]*\\n\\s*")

    fun apply(text: String): String =
        LINE_BREAK.replace(text) { m -> if (m.groupValues[1].isNotEmpty()) m.groupValues[1] + " " else ". " }
}
