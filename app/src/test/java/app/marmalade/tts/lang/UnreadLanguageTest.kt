package app.marmalade.tts.lang

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The language the "couldn't read some text" notice may name: only what the text settles (#295). */
class UnreadLanguageTest {

    @Test
    fun `a text that settles its language names it`() {
        val texts = mapOf(
            "यह फ़ाइल तैयार है।" to "hi",
            "मैं नहीं आऊँगा" to "hi",
            "これは東京です" to "ja",
            "コーヒー" to "ja",
            "駅" to "ja",
            "你好吗" to "zh",
            "这是一个测试" to "zh",
            "안녕하세요" to "ko",
            "Καλημέρα κόσμε" to "el",
            "สวัสดี" to "th",
            "வணக்கம்" to "ta",
            "Її мова" to "uk",
        )
        for ((text, language) in texts) assertEquals(text, language, UnreadLanguage.of(text))
    }

    @Test
    fun `anything else is unclear, never a guess`() {
        val texts = listOf(
            "मी घरी आहे", // Marathi
            "म घर जान्छु", // Nepali
            "सेटिंग", // a label several languages write so
            "東京都知事選挙", // a Japanese headline: Han only, LangDetector.script says zh
            "学生",
            "Привет мир", // Russian, but Bulgarian and others share every letter
            "Ёлка їй", // both a Ukrainian and a non-Ukrainian letter
            "مرحبا", // Arabic, Persian, Urdu …
            "שלום", // Hebrew or Yiddish
            "π", "ΔΤ", // maths
            "안녕 สวัสดี", // two languages
            "42 …", "",
        )
        for (text in texts) assertNull(text, UnreadLanguage.of(text))
    }
}
