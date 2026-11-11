package app.marmalade.tts.engine.vits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mandarin front end's rules, case by case, against hand-checked readings
 * (`test/resources/vits/zh/features.tsv`): erhua, 一/不 sandhi and the lack of
 * 3-3 sandhi, polyphones, neutral tones, ü finals, numbers, Latin letters and
 * punctuation. The dictionary is the subset of the pack's `pinyin-zh.txt` that
 * these sentences touch, which gives the full file's output on them.
 */
class MandarinPinyinTest {

    private val dict = ZhFixtures.dictionary()

    @Test
    fun everyFeatureCaseReadsAsChecked() {
        val failures = ZhFixtures.features().mapNotNull { (text, expected) ->
            val got = render(MandarinPinyin.convert(text, dict).units)
            if (got == expected) null else "$text: expected '$expected', got '$got'"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun syllablesSplitIntoTheModelsTokens() {
        assertEquals(PinyinUnit.Syllable("zh", "ong", 1), MandarinPinyin.syllable("zhong1"))
        assertEquals(PinyinUnit.Syllable(PinyinUnit.ZERO_INITIAL, "er", 2), MandarinPinyin.syllable("er2"))
        // y and w are initials in the training data, and finals keep their spelling.
        assertEquals(PinyinUnit.Syllable("y", "uan", 2), MandarinPinyin.syllable("yuan2"))
        assertEquals(PinyinUnit.Syllable("j", "u", 4), MandarinPinyin.syllable("ju4"))
        assertEquals(PinyinUnit.Syllable("l", "ve", 4), MandarinPinyin.syllable("lve4"))
    }

    @Test
    fun aCharacterMissingFromTheDictionaryIsSkippedAndCounted() {
        val converted = MandarinPinyin.convert("好人好", PinyinDictionary(mapOf("好" to "hao3")))
        assertEquals("hao3 hao3", render(converted.units))
        assertEquals(mapOf('人'.code to 1), converted.missing)
    }

    @Test
    fun segmentationPrefersFewerWords() {
        val words = MandarinPinyin.segment("我们银行".map { it.toString() }, dict)
        assertEquals(listOf("我们", "银行"), words.map { it.joinToString("") })
    }

    @Test
    fun textWithNothingToSayGivesNoUnits() {
        assertEquals(emptyList<PinyinUnit>(), MandarinPinyin.convert("“” 《》", dict).units)
    }

    /** Units in the fixture's notation: `hua1 er1 。`. */
    private fun render(units: List<PinyinUnit>): String = units.joinToString(" ") { u ->
        when (u) {
            is PinyinUnit.Syllable ->
                (if (u.initial == PinyinUnit.ZERO_INITIAL) "" else u.initial) + u.final + u.tone
            is PinyinUnit.Mark -> u.token
        }
    }
}
