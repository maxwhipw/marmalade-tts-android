package app.marmalade.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android's `java.util.regex` is ICU, which reads `[:` as the start of a
 * POSIX-style property name (`[:alpha:]`) that runs to the next `:]`. The
 * JVM doesn't, so a pattern like `[:：]…[0-9:]` passes every unit test and
 * throws `PatternSyntaxException` on the phone ("Incorrect Unicode
 * property"). ChineseNumbers' clock pattern crashed every Kokoro system-TTS
 * request that way on main (found by #163; the same class of bug as #22).
 * A source scan, since unit tests run on the JVM: no line building a Regex
 * may hold an unescaped `[:` followed later by an unescaped `:]`. Escape the
 * colon (`[\:：]`).
 */
class IcuRegexSyntaxTest {

    private val sources: List<File> =
        File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()

    @Test
    fun noPatternOpensAnIcuPropertyByAccident() {
        val hits = sources.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (opensIcuProperty(line)) "${file.name}:${i + 1}: ${line.trim()}" else null
            }
        }
        assertTrue("ICU reads these as [:property:] names:\n${hits.joinToString("\n")}", hits.isEmpty())
    }

    @Test
    fun scanCatchesTheShapeThatCrashed() {
        // Guards the scanner itself, so a passing scan means something.
        assertTrue(opensIcuProperty("""Regex(""${'"'}([0-9]{1,2})[:：]([0-9]{2})(?![0-9:])""${'"'})"""))
        assertEquals(false, opensIcuProperty("""Regex(""${'"'}([0-9]{1,2})[\:：]([0-9]{2})(?![0-9\:])""${'"'})"""))
        assertEquals(false, opensIcuProperty("""Regex("(?<=[:;])\\s+")"""))
        assertEquals(false, opensIcuProperty("""    // ICU reads "[:" … ":]" as a property name"""))
        assertTrue(sources.size > 100)
    }

    private fun opensIcuProperty(line: String): Boolean {
        val code = line.trim()
        if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return false
        val open = UNESCAPED_OPEN.find(line) ?: return false
        return UNESCAPED_CLOSE.find(line, open.range.last + 1) != null
    }

    private companion object {
        val UNESCAPED_OPEN = Regex("""(?<!\\)\[:""")
        val UNESCAPED_CLOSE = Regex("""(?<!\\):]""")
    }
}
