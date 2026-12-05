package app.marmalade.tts.data

import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.install.VoicePackCatalog
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The one definition of an alias that can't speak (#294, [emptyVoiceOf]). */
class EmptyVoiceTest {

    private val files: File = Files.createTempDirectory("empty-voice").toFile()

    @After
    fun cleanUp() {
        files.deleteRecursively()
    }

    private val alba = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID
    private val english = PocketVoiceCatalog.ENGINE
    private val hfAlpha = RetiredKokoro.voiceId("hf_alpha")
    private val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
    private val bella = KittenDirectVoiceCatalog.voiceId("Bella")
    private val leo = KittenDirectVoiceCatalog.voiceId("Leo")

    /** A Pocket download that speaks every voice its engine offers (v35+: the projection is there). */
    private fun speakingPocket(engine: String) {
        File(files, "engines/$engine").apply { mkdirs(); File(this, PocketVoiceLatents.PROJECTION).writeText("x") }
    }

    private fun engineDir(engine: String) = File(files, "engines/$engine").mkdirs()

    @Test
    fun `a voice whose download speaks it is not empty`() {
        speakingPocket(english)
        assertNull(emptyVoiceOf(alba, files))
    }

    @Test
    fun `a voice whose engine isn't downloaded is empty, for want of that engine`() {
        assertEquals(EmptyVoice.NotDownloaded(english), emptyVoiceOf(alba, files))
    }

    @Test
    fun `a Pocket download too old to speak (no projection) is the same not-downloaded state`() {
        engineDir(english)
        assertEquals(EmptyVoice.NotDownloaded(english), emptyVoiceOf(alba, files))
    }

    @Test
    fun `a 1_3_x Kokoro Hindi or Mandarin voice is empty for its hidden language`() {
        speakingPocket(english)
        assertEquals(EmptyVoice.HiddenLanguage("hi"), emptyVoiceOf(hfAlpha, files))
        assertEquals(EmptyVoice.HiddenLanguage("zh"), emptyVoiceOf(RetiredKokoro.voiceId("zf_xiaobei"), files))
        // The hidden voices themselves, Rasa and Chaowen, even with Chaowen's pack on disk (a test build's).
        assertEquals(EmptyVoice.HiddenLanguage("hi"), emptyVoiceOf(PocketLanguages.HINDI.voiceId("rasa_female"), files))
        val chaowen = VoicePackCatalog.ZH_CHAOWEN_MEDIUM
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${chaowen.id}").mkdirs()
        assertEquals(EmptyVoice.HiddenLanguage("zh"), emptyVoiceOf("${VitsVoiceCatalog.ENGINE}:${chaowen.id}", files))
    }

    @Test
    fun `a voice the build doesn't have, with nothing replacing it, is empty with no voice`() {
        speakingPocket(english)
        assertEquals(EmptyVoice.NoVoice, emptyVoiceOf("$english:nobody", files))
        assertEquals(EmptyVoice.NoVoice, emptyVoiceOf("some-gone-engine:voice", files))
        assertEquals(EmptyVoice.NoVoice, emptyVoiceOf("not-an-id", files))
    }

    @Test
    fun `a retired voice is judged by its replacement`() {
        // Kitten's Leo retires to English Pocket: empty until Pocket is downloaded, then not.
        assertEquals(EmptyVoice.NotDownloaded(english), emptyVoiceOf(leo, files))
        speakingPocket(english)
        assertNull(emptyVoiceOf(leo, files))
    }

    @Test
    fun `a VITS voice needs its own pack`() {
        val pack = VoicePackCatalog.forEngine(VitsVoiceCatalog.ENGINE).firstOrNull { !HiddenLanguages.hidesPack(it.id) }
        // Every VITS pack is hidden in 2.0.0 (Chinese #264, Ukrainian #307); the next case covers that.
        org.junit.Assume.assumeTrue(pack != null)
        pack!!
        val voice = "${VitsVoiceCatalog.ENGINE}:${pack.voices.first().voiceKey}"
        engineDir(VitsVoiceCatalog.ENGINE)
        assertEquals(EmptyVoice.NotDownloaded(VitsVoiceCatalog.ENGINE, pack.id), emptyVoiceOf(voice, files))
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${pack.id}").mkdirs()
        assertNull(emptyVoiceOf(voice, files))
    }

    @Test
    fun `a voice of the held Ukrainian pack is a hidden language's, even downloaded`() {
        // #307: data-curator holds the whole pack, Lada included.
        val pack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        engineDir(VitsVoiceCatalog.ENGINE)
        File(files, "engines/${VitsVoiceCatalog.ENGINE}/packs/${pack.id}").mkdirs()
        for (voice in pack.voices) {
            assertEquals(EmptyVoice.HiddenLanguage("uk"), emptyVoiceOf(VitsVoiceCatalog.voiceId(voice.voiceKey), files))
        }
    }

    @Test
    fun `a cloud voice is never empty here`() {
        assertNull(emptyVoiceOf(CloudApiVoiceCatalog.voiceId("venice", "tts-kokoro", "af_sky"), files))
    }

    // ---- Screen-reader grace users (#266, #267): their aliases speak, so none is empty ----

    @Test
    fun `a grace user's Kokoro voices speak as Siwis, Hindi included, so they are not empty`() {
        engineDir(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(siwis))
        assertNull(emptyVoiceOf(siwis, files, siwisCleared = true))
        assertNull(emptyVoiceOf(hfAlpha, files, siwisCleared = true))
        assertNull(emptyVoiceOf(RetiredKokoro.voiceId("zf_xiaobei"), files, siwisCleared = true))
    }

    @Test
    fun `a grace user's kept Kitten voice is not empty, one they didn't keep follows its retirement`() {
        engineDir(KittenDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, setOf(bella))
        assertNull(emptyVoiceOf(bella, files))
        assertEquals(EmptyVoice.NotDownloaded(english), emptyVoiceOf(leo, files))
    }

    @Test
    fun `once the grace period is over a Kokoro Hindi voice is empty like everyone's`() {
        engineDir(KokoroDirectVoiceCatalog.ENGINE)
        ScreenReaderGrace.write(files, emptySet())
        assertEquals(EmptyVoice.HiddenLanguage("hi"), emptyVoiceOf(hfAlpha, files, siwisCleared = true))
    }
}
