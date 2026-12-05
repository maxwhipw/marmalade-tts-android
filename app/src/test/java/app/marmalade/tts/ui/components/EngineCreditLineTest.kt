package app.marmalade.tts.ui.components

import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VoiceLibraryData
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineIntro
import app.marmalade.tts.install.EngineVoiceCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// -----------------------------------------------------------------------------
// #301 (Max 2026-12-05): each Pocket engine shows one credit line plus a voice
// count computed from the catalog, in place of its tagline and description.
// Robolectric for the merged resources and each locale's plural rules.
// -----------------------------------------------------------------------------

@RunWith(RobolectricTestRunner::class)
class EngineCreditLineTest {

    private val resources: Resources
        get() = ApplicationProvider.getApplicationContext<android.app.Application>().resources

    private val english = EngineCatalog.byName(PocketVoiceCatalog.ENGINE)!!
    private val flavors = listOf("play", "fdroid")

    /** The eight Pocket engines a 2.0.0 user can see. */
    private val pocketEngines = listOf(PocketVoiceCatalog.ENGINE) +
        listOf(
            PocketLanguages.GERMAN, PocketLanguages.FRENCH, PocketLanguages.SPANISH, PocketLanguages.PORTUGUESE,
            PocketLanguages.ITALIAN, PocketLanguages.DUTCH, PocketLanguages.JAPANESE,
        ).map { it.engine }

    private fun keys(n: Int): (String) -> Set<String> = { (1..n).mapTo(HashSet()) { "v$it" } }

    private fun credit(engine: String): Int = (EngineCatalog.byName(engine)!!.intro as EngineIntro.Credit).creditRes

    @Test
    fun `the count is however many voices the engine offers, 1, 4 or 12`() {
        for (n in listOf(1, 4, 12)) assertEquals(n, EngineVoiceCount.of(english, "fdroid", keys(n)))
        assertEquals("Pocket TTS by Kyutai · 1 voice", creditLine(resources, R.string.engine_pocket_credit, 1))
        assertEquals("Pocket TTS by Kyutai · 4 voices", creditLine(resources, R.string.engine_pocket_credit, 4))
        assertEquals("Pocket TTS by Kyutai · 12 voices", creditLine(resources, R.string.engine_pocket_credit, 12))
    }

    @Test
    fun `each engine's count is its voice list, the same in both flavours`() {
        val expected = mapOf(
            PocketVoiceCatalog.ENGINE to 10,
            PocketLanguages.GERMAN.engine to 1,
            PocketLanguages.FRENCH.engine to 4,
            PocketLanguages.SPANISH.engine to 5,
            PocketLanguages.PORTUGUESE.engine to 1,
            PocketLanguages.ITALIAN.engine to 1,
            PocketLanguages.DUTCH.engine to 4,
            PocketLanguages.JAPANESE.engine to 4,
        )
        assertEquals(pocketEngines.toSet(), expected.keys)
        for (flavor in flavors) for ((engine, n) in expected) {
            val descriptor = EngineCatalog.byName(engine)!!
            assertEquals("$engine $flavor", n, EngineVoiceCount.of(descriptor, flavor))
            assertEquals("$engine $flavor", SharedVoices.forEngine(engine).size, EngineVoiceCount.of(descriptor, flavor))
        }
    }

    @Test
    fun `Play offers no voice on an F-Droid-only engine, F-Droid counts its list`() {
        val small = EngineCatalog.byName(SmallPocket.ENGINE)!!
        assertTrue(small.fdroidOnly)
        assertEquals(0, EngineVoiceCount.of(small, "play"))
        assertEquals(SmallPocket.voices.size, EngineVoiceCount.of(small, "fdroid"))
        assertEquals(0, EngineVoiceCount.of(small, "play", keys(12)))
    }

    @Test
    fun `a withheld voice is not counted`() {
        // Siwis is a French library voice, withheld (#274): French counts its four cleared voices only.
        val siwis = SharedVoices.byKey("siwis")!!
        assertEquals("fr", siwis.language)
        assertTrue("siwis" in VoiceLibraryData.withheld)
        val french = PocketLanguages.FRENCH.engine
        val recordedInFrench = SharedVoices.all.filter { it.language == "fr" }
        assertTrue(recordedInFrench.size > EngineVoiceCount.of(EngineCatalog.byName(french)!!, "fdroid"))
        for (engine in pocketEngines) {
            val offered = SharedVoices.forEngine(engine).map { it.key }
            assertTrue(engine, offered.none { it in VoiceLibraryData.withheld })
            assertEquals(engine, offered.size, EngineVoiceCount.of(EngineCatalog.byName(engine)!!, "play"))
        }
    }

