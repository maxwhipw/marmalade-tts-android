package app.marmalade.tts.preprocessing

/**
 * What the text rules write instead of `\s`, `\w`, `\d` and `\b` (#455).
 * Those four mean one thing on the phone (ICU: every script) and another on
 * the JVM the unit tests run on (ASCII only), so a rule could pass its tests
 * and read differently on the phone. These mean the same on both.
 *
 * [SPACE], [WORD] and the digits `\p{Nd}` take every script, as the phone
 * always did: a no-break space is a space, "Größe" is one word.
 *
 * A token's edge is narrower. Japanese, Chinese and Thai put no space around
 * a time or an address, so "は12:00、" must end where the time does, while
 * "gelöst." must not end in the abbreviation "st.". So only a Latin letter,
 * a digit or an underscore carries a token on: [STARTS] and [ENDS].
 */
internal object RegexClasses {

    /** Whitespace, for inside a character class: ICU's `\s`. */
    const val SPACE = "\\t-\\r \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

    /** What a word is made of, for inside a character class: ICU's `\w`. */
    const val WORD = "\\p{IsAlphabetic}\\p{M}\\p{Nd}\\p{Pc}\\u200C\\u200D"

    /** What carries a token on, for inside a character class; the accents are for letters written in two characters. */
    const val JOINED = "\\p{IsLatin}\\u0300-\\u036F\\p{Nd}_"

    /**
     * Letters and marks of the scripts written without spaces between words
     * (Japanese, Chinese, Thai, Lao, Khmer, Burmese) and of Korean, which
     * joins its particles on, for inside a character class: what follows a
     * web address with no space is the sentence going on (#457).
     */
    const val UNSPACED = "\\u3000-\\u30FF\\u31F0-\\u31FF\\uFF00-\\uFFEF" +
        "\\p{IsHan}\\p{IsHangul}\\p{IsThai}\\p{IsLao}\\p{IsKhmer}\\p{IsMyanmar}"

    /** Where a token may start. */
    const val STARTS = "(?<![$JOINED])"

    /** Where a token may end. */
    const val ENDS = "(?![$JOINED])"
}
