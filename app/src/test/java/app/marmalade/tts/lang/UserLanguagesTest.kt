package app.marmalade.tts.lang

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The user's languages: section 1 of the shared rule with STT (#155), and the list's edits. */
class UserLanguagesTest {

    private fun locales(vararg tags: String) = tags.map(Locale::forLanguageTag)

    private fun codes(signals: LanguageSignals, choices: LanguageChoices = LanguageChoices()) =
        UserLanguages.of(signals, choices).map(UserLanguages::code)

    @Test
    fun `matching is on the primary language`() {
        assertEquals("de", UserLanguages.code(Locale.forLanguageTag("de-AT")))
        assertEquals("pt", UserLanguages.code("pt-BR"))
        assertEquals("en", UserLanguages.code(Locale.UK))
    }

    @Test
    fun `legacy codes are normalised`() {
        assertEquals("he", UserLanguages.code("iw"))
        assertEquals("id", UserLanguages.code("in"))
        assertEquals("yi", UserLanguages.code("ji"))
        @Suppress("DEPRECATION") // Android's own Locale still reports "iw" for Hebrew
        assertEquals("he", UserLanguages.code(Locale("iw", "IL")))
    }

    @Test
    fun `Cantonese is not Mandarin`() {
        for (tag in listOf("yue", "zh-HK", "zh-MO", "zh-Hant-HK")) assertEquals(tag, "yue", UserLanguages.code(tag))
        for (tag in listOf("zh", "zh-CN", "zh-TW", "zh-Hans-CN")) assertEquals(tag, "zh", UserLanguages.code(tag))
    }

    @Test
    fun `signals come in order - app language, the whole system list, keyboards, then added`() {
        val signals = LanguageSignals(app = locales("fr"), system = locales("en-US", "de-DE"), keyboards = locales("he-IL"))
        val rows = UserLanguages.rows(signals, LanguageChoices(added = listOf("ja")))
        assertEquals(listOf("fr", "en", "de", "he", "ja"), rows.map { it.code })
        assertEquals(setOf(LanguageSource.PHONE), rows[0].sources)
        assertEquals(setOf(LanguageSource.KEYBOARD), rows[3].sources)
        assertEquals(setOf(LanguageSource.ADDED), rows[4].sources)
        assertTrue(rows.all { it.ticked })
    }

    @Test
    fun `a language from several signals is one row with every source, at its first place`() {
        val signals = LanguageSignals(system = locales("en-US", "de-AT"), keyboards = locales("en-GB", "de-DE"))
        val rows = UserLanguages.rows(signals, LanguageChoices(added = listOf("de")))
        assertEquals(listOf("en", "de"), rows.map { it.code })
        assertEquals("the first signal's region is kept", Locale.forLanguageTag("de-AT"), rows[1].locale)
        assertEquals(setOf(LanguageSource.PHONE, LanguageSource.KEYBOARD, LanguageSource.ADDED), rows[1].sources)
    }

    @Test
    fun `an empty result means English`() {
        assertEquals(listOf(Locale.ENGLISH), UserLanguages.of(LanguageSignals(), LanguageChoices()))
        val everythingUnticked = LanguageChoices(unticked = setOf("de"))
        assertEquals(listOf(Locale.ENGLISH), UserLanguages.of(LanguageSignals(system = locales("de")), everythingUnticked))
    }

    @Test
    fun `a phone language can be unticked (Max's Q3) and stays listed`() {
        assertTrue(UserLanguages.PHONE_LANGUAGES_CAN_BE_UNTICKED)
        val signals = LanguageSignals(system = locales("en-US", "de-DE"))
        val choices = UserLanguages.setTicked(LanguageChoices(), "de", ticked = false)
        assertEquals(listOf("en"), codes(signals, choices))
        val de = UserLanguages.rows(signals, choices).single { it.code == "de" }
        assertFalse(de.ticked)
        assertFalse("a phone language has no remove button", de.removable)
        assertEquals(listOf("en", "de"), codes(signals, UserLanguages.setTicked(choices, "de", ticked = true)))
    }

    @Test
    fun `an added language can be removed, and adding it again ticks it`() {
        val signals = LanguageSignals(system = locales("en-US"))
        var choices = UserLanguages.add(LanguageChoices(), "de")
        assertEquals(listOf("en", "de"), codes(signals, choices))
        assertTrue(UserLanguages.rows(signals, choices).single { it.code == "de" }.removable)

        choices = UserLanguages.setTicked(choices, "de", ticked = false)
        assertEquals(listOf("en"), codes(signals, choices))
        assertEquals("unticked, not gone", listOf("en", "de"), UserLanguages.rows(signals, choices).map { it.code })

        assertEquals(listOf("en", "de"), codes(signals, UserLanguages.add(choices, "de")))
        choices = UserLanguages.remove(choices, "de")
        assertEquals(LanguageChoices(), choices)
        assertEquals(listOf("en"), UserLanguages.rows(signals, choices).map { it.code })
    }

