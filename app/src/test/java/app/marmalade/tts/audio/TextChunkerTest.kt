package app.marmalade.tts.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [TextChunker], focused on the CJK sentence-splitting added in
 * alpha.10.X plus regression coverage that the ASCII behaviour is unchanged.
 */
class TextChunkerTest {

    // -- CJK splitting (alpha.10.X) -------------------------------------------

    @Test
    fun japaneseSentencesSplitOnIdeographicStop_noWhitespace() {
        // 。 takes no following space in Japanese — must still split.
        val chunks = TextChunker.chunk(
            text = "これはテストです。元気ですか。さようなら。",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
        )
        assertEquals(
            listOf("これはテストです。", "元気ですか。", "さようなら。"),
            chunks,
        )
    }

    @Test
    fun japaneseFullwidthQuestionAndBangSplit() {
        val chunks = TextChunker.chunk(
            text = "元気ですか？はい！",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
        )
        assertEquals(listOf("元気ですか？", "はい！"), chunks)
    }

    @Test
    fun japaneseCommaDoesNotSplit() {
        // 、 is a clause comma, not a sentence end — stays in one chunk
        // (mirrors ASCII comma behaviour in sentenceOnly mode).
        val chunks = TextChunker.chunk(
            text = "こんにちは、元気ですか。",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
        )
        assertEquals(listOf("こんにちは、元気ですか。"), chunks)
    }

    // -- Devanagari danda (#62) ------------------------------------------------

    @Test
    fun hindiSentencesSplitAtTheDanda() {
        // A space after the danda, one before it ("है ।"), none at all, and a
        // double danda typed as "।।": each ends exactly one sentence.
        val text = "पहला वाक्य। दूसरा वाक्य॥ तीसरा वाक्य है । चौथा।पाँचवाँ।। छठा"
        val expected = listOf("पहला वाक्य।", "दूसरा वाक्य॥", "तीसरा वाक्य है ।", "चौथा।", "पाँचवाँ।।", "छठा")
        for (terminal in listOf(false, true)) {
            assertEquals(
                expected,
                TextChunker.chunk(
                    text = text,
                    maxChars = 255,
                    packSentences = false,
                    sentenceOnly = true,
                    allowWordSplits = false,
                    terminalMarksOnly = terminal,
                ),
            )
        }
    }

    @Test
    fun hindiPackingCutsAtADandaNotMidSentence() {
        val a = "यह पहला लंबा वाक्य है जिसमें बहुत सारे शब्द हैं।"
        val b = "यह दूसरा वाक्य है।"
        assertEquals(listOf("$a $b"), TextChunker.chunk("$a $b", maxChars = 80))
        assertEquals(listOf(a, b), TextChunker.chunk("$a $b", maxChars = a.length + 5))
    }

    // -- ASCII regression -----------------------------------------------------

    @Test
    fun englishStillSplitsOnPeriodSpace() {
        val chunks = TextChunker.chunk(
            text = "First sentence. Second sentence. Third one.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
        )
        assertEquals(
            listOf("First sentence.", "Second sentence.", "Third one."),
            chunks,
        )
    }

    @Test
    fun shortSingleSentenceIsOneChunk() {
        assertEquals(
            listOf("Hello there."),
            TextChunker.chunk("Hello there.", maxChars = 255),
        )
    }

    @Test
    fun blankInputIsEmpty() {
        assertTrue(TextChunker.chunk("   ", maxChars = 255).isEmpty())
    }

    // -- minChars merge + first-chunk exemption (TTFA) ------------------------

    @Test
    fun minCharsMergesTinySentences() {
        val chunks = TextChunker.chunk(
            text = "Yes. Sure thing. Absolutely, whenever you like it best.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 20,
        )
        assertEquals(
            listOf("Yes. Sure thing. Absolutely, whenever you like it best."),
            chunks,
        )
    }

    @Test
    fun exemptFirstEmitsShortOpeningSentenceAlone() {
        val chunks = TextChunker.chunk(
            text = "Yes. Sure thing. Absolutely, whenever you like it best.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 20,
            minCharsExemptFirst = true,
        )
        assertEquals(
            listOf("Yes.", "Sure thing. Absolutely, whenever you like it best."),
            chunks,
        )
    }

    // #124: chunk() doesn't cut at an abbreviation's period either (#98's
    // rule, SentenceGaps.isAbbreviation), in any of its boundary modes.

