package app.marmalade.tts.perf

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Recommendations by the user's languages first, then phone speed (#99). */
class LanguageRecommenderTest {

    private val pocket = PocketVoiceCatalog.ENGINE
    private val pocketDe = PocketLanguages.GERMAN.engine
    private val pocketFr = PocketLanguages.FRENCH.engine
    private val pocketIt = PocketLanguages.ITALIAN.engine
    private val pocketPt = PocketLanguages.PORTUGUESE.engine
    private val pocketHi = PocketLanguages.HINDI.engine
    private val pocketJa = PocketLanguages.JAPANESE.engine

    private val fdroid = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid")
    private val play = EngineCatalog.visibleTo(showDeveloper = false, flavor = "play")

    /** A phone twice as fast as the reference Pixel 6a. */
    private val fastPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF / 2, 20.0)

    /** A phone three times as slow as the reference: no Pocket keeps up (only Kitten did, until #235). */
    private val slowPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF * 3, 3.4)

    private fun recommend(
        tags: String,
        probe: DeviceProbe?,
        offered: List<EngineDescriptor> = fdroid,
        guesses: Boolean = true,
    ) = LanguageRecommender.recommend(tags.split(",").map(Locale::forLanguageTag), probe, offered, guesses)

    private fun LocaleRecommendation.byLanguage() = picks.associate { it.language.toLanguageTag() to it.engine }

    @Test
    fun `German and English on a fast phone get each language's Pocket`() {
        val r = recommend("de-DE,en-US", fastPhone)
        assertEquals(mapOf("de-DE" to pocketDe, "en-US" to pocket), r.byLanguage())
        assertEquals(listOf(pocketDe, pocket), r.engines)
        assertTrue(r.picks.all { it.native })
        assertTrue("two languages: the pills name them", r.namesLanguages)
        assertFalse(r.mayBeSlow(pocketDe))
        assertEquals(EngineFit.RECOMMENDED, r.fitOf(pocketDe))
    }

    @Test
    fun `German and English on a slow phone get each language's Pocket, both warned`() {
        // Nothing keeps up, but an engine that speaks the language beats none:
        // Pocket German for German, and English Pocket, the one English engine
        // since #235 (Kitten took English here until then).
        val r = recommend("de-DE,en-US", slowPhone)
        assertEquals(mapOf("de-DE" to pocketDe, "en-US" to pocket), r.byLanguage())
        assertTrue(r.mayBeSlow(pocketDe))
        assertTrue(r.mayBeSlow(pocket))
        assertEquals(EngineFit.RECOMMENDED, r.fitOf(pocketDe))
        assertEquals(EngineFit.RECOMMENDED, r.fitOf(pocket))
    }

    @Test
    fun `Brazilian Portuguese gets Pocket Portuguese on any phone`() {
        for (probe in listOf(fastPhone, slowPhone, null)) {
            val r = recommend("pt-BR", probe)
            assertEquals(listOf(pocketPt), r.engines)
            assertFalse("one language: the plain pill", r.namesLanguages)
        }
    }

    @Test
    fun `Dutch gets Pocket Dutch`() {
        val pocketNl = PocketLanguages.DUTCH.engine
        assertEquals(listOf(pocketNl), recommend("nl-NL", fastPhone).engines)
    }

    @Test
    fun `Japanese gets its own Pocket, even on a slow phone`() {
        // #172.
        assertEquals(listOf(pocketJa), recommend("ja-JP", fastPhone).engines)
        val slow = recommend("ja-JP", slowPhone)
        assertEquals(listOf(pocketJa), slow.engines)
        assertTrue(slow.mayBeSlow(pocketJa))
    }

    @Test
    fun `Hindi and English get the phone's English pick only, while Hindi is hidden (#264)`() {
        // Was Pocket Hindi plus English; Hindi is offered nowhere for now, so nothing is recommended for it.
        assertEquals(mapOf("en-US" to pocket), recommend("hi-IN,en-US", fastPhone).byLanguage())
        assertEquals(mapOf("en-US" to pocket), recommend("hi-IN,en-US", slowPhone).byLanguage())
        assertTrue(fdroid.none { it.name == pocketHi })
    }

    @Test
    fun `a language nothing speaks falls back to the English pick and says so`() {
        // No engine speaks Bulgarian natively (an opted-in Kitten alias read
        // it accented until #235); the accented tier is never recommended
        // (Max, 2026-09-20).
        val r = recommend("bg-BG", fastPhone)
        assertEquals(listOf(pocket), r.engines)
        assertFalse(r.picks.single().native)
        assertEquals(listOf(Locale.forLanguageTag("bg-BG")), r.unspoken)
        assertEquals(emptyList<Locale>(), r.languagesOf(pocket))
        assertEquals(listOf(pocket), recommend("bg-BG", slowPhone).engines)
    }

    @Test
    fun `an unspoken language beside English gets no pick of its own and no fallback`() {
        val r = recommend("bg-BG,en-GB", fastPhone)
        assertEquals(listOf(pocket), r.engines)
        assertEquals(listOf("en-GB"), r.picks.map { it.language.toLanguageTag() })
        assertEquals(listOf(Locale.forLanguageTag("en-GB")), r.languagesOf(pocket))
        assertFalse("only one language is served", r.namesLanguages)
        assertEquals(listOf(Locale.forLanguageTag("bg-BG")), r.unspoken)
        assertFalse("English is served, so this isn't the fallback", r.fallback)
    }

    @Test
    fun `an unspoken language beside German lists no English engine`() {
        // #155: the English engines stand in only when nothing speaks any of
        // the user's languages.
        val r = recommend("de-DE,bg-BG", null)
        assertEquals(listOf(pocketDe), r.engines)
        assertEquals(setOf(pocketDe), r.listed)
        assertEquals(listOf(Locale.forLanguageTag("bg-BG")), r.unspoken)
        assertFalse(r.fallback)
    }

    @Test
    fun `Cantonese isn't Mandarin, Taiwan's Mandarin is`() {
        for (tags in listOf("zh-HK", "zh-Hant-HK", "yue")) {
            assertFalse(tags, recommend(tags, fastPhone).picks.single().native)
        }
        // Mandarin's pick was VITS, whose install for zh fetches chaowen (#173); with Chinese hidden (#264)
        // nothing speaks it, so the English pick, not native.
        assertEquals(listOf(pocket), recommend("zh-TW", fastPhone).engines)
        assertFalse(recommend("zh-CN", fastPhone).picks.single().native)
    }

    @Test
    fun `German without Pocket German offered is never routed to an accented engine`() {
        val r = recommend("de-DE", fastPhone, fdroid.filter { it.name != pocketDe })
        assertEquals(listOf(pocket), r.engines)
        assertFalse(r.picks.single().native)
    }

    @Test
    fun `English alone keeps the speed-only verdict`() {
        for (probe in listOf(fastPhone, slowPhone, DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF, 10.11))) {
            val speed = EngineRecommender.recommend(probe, fdroid.map { it.name })!!
            val r = recommend("en-US", probe)
            assertEquals(listOf(speed.recommended), r.engines)
            for ((engine, fit) in speed.fits) {
                if (engine == speed.recommended) {
                    // The pick reads Recommended here; a slow phone's English
                    // Pocket (MAY_BE_SLOW to the speed verdict since #235)
                    // carries the warning through mayBeSlow instead.
                    assertEquals(engine, EngineFit.RECOMMENDED, r.fitOf(engine))
                    assertEquals(engine, fit == EngineFit.MAY_BE_SLOW, r.mayBeSlow(engine))
                } else {
                    assertEquals(engine, fit, r.fitOf(engine))
                }
            }
        }
    }

    @Test
    fun `with no probe signal, each language's best native engine and the static English pick`() {
        val noSignal = DeviceProbe(null, null)
        assertEquals(listOf(pocketDe, pocket), recommend("de-DE,en-US", noSignal).engines)
        assertEquals(listOf(pocketDe, pocket), recommend("de-DE,en-US", null).engines)
        assertFalse(recommend("ja-JP", null).mayBeSlow(pocketJa))
    }

    @Test
    fun `with guesses off a probe changes nothing but the static picks stand`() {
        // #145: what ships (SpeedGuess.ENABLED false). Languages decide alone.
        for (probe in listOf(fastPhone, slowPhone)) {
            val r = recommend("de-DE,en-US,ja-JP", probe, guesses = false)
            assertEquals(recommend("de-DE,en-US,ja-JP", null).picks, r.picks)
            assertEquals(listOf(pocketDe, pocket, pocketJa), r.engines)
            assertEquals(null, r.speed)
            assertFalse(r.mayBeSlow(pocketJa))
            assertFalse(r.mayBeSlow(pocket))
            for (d in fdroid) assertTrue(d.name, r.fitOf(d.name) != EngineFit.MAY_BE_SLOW)
        }
        assertEquals(SpeedGuess.ENABLED, recommend("en-US", slowPhone, guesses = SpeedGuess.ENABLED).speed != null)
    }

    @Test
    fun `languages are de-duplicated, and so are engines serving several of them`() {
        val regions = recommend("de-DE,de-AT,en-US", fastPhone)
        assertEquals(listOf("de-DE", "en-US"), regions.picks.map { it.language.toLanguageTag() })

        val r = recommend("fr-FR,it-IT", fastPhone)
        assertEquals(listOf(pocketFr, pocketIt), r.engines)
        assertTrue(r.namesLanguages)

        // One engine serving two of them is listed once.
        val shared = LocaleRecommendation(
            picks = listOf(
                LanguagePick(Locale.forLanguageTag("fr-FR"), pocketFr, native = true),
                LanguagePick(Locale.forLanguageTag("it-IT"), pocketFr, native = true),
            ),
            speed = null,
        )
        assertEquals(listOf(pocketFr), shared.engines)
        assertEquals(listOf("fr-FR", "it-IT"), shared.languagesOf(pocketFr).map { it.toLanguageTag() })
    }

    @Test
    fun `an engine installs for the first language it is recommended for (#173)`() {
        val vits = "vits-marmalade-v1"
        val r = LocaleRecommendation(
            picks = listOf(
                LanguagePick(Locale.forLanguageTag("en-US"), pocket, native = true),
                LanguagePick(Locale.forLanguageTag("zh-CN"), vits, native = true),
            ),
            speed = null,
        )
        assertEquals("zh", r.installLanguageOf(vits))
        assertEquals("en", r.installLanguageOf(pocket))
        assertEquals(null, r.installLanguageOf(pocketDe))
        // Cantonese stays apart from Mandarin.
        val hk = LocaleRecommendation(listOf(LanguagePick(Locale.forLanguageTag("zh-HK"), vits, native = true)), null)
        assertEquals("yue", hk.installLanguageOf(vits))
    }

    @Test
    fun `both flavors recommend the same engines`() {
        for (tags in listOf("de-DE,en-US", "fr-FR", "nl-NL", "ja-JP", "en-US")) {
            for (probe in listOf(fastPhone, slowPhone)) {
                assertEquals(tags, recommend(tags, probe, fdroid).engines, recommend(tags, probe, play).engines)
            }
        }
    }

    @Test
    fun `the recommended engines lead, then the user's own, then the rest for their languages, then Show more`() {
        val names = fdroid.map { it.name }
        val vits = app.marmalade.tts.install.VoicePackCatalog.VITS_MARMALADE_ENGINE
        val r = recommend("de-DE,en-US", fastPhone)
        // The user's own (installed or active) in catalog order. Each of these
        // languages has one engine since #235 (Kitten and VITS's Jenny also
        // spoke English until then), so no third group of the same language.
        val (first, more) = r.split(names, { it }, kept = { it == vits || it == pocketFr })
        // VITS isn't offered while Chinese is hidden (#264), so even kept it isn't listed.
        assertEquals(listOf(pocketDe, pocket, pocketFr), first)
        assertEquals("every other engine behind Show more (Max, 2026-11-07)", names - first.toSet(), more)
        // English alone on a slow phone: English Pocket is both the pick and installed, and listed once.
        val (slowFirst, _) = recommend("en-US", slowPhone).split(names, { it }, kept = { it == pocket })
        assertEquals(listOf(pocket), slowFirst)
    }
}
