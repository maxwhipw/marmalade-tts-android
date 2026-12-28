package app.marmalade.tts.service

import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.VoiceChoice
import app.marmalade.tts.playback.NoVoiceException
import app.marmalade.tts.playback.OneShotRequest
import app.marmalade.tts.playback.OneShotVoice
import app.marmalade.tts.playback.Origin
import app.marmalade.tts.playback.ResolveTarget
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Narrator's voice resolution — the routing rules MarmaladeSynthService
 * applied per request before C1, now once per session.
 */
class NarratorResolverTest {

    private val reverb = listOf<EffectBlock>(EffectBlock.Reverb(50f))
    private val pocket = PocketVoiceCatalog.ENGINE
    private val primary = alias("id-primary", pocket, PocketVoiceCatalog.voiceId("ramone"), speed = 1.3f, lang = "en-us")
    private val vits = VitsVoiceCatalog.ENGINE
    private val chaowen = VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
    private val zh = alias("id-zh", vits, chaowen, speed = 1.1f)
    private val aliases = mutableMapOf(primary.id to primary, zh.id to zh)
    private var primaryId: String? = primary.id
    private var shareChoice: VoiceChoice = VoiceChoice.Primary

    private val resolver = NarratorResolver(
        // TtsRouter.resolveAlias(id): the named alias, else the primary.
        aliasFor = { id -> id?.let { aliases[it] } ?: primaryId?.let { aliases[it] } },
        blocksFor = { effectId -> if (effectId == "fx-reverb") reverb else emptyList() },
        shareChoice = { shareChoice },
        rulesFor = { engine -> setOf("rules-of-$engine") },
    )

    @Test
    fun `an article in the primary alias takes its voice, effect, language and speed`() = runTest {
        val v = resolver.resolve(ResolveTarget.Article(VoiceChoice.Primary, "Hello."))

        assertEquals(pocket, v.engine)
        assertEquals(primary.voiceId, v.voiceId)
        assertEquals(reverb, v.effectBlocks)
        assertEquals("en-us", v.phonemizationLanguage)
        assertEquals(1.3f, v.aliasSpeed)
        assertEquals(setOf("rules-of-$pocket"), v.rules)
        assertFalse(v.cloud)
    }

    @Test
    fun `the whole text's language rides along for its segments`() = runTest {
        val seen = mutableListOf<Pair<String, String>>()
        val withLanguage = NarratorResolver(
            aliasFor = { primaryId?.let { aliases[it] } },
            blocksFor = { emptyList() },
            shareChoice = { shareChoice },
            rulesFor = { emptySet() },
            textLanguage = { text, voice -> seen += text to voice.voiceId; "fr" },
        )

        assertEquals("fr", withLanguage.resolve(ResolveTarget.Article(VoiceChoice.Primary, "Bonjour.")).textLanguage)
        assertEquals("fr", withLanguage.resolve(oneShot(OneShotVoice.Routed(VoiceChoice.Primary))).textLanguage)
        assertEquals(listOf("Bonjour." to primary.voiceId, "Hello." to primary.voiceId), seen)
    }

    /** #171, #209: an alias start-up hasn't moved off a retired voice yet speaks its replacement, on that engine. */
    @Test
    fun `a retired voice speaks its replacement on the replacement's engine`() = runTest {
        val kathleen = PocketVoiceCatalog.voiceId("kathleen")
        val retired = alias("id-retired", RetiredKokoro.ENGINE, RetiredKokoro.voiceId("af_bella"), speed = 1.3f)
        val live = NarratorResolver(
            aliasFor = { id -> id?.let { aliases[it] } ?: retired },
            blocksFor = { emptyList() },
            shareChoice = { shareChoice },
            rulesFor = { engine -> setOf("rules-of-$engine") },
            liveVoice = { id -> if (id == retired.voiceId) kathleen else id },
        )

        val v = live.resolve(ResolveTarget.Article(VoiceChoice.Primary, "Hello."))
        assertEquals(kathleen, v.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, v.engine)
        assertEquals(setOf("rules-of-${PocketVoiceCatalog.ENGINE}"), v.rules)
        assertEquals("the alias's speed rides along", 1.3f, v.aliasSpeed)
        // A voice that isn't retired is left alone.
        assertEquals(zh.voiceId, live.resolve(oneShot(OneShotVoice.Routed(VoiceChoice.Alias(zh.id, zh.voiceId, zh.engine, zh.speed)))).voiceId)
    }