    @Test
    fun exemptFirstDoesNotEmitAnAbbreviationAlone() {
        // VITS' call. Before #124 "Prof." was the whole first chunk.
        val chunks = TextChunker.chunk(
            text = "Prof. Smith arrived late. He sat down at the back and listened to the talk.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 80,
            minCharsExemptFirst = true,
        )
        assertEquals(
            listOf("Prof. Smith arrived late.", "He sat down at the back and listened to the talk."),
            chunks,
        )
    }

    @Test
    fun minCharsMergeDoesNotCutAtAnAbbreviation() {
        // Pocket's call. The text before "Prof." already reaches minChars,
        // so before #124 the chunk ended there.
        val chunks = TextChunker.chunk(
            text = "In the morning the visiting lecturer, Prof. Smith arrived. He sat down.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 40,
        )
        assertEquals(
            listOf("In the morning the visiting lecturer, Prof. Smith arrived.", "He sat down."),
            chunks,
        )
    }

    @Test
    fun packingDoesNotCutAtAnAbbreviation() {
        // The cloud engines' call. Before #124: "Results are below. See Fig." + "3 for details."
        assertEquals(
            listOf("Results are below.", "See Fig. 3 for details."),
            TextChunker.chunk("Results are below. See Fig. 3 for details.", maxChars = 30, sentenceOnly = true, allowWordSplits = false),
        )
        assertEquals(
            listOf("Results are below.", "See Fig. 3 for details."),
            TextChunker.chunk("Results are below. See Fig. 3 for details.", maxChars = 30, allowWordSplits = false),
        )
        assertEquals(
            listOf("Results are below.", "See Fig. 3 for details."),
            TextChunker.chunk(
                "Results are below. See Fig. 3 for details.",
                maxChars = 255,
                packSentences = false,
                terminalMarksOnly = true,
            ),
        )
    }

    @Test
    fun aOneLetterWordThatIsNoInitialStillEndsTheSentence() {
        // #124 review: "I" and a lower-case letter not before a digit are no
        // initials, so their period ends the sentence.
        val text = "Neither did I. Then we left. See p. 12 here."
        assertEquals(
            listOf("Neither did I.", "Then we left.", "See p. 12 here."),
            TextChunker.chunk(text, maxChars = 255, packSentences = false, sentenceOnly = true),
        )
        // The token plan: the first sentence stands alone, the tiny rest merges.
        assertEquals(listOf("Neither did I.", "Then we left. See p. 12 here."), plan(text).map { it.text })
    }

    @Test
    fun aLineBreakAfterAnAbbreviationStillSplits() {
        assertEquals(
            listOf("Ask Prof.", "Smith knows."),
            TextChunker.chunk("Ask Prof.\nSmith knows.", maxChars = 255, packSentences = false, sentenceOnly = true),
        )
    }

    @Test
    fun exemptFirstAppliesOnlyToFirstParagraph() {
        val chunks = TextChunker.chunk(
            text = "Hi. Second sentence here padding along.\n\nOk. Later paragraph sentence padding.",
            // Force past the single-chunk fast path so paragraphs split.
            maxChars = 60,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 20,
            minCharsExemptFirst = true,
        )
        assertEquals(
            listOf(
                "Hi.",
                "Second sentence here padding along.",
                "Ok. Later paragraph sentence padding.",
            ),
            chunks,
        )
    }

    @Test
    fun exemptFirstIsNoOpWhenFirstSentenceAlreadyLong() {
        val long = "This opening sentence is comfortably longer than the merge floor."
        val chunks = TextChunker.chunk(
            text = "$long Short tail.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
            minChars = 20,
            minCharsExemptFirst = true,
        )
        assertEquals(listOf(long, "Short tail."), chunks)
    }

    // -- terminalMarksOnly (R16 per-sentence mode) ----------------------------

    @Test
    fun terminalMarksOnlyKeepsColonAndSemicolonInSentence() {
        // Rows are computed per sentence; a `:`/`;` split would compute
        // them on fragments and re-register mid-sentence.
        val chunks = TextChunker.chunk(
            text = "Look at the panel: is it blinking; or not? All good.",
            maxChars = 255,
            packSentences = false,
            allowWordSplits = false,
            terminalMarksOnly = true,
        )
        assertEquals(
            listOf("Look at the panel: is it blinking; or not?", "All good."),
            chunks,
        )
    }

    @Test
    fun terminalMarksOnlySplitsEverySentence() {
        val chunks = TextChunker.chunk(
            text = "Stop! Don't touch that wire. Take three steps back, slowly.",
            maxChars = 255,
            packSentences = false,
            allowWordSplits = false,
            terminalMarksOnly = true,
        )
        assertEquals(
            listOf("Stop!", "Don't touch that wire.", "Take three steps back, slowly."),
            chunks,
        )
    }

