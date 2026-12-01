package app.marmalade.tts.data

import app.marmalade.tts.data.cloud.CloudModel
import app.marmalade.tts.data.cloud.CloudProvider
import app.marmalade.tts.data.cloud.CloudProviderDirectory
import app.marmalade.tts.install.VoicePackCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// -----------------------------------------------------------------------------
// Covers the one-hierarchy resolution that the alias card, the editor's Voice
// row and the picker breadcrumb all read. Regression-guards the raw-id leak
// that prompted the redesign: a cloud alias used to render
// "cloud-api-v1 · venice:tts-elevenlabs-turbo-v2-5:Aria" because the display
// code assumed a 2-part voiceId.
// -----------------------------------------------------------------------------

private val VENICE = CloudProvider(
    id = "venice",
    displayName = "Venice",
    baseUrl = "https://api.venice.ai/api/v1",
    keyHint = "",
    discoverVoices = true,
    models = listOf(
        CloudModel("tts-elevenlabs-turbo-v2-5", "ElevenLabs Turbo v2.5", listOf("Aria"), 44_100),
        CloudModel("tts-kokoro", "Kokoro", listOf("af_heart"), 24_000),
    ),
)

private val DIRECTORY = CloudProviderDirectory { id -> VENICE.takeIf { id == "venice" } }

class VoicePathTest {

    private val resolver = VoicePathResolver(DIRECTORY)

    @Test
    fun `cloud voice resolves provider, model and voice separately`() {
        val path = resolver.resolve(
            CloudApiVoiceCatalog.voiceId("venice", "tts-elevenlabs-turbo-v2-5", "Aria"),
            CloudApiVoiceCatalog.ENGINE,
        )

        assertEquals("Venice", path.source)
        assertEquals("ElevenLabs Turbo v2.5", path.model)
        assertEquals("Aria", path.voice)
        assertTrue(path.isCloud)
        // Three levels, so the middle one carries information and is kept.
        assertEquals("Venice › ElevenLabs Turbo v2.5", path.collapsed)
        assertEquals("ElevenLabs Turbo v2.5 · Aria", path.summary)
    }

    @Test
    fun `on-device voice collapses the redundant model level`() {
        val path = resolver.resolve(
            PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            PocketVoiceCatalog.ENGINE,
        )

        assertFalse(path.isCloud)
        // The engine IS the model, so `collapsed` must not repeat it —
        // "Pocket TTS › Pocket TTS" would be the giveaway of a bad merge.
        assertEquals(path.source, path.model)
        assertEquals(path.model, path.collapsed)
    }

    @Test
    fun `Pocket's Jenny reads Jenny (Dioco), a VITS speaker its pack's name`() {
        // #64: Jenny's licence asks for "Jenny (Dioco)" where practical.
        val pocket = resolver.resolve(PocketVoiceCatalog.voiceId("jenny"), PocketVoiceCatalog.ENGINE)
        val vits = resolver.resolve(
            VitsVoiceCatalog.voiceId("${VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id}#0"),
            VitsVoiceCatalog.ENGINE,
        )
        // The VITS Jenny pack left with espeak (#235): a stored id shows its raw key.
        val retired = resolver.resolve(VitsVoiceCatalog.voiceId(VitsVoiceCatalog.JENNY_PACK_ID), VitsVoiceCatalog.ENGINE)

        assertEquals("Jenny (Dioco)", pocket.voice)
        assertEquals("Lada (Ukrainian)", vits.voice)
        assertEquals(VitsVoiceCatalog.JENNY_PACK_ID, retired.voice)
        // Every other Pocket voice is still its capitalized key.
        assertEquals("Alba", resolver.resolve(PocketVoiceCatalog.voiceId("alba"), PocketVoiceCatalog.ENGINE).voice)
    }

    @Test
    fun `pocket voice key renders capitalized`() {
        val path = resolver.resolve(
            PocketVoiceCatalog.voiceId("javert"),
            PocketVoiceCatalog.ENGINE,
        )

        assertEquals("Javert", path.voice)
    }

    @Test
    fun `an unknown cloud model degrades to its raw id rather than throwing`() {
        // An alias can outlive the model it points at — the user downgrades,
        // or the provider retires a model. A slightly ugly label beats a crash.
        val path = resolver.resolve(
            CloudApiVoiceCatalog.voiceId("venice", "tts-retired", "Ghost"),
            CloudApiVoiceCatalog.ENGINE,
        )

        assertEquals("Venice", path.source)
        assertEquals("tts-retired", path.model)
        assertEquals("Ghost", path.voice)
        assertTrue(path.isCloud)
    }

