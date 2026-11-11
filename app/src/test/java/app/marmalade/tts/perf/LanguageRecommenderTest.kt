package app.marmalade.tts.perf

import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.KokoroGermanVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PreferredEngine
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Recommendations by the user's languages first, then phone speed (#99). */
class LanguageRecommenderTest {

    private val kitten = KittenDirectVoiceCatalog.ENGINE
    private val kokoro = KokoroDirectVoiceCatalog.ENGINE
    private val kokoroDe = KokoroGermanVoiceCatalog.ENGINE
    private val pocket = PocketVoiceCatalog.ENGINE
    private val pocketDe = PocketLanguages.GERMAN.engine
    private val pocketPt = PocketLanguages.PORTUGUESE.engine
    private val pocketHi = PocketLanguages.HINDI.engine
    private val pocketJa = PocketLanguages.JAPANESE.engine

    private val fdroid = EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid")
    private val play = EngineCatalog.visibleTo(showDeveloper = false, flavor = "play")

    /** A phone twice as fast as the reference Pixel 6a. */
    private val fastPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF / 2, 20.0)

    /** A phone three times as slow as the reference: nothing but Kitten keeps up. */
    private val slowPhone = DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF * 3, 3.4)

    /** #99 decision 1 flipped: every language prefers its own Pocket. */
    private val pocketFirst = PocketLanguages.PREFERRED_ENGINE.mapValues { PreferredEngine.POCKET }

    private fun recommend(
        tags: String,
        probe: DeviceProbe?,
        offered: List<EngineDescriptor> = fdroid,
        preferred: Map<String, PreferredEngine> = PocketLanguages.PREFERRED_ENGINE,
        guesses: Boolean = true,
    ) = LanguageRecommender.recommend(tags.split(",").map(Locale::forLanguageTag), probe, offered, preferred, guesses)

    private fun LocaleRecommendation.byLanguage() = picks.associate { it.language.toLanguageTag() to it.engine }

    @Test
    fun `German and English on a fast phone get Kokoro German and Pocket`() {
        // Decision 1 is open: Kokoro German, as before Pocket had languages.
        val today = recommend("de-DE,en-US", fastPhone)
        assertEquals(mapOf("de-DE" to kokoroDe, "en-US" to pocket), today.byLanguage())
        assertEquals(EngineFit.RECOMMENDED, today.fitOf(kokoroDe))
        assertEquals(EngineFit.FINE, today.fitOf(pocketDe))
    }

    @Test
    fun `flipped to Pocket, German and English on a fast phone get each language's Pocket`() {
        val r = recommend("de-DE,en-US", fastPhone, preferred = pocketFirst)
        assertEquals(mapOf("de-DE" to pocketDe, "en-US" to pocket), r.byLanguage())
        assertEquals(listOf(pocketDe, pocket), r.engines)
        assertTrue(r.picks.all { it.native })
        assertTrue("two languages: the pills name them", r.namesLanguages)
        assertFalse(r.mayBeSlow(pocketDe))
        assertEquals(EngineFit.RECOMMENDED, r.fitOf(pocketDe))
        assertEquals(EngineFit.FINE, r.fitOf(kokoroDe))
    }

    @Test
    fun `German and English on a slow phone get Pocket German, warned, and Kitten`() {
        // Nothing German keeps up; the faster of Pocket German and Kokoro
        // German still beats Kitten, which can't speak German at all. Speed
        // decides here, so the flip doesn't matter.
        assertEquals(
            recommend("de-DE,en-US", slowPhone).byLanguage(),
            recommend("de-DE,en-US", slowPhone, preferred = pocketFirst).byLanguage(),
        )
        val r = recommend("de-DE,en-US", slowPhone)
        assertEquals(mapOf("de-DE" to pocketDe, "en-US" to kitten), r.byLanguage())
        assertTrue(r.mayBeSlow(pocketDe))
        assertEquals(EngineFit.RECOMMENDED, r.fitOf(pocketDe))
        assertEquals(EngineFit.MAY_BE_SLOW, r.fitOf(kokoroDe))
        assertEquals(EngineFit.MAY_BE_SLOW, r.fitOf(pocket))
        assertFalse(r.mayBeSlow(kitten))
    }

    @Test
    fun `Brazilian Portuguese gets Kokoro's Portuguese voices, or Pocket Portuguese when flipped`() {
        for (probe in listOf(fastPhone, null)) {
            val r = recommend("pt-BR", probe)
            assertEquals(listOf(kokoro), r.engines)
            assertFalse("one language: the plain pill", r.namesLanguages)
        }
        // Too slow for both: the faster one.
        assertEquals(listOf(pocketPt), recommend("pt-BR", slowPhone).engines)
        for (probe in listOf(fastPhone, slowPhone, null)) {
            assertEquals(listOf(pocketPt), recommend("pt-BR", probe, preferred = pocketFirst).engines)
        }
    }

    @Test
    fun `Dutch, which no Kokoro speaks, gets Pocket Dutch either way`() {
        val pocketNl = PocketLanguages.DUTCH.engine
        assertEquals(listOf(pocketNl), recommend("nl-NL", fastPhone).engines)
        assertEquals(listOf(pocketNl), recommend("nl-NL", fastPhone, preferred = pocketFirst).engines)
    }

    @Test
    fun `Japanese gets its own Pocket ahead of Kokoro, even on a slow phone`() {
        // #172: no PREFERRED_ENGINE row, so Japanese prefers its Pocket.
        assertEquals(listOf(pocketJa), recommend("ja-JP", fastPhone).engines)
        val slow = recommend("ja-JP", slowPhone)
        assertEquals(listOf(pocketJa), slow.engines)
        assertTrue(slow.mayBeSlow(pocketJa))
    }

    @Test
    fun `Hindi and English get Pocket Hindi plus the phone's English pick`() {
        assertEquals(mapOf("hi-IN" to pocketHi, "en-US" to pocket), recommend("hi-IN,en-US", fastPhone).byLanguage())
        assertEquals(mapOf("hi-IN" to pocketHi, "en-US" to kitten), recommend("hi-IN,en-US", slowPhone).byLanguage())
    }

    @Test
    fun `a language nothing speaks falls back to the English pick and says so`() {
        // Kokoro reads Bulgarian with an accent: the accented tier is never
        // recommended (Max, 2026-09-20).
        assertTrue("bg" in EngineCatalog.byName(kokoro)!!.partialLanguageCodes)
        val r = recommend("bg-BG", fastPhone)
        assertEquals(listOf(pocket), r.engines)
        assertFalse(r.picks.single().native)
        assertEquals(listOf(Locale.forLanguageTag("bg-BG")), r.unspoken)
        assertEquals(emptyList<Locale>(), r.languagesOf(pocket))
        assertEquals(listOf(kitten), recommend("bg-BG", slowPhone).engines)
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
        assertEquals(listOf(kokoroDe), r.engines)
        assertEquals(setOf(kokoroDe, pocketDe), r.listed)
        assertEquals(listOf(Locale.forLanguageTag("bg-BG")), r.unspoken)
        assertFalse(r.fallback)
    }

    @Test
    fun `Cantonese isn't Mandarin, Taiwan's Mandarin is`() {
        for (tags in listOf("zh-HK", "zh-Hant-HK", "yue")) {
            assertFalse(tags, recommend(tags, fastPhone).picks.single().native)
        }
        // Mandarin's pick is VITS, whose install for zh fetches chaowen (#173).
        assertEquals(listOf("vits-marmalade-v1"), recommend("zh-TW", fastPhone).engines)
        assertEquals("zh", recommend("zh-CN", fastPhone).installLanguageOf("vits-marmalade-v1"))
    }

    @Test
    fun `German with neither German engine offered is never routed to accented Kokoro`() {
        val r = recommend("de-DE", fastPhone, fdroid.filter { it.name != pocketDe && it.name != kokoroDe })
        assertEquals(listOf(pocket), r.engines)
        assertFalse(r.picks.single().native)
    }

    @Test
    fun `English alone keeps the speed-only verdict exactly`() {
        for (probe in listOf(fastPhone, slowPhone, DeviceProbe(EngineRecommender.ANCHOR_PROBE_RTF, 10.11))) {
            val speed = EngineRecommender.recommend(probe, fdroid.map { it.name })!!
            val r = recommend("en-US", probe)
            assertEquals(listOf(speed.recommended), r.engines)
            for ((engine, fit) in speed.fits) assertEquals(engine, fit, r.fitOf(engine))
        }
    }

    @Test
    fun `with no probe signal, each language's best native engine and the static English pick`() {
        val noSignal = DeviceProbe(null, null)
        assertEquals(listOf(kokoroDe, kitten), recommend("de-DE,en-US", noSignal).engines)
        assertEquals(listOf(kokoroDe, kitten), recommend("de-DE,en-US", null).engines)
        assertEquals(listOf(pocketDe, kitten), recommend("de-DE,en-US", null, preferred = pocketFirst).engines)
        assertFalse(recommend("ja-JP", null).mayBeSlow(kokoro))
    }

    @Test
    fun `with guesses off a probe changes nothing but the static picks stand`() {
        // #145: what ships (SpeedGuess.ENABLED false). Languages decide alone.
        for (probe in listOf(fastPhone, slowPhone)) {
            val r = recommend("de-DE,en-US,ja-JP", probe, guesses = false)
            assertEquals(recommend("de-DE,en-US,ja-JP", null).picks, r.picks)
            assertEquals(listOf(kokoroDe, kitten, pocketJa), r.engines)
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
        assertEquals(listOf(kokoro), r.engines)
        assertEquals(listOf("fr-FR", "it-IT"), r.languagesOf(kokoro).map { it.toLanguageTag() })
        assertTrue(r.namesLanguages)
    }

    @Test
    fun `an engine installs for the first language it is recommended for (#173)`() {
        val vits = "vits-marmalade-v1"
        val r = LocaleRecommendation(
            picks = listOf(
                LanguagePick(Locale.forLanguageTag("en-US"), kitten, native = true),
                LanguagePick(Locale.forLanguageTag("zh-CN"), vits, native = true),
            ),
            speed = null,
        )
        assertEquals("zh", r.installLanguageOf(vits))
        assertEquals("en", r.installLanguageOf(kitten))
        assertEquals(null, r.installLanguageOf(kokoro))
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
        val (first, more) = r.split(names, { it }, kept = { it == kitten || it == kokoro })
        assertEquals(listOf(kokoroDe, pocket, kitten, kokoro, pocketDe, vits), first)
        assertEquals("every other engine behind Show more (Max, 2026-11-07)", names - first.toSet(), more)
        val flipped = recommend("de-DE,en-US", fastPhone, preferred = pocketFirst)
        assertEquals(listOf(pocketDe, pocket, kitten, kokoro, kokoroDe, vits), flipped.split(names, { it }, kept = { it == kitten || it == kokoro }).first)
        // English alone on a slow phone: Kitten is both the pick and installed.
        val (slowFirst, _) = recommend("en-US", slowPhone).split(names, { it }, kept = { it == kitten })
        assertEquals(listOf(kitten, pocket, vits), slowFirst)
    }

    /** Kokoro's English and Spanish voices retired (#171): neither language lists it, on any phone or flavour. */
    @Test
    fun `English and Spanish are never Kokoro's`() {
        for (offered in listOf(fdroid, play, EngineCatalog.visibleTo(showDeveloper = true, flavor = "fdroid"))) {
            for (probe in listOf(fastPhone, slowPhone, null)) {
                for (tags in listOf("en-US", "en-GB", "es-ES")) {
                    val r = recommend(tags, probe, offered)
                    assertFalse("$tags $probe", kokoro in r.engines)
                    assertFalse("$tags $probe", kokoro in r.listed)
                }
            }
        }
    }
}