    @Test
    fun terminalMarksOnlySplitsOnNewlines() {
        val chunks = TextChunker.chunk(
            text = "First line\nsecond line",
            maxChars = 255,
            packSentences = false,
            allowWordSplits = false,
            terminalMarksOnly = true,
        )
        assertEquals(listOf("First line", "second line"), chunks)
    }

    @Test
    fun terminalMarksOnlyKeepsMarkInsideClosingQuoteAttached() {
        // '?" she asked.' — the mark sits inside the quotes, so the
        // quoted sentence stays with its attribution (CLI run-split
        // behaviour: the lookbehind sees the quote, not the mark).
        val chunks = TextChunker.chunk(
            text = "\"Where did you put the keys?\" she asked. He shrugged.",
            maxChars = 255,
            packSentences = false,
            allowWordSplits = false,
            terminalMarksOnly = true,
        )
        assertEquals(
            listOf("\"Where did you put the keys?\" she asked.", "He shrugged."),
            chunks,
        )
    }

    // -- splitToFit (engine token-cap fallback) --------------------------------

    /** Stand-in for "phonemizes to ≤ cap tokens": a plain char budget. */
    private fun fitsIn(n: Int): (String) -> Boolean = { it.length <= n }

    @Test
    fun splitToFitReturnsTextThatFitsUntouched() {
        assertEquals(listOf("Short enough."), TextChunker.splitToFit("  Short enough. ", fitsIn(50)))
    }

    @Test
    fun splitToFitPrefersCommasAndRepacksClauses() {
        val text = "one two three, four five six, seven eight nine, ten eleven twelve."
        val pieces = TextChunker.splitToFit(text, fitsIn(32))
        // Clauses re-pack while they fit; every cut lands after a comma.
        assertEquals(
            listOf("one two three, four five six,", "seven eight nine,", "ten eleven twelve."),
            pieces,
        )
    }

    @Test
    fun splitToFitDoesNotCutDigitCommasOrClockColons() {
        val text = "It cost 1,000 dollars at 10:30 and nobody minded at all"
        val pieces = TextChunker.splitToFit(text, fitsIn(30))
        assertTrue(pieces.none { it.endsWith("1,") || it.endsWith("10:") })
        assertEquals(text, pieces.joinToString(" "))
    }

    @Test
    fun splitToFitCutsChineseAtFullwidthCommaWithoutWhitespace() {
        val text = "今天天气很好，我们去公园散步，然后回家吃饭。"
        val pieces = TextChunker.splitToFit(text, fitsIn(8))
        assertEquals(listOf("今天天气很好，", "我们去公园散步，", "然后回家吃饭。"), pieces)
    }

    @Test
    fun splitToFitCutsJapaneseAtIdeographicComma() {
        val text = "雨が降っていたので、傘を持って出かけたが、途中で止んだ。"
        val pieces = TextChunker.splitToFit(text, fitsIn(12))
        assertEquals(listOf("雨が降っていたので、", "傘を持って出かけたが、", "途中で止んだ。"), pieces)
    }

    @Test
    fun splitToFitHardSplitsUnpunctuatedCjkWithoutDroppingText() {
        val text = "中文没有空格也没有标点的一段很长的句子需要硬切分才能放进模型"
        val pieces = TextChunker.splitToFit(text, fitsIn(10))
        assertTrue(pieces.all { it.length <= 10 })
        assertEquals(text, pieces.joinToString(""))
    }

    @Test
    fun splitToFitFallsBackToWordsForAnUnpunctuatedRunOn() {
        val text = List(40) { "word$it" }.joinToString(" ")
        val pieces = TextChunker.splitToFit(text, fitsIn(50))
        assertTrue(pieces.size > 1)
        assertTrue(pieces.all { it.length <= 50 })
        assertEquals(text, pieces.joinToString(" "))
    }

    @Test
    fun splitToFitNeverSplitsASurrogatePair() {
        val text = "😀".repeat(9)
        val pieces = TextChunker.splitToFit(text, fitsIn(5))
        assertTrue(pieces.none { Character.isHighSurrogate(it.last()) || Character.isLowSurrogate(it.first()) })
        assertEquals(text, pieces.joinToString(""))
    }

    // -- planByTokens (token-sized plan, T3 + T4) ------------------------------

