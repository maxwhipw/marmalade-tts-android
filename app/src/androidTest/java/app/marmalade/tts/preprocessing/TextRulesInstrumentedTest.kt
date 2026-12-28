package app.marmalade.tts.preprocessing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.engine.pocket.PocketLanguageText
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The text rules on a real Android regex engine (#455). It is ICU, and the JVM
 * the unit tests run on isn't: the same pattern can match differently. Reads
 * `androidTest/assets/text-rules.tsv` (engine, input, what the JVM makes of
 * it) and expects the same here. `TextRulesGoldenTest`, a unit test, keeps that
 * file equal to the JVM's output.
 *
 * How to run it: REPO-MAP.md, "Preprocessing".
 */
@RunWith(AndroidJUnit4::class)
class TextRulesInstrumentedTest {

    @Test
    fun theRulesReadAsOnTheJvm() {
        // The date rule asks the region.
        val before = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val lines = InstrumentationRegistry.getInstrumentation().context.assets.open("text-rules.tsv")
                .bufferedReader().readLines().filter { it.isNotEmpty() }
            val wrong = lines.mapNotNull { line ->
                val (engine, input, expected) = line.split('\t')
                val got = escape(spoken(engine, unescape(input)))
                if (got == expected) null else "$engine: $input\n  JVM     $expected\n  Android $got"
            }
            assertTrue("only ${lines.size} lines", lines.size > 300)
            assertEquals("${wrong.size} of ${lines.size} differ:\n${wrong.joinToString("\n")}", 0, wrong.size)
        } finally {
            Locale.setDefault(before)
        }
    }

    // The same three functions as in TextRulesGoldenTest: the two test source sets share no code.

    private fun spoken(engine: String, text: String): String {
        val prepared = Preprocessor().prepare(text, EngineProfiles.defaultsFor(engine), engine, "").text
        val language = PocketLanguages.byEngine(engine)?.code ?: return prepared
        return PocketLanguageText.prepare(prepared, language, emptyMap())
    }

    private fun escape(s: String) = s.replace("\n", "\\n")

    private fun unescape(s: String) = s.replace("\\n", "\n")
}
