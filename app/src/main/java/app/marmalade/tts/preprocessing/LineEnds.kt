package app.marmalade.tts.preprocessing

/**
 * What ends a line on its own, so no rule adds a full stop after it (#430):
 * one list for the `linebreaks` and `terminal_punctuation` rules and Pocket's
 * line breaks, all scripts together. [MARKS] goes inside a regex's
 * character class.
 */
internal object LineEnds {

    /** Sentence and clause marks: ASCII, the ellipsis, Japanese and Chinese (full-width too), the danda. */
    const val MARKS = ".!?,;:…。、！？．，：；।॥"

    /** Quotes and brackets that may close after a mark; German “ and « close too. */
    private const val CLOSERS = "\"'“”‘’)\\]«»‹›」』）】"

    /** Any [CLOSERS] after a mark, French with its space ("Bonjour ! »"). A pattern, not for a class. */
    const val CLOSED = "(?:[ \u00A0\u202F]?[$CLOSERS]){0,5}"
}