    @Test
    fun `an article picked for another alias reads in that alias`() = runTest {
        val v = resolver.resolve(ResolveTarget.Article(VoiceChoice.Alias("id-zh", zh.voiceId, zh.engine, zh.speed), ""))

        assertEquals(zh.voiceId, v.voiceId)
        assertEquals(1.1f, v.aliasSpeed)
    }

    /** The reader's alias deleted before its first play: the primary reads it. */
    @Test
    fun `a deleted alias falls back to the primary`() = runTest {
        aliases.remove("id-zh")

        val v = resolver.resolve(ResolveTarget.Article(VoiceChoice.Alias("id-zh", zh.voiceId, zh.engine, zh.speed), ""))

        assertEquals(primary.voiceId, v.voiceId)
    }

    @Test
    fun `an installed voice no alias uses is spoken dry at 1x with the engine's own language detection`() = runTest {
        val v = resolver.resolve(
            ResolveTarget.Article(VoiceChoice.Installed(chaowen, vits), ""),
        )

        assertEquals(chaowen, v.voiceId)
        assertEquals(emptyList<EffectBlock>(), v.effectBlocks)
        assertNull(v.phonemizationLanguage)
        assertEquals(1f, v.aliasSpeed)
    }

    @Test
    fun `with no alias at all an article reads in the default voice`() = runTest {
        primaryId = null

        val v = resolver.resolve(ResolveTarget.Article(VoiceChoice.Primary, ""))

        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, v.voiceId)
        assertEquals(PocketVoiceCatalog.ENGINE, v.engine)
        assertEquals(1f, v.aliasSpeed)
    }

    @Test
    fun `an explicit voice is spoken exactly as given`() = runTest {
        val javert = PocketVoiceCatalog.voiceId("javert")
        val v = resolver.resolve(
            oneShot(OneShotVoice.Explicit(javert, reverb, "en-us", speed = 1.4f)),
        )

        assertEquals(PocketVoiceCatalog.ENGINE, v.engine)
        assertEquals(javert, v.voiceId)
        assertEquals(reverb, v.effectBlocks)
        assertEquals("en-us", v.phonemizationLanguage)
        assertEquals(1.4f, v.aliasSpeed)
    }

    @Test
    fun `a saved alias expressiveness changes nothing the engine is handed (#232)`() = runTest {
        val plain = resolver.resolve(ResolveTarget.Article(VoiceChoice.Primary, ""))
        aliases[primary.id] = primary.copy(expressiveness = 0.7f)
        assertEquals(plain, resolver.resolve(ResolveTarget.Article(VoiceChoice.Primary, "")))
    }

    /** A request with no voice and no primary alias: its own engine, speed and effect extras. */
    @Test
    fun `a routed one-shot with no alias speaks its fallback`() = runTest {
        primaryId = null
        val fallback = OneShotVoice.Explicit(
            PocketVoiceCatalog.voiceId("kathleen"),
            reverb,
            speed = 0.8f,
            engine = PocketVoiceCatalog.ENGINE,
        )

        val v = resolver.resolve(oneShot(OneShotVoice.Routed(VoiceChoice.Primary, fallback)))

        assertEquals(PocketVoiceCatalog.ENGINE, v.engine)
        assertEquals(reverb, v.effectBlocks)
        assertEquals(0.8f, v.aliasSpeed)
    }

    @Test
    fun `a routed one-shot with a primary alias ignores its fallback`() = runTest {
        val v = resolver.resolve(
            oneShot(OneShotVoice.Routed(VoiceChoice.Primary, OneShotVoice.Explicit(PocketVoiceCatalog.voiceId("javert"), speed = 0.8f))),
        )

        assertEquals(primary.voiceId, v.voiceId)
        assertEquals(1.3f, v.aliasSpeed)
    }

    @Test
    fun `a shared text moved to an installed voice is spoken dry at 1x`() = runTest {
        shareChoice = VoiceChoice.Installed(chaowen, vits)

        val v = resolver.resolve(oneShot(OneShotVoice.LanguageAware()))

        assertEquals(chaowen, v.voiceId)
        assertEquals(emptyList<EffectBlock>(), v.effectBlocks)
        assertEquals(1f, v.aliasSpeed)
        assertNull(v.phonemizationLanguage)
    }

    /** #368: nothing can speak. The share fails as a missing engine, without trying the default voice. */
    @Test
    fun `a shared text nothing can speak is no voice, not the default voice`() = runTest {
        shareChoice = VoiceChoice.None

        val failure = runCatching { resolver.resolve(oneShot(OneShotVoice.LanguageAware())) }.exceptionOrNull()

        assertTrue("$failure", failure is NoVoiceException)
        val article = runCatching { resolver.resolve(ResolveTarget.Article(VoiceChoice.None, "Hello.")) }.exceptionOrNull()
        assertTrue("$article", article is NoVoiceException)
    }

    @Test
    fun `a shared text its primary speaks stays on the primary`() = runTest {
        val v = resolver.resolve(oneShot(OneShotVoice.LanguageAware()))

        assertEquals(primary.voiceId, v.voiceId)
    }

    @Test
    fun `cloud voices are marked, unknown engines narrow to the default`() = runTest {
        val cloud = resolver.resolve(oneShot(OneShotVoice.Explicit("${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_sky")))
        assertTrue(cloud.cloud)
        assertEquals(CloudApiVoiceCatalog.ENGINE, cloud.engine)

        val unknown = resolver.resolve(oneShot(OneShotVoice.Explicit("nosuch:voice", engine = "nosuch")))
        assertEquals(EngineRegistry.DEFAULT_ENGINE, unknown.engine)
        assertEquals(setOf("rules-of-${EngineRegistry.DEFAULT_ENGINE}"), unknown.rules)
    }

    /** #204: a preview's sample stands in for the engine only where the engine would speak. */
    @Test
    fun `a preview's sample plays only for the voice asked for, with its engine installed`() = runTest {
        val ramone = primary.voiceId
        val retired = RetiredKokoro.voiceId("af_bella")
        var installed = true
        val asked = mutableListOf<Pair<String, String>>()
        val samples = NarratorResolver(
            aliasFor = { null },
            blocksFor = { emptyList() },
            shareChoice = { shareChoice },
            rulesFor = { emptySet() },
            liveVoice = { id -> if (id == retired) ramone else id },
            installed = { id -> installed && id == ramone },
            sampleFor = { id, text -> asked += id to text; if (id == ramone) "voice-samples/ramone.opus" else null },
        )
        fun preview(voiceId: String) = oneShot(OneShotVoice.Explicit(voiceId, preview = true))

        assertEquals("voice-samples/ramone.opus", samples.resolve(preview(ramone)).sample)
        assertEquals("looked up by the voice and the text it would say", listOf(ramone to "Hello."), asked)
        assertNull("the replacement's sample isn't the retired voice's", samples.resolve(preview(retired)).sample)
        assertNull("not a preview: no sample", samples.resolve(oneShot(OneShotVoice.Explicit(ramone))).sample)
        installed = false
        val missing = samples.resolve(preview(ramone))
        assertNull("renders live, so the missing engine is reported", missing.sample)
        assertEquals(ramone, missing.voiceId)
    }

    private fun oneShot(voice: OneShotVoice) = ResolveTarget.OneShot(OneShotRequest("Hello.", voice, Origin.External))

    private fun alias(id: String, engine: String, voiceId: String, speed: Float, lang: String? = null) = VoiceAlias(
        id = id,
        name = id,
        engine = engine,
        voiceId = voiceId,
        speed = speed,
        effectPreset = "NONE",
        effectId = "fx-reverb",
        phonemizationLanguage = lang,
        createdAt = 0L,
    )
}
