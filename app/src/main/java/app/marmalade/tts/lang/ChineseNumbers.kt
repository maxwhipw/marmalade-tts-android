package app.marmalade.tts.lang

/**
 * Arabic numbers in Chinese text as Chinese numerals, so a Mandarin
 * pinyin dictionary reads them (#138, written for Kokoro's Mandarin lexicon;
 * today the VITS pinyin pack's front end, [app.marmalade.tts.engine.vits.MandarinPinyin]).
 * Kokoro sent everything between Han runs to espeak en-us, which read
 * "会议9:30开始" as "会议 nine thirty 开始", and the English text rules had
 * already made "75%" "75 percent". Misaki reads them in Chinese first (cn2an).
 *
 * Covers what Chinese text writes with digits: whole numbers (万, 亿, 零),
 * decimals (三点一四), percent (百分之七十五), clock times (九点三十分), years
 * read digit by digit (二〇二六年 is written 二零二六年 here: the lexicon has 零),
 * numeric dates (2026-03-11 → 二零二六年三月十一日), a minus (负五), °C (摄氏度,
 * below zero 零下) and ¥ $ € prices. Patterns use `[0-9]`, not `\d`:
 * Android's regex is ICU (#22).
 */
object ChineseNumbers {

    private const val DIGITS = "零一二三四五六七八九"

    /**
     * Whether [text] is Chinese: Han characters, no kana (Japanese), and at
     * least as many Han characters as words in other scripts. "我用iPhone"
     * is Chinese; an English sentence with a Chinese name in it ("I met 王伟
     * at 9:30") stays English.
     */
    fun isChinese(text: String): Boolean {
        var han = 0
        var otherWords = 0
        var inWord = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            // Kana, but not the middle dot and long-vowel mark Chinese uses too ("迈克尔・乔丹").
            if ((cp in 0x3040..0x30FF && cp != 0x30FB && cp != 0x30FC) || cp in 0x31F0..0x31FF) return false
            val isHan = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
            if (isHan) han++
            val letter = !isHan && Character.isLetter(cp)
            if (letter && !inWord) otherWords++
            inWord = letter
        }
        return han > 0 && han >= otherWords
    }

    private val DATE = Regex("""(?<![0-9])([0-9]{4})[-/.]([0-9]{1,2})[-/.]([0-9]{1,2})(?![0-9])""")
    private val YEAR = Regex("""(?<![0-9])([0-9]{4})(?=\s?年)""")
    // Colons escaped: Android's ICU regex reads "[:" … ":]" as a property name (IcuRegexSyntaxTest).
    private val CLOCK = Regex("""(?<![0-9])([0-9]{1,2})[\:：]([0-9]{2})(?![0-9\:])""")
    private val NUMBER = """[0-9]{1,3}(?:,[0-9]{3})+(?:\.[0-9]+)?|[0-9]+(?:\.[0-9]+)?"""
    private val SIGN = """(?<![0-9A-Za-z])([-−])?"""
    private val CELSIUS = Regex("""$SIGN($NUMBER)\s?(?:°\s?C|℃)(?![A-Za-z])""")
    private val PERCENT = Regex("""$SIGN($NUMBER)\s?[%％]""")
    private val PRICE = Regex("""([¥￥€${'$'}])\s?($NUMBER)""")
    private val SIGNED = Regex("""$SIGN($NUMBER)""")

    fun expand(text: String): String {
        if (text.none { it in '0'..'9' }) return text
        var s = DATE.replace(text) { m ->
            val (y, mo, d) = m.destructured
            if (mo.toInt() !in 1..12 || d.toInt() !in 1..31) m.value
            else digitByDigit(y) + "年" + cardinal(mo.toLong()) + "月" + cardinal(d.toLong()) + "日"
        }
        s = YEAR.replace(s) { m -> digitByDigit(m.groupValues[1]) }
        s = CLOCK.replace(s) { m ->
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            when {
                h > 23 || min > 59 -> m.value
                min == 0 -> cardinal(h.toLong()) + "点"
                min < 10 -> cardinal(h.toLong()) + "点零" + DIGITS[min] + "分"
                else -> cardinal(h.toLong()) + "点" + cardinal(min.toLong()) + "分"
            }
        }
        s = CELSIUS.replace(s) { m -> (if (m.groupValues[1].isEmpty()) "" else "零下") + number(m.groupValues[2]) + "摄氏度" }
        s = PERCENT.replace(s) { m -> sign(m.groupValues[1]) + "百分之" + number(m.groupValues[2]) }
        s = PRICE.replace(s) { m -> number(m.groupValues[2]) + CURRENCY.getValue(m.groupValues[1]) }
        return SIGNED.replace(s) { m -> sign(m.groupValues[1]) + number(m.groupValues[2]) }
    }

    private val CURRENCY = mapOf("¥" to "元", "￥" to "元", "$" to "美元", "€" to "欧元")

    private fun sign(minus: String) = if (minus.isEmpty()) "" else "负"

    /** "1,234.5" → 一千二百三十四点五; a long or zero-led run ("007", a phone number) digit by digit. */
    private fun number(raw: String): String {
        val plain = raw.replace(",", "")
        val whole = plain.substringBefore('.')
        val limit = if (',' in raw) MAX_GROUPED_DIGITS else MAX_DIGITS
        val wholeWords = if (whole.length > limit || (whole.length > 1 && whole[0] == '0')) digitByDigit(whole) else cardinal(whole.toLong())
        return if ('.' in plain) wholeWords + "点" + digitByDigit(plain.substringAfter('.')) else wholeWords
    }

    private fun digitByDigit(digits: String): String = digits.map { DIGITS[it - '0'] }.joinToString("")

    /** 0 ≤ [n] < 10¹²: 十一, 一百零五, 一万零五, 二万零三百, 一亿零一. */
    internal fun cardinal(n: Long): String {
        if (n == 0L) return "零"
        val sb = StringBuilder()
        var rest = n
        var gap = false
        for ((unit, name) in listOf(100_000_000L to "亿", 10_000L to "万", 1L to "")) {
            val part = (rest / unit).toInt()
            rest %= unit
            if (part == 0) {
                if (sb.isNotEmpty()) gap = true
                continue
            }
            if (sb.isNotEmpty() && (gap || part < 1000)) sb.append('零')
            sb.append(section(part)).append(name)
            gap = false
        }
        // 10–19 lead with 十, not 一十 ("十一", "十一万").
        return if (sb.startsWith("一十")) sb.substring(1) else sb.toString()
    }

    /** 1..9999 in 千 百 十, with one 零 for each run of missing places. */
    private fun section(n: Int): String {
        val sb = StringBuilder()
        var gap = false
        for ((place, name) in listOf(1000 to "千", 100 to "百", 10 to "十", 1 to "")) {
            val d = n / place % 10
            if (d == 0) {
                if (sb.isNotEmpty()) gap = true
                continue
            }
            if (gap) sb.append('零')
            sb.append(DIGITS[d]).append(name)
            gap = false
        }
        return sb.toString()
    }

    /**
     * Up to 999 999 999 reads as one number; longer is digits (an 11-digit
     * phone number), unless its thousands are grouped: then up to twelve.
     */
    private const val MAX_DIGITS = 9
    private const val MAX_GROUPED_DIGITS = 12
}
