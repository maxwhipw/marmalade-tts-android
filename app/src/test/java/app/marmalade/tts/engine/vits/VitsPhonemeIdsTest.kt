package app.marmalade.tts.engine.vits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phoneme→id mapper, against the REAL maps of the grapheme pack
 * `uk-ukrainian_tts-medium` and the pinyin pack `zh-chaowen-medium`.
 *
 * This is the part of the engine most worth unit-testing: it's pure, and a
 * single wrong id or a dropped pad produces plausible-looking output that
 * renders as noise on device. The espeak IPA path and its tests (clause
 * splitting, terminators, language-switch flags) went with espeak in #235.
 *
 * Robolectric only because the fixtures are parsed with [VitsPackConfig]
 * (`org.json` is stubbed on a plain JVM); the code under test is pure Kotlin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VitsPhonemeIdsTest {

    /**
     * The real map of the grapheme pack `uk-ukrainian_tts-medium`: 49 entries,
     * Ukrainian letters plus punctuation, no IPA at all.
     */
    private val textIdMap: Map<String, List<Int>> =
        VitsTestFixtures.config("uk-ukrainian_tts-medium").phonemeIdMap

    /** Single-id lookup in [textIdMap], derived rather than hardcoded. */
    private fun textId(ch: Char): Int =
        checkNotNull(textIdMap[ch.toString()]) { "'$ch' missing from the grapheme map" }.single()

    @Test
    fun encodeTextMapsCharactersWithTheSameWrappingAndPadInterspersal() {
        val encoded = VitsPhonemeIds.encodeText("Привіт!", textIdMap)

        // Derived from the pack's own map: ^ _ then each character + _ , then $.
        val expected = buildList {
            add(textId('^'))
            add(textId('_'))
            for (ch in "привіт!") {
                add(textId(ch))
                add(textId('_'))
            }
            add(textId('$'))
        }
        assertEquals(expected, encoded.ids.toList())
        assertEquals("every character is in the pack's map", emptyMap<Int, Int>(), encoded.missing)

        // Structural invariants, independent of the derivation above.
        val ids = encoded.ids
        assertEquals(listOf(1, 0), listOf(ids[0], ids[1]))
        assertEquals(2, ids[ids.size - 1])
        for (i in 2 until ids.size - 1 step 2) {
            assertEquals("id at $i must be followed by the pad", 0, ids[i + 1])
        }
        // Punctuation flows through as itself — '!' is an entry in the map, and
        // nothing synthesizes a terminator (the espeak path did, until #235).
        assertEquals(textId('!'), ids[ids.size - 3])
    }

    @Test
    fun encodeTextCaseFoldsSoAShoutedWordIsTheSameInput() {
        assertEquals(
            VitsPhonemeIds.encodeText("привіт", textIdMap).ids.toList(),
            VitsPhonemeIds.encodeText("ПРИВІТ", textIdMap).ids.toList(),
        )
    }

    @Test
    fun encodeTextAppendsNoTerminatorOfItsOwn() {
        // The espeak path invented a '.' for an unpunctuated clause. A grapheme
        // model was trained on the writer's own punctuation, so adding one
        // would put a sound in the input nobody typed.
        val bare = VitsPhonemeIds.encodeText("привіт", textIdMap).ids.toList()
        val stopped = VitsPhonemeIds.encodeText("привіт.", textIdMap).ids.toList()
        assertEquals("a full stop must cost exactly one id + its pad", bare.size + 2, stopped.size)
        assertEquals(textId('.'), stopped[stopped.size - 3])
        // …and the unpunctuated form ends on its last letter, not on a stop.
        assertEquals(textId('т'), bare[bare.size - 3])
    }

    @Test
    fun encodeTextNfdDecomposesUkrainianLettersThatTheMapStoresAsBaseAndMark() {
        // U+0439 CYRILLIC SMALL LETTER SHORT I decomposes to и + combining
        // breve, and the map carries the base letter and the breve as separate
        // entries — it also carries "й" itself, which NFD makes unreachable.
        // Getting this wrong would drop every "й" in the language.
        val encoded = VitsPhonemeIds.encodeText("й", textIdMap)
        assertEquals(emptyMap<Int, Int>(), encoded.missing)
        assertEquals(
            listOf(
                textId('^'), textId('_'),
                textId('и'), textId('_'),
                textId('̆'), textId('_'),
                textId('$'),
            ),
            encoded.ids.toList(),
        )
    }

    @Test
    fun encodeTextNfdSplitsAPrecomposedAccentSoTheStressMarkIsFound() {
        // The map has a standalone combining acute (U+0301) but no precomposed
        // accented letter. "é" (U+00E9) must decompose so the acute is mapped —
        // its Latin base is legitimately absent and skipped.
        val encoded = VitsPhonemeIds.encodeText("é", textIdMap)
        assertEquals(mapOf('e'.code to 1), encoded.missing)
        assertEquals(
            listOf(textId('^'), textId('_'), textId('́'), textId('_'), textId('$')),
            encoded.ids.toList(),
        )
    }

    @Test
    fun encodeTextSkipsAndCountsCharactersTheMapDoesNotHave() {
        // Latin letters aren't in a Ukrainian grapheme map. Skipping costs one
        // sound; failing the synth would cost the sentence.
        val encoded = VitsPhonemeIds.encodeText("привітz", textIdMap)
        assertEquals(mapOf('z'.code to 1), encoded.missing)
        assertEquals(
            VitsPhonemeIds.encodeText("привіт", textIdMap).ids.toList(),
            encoded.ids.toList(),
        )
    }

    @Test
    fun encodeTextTreatsParenthesesAsPlainCharactersNotLanguageFlags() {
        // In the espeak path "(en)" was a language-switch flag to strip. In text
        // mode there is no espeak, so a parenthesis is just a character — here
        // one the map lacks, hence counted rather than treated as a flag that
        // would swallow the letters between the brackets.
        val encoded = VitsPhonemeIds.encodeText("(та)", textIdMap)
        assertEquals(mapOf('('.code to 1, ')'.code to 1), encoded.missing)
        assertEquals(
            listOf(textId('^'), textId('_'), textId('т'), textId('_'), textId('а'), textId('_'), textId('$')),
            encoded.ids.toList(),
        )
    }

    @Test
    fun encodeTextWalksCodepointsAndCountsWhatItSkips() {
        // "🙂" is outside the BMP — proof the walk is codepoint-based: a
        // char-based loop would report two missing surrogate halves.
        val encoded = VitsPhonemeIds.encodeText("при🙂🙂т", textIdMap)

        assertEquals(mapOf(0x1F642 to 2), encoded.missing)
        assertEquals("U+1F642×2", VitsPhonemeIds.describeMissing(encoded.missing))
        // The surrounding characters survive — a missing symbol costs a sound,
        // not the sentence.
        assertEquals(
            VitsPhonemeIds.encodeText("прит", textIdMap).ids.toList(),
            encoded.ids.toList(),
        )
    }

    @Test
    fun encodeTextOfNothingIsTheBareWrapping() {
        assertEquals(
            listOf(textId('^'), textId('_'), textId('$')),
            VitsPhonemeIds.encodeText("", textIdMap).ids.toList(),
        )
    }

    /** #443 2-8: the model makes some sound of markers and marks alone, so such a chunk isn't rendered. */
    @Test
    fun aChunkWithNoLetterInTheMapSaysNothing() {
        fun speaks(text: String) = VitsPhonemeIds.encodeText(text, textIdMap).speaks
        assertTrue(speaks("Привіт!"))
        assertTrue("one letter is enough", speaks("ok, а."))
        // The space, the full stop and "é"'s accent are in the map; the letters aren't.
        for (text in listOf("Hello world.", "café", "…", "?!", " ", "")) assertEquals(text, false, speaks(text))
    }

    @Test
    fun aPinyinChunkOfOnlyMarksSaysNothing() {
        val pinyinMap = VitsTestFixtures.config("zh-chaowen-medium").phonemeIdMap
        assertEquals(false, VitsPhonemeIds.encodePinyin(listOf(PinyinUnit.Mark("。")), pinyinMap).speaks)
        assertTrue(VitsPhonemeIds.encodePinyin(listOf(MandarinPinyin.syllable("hao3"), PinyinUnit.Mark("。")), pinyinMap).speaks)
    }

    @Test
    fun pinyinPadsPerSyllableWithNoPadAfterBos() {
        // Desktop ids (Piper 1.8 + g2pW, chaowen) for 今天天气很好。:
        // j in 1 _ t ian 1 _ t ian 1 _ q i 4 _ h en 3 _ h ao 3 _ 。 _
        val pinyinMap = VitsTestFixtures.config("zh-chaowen-medium").phonemeIdMap
        val units = listOf("jin1", "tian1", "tian1", "qi4", "hen3", "hao3")
            .map(MandarinPinyin::syllable) + PinyinUnit.Mark("。")
        val encoded = VitsPhonemeIds.encodePinyin(units, pinyinMap)
        assertEquals(
            listOf(1, 15, 45, 64, 0, 9, 44, 64, 0, 9, 44, 64, 0, 16, 39, 67, 0, 14, 35, 66, 0, 14, 32, 66, 0, 69, 0, 2),
            encoded.ids.toList(),
        )
        assertTrue(encoded.missing.isEmpty())
    }
}
