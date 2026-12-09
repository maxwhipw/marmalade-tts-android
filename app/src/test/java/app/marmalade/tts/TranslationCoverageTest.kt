package app.marmalade.tts

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Every user-visible string goes in all 8 locales (CLAUDE.md). The approved
 * notices and the alias card's lines stayed English-only for a while after
 * their wording settled (#376), so this fails as soon as a translatable string
 * in `values/` is missing from any locale, unless it is on [UNTRANSLATED]:
 * wording not shown in 2.0.0 or not yet signed off by Max. Translating one of
 * those means taking it off the list, which the stale-entry test enforces.
 */
class TranslationCoverageTest {

    private val locales = listOf("es", "fr", "hi", "it", "ja", "pt-rBR", "zh-rCN")

    /** A resource's name and its texts (one per plural item), from every XML file of one `values*` directory. */
    private fun resources(dir: String): Map<String, List<String>> {
        val files = File("src/main/res/$dir").listFiles { f -> f.extension == "xml" }.orEmpty()
        assertTrue(dir, files.isNotEmpty())
        val out = HashMap<String, List<String>>()
        for (file in files) {
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
            if (root.tagName != "resources") continue
            val children = root.childNodes
            for (i in 0 until children.length) {
                val e = children.item(i) as? Element ?: continue
                if (e.getAttribute("translatable") == "false") continue
                val texts = when (e.tagName) {
                    "string" -> listOf(e.textContent)
                    "plurals", "string-array" -> e.getElementsByTagName("item").let { items -> (0 until items.length).map { items.item(it).textContent } }
                    else -> continue
                }
                out[e.getAttribute("name")] = texts
            }
        }
        return out
    }

    private val english by lazy { resources("values") }
    private val translated by lazy { locales.associateWith { resources("values-$it") } }

    @Test
    fun `every translatable string is in every locale, but for the allowlist`() {
        val missing = locales.flatMap { locale ->
            (english.keys - translated.getValue(locale).keys - UNTRANSLATED).map { "values-$locale: $it" }
        }
        assertEquals("Translate these (or, if Max hasn't signed the wording off, allowlist them here)", emptyList<String>(), missing.sorted())
    }

    @Test
    fun `every allowlisted string still exists and is still untranslated`() {
        for (name in UNTRANSLATED) {
            assertTrue("$name is gone from values/: take it off the allowlist", name in english)
            assertTrue("$name is translated: take it off the allowlist", locales.any { name !in translated.getValue(it) })
        }
    }

    @Test
    fun `translations keep the English placeholders`() {
        val placeholder = Regex("""%(\d+\$)?[sdf]""")
        fun placeholders(texts: List<String>) = texts.flatMap { t -> placeholder.findAll(t).map { it.value } }.toSet()
        for (locale in locales) for ((name, texts) in translated.getValue(locale)) {
            val source = english[name] ?: continue
            assertEquals("values-$locale $name", placeholders(source), placeholders(texts))
        }
    }

    private companion object {
        /** English-only on purpose (#376); each group says why. */
        val UNTRANSLATED: Set<String> = setOf(
            // Draft notifications posted only after a later upgrade (FirstVoiceNotification.postIfNeeded), not in 2.0.0:
            // the first-voice offer and the Pocket notice.
            "first_voice_notification_offer",
            "pocket_notice_title",
            "pocket_notice_text",
            // The draft voice-change card (#170): not shown in 2.0.0 (VoiceChangeViewModel.SHOWN).
            "voice_change_title",
            "voice_change_body",
            "voice_change_body_engine",
            "voice_change_alias_line",
            "voice_change_alias_line_for_now",
            "voice_change_alias_line_for_now_pack",
            "voice_change_default_line",
            "voice_change_default_line_for_now",
            "voice_change_default_line_for_now_pack",
            "voice_change_download_needed",
            "voice_change_download_size",
            "voice_change_change",
            "voice_change_choose",
            "voice_change_choose_for",
            "voice_change_choose_for_default",
            "voice_change_ok",
            // Hidden Hindi's engine (#264, #172 draft): not shown until Hindi returns and Max signs the text off.
            "engine_pocket_hi_desc",
            "engine_pocket_hi_license",
        )
    }
}
