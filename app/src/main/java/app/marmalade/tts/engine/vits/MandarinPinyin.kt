package app.marmalade.tts.engine.vits

import app.marmalade.tts.lang.ChineseNumbers
import java.io.File

/**
 * One unit of a pinyin pack's input: a syllable, or a punctuation mark the
 * model has a token for. [VitsPhonemeIds.encodePinyin] puts one pad after
 * each unit.
 */
sealed interface PinyinUnit {
    /**
     * [initial] is [ZERO_INITIAL] for a syllable that starts with a vowel
     * (`a`, `e`, `o`, `er`); `y` and `w` count as initials, as in the model's
     * training data. [final] is spelled as written (`iu`, `ui`, `un`; ü as
     * `v`), [tone] 1–4, 5 for neutral.
     */
    data class Syllable(val initial: String, val final: String, val tone: Int) : PinyinUnit

    data class Mark(val token: String) : PinyinUnit

    companion object {
        const val ZERO_INITIAL = "Ø"
    }
}

/**
 * The pack's Han → pinyin table (`pinyin-zh.txt`, built by
 * `scripts/vits-pack-zh/build_pinyin_dict.py`): single characters with their
 * default reading, and phrases whose readings settle polyphones (银行 yin2
 * hang2, 行走 xing2 zou3). Values are numbered syllables, space-separated.
 */
class PinyinDictionary(private val entries: Map<String, String>) {

    /** Number of entries (characters and phrases), for the load log. */
    val size: Int get() = entries.size

    /** Longest key, in code points: the word matcher's window. */
    val maxWordLength: Int = entries.keys.maxOfOrNull { it.codePointCount(0, it.length) } ?: 1

    operator fun get(word: String): String? = entries[word]

    operator fun contains(word: String): Boolean = word in entries

    companion object {
        const val FILE_NAME = "pinyin-zh.txt"

        /** `<han>\t<syllables>` lines; `#` comments and blank lines skipped. */
        fun parse(lines: Sequence<String>): PinyinDictionary {
            val map = HashMap<String, String>(1 shl 17)
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                map[line.substring(0, tab)] = line.substring(tab + 1)
            }
            return PinyinDictionary(map)
        }

        fun load(file: File): PinyinDictionary =
            file.bufferedReader(Charsets.UTF_8).useLines { parse(it) }
    }
}

/**
 * Text → pinyin units for a `phoneme_type: "pinyin"` pack (Piper's zh_CN
 * chaowen). Marmalade's own front end, no Piper code: the conventions below
 * were read off the desktop pipeline's output (Piper 1.8 + g2pW, run at arm's
 * length), and `MandarinPinyinParityTest` pins them against it.
 *
 *  1. Full-width digits and letters fold to ASCII, then digits become
 *     Chinese numerals ([ChineseNumbers.expand]); a digit it leaves (MP3,
 *     A4) is read digit by digit.
 *  2. Each Han run is cut into dictionary words (bidirectional maximum
 *     matching) and each word read from the dictionary; a character with no
 *     entry is skipped and counted.
 *  3. 一 and 不 change tone by the next syllable (不是 bu2, 一起 yi4, 一个
 *     yi2), except where 一 is a numeral (第一, 十一, 一九八四, 统一). No 3-3
 *     sandhi: the training transcripts keep both third tones (很好 hen3 hao3),
 *     so the model learned to say the change itself.
 *  4. An erhua 儿 (哪儿, 一点儿) is its own syllable `Ø er 1`, as in training;
 *     a 儿 that means "child" (女儿, 婴儿) keeps er2. Measure-word 个, the
 *     particles 得 and 地, and the second half of 爸爸-type doubles are
 *     neutral, as in training.
 *  5. Latin letters are spelled with their Mandarin letter names (PDF → pi4
 *     di4 ai4 fu5); Piper's own front end dropped or garbled them.
 *  6. Punctuation the model has a token for passes through; quotes, brackets
 *     and spaces are dropped, as in training.
 */
object MandarinPinyin {

    /** Result of [convert]: the units plus Han characters the dictionary lacked. */
    data class Converted(val units: List<PinyinUnit>, val missing: Map<Int, Int>)

    /** Marks with a token in chaowen's map (all but `。.？?！!` share the pause id). */
    private const val MARKS = "。.？?！!—…、，,：:；;"

    /**
     * Mandarin letter names, as Chinese speakers spell an acronym. The
     * syllables are ones the training data has (Q as qiu1 rather than an
     * unseen `k iu`).
     */
    private val LETTERS: Map<Char, String> = mapOf(
        'a' to "ei1", 'b' to "bi4", 'c' to "xi1", 'd' to "di4", 'e' to "yi4",
        'f' to "ai4 fu5", 'g' to "ji4", 'h' to "ai4 qi1", 'i' to "ai4", 'j' to "zhei4",
        'k' to "kai4", 'l' to "ai4 le5", 'm' to "ai4 mu5", 'n' to "en1", 'o' to "ou1",
        'p' to "pi4", 'q' to "qiu1", 'r' to "a4 er5", 's' to "ai4 si1", 't' to "ti4",
        'u' to "you1", 'v' to "wei1", 'w' to "da2 bu5 liu5", 'x' to "ai4 ke4 si1",
        'y' to "wai4", 'z' to "zei4",
    )

