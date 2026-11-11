package app.marmalade.tts.lang

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.perf.LanguageRecommender
import app.marmalade.tts.perf.LocaleRecommendation
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared rule's test table T1–T13 (#155; agent-wiki
 * `projects/marmalade-user-languages.md`, section 6): the inputs are the
 * STT app's too, the expected lists are this app's catalog. Each case runs
 * the whole path the Engines tab takes: signals → [UserLanguages.of] →
 * [LanguageRecommender.recommend] → [LocaleRecommendation.split], as
 * shipped (no speed guesses). "Not listed" in the spec's table is "behind
 * Show more" here: every engine stays reachable (Max, 2026-11-07).
 */
class SharedLanguageRuleTest {

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val kokoroDe = KokoroGermanVoiceCatalog.ENGINE
    private val pocket = PocketVoiceCatalog.ENGINE
    private val vits = VoicePackCatalog.VITS_MARMALADE_ENGINE

    /** The Engines tab's catalog in each mode (setup shows the ordinary one). */
    private val ordinary = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").map { it.name }
    private val developer = EngineCatalog.visibleTo(showDeveloper = true, flavor = "fdroid").map { it.name }

    /**
     * The engines English speakers get: Kitten recommended, then the catalog's
     * order. Never Kokoro: its English voices retired (#171).
     */
    private val englishList = listOf(kitten, pocket, vits)

    private class Listing(val recommendation: LocaleRecommendation, val shown: List<String>, val more: List<String>)

    private fun listing(
        app: List<String> = emptyList(),
        system: List<String>,
        keyboards: List<Locale> = emptyList(),
        installed: Set<String> = emptySet(),
        developerMode: Boolean = false,
    ): Listing {
        val signals = LanguageSignals(app.map(Locale::forLanguageTag), system.map(Locale::forLanguageTag), keyboards)
        val r = LanguageRecommender.recommend(
            UserLanguages.of(signals, LanguageChoices()),
            probe = null,
            offered = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid"),
            guesses = false,
        )
        val items = if (developerMode) developer else ordinary
        val (shown, more) = r.split(items, { it }, { it in installed })
        assertEquals("every engine is reachable, once", items.sorted(), (shown + more).sorted())
        return Listing(r, shown, more)
    }

    @Test
    fun `T1 English - English-capable engines, every other behind Show more`() {
        val t1 = listing(system = listOf("en-US"))
        assertEquals(englishList, t1.shown)
        assertEquals(ordinary - englishList.toSet(), t1.more)
        assertTrue(kokoro in t1.more)
        assertTrue(t1.recommendation.unspoken.isEmpty())
    }

    @Test
    fun `T2 German and English - their engines, French and Spanish behind Show more`() {
        val t2 = listing(system = listOf("de-DE", "en-US"))
        assertEquals(listOf(kokoroDe, kitten, pocket, PocketLanguages.GERMAN.engine, vits), t2.shown)
        assertTrue(t2.more.containsAll(listOf(PocketLanguages.FRENCH.engine, PocketLanguages.SPANISH.engine)))
    }

    @Test
    fun `T3 Brazilian Portuguese - Portuguese engines, the rest behind Show more`() {
        val t3 = listing(system = listOf("pt-BR"))
        assertEquals(listOf(kokoro, PocketLanguages.PORTUGUESE.engine), t3.shown)
        assertFalse(t3.recommendation.fallback)
    }

    @Test
    fun `T4 Japanese - its own Pocket first, then Kokoro`() {
        // #172: Pocket Japanese leads; Kokoro's Japanese voices are being retired (#171).
        assertEquals(listOf(PocketLanguages.JAPANESE.engine, kokoro), listing(system = listOf("ja-JP")).shown)
    }

    @Test
    fun `T5 Hindi and English - Pocket Hindi for Hindi plus the English engines`() {
        val t5 = listing(system = listOf("hi-IN", "en-US"))
        val pocketHi = PocketLanguages.HINDI.engine
        assertEquals(listOf(pocketHi, kitten, kokoro, pocket, vits), t5.shown)
        assertEquals(listOf(pocketHi, kitten), t5.recommendation.engines)
    }

    @Test
    fun `T6 Hong Kong Chinese is Cantonese - not Mandarin, so the English fallback`() {
        val t6 = listing(system = listOf("zh-HK"))
        assertTrue(t6.recommendation.fallback)
        assertEquals(listOf(Locale.forLanguageTag("zh-HK")), t6.recommendation.unspoken)
        assertEquals("the English engines stand in", englishList, t6.shown)
        assertEquals(emptyList<Locale>(), t6.recommendation.languagesOf(kokoro))
        // Mandarin, by contrast, gets the engine that speaks it: VITS
        // (chaowen, #173), since Kokoro's Mandarin retired (#171).
        assertEquals(listOf(vits), listing(system = listOf("zh-TW")).shown)
    }

    @Test
    fun `T7 a language nothing speaks - the English fallback, labelled`() {
        val t7 = listing(system = listOf("xh-ZA"))
        assertTrue("the screen says the list is English", t7.recommendation.fallback)
        assertEquals(listOf(Locale.forLanguageTag("xh-ZA")), t7.recommendation.unspoken)
        assertEquals(englishList, t7.shown)
    }

    @Test
    fun `T8 English with a Hebrew Gboard - English engines, Hebrew named as unspoken`() {
        val t8 = listing(system = listOf("en-US"), keyboards = listOf(Locale.forLanguageTag("he-IL")))
        assertEquals(englishList, t8.shown)
        assertEquals(listOf("he"), t8.recommendation.unspoken.map(UserLanguages::code))
        assertFalse("English is served", t8.recommendation.fallback)
    }

    @Test
    fun `T9 English with FUTO Keyboard, which reports no language - as T1`() {
        val t9 = listing(system = listOf("en-US"), keyboards = listOf(Locale.ROOT))
        assertEquals(englishList, t9.shown)
        assertTrue(t9.recommendation.unspoken.isEmpty())
    }

    @Test
    fun `T10 app language French on an English phone - French first, then English`() {
        val t10 = listing(app = listOf("fr"), system = listOf("en-US"))
        assertEquals(listOf("fr", "en"), t10.recommendation.picks.map { UserLanguages.code(it.language) })
        assertEquals(listOf(kokoro, kitten, pocket, PocketLanguages.FRENCH.engine, vits), t10.shown)
    }

    @Test
    fun `T11 iw is Hebrew`() {
        val t11 = listing(system = listOf("iw"))
        assertEquals(listOf("he"), t11.recommendation.unspoken.map(UserLanguages::code))
        assertEquals(listing(system = listOf("he")).shown, t11.shown)
        assertTrue(t11.recommendation.fallback)
    }

    @Test
    fun `T12 an installed engine whose language was removed stays listed`() {
        val pocketDe = PocketLanguages.GERMAN.engine
        val t12 = listing(system = listOf("en-US"), installed = setOf(pocketDe))
        assertEquals(listOf(kitten, pocketDe, pocket, vits), t12.shown)
        assertFalse(pocketDe in t12.more)
    }

    @Test
    fun `T13 developer mode adds the developer engines behind Show more`() {
        val t13 = listing(system = listOf("en-US"), developerMode = true)
        assertEquals(englishList, t13.shown)
        assertEquals(developer.toSet(), (t13.shown + t13.more).toSet())
        assertTrue(kokoroDe in t13.more)
        assertTrue(EngineCatalog.developerOnlyNames.all { it in t13.more })
    }
}