    /**
     * Fake encoder: one token per non-space character, three per CJK
     * character or mark (Kokoro, removed in #209, measured ≈1.1 for English, ≈3.4 for
     * Chinese). Deterministic, so plans can be asserted exactly.
     */
    private val fakeTokens: (String) -> Int = { s ->
        s.fold(0) { n, c -> n + if (c.code >= 0x3000) 3 else if (c.isWhitespace()) 0 else 1 }
    }

    private val budget = TextChunker.TokenBudget(mergeFloor = 90, target = 200, firstPiece = 40, growth = 1.5)

    private fun plan(text: String, b: TextChunker.TokenBudget = budget) =
        TextChunker.planByTokens(text, b, count = fakeTokens)

    /** A clause of [words] four-letter words ending in [end]: 4 × words + 1 tokens. */
    private fun clause(words: Int, end: Char) = List(words) { "wxyz" }.joinToString(" ") + end

    private fun isHiragana(c: Char) = c in 'ぁ'..'ゟ'

    @Test
    fun planMergesTinySentencesButNotTheFirst() {
        assertEquals(
            listOf("First sentence.", "Second sentence. Third one."),
            plan("First sentence. Second sentence. Third one.").map { it.text },
        )
    }

    // #98: an abbreviation's period (SentenceGaps' rule) is no sentence
    // boundary, so no piece ends there.

    @Test
    fun planDoesNotCutTheFirstPieceAtAnAbbreviation() {
        val texts = listOf(
            "See Fig. 3 for details. Then more.",
            "Dr. Smith arrived. He sat down.",
            "She joined the U.S. Army in 1990. Then more.",
        )
        assertEquals(
            listOf(
                listOf("See Fig. 3 for details.", "Then more."),
                listOf("Dr. Smith arrived.", "He sat down."),
                listOf("She joined the U.S. Army in 1990.", "Then more."),
            ),
            texts.map { t -> plan(t).map { it.text } },
        )
    }

    @Test
    fun planDoesNotCutAGermanDateAtTheDaysPeriod() {
        // #138: Kokoro German said "am 14." and "März in Berlin." as two pieces.
        assertEquals(
            listOf("Wir treffen uns am 14. März in Berlin.", "Dann essen wir."),
            plan("Wir treffen uns am 14. März in Berlin. Dann essen wir.").map { it.text },
        )
        assertEquals(
            listOf("Am 28.02. um 10 Uhr.", "Dann essen wir."),
            plan("Am 28.02. um 10 Uhr. Dann essen wir.").map { it.text },
        )
    }

    @Test
    fun chunkDoesNotCutAGermanDateAtTheDaysPeriod() {
        // Pocket German and VITS chunk with chunk(); Pocket spells the date out
        // first, but a chunker must not cut it either way.
        val chunks = TextChunker.chunk(
            text = "Wir treffen uns am 14. März in Berlin. Dann essen wir.",
            maxChars = 255,
            packSentences = false,
            sentenceOnly = true,
            allowWordSplits = false,
        )
        assertEquals(listOf("Wir treffen uns am 14. März in Berlin.", "Dann essen wir."), chunks)
    }

    @Test
    fun planDoesNotCutALaterPieceAtAnAbbreviation() {
        // Before #98 "Dr." topped the 89-token sentence over the merge floor,
        // so "Smith arrived." started a piece of its own.
        val long = clause(22, '.')
        assertEquals(
            listOf("Hi.", "$long Dr. Smith arrived."),
            plan("Hi. $long Dr. Smith arrived.").map { it.text },
        )
    }

    @Test
    fun planSplitsHindiAtTheDanda() {
        // Before #62 a Hindi paragraph had no sentence boundary: the whole
        // thing was one unit, cut at commas or word gaps once over budget.
        assertEquals(
            listOf("पहला वाक्य।", "दूसरा वाक्य। तीसरा ।"),
            plan("पहला वाक्य। दूसरा वाक्य। तीसरा ।").map { it.text },
        )
        val long = "यह एक लंबा वाक्य है, जिसमें कई शब्द हैं और कई विचार भी हैं"
        val sentence = "$long, ${long}।" // 92 tokens each: over the merge floor
        val chunks = plan("$sentence $sentence $sentence")
        assertEquals(listOf(sentence, sentence, sentence), chunks.map { it.text })
        assertTrue(chunks.all { it.rowTokens == null })
    }

    @Test
    fun planOnlyExemptsTheFirstParagraphsFirstSentence() {
        assertEquals(listOf("Hi.", "Ok. Fine."), plan("Hi.\n\nOk. Fine.").map { it.text })
    }

