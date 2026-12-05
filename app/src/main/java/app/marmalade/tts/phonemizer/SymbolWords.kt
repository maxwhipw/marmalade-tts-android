package app.marmalade.tts.phonemizer

// -----------------------------------------------------------------------------
// SymbolWords — "<", ">", "#1" and "&" in words, before espeak (#140).
//
// Voices narrowed to the structural rules that go through espeak (the grace
// period's non-English Kokoro, Kitten on auto; VITS packs did until #235)
// hand these signs to espeak as written, and espeak-ng 1.52
// (tools/espeak-shim-check, 2026-11-06):
// - drops a bare "<" or ">" in every language: "x < 7" reads "x 7"; "<=" is
//   "igual" alone in Spanish and nothing in French; "≤" and "≥" it drops in
//   Spanish, French and Portuguese, and in Spanish and French the minus of a
//   negative number ("x > -2" read "x dos");
// - reads "#1" as "almohadilla uno" (es) and "cancelletto uno" (it), and
//   drops the sign in French and Portuguese ("un", "um");
// - reads "&" as "ampersand" (es) and "and" (it).
// German reads "#1" ("Nummer eins") and "&" ("und") itself, as French and
// Portuguese read "&" ("et", "e"); English voices have the math, number_sign
// and ampersand rules. Languages with no entry are left alone.
//
// A comparison is only read between two operands, each a number or a word of
// at most three letters ("x", "pH") and not part of a hyphenated word, with
// the sign spaced on both sides or on neither, and a chain only when every
// link is one: so tags ("<b>1</b>"), arrows ("->", "=>", "x<-5"), shifts
// ("<<"), quotes ("> cita"), hearts ("Te <3", "te amo<3") and menu paths
// ("Ajustes > Red > Wi-Fi") keep their signs. A number sign
// reads only glued to a number and not after a letter ("C#7" is a note);
// an ampersand only between spaces ("AT&T" stays).
// -----------------------------------------------------------------------------

object SymbolWords {

    private class Words(
        val less: String,
        val greater: String,
        val lessOrEqual: String,
        val greaterOrEqual: String,
        val minus: String,
        /** "#1" → "número 1"; null where espeak reads it. */
        val number: String? = null,
        /** "a & b" → "a y b"; null where espeak reads it. */
        val and: ((next: String) -> String)? = null,
    )

    /** A word starting with an i sound, before which Spanish "y" is "e" ("padres e hijos"); not "hie"/"hia". */
    private val ES_I_SOUND = Regex("^(?:[iíIÍ]|[hH][iíIÍ](?![aeAE]))")

    private val WORDS: Map<String, Words> = mapOf(
        "es" to Words(
            "menor que", "mayor que", "menor o igual que", "mayor o igual que", "menos", "número",
            and = { next -> if (ES_I_SOUND.containsMatchIn(next)) "e" else "y" },
        ),
        "fr" to Words("inférieur à", "supérieur à", "inférieur ou égal à", "supérieur ou égal à", "moins", "numéro"),
        "it" to Words("minore di", "maggiore di", "minore o uguale a", "maggiore o uguale a", "meno", "numero", and = { "e" }),
        "pt" to Words("menor que", "maior que", "menor ou igual a", "maior ou igual a", "menos", "número"),
        "de" to Words("kleiner als", "größer als", "kleiner oder gleich", "größer oder gleich", "minus"),
    )

    /** An operand, its minus aside: a number or a word of at most three letters. */
    private const val OPERAND = """(?:[0-9]+(?:[.,][0-9]+){0,8}%?|\p{L}{1,3})"""
    private const val SIGN = """(?:[<>]=?|[≤≥])"""
    private const val SPACE = """[ \t\u00A0\u202F]"""

