package app.marmalade.tts.lang

import java.lang.Character.UnicodeScript

/**
 * The language of text a voice could read nothing of (#295), for the notice
 * that names it: an ISO-639-1 code only when the text itself settles it, else
 * null. Never a guess (Max 2026-12-02), and never the request's language,
 * which says nothing about the text.
 *
 * [LangDetector.script] isn't enough: it routes speech, so it answers "hi" for
 * any Devanagari (Marathi, Nepali) and "zh" for any six Han characters (a
 * Japanese headline). Its Han markers are certain and are used here.
 */
object UnreadLanguage {

    /**
     * Scripts one living language is written in. Left out, because several
     * are: Arabic, Cyrillic, Hebrew (Yiddish), Bengali (Assamese), Kannada
     * (Tulu), Myanmar, Ethiopic, Tibetan. Devanagari, Han, Greek and
     * Ukrainian's Cyrillic have their own evidence in [of].
     */
    private val ONE_LANGUAGE: Map<UnicodeScript, String> = mapOf(
        UnicodeScript.HANGUL to "ko",
        UnicodeScript.THAI to "th",
        UnicodeScript.LAO to "lo",
        UnicodeScript.KHMER to "km",
        UnicodeScript.GEORGIAN to "ka",
        UnicodeScript.ARMENIAN to "hy",
        UnicodeScript.TAMIL to "ta",
        UnicodeScript.TELUGU to "te",
        UnicodeScript.MALAYALAM to "ml",
        UnicodeScript.GUJARATI to "gu",
        UnicodeScript.GURMUKHI to "pa",
        UnicodeScript.SINHALA to "si",
        UnicodeScript.ORIYA to "or",
    )

    /** Words Hindi uses all the time and Marathi, Nepali and Sanskrit don't (not "में" or "लिए", which its neighbours share). */
    private val HINDI_WORDS = setOf("है", "हैं", "हूँ", "हूं", "नहीं", "और")

    /** Greek letters stand alone in maths ("π", "ΔT"): a Greek word has this many in a row. */
    private val GREEK_WORD = Regex("""[\u0370-\u03FF\u1F00-\u1FFF]{4,}""")

    private val DEVANAGARI_WORD = Regex("""[ऀ-ॣ॰-ॿ]+""")

    fun of(text: String): String? {
        val scripts = HashSet<UnicodeScript>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val script = UnicodeScript.of(cp)
            if (Character.isLetter(cp) && script != UnicodeScript.COMMON && script != UnicodeScript.INHERITED) scripts += script
        }
        return when {
            scripts.isEmpty() -> null
            // Only Japanese mixes kana in; with Han alone, only a character the other language doesn't write.
            scripts.all { it in JAPANESE } -> when {
                scripts != HAN_ONLY -> "ja"
                text.any { it in LangDetector.HAN_ZH } -> "zh"
                text.any { it in LangDetector.HAN_JA } -> "ja"
                else -> null
            }
            scripts.size > 1 -> null
            UnicodeScript.DEVANAGARI in scripts -> "hi".takeIf { DEVANAGARI_WORD.findAll(text).any { it.value in HINDI_WORDS } }
            UnicodeScript.CYRILLIC in scripts ->
                // ї is Ukrainian's and Rusyn's; Rusyn also has ы.
                "uk".takeIf { text.any { it in "їЇ" } && text.none { it in "ыЫёЁъЪэЭ" } }
            UnicodeScript.GREEK in scripts -> "el".takeIf { GREEK_WORD.containsMatchIn(text) }
            else -> ONE_LANGUAGE[scripts.single()]
        }
    }

    private val HAN_ONLY = setOf(UnicodeScript.HAN)
    private val JAPANESE = setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA)
}
