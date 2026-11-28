package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.FirstVoice
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.service.MarmaladeTtsService
import app.marmalade.tts.ui.screen.LanguagesViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #264 (Max, 2026-11-27): Hindi and Chinese are offered nowhere in 1.4.0, developer mode and both
 * flavours included, each behind one line of [HiddenLanguages.CODES].
 */
class HiddenLanguagesTest {

    private val hindi = PocketLanguages.HINDI.engine
    private val vits = VitsVoiceCatalog.ENGINE
    private val chaowen = VoicePackCatalog.ZH_CHAOWEN_MEDIUM
    private val chaowenVoice = VitsVoiceCatalog.voiceId(chaowen.id)
    private val rasa = PocketLanguages.HINDI.voiceId("rasa_female")
    private val flavors = listOf("play", "fdroid")

    @Test
    fun `Hindi and Chinese are hidden, nothing else`() {
        assertEquals(setOf("hi", "zh"), HiddenLanguages.CODES)
        assertTrue(HiddenLanguages.hidesEngine(hindi))
        assertTrue(HiddenLanguages.hidesPack(chaowen.id))
        assertTrue(HiddenLanguages.hidesVoice(rasa))
        assertTrue(HiddenLanguages.hidesVoice(chaowenVoice))
        assertFalse(HiddenLanguages.hidesEngine(PocketLanguages.JAPANESE.engine))
        assertFalse(HiddenLanguages.hidesEngine(vits))
        assertFalse(HiddenLanguages.hidesPack(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id))
        assertFalse(HiddenLanguages.hidesVoice(PocketVoiceCatalog.voiceId("kathleen")))
        // A retired id isn't hidden: it is a Kokoro voice, retired.
        assertFalse(HiddenLanguages.hidesVoice(RetiredKokoro.voiceId("hf_alpha")))
    }

    @Test
    fun `no engine list shows Pocket Hindi, developer mode and both flavours included`() {
        for (flavor in flavors) for (developer in listOf(false, true)) {
            assertTrue("$flavor $developer", EngineCatalog.visibleTo(developer, flavor).none { it.name == hindi })
        }
        // Still resolvable, so an alias on it doesn't break.
        assertEquals(hindi, EngineCatalog.byName(hindi)?.name)
    }

    @Test
    fun `with Chaowen hidden VITS is listed only in F-Droid developer mode, and Play still has no developer toggle`() {
        val descriptor = EngineCatalog.byName(vits)!!
        // Not developer-only: that would also take it out of system TTS routing and warm-up.
        assertFalse(descriptor.developerOnly)
        assertFalse(descriptor.fdroidOnly)
        assertEquals(emptyList<String>(), descriptor.languageCodes)
        assertTrue(EngineCatalog.visibleTo(showDeveloper = false, flavor = "fdroid").none { it.name == vits })
        assertTrue(EngineCatalog.visibleTo(showDeveloper = true, flavor = "play").none { it.name == vits })
        assertTrue(EngineCatalog.visibleTo(showDeveloper = true, flavor = "fdroid").any { it.name == vits })
        assertFalse(EngineCatalog.developerModeRevealsAnything("play"))
        // The card's own Install fetches a pack a developer may see, never Chaowen.
        assertEquals(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id, descriptor.defaultPackId)
    }

    @Test
    fun `no pack list shows Chaowen, and Chinese has no preferred pack`() {
        assertEquals(emptyList<Any>(), VoicePackCatalog.releasedForEngine(vits))
        assertFalse(chaowen in VoicePackCatalog.listedForEngine(vits))
        assertTrue(chaowen in VoicePackCatalog.forEngine(vits)) // kept in the catalog
        assertNull(VoicePackCatalog.packFor(vits, "zh"))
        assertEquals(emptyMap<String, String>(), VoicePackCatalog.PREFERRED_PACK)
    }

    private fun row(id: String, engine: String, language: String) =
        VoiceMeta(id = id, engine = engine, displayName = id, languageCode = language, sampleRate = 24_000, gender = null, sortOrder = 0)

    @Test
    fun `a hidden language's voice is never pickable, even on disk in developer mode`() {
        val voices = listOf(row(rasa, hindi, "hi-IN"), row(chaowenVoice, vits, "zh-CN"))
        val assets = InstalledVoiceAssets(
            engines = setOf(hindi, vits),
            packs = setOf(chaowen.id),
            pocketLanguageVoices = mapOf(hindi to setOf("rasa_female")),
        )
        for (flavor in flavors) for (developer in listOf(false, true)) {
            assertEquals("$flavor $developer", emptyList<VoiceMeta>(), voices.pickableVoices(assets, developer, flavor))
        }
    }

    @Test
    fun `system TTS advertises no hidden language's voice, even on disk`() {
        val advertised = MarmaladeTtsService.advertisableVoices(
            listOf(row(rasa, hindi, "hi-IN"), row(chaowenVoice, vits, "zh-CN")),
            isEngineInstalled = { true },
            installedPocketVoices = { listOf("rasa_female") },
            installedVitsPacks = { listOf(chaowen.id) },
        )
        assertEquals(emptyList<VoiceMeta>(), advertised)
    }

    @Test
    fun `no audition sample, licence entry or addable language for them`() {
        assertTrue(VoiceSampleSet.voices.none { HiddenLanguages.hidesVoice(it.id) })
        val keys = LicenseCatalog.components.map { it.key }
        for (key in listOf("vits-chaowen", "hifi-tts", "pinyin-zh", "pocket-hi-weights", "pocket-hi-voices")) {
            assertFalse(key, key in keys)
        }
        assertTrue(LicenseCatalog.components.none { it.language in HiddenLanguages.CODES })
        val offered = LanguagesViewModel.offeredCodes()
        assertFalse("hi" in offered)
        assertFalse("zh" in offered)
        assertTrue("ja" in offered)
    }

    @Test
    fun `a Hindi phone's first voice is English Pocket, and Pocket Hindi on disk isn't a first voice`() {
        assertEquals(PocketVoiceCatalog.ENGINE, FirstVoice.engineFor("hi-IN").name)
        assertEquals(PocketLanguages.JAPANESE.engine, FirstVoice.engineFor("ja").name)
        assertTrue(FirstVoice.needed { it == hindi })
        assertFalse(FirstVoice.needed { it == PocketVoiceCatalog.ENGINE })
    }
}