    /**
     * One link of a comparison: the left operand (minus, group 1; operand, 2),
     * the sign spaced on both sides (3, then the right operand's minus, 4) or
     * on neither (5; "x<-5" is an arrow), then the right operand (6), only
     * looked at so a chain ("0<x<1") is one link after another. An operand
     * isn't part of a hyphenated word ("Wi-Fi").
     */
    private val COMPARISON = Regex(
        """(?<![\p{L}\p{N}.,_]|\p{L}[-'’])([-−]?)($OPERAND)(?:$SPACE+($SIGN)$SPACE+([-−]?)|($SIGN))""" +
            """(?=($OPERAND)(?![\p{L}\p{N}]|[-'’]\p{L}))""",
    )
    private val NUMBER_SIGN = Regex("""(?<![\p{L}\p{N}#&])#(?=[0-9])""")
    private val AMPERSAND = Regex("""(?<=\s)&\s+(\S*)""")

    /** Apply the fixup for text about to be phonemized with espeak [voice] ("es", "fr-fr", "de"). */
    fun apply(text: String, voice: String): String {
        val w = WORDS[voice.substringBefore('-').lowercase()] ?: return text
        var out = if (text.any { it in "<>≤≥" }) comparisons(text, w) else text
        if (w.number != null && '#' in out) out = NUMBER_SIGN.replace(out, w.number + " ")
        if (w.and != null && '&' in out) {
            out = AMPERSAND.replace(out) { m -> w.and.invoke(m.groupValues[1]) + " " + m.groupValues[1] }
        }
        return out
    }

    /**
     * [text] with its comparisons in words. A chain reads only if every link
     * is a comparison: "Ajustes > Red > Wi-Fi" is a menu path, not "Red mayor
     * que Wi-Fi".
     */
    private fun comparisons(text: String, w: Words): String {
        val links = COMPARISON.findAll(text).filterNot { isTagOrHeart(text, it) }.toList()
        if (links.isEmpty()) return text
        val keep = BooleanArray(links.size)
        var i = 0
        while (i < links.size) {
            var j = i
            while (j + 1 < links.size && links[j + 1].range.first == links[j].range.last + 1) j++
            val start = links[i].range.first
            val end = links[j].range.last + 1 + links[j].groupValues[6].length
            val signBefore = text.substring(0, start).trimEnd(' ', '\t', '\u00A0', '\u202F').lastOrNull()
            val signAfter = text.substring(end).trimStart(' ', '\t', '\u00A0', '\u202F').firstOrNull()
            val alone = signBefore?.let { it in "<>≤≥=" } != true && signAfter?.let { it in "<>≤≥" } != true
            for (k in i..j) keep[k] = alone
            i = j + 1
        }
        val sb = StringBuilder()
        var pos = 0
        for ((k, m) in links.withIndex()) {
            if (!keep[k]) continue
            val g = m.groupValues
            val words = when (g[3].ifEmpty { g[5] }) {
                "<" -> w.less
                ">" -> w.greater
                "<=", "≤" -> w.lessOrEqual
                else -> w.greaterOrEqual
            }
            fun minus(written: String) = if (written.isEmpty()) "" else w.minus + " "
            sb.append(text, pos, m.range.first).append(minus(g[1])).append(g[2]).append(' ')
                .append(words).append(' ').append(minus(g[4]))
            pos = m.range.last + 1
        }
        return sb.append(text, pos, text.length).toString()
    }

    /** A tag ("a<b>c", "<b>1</b>") or a heart glued to a word ("te amo<3"), not a comparison. */
    private fun isTagOrHeart(text: String, m: MatchResult): Boolean {
        val g = m.groupValues
        val sign = g[3].ifEmpty { g[5] }
        val before = text.getOrNull(m.range.first - 1)
        val after = text.getOrNull(m.range.last + 1 + g[6].length)
        if ((sign[0] == '<' && after == '>') || (sign[0] == '>' && before == '<')) return true
        // Glued "<3" after a word longer than a letter: "x<3" compares, "amo<3" loves.
        return g[5] == "<" && g[6].all { it == '3' } && g[2].length > 1 && g[2][0].isLetter()
    }
}
