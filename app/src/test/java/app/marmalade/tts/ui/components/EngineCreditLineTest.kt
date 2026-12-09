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
// #301 (Max 2026-12-05): each Pocket engine shows its credit plus a voice count
// computed from the catalog, in place of its tagline and description; q21
// (Max 2026-12-07, #371): "Text to speech engine by Kyutai with 10 voices" on
// the card, "Pocket TTS, a text to speech engine by Kyutai with 10 voices"
// elsewhere. #376 (Max 2026-12-08): German credits Marmalade's fine-tune in
// the Japanese pattern.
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

    private fun credit(engine: String): EngineIntro.Credit = EngineCatalog.byName(engine)!!.intro as EngineIntro.Credit

    @Test
    fun `the count is however many voices the engine offers, 1, 4 or 12`() {
        for (n in listOf(1, 4, 12)) assertEquals(n, EngineVoiceCount.of(english, "fdroid", keys(n)))
        val res = R.plurals.engine_pocket_line
        assertEquals("Pocket TTS, a text to speech engine by Kyutai with 1 voice", creditLine(resources, res, 1))
        assertEquals("Pocket TTS, a text to speech engine by Kyutai with 4 voices", creditLine(resources, res, 4))
        assertEquals("Pocket TTS, a text to speech engine by Kyutai with 12 voices", creditLine(resources, res, 12))
        val card = R.plurals.engine_pocket_card_line
        assertEquals("Text to speech engine by Kyutai with 1 voice", creditLine(resources, card, 1))
        assertEquals("Text to speech engine by Kyutai with 4 voices", creditLine(resources, card, 4))
        assertEquals("Text to speech engine by Kyutai with 12 voices", creditLine(resources, card, 12))
        val german = "by Kyutai, fine-tuned for German by Marmalade, with"
        assertEquals("Text to speech engine $german 1 voice", creditLine(resources, R.plurals.engine_pocket_de_card_line, 1))
        assertEquals("Text to speech engine $german 12 voices", creditLine(resources, R.plurals.engine_pocket_de_card_line, 12))
        assertEquals("Pocket TTS, a text to speech engine $german 1 voice", creditLine(resources, R.plurals.engine_pocket_de_line, 1))
        assertEquals("Pocket TTS, a text to speech engine $german 12 voices", creditLine(resources, R.plurals.engine_pocket_de_line, 12))
        val fineTune = "by Kyutai, fine-tuned for Japanese by takuma104 and Marmalade, with"
        assertEquals("Text to speech engine $fineTune 1 voice", creditLine(resources, R.plurals.engine_pocket_ja_card_line, 1))
        assertEquals("Text to speech engine $fineTune 12 voices", creditLine(resources, R.plurals.engine_pocket_ja_card_line, 12))
        assertEquals("Pocket TTS, a text to speech engine $fineTune 1 voice", creditLine(resources, R.plurals.engine_pocket_ja_line, 1))
        assertEquals("Pocket TTS, a text to speech engine $fineTune 12 voices", creditLine(resources, R.plurals.engine_pocket_ja_line, 12))
    }

    @Test
    fun `each engine's count is its voice list, the same in both flavours`() {
        // The lists themselves (2.0.0: en 10, de 1, fr 4, es 5, pt 1, it 1, nl 4, ja 4) are ClearedVoicesTest's to pin.
        for (flavor in flavors) for (engine in pocketEngines) {
            val count = EngineVoiceCount.of(EngineCatalog.byName(engine)!!, flavor)
            assertEquals("$engine $flavor", SharedVoices.forEngine(engine).size, count)
            assertEquals("$engine $flavor", PocketLanguages.byEngine(engine)?.voices?.size ?: PocketVoiceCatalog.voices.size, count)
            assertTrue("$engine $flavor", count >= 1)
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
        val kyutai = EngineIntro.Credit(R.plurals.engine_pocket_card_line, R.plurals.engine_pocket_line)
        assertEquals(kyutai, credit(PocketVoiceCatalog.ENGINE))
        assertEquals(kyutai, credit(SmallPocket.ENGINE))
        assertEquals(EngineIntro.Credit(R.plurals.engine_pocket_de_card_line, R.plurals.engine_pocket_de_line), credit(PocketLanguages.GERMAN.engine))
        assertEquals(EngineIntro.Credit(R.plurals.engine_pocket_ja_card_line, R.plurals.engine_pocket_ja_line), credit(PocketLanguages.JAPANESE.engine))
        for (language in listOf(PocketLanguages.FRENCH, PocketLanguages.SPANISH, PocketLanguages.PORTUGUESE, PocketLanguages.ITALIAN, PocketLanguages.DUTCH)) {
            assertEquals(language.code, kyutai, credit(language.engine))
        }
        for (engine in pocketEngines) {
            val line = creditLine(resources, credit(engine).fullRes, 4)
            assertTrue(line, line.startsWith("Pocket TTS, a text to speech engine by Kyutai"))
            // The old card taglines ("The most expressive, characterful English voices.", "Expressive voices,
            // trained on this language.") and descriptions all claimed expressiveness or a language.
            assertFalse(line, line.contains("xpressive") || line.contains("only"))
        }
        // Only hidden Hindi and VITS keep a pitch.
        val pitched = EngineCatalog.all.filter { it.intro is EngineIntro.Pitch }.map { it.name }.toSet()
        assertEquals(setOf(PocketLanguages.HINDI.engine, "vits-marmalade-v1"), pitched)
    }

    @Test
    fun `the card says what it is and who made it with the count, the dialogs add the family name (q21, #371)`() {
        // Max's exact texts, 2026-12-07.
        assertEquals("Text to speech engine by Kyutai with 10 voices", creditLine(resources, R.plurals.engine_pocket_card_line, 10))
        assertEquals(
            "Text to speech engine by Kyutai, fine-tuned for German by Marmalade, with 1 voice",
            creditLine(resources, R.plurals.engine_pocket_de_card_line, 1),
        )
        assertEquals(
            "Text to speech engine by Kyutai, fine-tuned for Japanese by takuma104 and Marmalade, with 4 voices",
            creditLine(resources, R.plurals.engine_pocket_ja_card_line, 4),
        )
        assertEquals("Pocket TTS, a text to speech engine by Kyutai with 10 voices", creditLine(resources, R.plurals.engine_pocket_line, 10))
        // #376 (Max 2026-12-08).
        assertEquals(
            "Pocket TTS, a text to speech engine by Kyutai, fine-tuned for German by Marmalade, with 1 voice",
            creditLine(resources, R.plurals.engine_pocket_de_line, 1),
        )
        assertEquals(
            "Pocket TTS, a text to speech engine by Kyutai, fine-tuned for Japanese by takuma104 and Marmalade, with 4 voices",
            creditLine(resources, R.plurals.engine_pocket_ja_line, 4),
        )
    }

    @Test
    @Config(qualifiers = "fr")
    fun `French counts one voice as singular`() {
        assertEquals("Moteur de synthèse vocale par Kyutai avec 1 voix", creditLine(resources, R.plurals.engine_pocket_card_line, 1))
        assertEquals("Pocket TTS, un moteur de synthèse vocale par Kyutai avec 12 voix", creditLine(resources, R.plurals.engine_pocket_line, 12))
    }

    @Test
    @Config(qualifiers = "es")
    fun `Spanish agrees in number`() {
        assertEquals("Motor de síntesis de voz de Kyutai con 1 voz", creditLine(resources, R.plurals.engine_pocket_card_line, 1))
        assertEquals("Pocket TTS, un motor de síntesis de voz de Kyutai con 4 voces", creditLine(resources, R.plurals.engine_pocket_line, 4))
        assertEquals("Motor de síntesis de voz de Kyutai, ajustado para alemán por Marmalade, con 12 voces", creditLine(resources, R.plurals.engine_pocket_de_card_line, 12))
    }

    @Test
    @Config(qualifiers = "ja")
    fun `Japanese has one form`() {
        assertEquals("Kyutai 製のテキスト読み上げエンジン、1 ボイス搭載", creditLine(resources, R.plurals.engine_pocket_card_line, 1))
        assertEquals("Pocket TTS：Kyutai 製のテキスト読み上げエンジン、12 ボイス搭載", creditLine(resources, R.plurals.engine_pocket_line, 12))
        assertEquals(
            "Kyutai 製のテキスト読み上げエンジン（takuma104 と Marmalade が日本語向けにファインチューニング）、4 ボイス搭載",
            creditLine(resources, R.plurals.engine_pocket_ja_card_line, 4),
        )
    }

    @Test
    fun `every locale has its own lines, with no middle dot for a screen reader to name`() {
        // A word only that locale's lines have, so a locale that fell back to English fails.
        val words = mapOf(
            "en" to "with", "es" to "con", "fr" to "avec", "hi" to "साथ", "it" to "con",
            "ja" to "ボイス", "pt-rBR" to "com", "zh-rCN" to "语音",
        )
        // q21 (#371): every line says what Pocket TTS is, in the app's own word for a text to speech engine.
        val engineWords = mapOf(
            "en" to "text to speech engine", "es" to "síntesis de voz", "fr" to "synthèse vocale", "hi" to "टेक्स्ट-टू-स्पीच इंजन",
            "it" to "sintesi vocale", "ja" to "テキスト読み上げエンジン", "pt-rBR" to "texto em fala", "zh-rCN" to "文字转语音引擎",
        )
        val germanWords = mapOf(
            "en" to "German", "es" to "alemán", "fr" to "allemand", "hi" to "जर्मन", "it" to "tedesco",
            "ja" to "ドイツ語", "pt-rBR" to "alemão", "zh-rCN" to "德语",
        )
        val all = listOf(
            R.plurals.engine_pocket_card_line, R.plurals.engine_pocket_line,
            R.plurals.engine_pocket_de_card_line, R.plurals.engine_pocket_de_line,
            R.plurals.engine_pocket_ja_card_line, R.plurals.engine_pocket_ja_line,
        )
        for ((locale, word) in words) {
            RuntimeEnvironment.setQualifiers(locale)
            for (res in all) for (n in listOf(1, 4, 12)) {
                val line = creditLine(resources, res, n)
                assertTrue("$locale: $line", line.contains(word) && line.contains("$n") && line.contains("Kyutai"))
                assertTrue("$locale: $line", line.contains(engineWords.getValue(locale), ignoreCase = true))
                assertFalse("$locale: $line", line.contains("·"))
            }
            // The card leaves the family name to the line above it; the full line has it.
            for (res in listOf(R.plurals.engine_pocket_card_line, R.plurals.engine_pocket_de_card_line, R.plurals.engine_pocket_ja_card_line)) {
                assertFalse("$locale", creditLine(resources, res, 4).contains("Pocket TTS"))
            }
            for (res in listOf(R.plurals.engine_pocket_line, R.plurals.engine_pocket_de_line, R.plurals.engine_pocket_ja_line)) {
                assertTrue("$locale", creditLine(resources, res, 4).contains("Pocket TTS"))
            }
            for (res in listOf(R.plurals.engine_pocket_ja_card_line, R.plurals.engine_pocket_ja_line)) {
                assertTrue("$locale", creditLine(resources, res, 4).contains("takuma104"))
            }
            // German credits Marmalade alone (#376), naming German in that locale's own word.
            for (res in listOf(R.plurals.engine_pocket_de_card_line, R.plurals.engine_pocket_de_line)) {
                val line = creditLine(resources, res, 4)
                assertTrue("$locale: $line", line.contains("Marmalade") && line.contains(germanWords.getValue(locale)))
                assertFalse("$locale: $line", line.contains("takuma104"))
            }
        }
        RuntimeEnvironment.setQualifiers("en")
    }
}
