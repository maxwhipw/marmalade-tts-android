package app.marmalade.tts.preprocessing

import app.marmalade.tts.R
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/**
 * The text-cleanup switch descriptions live in `strings_preprocessing.xml`
 * (#130A), so every locale sees its own language. Pins that each rule points
 * at its own `preprocessing_rule_<name>_desc` string and that all 8 locales
 * carry every one of them, with the same examples (one `→` per example).
 */
class PreprocessingRuleDescriptionsTest {

    private val locales = listOf("", "-es", "-fr", "-hi", "-it", "-ja", "-pt-rBR", "-zh-rCN")

    private fun key(rule: PreprocessingRule) = "preprocessing_rule_${rule.name}_desc"

    private fun strings(locale: String): Map<String, String> {
        val file = File("src/main/res/values$locale/strings_preprocessing.xml")
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            .documentElement.getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .associate { it.getAttribute("name") to it.textContent }
    }

    @Test
    fun everyRulePointsAtItsOwnDescription() {
        for (rule in PreprocessingRules.ALL) {
            val expected = R.string::class.java.getField(key(rule)).getInt(null)
            assertEquals(rule.name, expected, rule.descriptionRes)
        }
    }

    @Test
    fun everyLocaleDescribesExactlyTheRules() {
        val keys = PreprocessingRules.ALL.map(::key).toSet()
        for (locale in locales) {
            assertEquals("values$locale", keys, strings(locale).keys)
        }
    }

    @Test
    fun translationsKeepEveryExample() {
        val english = strings("")
        for (locale in locales.drop(1)) {
            val translated = strings(locale)
            for ((name, text) in english) {
                assertEquals(
                    "values$locale $name: one → per example, as in English",
                    text.count { it == '→' },
                    translated.getValue(name).count { it == '→' },
                )
            }
        }
    }
}
