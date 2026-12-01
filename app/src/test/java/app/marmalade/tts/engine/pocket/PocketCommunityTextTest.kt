package app.marmalade.tts.engine.pocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The text steps of the community Pocket languages (#172): Hindi, whose
 * tokenizer has only Devanagari, and Japanese, whose sentence marks must
 * survive until the text is chunked. Robolectric, for `android.icu`.
 */
@RunWith(RobolectricTestRunner::class)
class PocketCommunityTextTest {

    private val japaneseMap: Map<Char, String> = mapOf(
        '。' to ".", '、' to ",", '「' to "", '」' to "", '？' to "?", '！' to "!", '１' to "1", '０' to "0",
    )

    private fun hi(text: String) = PocketLanguageText.prepare(text, "hi", emptyMap())
    private fun hiModel(text: String) = PocketLanguageText.forModel(hi(text), "hi", emptyMap())

    @Test
    fun `Hindi numbers, times, dates, prices and percent become Hindi words`() {
        assertEquals("दस बजकर तीस मिनट पर मिलेंगे।", hi("10:30 पर मिलेंगे।"))
        assertEquals("दस बजे", hi("10:00"))
        assertEquals("पाँच", hi("५"))
        assertEquals("बारह रुपये पचास पैसे", hi("₹12.50"))
        assertEquals("पचास रुपये", hi("50 रुपये"))
        assertEquals("पचास प्रतिशत", hi("50%"))
        assertEquals("तीन दशमलव शून्य पाँच", hi("3.05"))
        assertEquals("एक लाख", hi("1,00,000"))
        assertTrue(hi("10/11/2026"), hi("10/11/2026").startsWith("दस नवंबर "))
        assertTrue(hi("10/11/2026").none { it in '0'..'9' })
        // A phone number reads digit by digit.
        assertEquals("शून्य नौ आठ", hi("098"))
        // A minus before a number is read, not dropped with the hyphen (#306 M2).
        assertEquals("माइनस पाँच डिग्री", hi("-5°"))
        assertEquals("माइनस दो दशमलव पाँच", hi("\u22122.5"))
    }

    @Test
    fun `a Hindi clock time takes the बजे written after it, once`() {
        // #186: "12:00 बजे" read "बारह बजे बजे" on the 6a.
        assertEquals("खाना बारह बजे और", hi("खाना 12:00 बजे और"))
        assertEquals("शाम छह बजकर तीस मिनट मिलेंगे", hi("शाम 6:30 बजे मिलेंगे"))
        assertEquals("अठारह बजकर तीस मिनट है।", hi("18:30बजे है।"))
        // "बजेगी" (will ring) is a verb, not the clock's बजे.
        assertEquals("घंटी छह बजकर तीस मिनट बजेगी", hi("घंटी 6:30 बजेगी"))
    }

    @Test
    fun `Hindi spells Latin letters with their Hindi names and turns symbols into words`() {
        assertEquals("पीडीएफ़ भेजो", hi("PDF भेजो"))
        // Letter by letter, as Japanese Pocket reads English.
        assertEquals("ईएमएआईएल", hi("email"))
        assertEquals("राम और श्याम", hi("राम & श्याम"))
    }

    @Test
    fun `Hindi keeps its sentence marks until chunking, then the model gets Devanagari alone`() {
        // The chunker splits at the danda, so prepare keeps it.
        assertTrue(hi("ठीक है। चलो!").contains('।'))
        assertEquals("ठीक है चलो", hiModel("ठीक है। चलो!"))
        assertEquals("क्या", hiModel("\"क्या?\""))
        assertEquals("", hiModel("!!! ..."))
        // Zero-width joiners go; nukta and chandrabindu stay.
        assertEquals("ज़रूर हूँ", hiModel("ज़रूर‍ हूँ।"))
    }

    @Test
    fun `Japanese keeps 。 for the chunker, and the model gets its rewrites without spaces`() {
        assertEquals("今日は晴れ。明日は雨。", PocketLanguageText.prepare("今日は晴れ。明日は雨。", "ja", japaneseMap))
        assertEquals("今日は晴れ.明日は雨.", PocketLanguageText.forModel("今日は晴れ。 明日は雨。", "ja", japaneseMap))
        assertEquals("彼はこんにちはと言った.", PocketLanguageText.forModel("彼は「こんにちは」と言った。", "ja", japaneseMap))
        // Digits stay digits (the model reads them); full-width ones become ASCII.
        assertEquals("10時に.", PocketLanguageText.forModel("１０時に。", "ja", japaneseMap))
        // Thousands separators go (the model reads "3,500" as "3, 500"); other commas stay.
        assertEquals("一人3500円,全部で1000000円.", PocketLanguageText.forModel("一人3,500円、全部で1,000,000円。", "ja", japaneseMap))
        assertEquals("1,2,3.", PocketLanguageText.forModel("1,2,3。", "ja", japaneseMap))
        // A space between two Latin words stays.
        assertEquals("PDF fileを送って.", PocketLanguageText.forModel("PDF file を送って。", "ja", japaneseMap))
    }

    @Test
    fun `a Japanese clock time gets 時 and 分`() {
        // #186: the model read "18:30" as "18、30" and "12:00" as "12、00" (Whisper, 6a).
        val ja = { t: String -> PocketLanguageText.prepare(t, "ja", japaneseMap) }
        assertEquals("会議は15時45分に始まります。", ja("会議は15:45に始まります。"))
        assertEquals("昼食は12時、夕食は18時30分です。", ja("昼食は12:00、夕食は18:30です。"))
        assertEquals("午前7時5分", ja("午前7:05"))
        assertEquals("18時30分", ja("１８：３０"))
        // Not clocks: hours and minutes out of range, a duration with seconds, a ratio.
        assertEquals("25:00", ja("25:00"))
        assertEquals("1:23:45", ja("1:23:45"))
        assertEquals("16:9の画面", ja("16:9の画面"))
        // Idempotent, as Pocket prepares a paragraph and then each chunk again.
        assertEquals(ja("18:30です。"), ja(ja("18:30です。")))
        assertEquals("18時30分です.", PocketLanguageText.forModel(ja("18:30です。"), "ja", japaneseMap))
    }

    @Test
    fun `Kyutai's languages are untouched after chunking`() {
        assertEquals("Bonjour, ça va ?", PocketLanguageText.forModel("Bonjour, ça va ?", "fr", mapOf('«' to "")))
    }

    @Test
    fun `line breaks after Japanese and Hindi sentence marks get no extra period`() {
        assertEquals("文。 次", PocketLineBreaks.apply("文。\n次"))
        assertEquals("ठीक है। चलो", PocketLineBreaks.apply("ठीक है।\nचलो"))
        assertEquals("Title. Next", PocketLineBreaks.apply("Title\nNext"))
    }
}