    /** Initials, longest first so `zh` wins over `z`. Same list as the build script. */
    private val INITIALS = listOf(
        "zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
        "j", "q", "x", "r", "z", "c", "s", "y", "w",
    )

    /** Readings of a digit ChineseNumbers left in place, 0-9. */
    private val DIGIT_READINGS = listOf("ling2", "yi1", "er4", "san1", "si4", "wu3", "liu4", "qi1", "ba1", "jiu3")

    /** Numerals next to which 一 is the number one, not a sandhi 一. */
    private const val DIGIT_CHARS = "零〇一二三四五六七八九十两"

    /**
     * Characters before 儿 that make it a word for "child" rather than erhua
     * (女儿, 婴儿, 孤儿, 幼儿, 胎儿, 健儿, 宠儿, 患儿, 少儿, 孙儿, 侄儿, 男儿,
     * 新生儿, 弃儿, 育儿, 托儿, 妻儿, 混血儿, 低能儿, 乳儿).
     */
    private const val CHILD_BEFORE_ER = "女婴孤幼胎健宠患少孙侄男生弃育托妻血能乳"

    /** Neutral particles that close a word. */
    private const val PARTICLES = "的了吗呢吧啊呀嘛"

    /** Numerals and demonstratives before a measure word (这个人 is 这个 + 人). */
    private const val BEFORE_MEASURE = "一二两三四五六七八九十百千万几这那哪每某多半"

    /** Doubled words whose second syllable is neutral: kin terms, 宝宝, 星星, 娃娃. */
    private const val NEUTRAL_DOUBLES = "爸妈哥姐弟妹爷奶姥叔舅伯婶姑婆公宝星娃太"

    fun convert(text: String, dict: PinyinDictionary): Converted {
        val units = ArrayList<PinyinUnit>()
        val missing = LinkedHashMap<Int, Int>()
        val src = ChineseNumbers.expand(foldFullWidth(text))
        var i = 0
        while (i < src.length) {
            val cp = src.codePointAt(i)
            when {
                isHan(cp) -> {
                    var end = i
                    while (end < src.length && isHan(src.codePointAt(end))) {
                        end += Character.charCount(src.codePointAt(end))
                    }
                    hanRun(src.substring(i, end), dict, units, missing)
                    i = end
                }
                cp in '0'.code..'9'.code -> {
                    units.add(syllable(DIGIT_READINGS[cp - '0'.code]))
                    i++
                }
                cp < 0x80 && Character.isLetter(cp) -> {
                    for (s in LETTERS.getValue(cp.toChar().lowercaseChar()).split(' ')) units.add(syllable(s))
                    i++
                }
                else -> {
                    val ch = String(Character.toChars(cp))
                    if (ch in MARKS) units.add(PinyinUnit.Mark(ch))
                    i += Character.charCount(cp)
                }
            }
        }
        return Converted(units, missing)
    }

    /** ２０２６, ＰＤＦ → 2026, PDF: full-width digits and letters, common in mainland text. */
    private fun foldFullWidth(text: String): String {
        if (text.none { it in '\uFF10'..'\uFF5A' }) return text
        return buildString(text.length) {
            for (ch in text) {
                val fold = ch in '\uFF10'..'\uFF19' || ch in '\uFF21'..'\uFF3A' || ch in '\uFF41'..'\uFF5A'
                append(if (fold) ch - 0xFEE0 else ch)
            }
        }
    }

    /** One Han character of a run: its reading and where it sits in its word. */
    private class Han(val ch: String, val reading: String?, val wordStart: Boolean, val wordEnd: Boolean)