    @Test
    fun `a hidden language's engine offers none`() {
        assertEquals(0, EngineVoiceCount.of(EngineCatalog.byName(PocketLanguages.HINDI.engine)!!, "fdroid", keys(4)))
    }

    @Test
    fun `no Pocket engine shows a tagline or a description, only its credit`() {
        for (engine in pocketEngines + SmallPocket.ENGINE) {
            assertTrue(engine, EngineCatalog.byName(engine)!!.intro is EngineIntro.Credit)
        }
        assertEquals(R.string.engine_pocket_credit, credit(PocketVoiceCatalog.ENGINE))
        assertEquals(R.string.engine_pocket_de_credit, credit(PocketLanguages.GERMAN.engine))
        assertEquals(R.string.engine_pocket_ja_credit, credit(PocketLanguages.JAPANESE.engine))
        for (language in listOf(PocketLanguages.FRENCH, PocketLanguages.SPANISH, PocketLanguages.PORTUGUESE, PocketLanguages.ITALIAN, PocketLanguages.DUTCH)) {
            assertEquals(language.code, R.string.engine_pocket_credit, credit(language.engine))
        }
        for (engine in pocketEngines) {
            val line = resources.getString(credit(engine))
            assertTrue(line, line.startsWith("Pocket TTS by Kyutai"))
            // The old card taglines ("The most expressive, characterful English voices.", "Expressive voices,
            // trained on this language.") and descriptions all claimed expressiveness or a language.
            assertFalse(line, line.contains("xpressive") || line.contains("only"))
        }
        // Only hidden Hindi and VITS keep a pitch.
        val pitched = EngineCatalog.all.filter { it.intro is EngineIntro.Pitch }.map { it.name }.toSet()
        assertEquals(setOf(PocketLanguages.HINDI.engine, "vits-marmalade-v1"), pitched)
    }

    @Test
    fun `the signed-off English texts`() {
        assertEquals("Pocket TTS by Kyutai", resources.getString(R.string.engine_pocket_credit))
        assertEquals("Pocket TTS by Kyutai", resources.getString(R.string.engine_pocket_de_credit))
        assertEquals(
            "Pocket TTS by Kyutai, fine-tuned for Japanese by takuma104 and Marmalade",
            resources.getString(R.string.engine_pocket_ja_credit),
        )
    }

    @Test
    @Config(qualifiers = "fr")
    fun `French counts one voice as singular`() {
        assertEquals("Pocket TTS par Kyutai · 1 voix", creditLine(resources, R.string.engine_pocket_credit, 1))
        assertEquals("Pocket TTS par Kyutai · 12 voix", creditLine(resources, R.string.engine_pocket_credit, 12))
    }

    @Test
    @Config(qualifiers = "es")
    fun `Spanish agrees in number`() {
        assertEquals("Pocket TTS de Kyutai · 1 voz", creditLine(resources, R.string.engine_pocket_credit, 1))
        assertEquals("Pocket TTS de Kyutai · 4 voces", creditLine(resources, R.string.engine_pocket_credit, 4))
    }

    @Test
    @Config(qualifiers = "ja")
    fun `Japanese has one form`() {
        assertEquals("Kyutai の Pocket TTS · 1 ボイス", creditLine(resources, R.string.engine_pocket_credit, 1))
        assertEquals("Kyutai の Pocket TTS · 12 ボイス", creditLine(resources, R.string.engine_pocket_credit, 12))
    }

    @Test
    fun `a screen reader hears a comma, not the middle dot, in every locale`() {
        for (locale in listOf("en", "es", "fr", "hi", "it", "ja", "pt-rBR", "zh-rCN")) {
            RuntimeEnvironment.setQualifiers(locale)
            for (res in listOf(R.string.engine_pocket_credit, R.string.engine_pocket_de_credit, R.string.engine_pocket_ja_credit)) {
                for (n in listOf(1, 4, 12)) {
                    val line = creditLine(resources, res, n)
                    assertTrue("$locale: $line", line.contains(" · "))
                    val spoken = spokenCreditLine(line)
                    assertFalse("$locale: $spoken", spoken.contains("·"))
                    assertTrue("$locale: $spoken", spoken.contains("$n"))
                }
            }
        }
        RuntimeEnvironment.setQualifiers("en")
        assertEquals("Pocket TTS by Kyutai, 4 voices", spokenCreditLine(creditLine(resources, R.string.engine_pocket_credit, 4)))
    }
}