    @Test
    fun `an unknown provider degrades to its raw id`() {
        val path = resolver.resolve(
            CloudApiVoiceCatalog.voiceId("gone", "tts-x", "Voice"),
            CloudApiVoiceCatalog.ENGINE,
        )

        assertEquals("gone", path.source)
        assertTrue(path.isCloud)
    }

    @Test
    fun `legacy two-part cloud ids still resolve`() {
        // Ids seeded before the provider era (CATALOG_VERSION 25) are
        // `cloud-api-v1:<voice>`; parseVoiceId maps them onto venice/kokoro.
        val path = resolver.resolve("${CloudApiVoiceCatalog.ENGINE}:af_heart", CloudApiVoiceCatalog.ENGINE)

        assertEquals("Venice", path.source)
        assertEquals("Kokoro", path.model)
        assertEquals("af_heart", path.voice)
    }

    @Test
    fun `no raw voice id ever reaches a display string`() {
        // The specific bug this redesign fixed: every user-visible field must
        // be free of colons and the engine key.
        val path = resolver.resolve(
            CloudApiVoiceCatalog.voiceId("venice", "tts-kokoro", "af_heart"),
            CloudApiVoiceCatalog.ENGINE,
        )

        for (shown in listOf(path.source, path.model, path.voice, path.summary)) {
            assertFalse("'$shown' leaks the engine key", shown.contains(CloudApiVoiceCatalog.ENGINE))
            assertFalse("'$shown' leaks a raw id separator", shown.contains(":"))
        }
    }

    @Test
    fun `a screen-reader grace user's kept voices show their 1_3_4 names, not raw ids`() {
        // #278: Kitten, Kokoro and Kokoro German are in no EngineCatalog in
        // 1.4.0, so Speak and Aliases showed "kokoro-direct-v1_0 · Ff_siwis",
        // and TalkBack read it aloud to the very users the grace period is for.
        assertEquals("Kokoro · Siwis", resolver.resolve(ScreenReaderGrace.SIWIS, KokoroDirectVoiceCatalog.ENGINE).summary)
        assertEquals("Kitten TTS Nano · Rosie", resolver.resolve(KittenDirectVoiceCatalog.voiceId("Rosie"), KittenDirectVoiceCatalog.ENGINE).summary)
        assertEquals(
            "Kokoro German · Thorsten",
            resolver.resolve(KokoroGermanVoiceCatalog.DEFAULT_VOICE_ID, KokoroGermanVoiceCatalog.ENGINE).summary,
        )
        // The alias editor's Voice row shows the collapsed engine name.
        assertEquals("Kokoro", resolver.resolve(ScreenReaderGrace.SIWIS, KokoroDirectVoiceCatalog.ENGINE).collapsed)
        // Every voice a grace engine can keep: no engine key, no raw voice key.
        val graceVoices = KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices + KokoroGermanVoiceCatalog.voices
        for (voice in graceVoices) {
            val path = resolver.resolve(voice.id, voice.engine)
            for (shown in listOf(path.source, path.voice, path.summary, path.collapsed)) {
                assertFalse("'$shown' leaks the engine id", shown.contains(voice.engine))
                assertFalse("'$shown' leaks a raw id separator", shown.contains(":") || shown.contains("_"))
            }
        }
    }

    @Test
    fun `a voice of an engine this build doesn't know has no known name, so an empty alias names nothing (#299)`() {
        val unknown = resolver.resolve("piper-v1:en_US-amy-medium", "piper-v1")
        assertEquals("En_US-amy-medium", unknown.voice)
        assertFalse(unknown.nameKnown)
        assertFalse(resolver.resolve("${VitsVoiceCatalog.ENGINE}:gone-pack", VitsVoiceCatalog.ENGINE).nameKnown)
        // Retired and grace engines' voices still have their names.
        val siwis = resolver.resolve(RetiredKokoro.voiceId("ff_siwis"), RetiredKokoro.voiceId("ff_siwis").substringBefore(':'))
        assertEquals("Siwis", siwis.voice)
        assertTrue(siwis.nameKnown)
        assertTrue(resolver.resolve(RetiredKitten.voiceId("Bella"), RetiredKitten.ENGINE).nameKnown)
        assertTrue(resolver.resolve(PocketLanguages.FRENCH.voiceId("estelle"), PocketLanguages.FRENCH.engine).nameKnown)
    }
}
