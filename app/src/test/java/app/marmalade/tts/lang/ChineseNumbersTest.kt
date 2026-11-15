package app.marmalade.tts.lang

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #138: Mandarin voices read numbers in Chinese. Kokoro (removed in #209)
 * used to send the digits between Han runs to espeak en-us ("会议 nine
 * thirty 开始"); the VITS pinyin pack reads them through this today.
 */
class ChineseNumbersTest {

    private fun expand(text: String) = ChineseNumbers.expand(text)

    @Test
    fun `whole numbers in Chinese numerals`() {
        assertEquals("零", ChineseNumbers.cardinal(0))
        assertEquals("十", ChineseNumbers.cardinal(10))
        assertEquals("十一", ChineseNumbers.cardinal(11))
        assertEquals("二十", ChineseNumbers.cardinal(20))
        assertEquals("一百零五", ChineseNumbers.cardinal(105))
        assertEquals("一千零一十", ChineseNumbers.cardinal(1010))
        assertEquals("一万二千三百四十五", ChineseNumbers.cardinal(12345))
        assertEquals("一万零五", ChineseNumbers.cardinal(10005))
        assertEquals("二万零三百", ChineseNumbers.cardinal(20300))
        assertEquals("十一万", ChineseNumbers.cardinal(110000))
        assertEquals("一亿零一", ChineseNumbers.cardinal(100000001))
        assertEquals("一亿零五万", ChineseNumbers.cardinal(100050000))
    }

    @Test
    fun `times, percent, decimals and prices`() {
        assertEquals("会议在九点三十分开始，打百分之七十五折。", expand("会议在9:30开始，打75%折。"))
        assertEquals("八点零五分出发", expand("8:05出发"))
        assertEquals("十二点见", expand("12:00见"))
        assertEquals("圆周率是三点一四", expand("圆周率是3.14"))
        assertEquals("一共五元，或者一千二百美元", expand("一共¥5，或者$1,200"))
        assertEquals("今天二十摄氏度，明天零下五摄氏度", expand("今天20°C，明天-5℃"))
        assertEquals("负五", expand("-5"))
    }

    @Test
    fun `years digit by digit, dates with their units`() {
        assertEquals("二零二六年三月十一日", expand("2026年3月11日"))
        assertEquals("二零二六年三月十一日开会", expand("2026-03-11开会"))
        assertEquals("第三名", expand("第3名"))
    }

    @Test
    fun `zero-led and long runs digit by digit, ranges keep their dash`() {
        assertEquals("电话一三八零零一三八零零零", expand("电话13800138000"))
        assertEquals("零零七", expand("007"))
        assertEquals("一-二天", expand("1-2天"))
    }

    @Test
    fun `Chinese is Han text without kana, not an English sentence with a name in it`() {
        assertTrue(ChineseNumbers.isChinese("会议在9:30开始。"))
        assertTrue(ChineseNumbers.isChinese("我用iPhone"))
        assertTrue(ChineseNumbers.isChinese("迈克尔・乔丹在2026年退休"))
        assertFalse(ChineseNumbers.isChinese("I met 王伟 at 9:30."))
        assertFalse(ChineseNumbers.isChinese("東京に行きます"))
        assertFalse(ChineseNumbers.isChinese("Meet at 9:30"))
    }
}