    @Test
    fun `adding the same language twice keeps one entry`() {
        val choices = UserLanguages.add(UserLanguages.add(LanguageChoices(), "de"), "de")
        assertEquals(listOf("de"), choices.added)
    }

    @Test
    fun `a keyboard with no language, like FUTO, adds nothing`() {
        val futo = LanguageSignals(system = locales("en-US"), keyboards = listOf(Locale.ROOT))
        assertEquals(listOf("en"), codes(futo))
        assertEquals(setOf(LanguageSource.PHONE), UserLanguages.rows(futo, LanguageChoices()).single().sources)
    }

    // -- the tick box of the combined screen (design C2) ---------------------

    @Test
    fun `ticking a language that isn't listed adds it, ticked`() {
        val signals = LanguageSignals(system = locales("en-US"))
        val choices = UserLanguages.tick(signals, LanguageChoices(), "de", ticked = true)
        assertEquals(listOf("de"), choices.added)
        assertEquals(listOf("en", "de"), codes(signals, choices))
    }

    @Test
    fun `unticking a language the user added removes it`() {
        val signals = LanguageSignals(system = locales("en-US"))
        val added = UserLanguages.tick(signals, LanguageChoices(), "de", ticked = true)
        val choices = UserLanguages.tick(signals, added, "de", ticked = false)
        assertEquals(LanguageChoices(), choices)
        assertEquals(listOf("en"), UserLanguages.rows(signals, choices).map { it.code })
    }

    @Test
    fun `unticking a phone language keeps it listed, unticked`() {
        val signals = LanguageSignals(system = locales("en-US", "ja-JP"))
        val choices = UserLanguages.tick(signals, LanguageChoices(), "ja", ticked = false)
        assertEquals(setOf("ja"), choices.unticked)
        assertEquals(listOf("en", "ja"), UserLanguages.rows(signals, choices).map { it.code })
        assertEquals(listOf("en", "ja"), codes(signals, UserLanguages.tick(signals, choices, "ja", ticked = true)))
    }

    @Test
    fun `a language the user added that the phone also lists is unticked, not removed`() {
        val signals = LanguageSignals(system = locales("en-US"), keyboards = locales("de-DE"))
        val both = LanguageChoices(added = listOf("de"))
        assertFalse(UserLanguages.rows(signals, both).single { it.code == "de" }.removable)
        val choices = UserLanguages.tick(signals, both, "de", ticked = false)
        assertEquals(listOf("en"), codes(signals, choices))
        assertTrue("still listed", UserLanguages.rows(signals, choices).any { it.code == "de" })
    }

    @Test
    fun `unticking a language that isn't listed changes nothing`() {
        val signals = LanguageSignals(system = locales("en-US"))
        assertEquals(LanguageChoices(), UserLanguages.tick(signals, LanguageChoices(), "fr", ticked = false))
    }

    @Test
    fun `the last ticked language can't be unticked`() {
        val signals = LanguageSignals(system = locales("en-US", "ja-JP"))
        val choices = UserLanguages.tick(signals, LanguageChoices(), "ja", ticked = false)
        val en = UserLanguages.rows(signals, choices).single { it.code == "en" }
        assertTrue(en.onlyTicked)
        assertFalse(en.canUntick)
        assertEquals("tick() ignores it", choices, UserLanguages.tick(signals, choices, "en", ticked = false))
    }

    @Test
    fun `a second ticked language makes both untickable again`() {
        val signals = LanguageSignals(system = locales("en-US", "ja-JP"))
        val one = UserLanguages.tick(signals, LanguageChoices(), "ja", ticked = false)
        val both = UserLanguages.tick(signals, one, "ja", ticked = true)
        assertTrue(UserLanguages.rows(signals, both).all { it.ticked && it.canUntick && !it.onlyTicked })
        assertEquals(listOf("ja"), codes(signals, UserLanguages.tick(signals, both, "en", ticked = false)))
    }

    @Test
    fun `an added language that is the only ticked one isn't removed`() {
        val signals = LanguageSignals(system = locales("en-US"))
        val added = UserLanguages.tick(signals, LanguageChoices(), "de", ticked = true)
        val choices = UserLanguages.tick(signals, added, "en", ticked = false)
        assertEquals(listOf("de"), codes(signals, choices))
        val de = UserLanguages.rows(signals, choices).single { it.code == "de" }
        assertFalse(de.canUntick)
        assertEquals(choices, UserLanguages.tick(signals, choices, "de", ticked = false))
        assertEquals(listOf("de"), UserLanguages.tick(signals, choices, "de", ticked = false).added)
    }
}
