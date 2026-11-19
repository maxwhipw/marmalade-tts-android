package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.VitsVoiceCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #147: the CLI's `code` rule is a port of ours, and its fixture table
 * (marmalade-tts-cli ts/test/fixtures/code-rule.json, CLI #52, copied in
 * verbatim from its 26cbfe6 as `preprocessing/code-rule.json`) keeps the two
 * apps identical.
 * Every row runs through our pipeline and must give its `want`.
 *
 * Rows that differ between the apps, and why:
 * - A row with a `cli` field ("blank lines around a block keep the
 *   paragraphs") is a whitespace difference only: the CLI's final collapse
 *   joins a blank line into one line break, while [Preprocessor] keeps
 *   paragraphs ("\n\n") for the chunkers. We check `want`, which is ours.
 * - The last three rows came from the CLI (its #52 round 2: the "!" of an
 *   image link isn't the code's punctuation); #147 mirrored that fix.
 * - The `profile` rows name the CLI's `kitten` engine, whose profile is
 *   every rule. The app removed Kitten (#235); its full set is VITS
 *   Marmalade's default now, so those rows run on VITS.
 * - The non-English row ("non-English utterances skip code too") names the
 *   CLI's `kokoro` engine. The app removed Kokoro (#209), so here it runs on
 *   a VITS voice in another language (Chaowen; French on Kitten until
 *   #235), which narrows to the same structural rules Kokoro did
 *   ([EngineProfiles.forUtterance]).
 *
 * The fixture stays verbatim either way.
 *
 * `org.json` needs Robolectric (the plain-JVM stub returns empty objects).
 */
@RunWith(RobolectricTestRunner::class)
class CodeRuleParityTest {

    private val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })

    private data class Row(val index: Int, val test: String, val run: String, val engine: String?, val input: String, val want: String)

    private val rows: List<Row> by lazy {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("preprocessing/code-rule.json")) {
            "missing test resource preprocessing/code-rule.json"
        }
        val cases = JSONObject(stream.use { it.readBytes().toString(Charsets.UTF_8) }).getJSONArray("cases")
        (0 until cases.length()).map { i ->
            val o = cases.getJSONObject(i)
            Row(i, o.getString("test"), o.getString("run"), o.optString("engine").ifEmpty { null }, o.getString("input"), o.getString("want"))
        }
    }

    /** The fixture's engine names, as our engine ids. */
    private fun engineId(name: String?) = when (name) {
        "kitten" -> VitsVoiceCatalog.ENGINE
        else -> error("unknown fixture engine $name")
    }

    private fun run(row: Row): String = when (row.run) {
        "profile" -> preprocessor.apply(row.input, EngineProfiles.defaultsFor(engineId(row.engine)))
        // The fixture's non-English row is French text on the CLI's Kokoro;
        // here a non-English VITS voice reads it (see the class comment).
        "nonEnglish" -> {
            val engine = VitsVoiceCatalog.ENGINE
            val rules = EngineProfiles.forUtterance(
                engine, VitsVoiceCatalog.DEFAULT_VOICE_ID, EngineProfiles.defaultsFor(engine), null,
            )
            preprocessor.apply(row.input, rules)
        }
        else -> preprocessor.apply(row.input, row.run.split("+").toSet())
    }

    @Test
    fun `every CLI fixture row gives the same output here`() {
        assertTrue("fixture table loaded", rows.size >= 90)
        val failures = rows.mapNotNull { row ->
            val got = run(row)
            if (got == row.want) null else "[${row.index}] ${row.test}\n  input: ${row.input}\n  want:  ${row.want}\n  got:   $got"
        }
        assertEquals("rows that differ:\n" + failures.joinToString("\n"), 0, failures.size)
    }
}
