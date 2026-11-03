package app.marmalade.tts

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release builds strip only `Log.d`/`Log.v` (proguard-rules.pro), so info,
 * warn and error lines reach logcat and every bug-report zip. None of them may
 * carry the text being spoken (#117, SEC-2; SECURITY.md "Log hygiene"). A
 * source scan, narrow on purpose: it catches the shapes that leaked before,
 * a `text="…"` field in a log summary and a log line interpolating a
 * variable that holds user text. Lengths and counts are fine.
 */
class ReleaseLogHygieneTest {

    private val sources: List<File> =
        File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()

    private fun offenders(pattern: Regex, lineFilter: (String) -> Boolean = { true }): List<String> =
        sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (lineFilter(line) && pattern.containsMatchIn(line)) "${file.name}:${i + 1}: ${line.trim()}" else null
            }
        }

    @Test
    fun noLogSummaryCarriesATextField() {
        val hits = offenders(Regex("""text=\\"\$"""))
        assertTrue("user text in a log summary:\n${hits.joinToString("\n")}", hits.isEmpty())
    }

    @Test
    fun noReleaseLevelLogInterpolatesUserText() {
        val userText = Regex("""\$\{?(text|rawText|miniChunk|line|sentence|utterance|snippet)\b(?!\.length|\.size)""")
        val hits = offenders(userText) { Regex("""Log\.[iwe]\(""").containsMatchIn(it) }
        assertTrue("user text at info/warn/error:\n${hits.joinToString("\n")}", hits.isEmpty())
    }

    @Test
    fun scanSeesTheSources() {
        // Guards the scan itself: a wrong working directory would pass vacuously.
        assertTrue(sources.size > 100)
    }
}