    @Test
    fun planMergeStopsAtTheTarget() {
        val big = clause(49, '.') // 197 tokens
        val within = clause(39, '.') // 157 tokens
        // 6 + 197 > 200: the tiny sentence stays alone rather than build a monster chunk.
        assertEquals(
            listOf("Opening line here.", "Brief.", big),
            plan("Opening line here. Brief. $big").map { it.text },
        )
        assertEquals(
            listOf("Opening line here.", "Brief. $within"),
            plan("Opening line here. Brief. $within").map { it.text },
        )
    }

    @Test
    fun planKeepsASentenceWithinToleranceWhole() {
        // 6 × 41 = 246 tokens: over the 200 target but within 1.35 × 200.
        val sentence = List(5) { clause(10, ',') }.joinToString(" ") + " " + clause(10, '.')
        assertEquals(listOf(sentence), plan(sentence).map { it.text })
    }

    @Test
    fun planCutsAnOverBudgetFirstSentenceSmallFirstThenGrows() {
        val first = List(7) { clause(10, ',') }.joinToString(" ") + " " + clause(10, '.') // 8 × 41 = 328
        val second = List(7) { clause(10, ',') }.joinToString(" ") + " " + clause(10, '.')
        val chunks = plan("$first $second")
        val firstPieces = chunks.takeWhile { !it.text.endsWith(".") } + chunks.first { it.text.endsWith(".") }
        // Small first piece = the first clause alone (41 tokens, over the 40 target: one clause is the floor).
        assertEquals(clause(10, ','), chunks[0].text)
        assertEquals(41, chunks[0].tokens)
        assertTrue(firstPieces.size >= 3)
        assertEquals(first, firstPieces.joinToString(" ") { it.text })
        assertTrue(chunks.all { it.tokens <= 200 })
        // The second over-budget sentence is not the request's first chunk: packed to target at once.
        val secondFirst = chunks[firstPieces.size]
        assertEquals(164, secondFirst.tokens)
        assertEquals(second, chunks.drop(firstPieces.size).joinToString(" ") { it.text })
    }

    @Test
    fun planCutsAChineseRunOnAtCommasWithASmallFirstPiece() {
        val clause = "今天天气很好我们，" // 27 tokens
        val sentence = clause.repeat(11) + "今天天气很好我们。" // 324 tokens
        val chunks = plan(sentence)
        assertTrue(chunks.size > 1)
        assertEquals(clause, chunks[0].text)
        assertTrue(chunks.all { it.text.endsWith("，") || it.text.endsWith("。") })
        assertTrue(chunks.all { it.tokens <= 200 })
        // No space is ever added to CJK text.
        assertEquals(sentence, chunks.joinToString("") { it.text })
    }

    @Test
    fun planSplitsSentencesAtFullWidthSemicolonAndColonAndJoinsCjkWithoutSpaces() {
        assertEquals(listOf("第一句；", "第二句：第三句。"), plan("第一句；第二句：第三句。").map { it.text })
        assertEquals(listOf("你好。", "谢谢。再见。"), plan("你好。谢谢。再见。").map { it.text })
    }

    @Test
    fun planNeverCutsJapaneseMidWordWhenAKanaKanjiBoundaryExists() {
        // No 、 at all: 97 chars ≈ 291 tokens, one clause over the target.
        val sentence = "東京に行きました".repeat(12) + "。"
        val chunks = plan(sentence)
        assertTrue(chunks.size > 1)
        for ((a, b) in chunks.zipWithNext()) {
            assertTrue("cut '${a.text}' | '${b.text}'", isHiragana(a.text.last()) && !isHiragana(b.text.first()))
        }
        assertEquals(sentence, chunks.joinToString("") { it.text })
    }