    private fun hanRun(
        run: String,
        dict: PinyinDictionary,
        out: MutableList<PinyinUnit>,
        missing: MutableMap<Int, Int>,
    ) {
        val chars = run.codePoints().toArray().map { String(Character.toChars(it)) }
        val hans = ArrayList<Han>(chars.size)
        for (word in segment(chars, dict)) {
            val reading = dict[word.joinToString("")]?.split(' ')
            for ((k, ch) in word.withIndex()) {
                hans.add(Han(ch, reading?.get(k) ?: dict[ch], k == 0, k == word.lastIndex))
            }
        }
        val readings = hans.map { it.reading }
        for ((k, h) in hans.withIndex()) {
            val base = readings[k]
            if (base == null) {
                val cp = h.ch.codePointAt(0)
                missing[cp] = (missing[cp] ?: 0) + 1
                continue
            }
            val prev = hans.getOrNull(k - 1)?.ch
            val next = hans.getOrNull(k + 1)?.ch
            val nextTone = readings.getOrNull(k + 1)?.last()?.digitToInt()
            val read = when {
                h.ch == "一" && base.startsWith("yi") ->
                    "yi" + yiTone(h, prev, next, hans.getOrNull(k + 2)?.ch, nextTone)
                h.ch == "不" && base.startsWith("bu") -> if (nextTone == 4) "bu2" else "bu4"
                h.ch == "儿" && prev != null && !(h.wordStart && !h.wordEnd) &&
                    prev !in CHILD_BEFORE_ER -> "er1"
                // Measure-word 个 (一个, 两个, 这个人) is neutral in training;
                // 个人 and 整个 aren't.
                h.ch == "个" && prev != "整" &&
                    (!(h.wordStart && !h.wordEnd) || (prev != null && prev in BEFORE_MEASURE)) -> "ge5"
                // Alone, 得 and 地 are mostly the particles (跑得快, 慢慢地);
                // 得到, 地方 are words, and 得以/得名, 地里/地上 stay as read.
                h.ch == "得" && h.wordStart && h.wordEnd && (next == null || next !in "到以名失知") -> "de5"
                h.ch == "地" && h.wordStart && h.wordEnd && prev != "各" &&
                    (next == null || next !in "里上下") -> "de5"
                // Sentence-final 么 is the question particle (可以么).
                h.ch == "么" && h.wordStart && h.wordEnd && next == null -> "ma5"
                // 长 before 着/出/满/得 is "grow" (长着, 长得很高).
                h.ch == "长" && h.wordStart && h.wordEnd && next != null && next in "着出满得" -> "zhang3"
                // Alone, 为 is "be/as" (大米为原料) unless it's "for" someone (为您).
                h.ch == "为" && h.wordStart && h.wordEnd ->
                    if (next != null && next in "您你我他她它大人") "wei4" else "wei2"
                // Kinship doubles (爸爸, 奶奶, 宝宝) end neutral; adverbs (常常) don't.
                prev == h.ch && h.ch in NEUTRAL_DOUBLES && hans.getOrNull(k - 2)?.ch != h.ch ->
                    base.dropLast(1) + "5"
                else -> base
            }
            out.add(syllable(read))
        }
    }

    /** 一's tone in context; see the class kdoc, point 3. */
    private fun yiTone(h: Han, prev: String?, next: String?, afterNext: String?, nextTone: Int?): Int = when {
        nextTone == null -> 1
        // A number's 一点 (一点五 for 1.5, 一点三十分 for 1:30, 一点钟), not 一点儿.
        next == "点" && afterNext != null && afterNext in "${DIGIT_CHARS}钟半" -> 1
        prev == "第" -> 1
        prev != null && prev in DIGIT_CHARS -> 1
        next != null && next in DIGIT_CHARS -> 1
        next == "月" -> 1
        prev == "月" && (next == "日" || next == "号") -> 1
        h.wordEnd && !h.wordStart -> 1
        // Before a sentence particle 一 ends its word (…之一的, 是第一吗).
        next != null && next in PARTICLES -> 1
        nextTone == 4 || nextTone == 5 -> 2
        else -> 4
    }

    /**
     * Cut a Han run into dictionary words: forward and backward maximum
     * matching, keeping the cut with fewer words, then fewer single
     * characters, then the backward one (it gets 研究生命 right).
     */
    internal fun segment(chars: List<String>, dict: PinyinDictionary): List<List<String>> {
        val forward = ArrayList<List<String>>()
        var i = 0
        while (i < chars.size) {
            val len = longest(chars, i, dict, forward = true)
            forward.add(chars.subList(i, i + len))
            i += len
        }
        val backward = ArrayList<List<String>>()
        var j = chars.size
        while (j > 0) {
            val len = longest(chars, j, dict, forward = false)
            backward.add(0, chars.subList(j - len, j))
            j -= len
        }
        if (forward.size != backward.size) return if (forward.size < backward.size) forward else backward
        val singlesF = forward.count { it.size == 1 }
        val singlesB = backward.count { it.size == 1 }
        return if (singlesF < singlesB) forward else backward
    }

    private fun longest(chars: List<String>, at: Int, dict: PinyinDictionary, forward: Boolean): Int {
        val room = if (forward) chars.size - at else at
        for (len in minOf(room, dict.maxWordLength) downTo 2) {
            val word = if (forward) chars.subList(at, at + len) else chars.subList(at - len, at)
            if (word.joinToString("") in dict) return len
        }
        return 1
    }

    /** `zhong1` → (zh, ong, 1); `er1` → (Ø, er, 1). Readings come from a checked table. */
    internal fun syllable(numbered: String): PinyinUnit.Syllable {
        val tone = numbered.last().digitToInt()
        val plain = numbered.dropLast(1)
        val initial = INITIALS.firstOrNull { plain.startsWith(it) } ?: PinyinUnit.ZERO_INITIAL
        val final = if (initial == PinyinUnit.ZERO_INITIAL) plain else plain.substring(initial.length)
        return PinyinUnit.Syllable(initial, final, tone)
    }

    private fun isHan(cp: Int): Boolean = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
}
