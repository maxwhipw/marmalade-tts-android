package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.engine.pocket.PocketLanguageText
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Keeps `androidTest/assets/text-rules.tsv` equal to what the rules make of its
 * inputs on the JVM, so `TextRulesInstrumentedTest` can compare a real Android
 * regex engine with it (#455). Robolectric for `android.icu`'s number words.
 *
 * When a rule changes on purpose this fails and writes the new file to
 * `app/build/outputs/text-rules.tsv`: read the difference, then copy it over
 * the old one. To add an input, add a line with the engine and the input.
 */
@RunWith(RobolectricTestRunner::class)
class TextRulesGoldenTest {

    @Test
    fun `the list the phone is checked against is the JVM's output`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val golden = File("src/androidTest/assets/text-rules.tsv").readLines().filter { it.isNotEmpty() }
            val now = golden.map { line ->
                val (engine, input) = line.split('\t')
                "$engine\t$input\t${escape(spoken(engine, unescape(input)))}"
            }
            val changed = golden.zip(now).filter { it.first != it.second }
            if (changed.isNotEmpty()) {
                File("build/outputs").mkdirs()
                File("build/outputs/text-rules.tsv").writeText(now.joinToString("\n", postfix = "\n"))
            }
            assertEquals("see app/build/outputs/text-rules.tsv\n" + changed.joinToString("\n") { "${it.first}\n  now ${it.second}" }, 0, changed.size)
        } finally {
            Locale.setDefault(before)
        }
    }

    /** `\b`, `\w`, `\s` and `\d` mean something else on the phone; [RegexClasses] has what to write instead. */
    @Test
    fun `no text rule uses a class the phone reads differently`() {
        val files = File("src/main/java/app/marmalade/tts").let { root ->
            File(root, "preprocessing").listFiles().orEmpty().toList() + File(root, "reader").listFiles().orEmpty()
        }
        assertTrue(files.size > 15)
        val hits = files.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                val code = line.trim()
                val comment = code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")
                if (!comment && ENGINE_CLASS.containsMatchIn(code.replace("[\\\\s\\\\S]", ""))) "${file.name}:${i + 1}: $code" else null
            }
        }
        assertTrue(hits.joinToString("\n"), hits.isEmpty())
    }

    // The same three functions as in TextRulesInstrumentedTest: the two test source sets share no code.

    private fun spoken(engine: String, text: String): String {
        val prepared = Preprocessor().prepare(text, EngineProfiles.defaultsFor(engine), engine, "").text
        val language = PocketLanguages.byEngine(engine)?.code ?: return prepared
        return PocketLanguageText.prepare(prepared, language, emptyMap())
    }

    private fun escape(s: String) = s.replace("\n", "\\n")

    private fun unescape(s: String) = s.replace("\\n", "\n")

    private companion object {
        val ENGINE_CLASS = Regex("""\\[bwsdBWSD]""")
    }
}
