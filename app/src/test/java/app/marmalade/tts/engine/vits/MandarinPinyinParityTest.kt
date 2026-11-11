package app.marmalade.tts.engine.vits

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Id parity with the pipeline chaowen was trained through (Piper 1.8 + g2pW,
 * run at arm's length on desktop), on 200 of chaowen's own CC0 training
 * sentences (`test/resources/vits/zh/parity.tsv`).
 *
 * Full parity isn't the goal. g2pW was trained on Taiwan Mandarin and gives
 * Taiwan readings (和 han4, 期 qi2, 质 zhi2); we keep the mainland ones on
 * purpose, since `h e 2` is a sequence the model knows well. It also reads 一
 * and 不 unevenly (一样 yi1, 一本 yi4), where we follow the sandhi rule. At
 * #173 (2026-11-10): 75.5% of sentences identical, 98.65% of syllables; of the
 * 55 differing syllables, 42 are those Taiwan readings. The floors below catch
 * a regression in the converter or the id layout, which would cost far more.
 *
 * Robolectric for the pack config's `org.json` parse.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MandarinPinyinParityTest {

    private val idMap = VitsTestFixtures.config("zh-chaowen-medium").phonemeIdMap
    private val dict = ZhFixtures.dictionary()

    @Test
    fun idsMatchTheDesktopPipelineOnChaowensSentences() {
        val rows = ZhFixtures.parity()
        var exact = 0
        var same = 0
        var total = 0
        for ((text, desktop) in rows) {
            val ids = VitsPhonemeIds.encodePinyin(MandarinPinyin.convert(text, dict).units, idMap).ids
            val mine = ids.copyOfRange(1, ids.size - 1)
            if (mine.contentEquals(desktop)) exact++
            val a = units(desktop)
            same += lcs(a, units(mine))
            total += a.size
        }
        val exactRate = exact.toDouble() / rows.size
        val unitRate = same.toDouble() / total
        val summary = "exact $exact/${rows.size}, syllables $same/$total"
        println("MandarinPinyinParityTest: $summary")
        assertTrue("sentence parity fell: $summary", exactRate >= 0.72)
        assertTrue("syllable parity fell: $summary", unitRate >= 0.98)
    }

    /** Split a pad-terminated id body into units (one syllable or mark each). */
    private fun units(body: IntArray): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var cur = ArrayList<Int>()
        for (id in body) {
            if (id == PAD) {
                out.add(cur)
                cur = ArrayList()
            } else {
                cur.add(id)
            }
        }
        return out
    }

    private fun lcs(a: List<List<Int>>, b: List<List<Int>>): Int {
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        return dp[0][0]
    }

    private companion object {
        const val PAD = 0
    }
}