    @Test
    fun planHardCutsUnpunctuatedChineseWithoutDroppingText() {
        val sentence = "中文没有空格也没有标点".repeat(10) // 300 tokens, no marks, all Han
        val chunks = plan(sentence)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.tokens <= 200 })
        assertEquals(sentence, chunks.joinToString("") { it.text })
    }

    @Test
    fun planNeverCutsInsideAThousandsSeparator() {
        val sentence = List(80) { if (it % 10 == 5) "1,000" else "wxyz" }.joinToString(" ") + "."
        val chunks = plan(sentence)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.none { it.text.endsWith("1,") || it.text.startsWith("000") })
    }

    @Test
    fun planRejoinsARuntTail() {
        val tight = TextChunker.TokenBudget(mergeFloor = 0, target = 20, firstPiece = 20, growth = 1.0)
        val a = "a".repeat(19) + ","
        val b = "b".repeat(19) + ","
        assertEquals(listOf(a, "$b cc."), plan("$a $b cc.", tight).map { it.text })
    }

    @Test
    fun planPiecesCarryTheirWholeSentencesTokenCountAndWholeChunksDoNot() {
        val clause = "今天天气很好我们，"
        val sentence = clause.repeat(11) + "今天天气很好我们。" // 324 tokens, cut
        val chunks = plan("短句。$sentence") // "短句。" 9 tokens, whole
        assertEquals(null, chunks[0].rowTokens)
        assertTrue(chunks.size > 2)
        assertTrue(chunks.drop(1).all { it.rowTokens == 324 })
        assertEquals(listOf(null, null), plan("First sentence. Second sentence. Third one.").map { it.rowTokens })
    }

    // -- short first piece (T1) ------------------------------------------------

    private val news = "After three days of heavy rain, the river finally burst its banks " +
        "early on Tuesday morning, flooding dozens of homes along the valley." // 26 + 50 + 36 tokens

    @Test
    fun shortFirstPieceCutsTheFirstSentenceAtItsFirstClauseThenGrows() {
        var seen = -1
        val chunks = TextChunker.planByTokens(news, budget, cutFirstSentence = { seen = it; true }, fakeTokens)
        assertEquals(112, seen)
        assertEquals(
            listOf(
                "After three days of heavy rain,",
                "the river finally burst its banks early on Tuesday morning,",
                "flooding dozens of homes along the valley.",
            ),
            chunks.map { it.text },
        )
        assertEquals(listOf(26, 50, 36), chunks.map { it.tokens })
        // Every piece keeps the whole sentence's style row (T6).
        assertTrue(chunks.all { it.rowTokens == 112 })
    }

    @Test
    fun shortFirstPieceOnlyWhenAskedAndOnlyForTheFirstSentence() {
        assertEquals(listOf(news), plan(news).map { it.text })
        val chunks = TextChunker.planByTokens("$news $news", budget, cutFirstSentence = { true }, fakeTokens)
        assertEquals(4, chunks.size)
        assertEquals(news, chunks.last().text)
        assertEquals(null, chunks.last().rowTokens)
    }

    @Test
    fun shortFirstPieceKeepsTheSentenceWholeWithoutAUsableClauseMark() {
        val cut = { _: Int -> true }
        // No mark at all.
        val plain = List(20) { "wxyz" }.joinToString(" ") + "."
        assertEquals(listOf(plain), TextChunker.planByTokens(plain, budget, cut, fakeTokens).map { it.text })
        // First clause too long for a short first piece (> 55 tokens).
        val longHead = clause(15, ',') + " " + clause(5, '.')
        assertEquals(listOf(longHead), TextChunker.planByTokens(longHead, budget, cut, fakeTokens).map { it.text })
        // First piece would be a runt (< 15 tokens) — "Hi," alone.
        val runtHead = "Hi, " + clause(20, '.')
        assertEquals(listOf(runtHead), TextChunker.planByTokens(runtHead, budget, cut, fakeTokens).map { it.text })
        // Already short: within 1.35 × the first-piece target.
        val short = "Yes, of course, I will be there."
        assertEquals(listOf(short), TextChunker.planByTokens(short, budget, cut, fakeTokens).map { it.text })
    }

    @Test
    fun shortFirstPieceTakesATinyOpeningClauseWithTheNext() {
        val s = "Well, " + clause(7, ',') + " " + clause(20, '.') // 5 + 29 + 81
        val chunks = TextChunker.planByTokens(s, budget, cutFirstSentence = { true }, fakeTokens)
        assertEquals("Well, " + clause(7, ','), chunks[0].text)
        assertEquals(34, chunks[0].tokens)
    }

    @Test
    fun shortFirstPieceCutsJapaneseAtAnIdeographicComma() {
        val s = "雨が降っていたので、傘を持って出かけたが、途中で止んだので本当に良かった。" // 10 + 11 + 16 chars × 3
        val chunks = TextChunker.planByTokens(s, budget, cutFirstSentence = { true }, fakeTokens)
        assertEquals("雨が降っていたので、", chunks[0].text)
        assertEquals(s, chunks.joinToString("") { it.text })
    }

    @Test
    fun planOfBlankTextIsEmpty() {
        assertTrue(plan("  \n ").isEmpty())
    }
}
