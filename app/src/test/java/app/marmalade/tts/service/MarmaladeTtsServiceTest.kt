package app.marmalade.tts.service

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.watermark.MarkingLatency
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.audio.watermark.WatermarkModel
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.Retirement
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.allRetiredVoices
import app.marmalade.tts.data.allRetirements
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.engine.EngineNotInstalledException
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.kitten.KittenDirectEngine
import app.marmalade.tts.engine.vits.VitsDirectEngine
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.Preprocessor
import app.marmalade.tts.preprocessing.PreprocessingRules
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.sin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.MarkingDelay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// ---------------------------------------------------------------------------
// Data flow
// ---------------------------------------------------------------------------
//   Robolectric provides ApplicationContext + real android.speech.tts classes.
//   We instantiate MarmaladeTtsService directly (no ServiceController setup —
//   the public-API path we exercise, onSynthesizeText / onIsLanguageAvailable,
//   is callable on a bare service instance once its injected fields are set).
//
//   The two `@Inject lateinit var` fields are set via reflection in @Before
//   (Hilt is not running in this JVM test). We swap in:
//     * FakeKittenDirectEngine  — JVM-safe subclass overriding sampleRate +
//                             synthesize() so we never touch the ONNX Runtime
//                             session (which won't load in Robolectric).
//     * FakeVoiceMetaDao    — in-memory stub seeded with KittenDirectVoiceCatalog.
//
//   FakeSynthesisCallback implements android.speech.tts.SynthesisCallback
//   (an interface — no test constructor needed) and records every call as
//   a typed Event so assertions can verify ordering, sample-rate, format,
//   and total byte counts without poking at framework internals.
//
//   These tests cover the orchestration that PcmEncodingTest can't: the
//   pcm16ToLittleEndianBytes helper is already unit-tested in isolation,
//   but the start→audioAvailable*→done call sequence, the error-on-throw
//   path, and the maxBufferSize chunking guarantee all need the full
//   onSynthesizeText flow to assert against.
// ---------------------------------------------------------------------------

@RunWith(RobolectricTestRunner::class)
class MarmaladeTtsServiceTest {

    private lateinit var service: MarmaladeTtsService
    private lateinit var fakeEngine: FakeKittenDirectEngine
    private lateinit var fakeVits: FakeVitsDirectEngine
    private lateinit var fakeDao: FakeVoiceMetaDao
    private lateinit var fakeSettings: FakePreprocessSettings
    private lateinit var preprocessor: Preprocessor

    /** The system locale [LanguageRoute] reads (#134); English unless a test sets it. */
    private var systemLocale: Locale = Locale.ENGLISH

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        fakeSettings = FakePreprocessSettings()
        fakeEngine = FakeKittenDirectEngine(ctx, fakeSettings)
        fakeVits = FakeVitsDirectEngine(ctx)
        // Seed both catalogs so the engine-routing tests can resolve a
        // kitten-direct:* or vits-marmalade-v1:* voice through the DAO
        // lookup. The VITS rows stay out of the negotiation surfaces until
        // the fake reports a pack installed — see the VITS suite below.
        // Pocket rows come with installPocket, cloud rows with installCloudVoices.
        fakeDao = FakeVoiceMetaDao(
            KittenDirectVoiceCatalog.voices +
                VitsVoiceCatalog.voices,
        )
        preprocessor = Preprocessor(
            rulesByName = PreprocessingRules.ALL.associateBy { it.name },
        )
        service = MarmaladeTtsService()
        // A real base context, so filesDir resolves: liveVoiceId reads it to
        // see which engines a retired voice's replacements are installed on.
        android.content.ContextWrapper::class.java
            .getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }
            .invoke(service, ctx)
        // Inject by reflection — Hilt isn't running so the @Inject lateinit
        // vars are unset. Reflection bypasses the lateinit "isInitialized"
        // guard. We only set the fields these tests exercise: an engine
        // registry holding the two fakes most tests route to (Kitten, VITS),
        // the DAO/preprocessor/settings/router, and effectResolver. Tests
        // that need Pocket or the cloud engine add it ([register]).
        registerEngines()
        // installedVoices() probes the VITS engine's install/pack state on every
        // negotiation callback, so the field must be set for every test — not
        // only the VITS-routing ones.
        setField(service, "vits", fakeVits)
        setField(service, "voiceDao", fakeDao)
        // A mark of zero: the audio comes out as the engine made it, so the
        // tests below compare against the engine's PCM. The watermark's own
        // tests set a real offset.
        setField(service, "watermark", watermarkAdding(0f))
        setField(service, "preprocessor", preprocessor)
        setField(service, "settings", fakeSettings)
        // effectResolver is only touched on the alias-routing branch, which
        // these tests don't hit (explicit voices / no primary alias). Set a
        // dry resolver anyway so the lateinit is initialised defensively.
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = emptyList()
        })
        // TtsRouter takes a (mappingDao, aliasDao, settings) triple. The
        // existing service tests don't exercise per-app routing — they
        // hand off voice IDs explicitly — but the field must be set or
        // the lateinit guard fires. Empty inline fakes are simpler than
        // mocking; resolveAlias returns null (no per-app match, no
        // primary set on FakePreprocessSettings) which is what these
        // tests expect (= service falls back to engine default).
        setField(service, "router", TtsRouter(
            mappingDao = EmptyMappingDao,
            aliasDao = EmptyAliasDao,
            settings = fakeSettings,
        ))
        // onLoadLanguage fires the background warm-up. The two real engines
        // here have nothing installed, so ensureModelLoaded throws
        // EngineNotInstalledException inside the warm-up's own catch.
        // onSynthesizeText brackets every synthesis with residency
        // begin/end. Nothing to evict here — an empty releaser map keeps
        // the policy inert while the lateinit stays satisfied.
        setField(service, "residency", EngineResidency(
            releasers = emptyMap(),
            keepaliveMode = { KeepaliveMode.Off },
            clock = { 0L },
        ))
        // Real detector against the shipped table — the auto-detect tests
        // are about the service's routing decisions, and a fake detector
        // would only pin the fake. Read off disk rather than through
        // Robolectric's asset manager, which doesn't serve this module's
        // assets to unit tests.
        setField(
            service,
            "languageRoute",
            LanguageRoute(LangDetector(java.io.File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) {
                systemLocale
            },
        )
        setField(
            service,
            "engineWarmup",
            EngineWarmup(
                EngineRegistry(
                    listOf(
                        fakeEngine,
                        PocketEngine(ctx, fakeSettings),
                        fakeVits,
                    ),
                ),
            ),
        )
    }

    /** Engines a test added beside the Kitten and VITS fakes ([register]). */
    private val extraEngines = mutableListOf<TtsEngine>()

    /** Put [engine] in the service's registry beside the fakes setUp wires. */
    private fun register(engine: TtsEngine) {
        extraEngines += engine
        registerEngines()
    }

    private fun registerEngines() {
        setField(service, "engines", EngineRegistry(listOf(fakeEngine, fakeVits) + extraEngines))
    }

    /**
     * Pocket [engines] installed: a download laid out on disk the way
     * [PocketEngine.isInstalled] checks it (graphs, tokenizer, bundle.json,
     * every offered voice's WAV), the real engine in the registry, its rows
     * in the DAO. The real engine is what system TTS asks for the voices on
     * disk, so no fake stands in; it can't synthesize under Robolectric (no
     * ONNX Runtime), so a test that hands an utterance to one asserts on
     * [resolve] instead. Call it before the first negotiation call:
     * installedVoices() snapshots the DAO once.
     */
    private fun installPocket(vararg engines: String) {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        for (engine in engines) {
            val dir = java.io.File(ctx.filesDir, "engines/$engine")
            java.io.File(dir, "voices").mkdirs()
            for (name in listOf("tokenizer.model", "bos_before_voice.npy")) java.io.File(dir, name).writeText("x")
            for (g in listOf("text_conditioner", "mimi_encoder", "mimi_decoder", "flow_lm_main_int8", "flow_lm_flow")) {
                java.io.File(dir, "$g.onnx").writeText("x")
            }
            java.io.File(dir, "bundle.json").writeText(
                """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                   "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                   "onnx_files": {"text_conditioner": "text_conditioner.onnx", "mimi_encoder": "mimi_encoder.onnx",
                   "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
                   "flow_lm_flow": "flow_lm_flow.onnx"},
                   "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
            )
            val rows = PocketLanguages.byEngine(engine)?.voices ?: PocketVoiceCatalog.voices
            for (key in rows.map { it.id.substringAfter(':') } + PocketLanguages.defaultVoiceKeyFor(engine)) {
                java.io.File(dir, "voices/$key.wav").writeText("x")
            }
            fakeDao.rows += rows.associateBy { it.id }
            register(PocketEngine(ctx, fakeSettings, engine))
        }
    }

    /**
     * What onSynthesizeText would speak [request] with (voice, phonemization
     * language, fallback), for an utterance that goes to a real Pocket
     * engine ([installPocket]).
     */
    private fun resolve(request: SynthesisRequest): MarmaladeTtsService.SynthParams =
        service.resolveUtteranceLanguage(request, service.resolveSynthParams(request), request.charSequenceText.toString())

    private object EmptyMappingDao : app.marmalade.tts.data.db.AppAliasMappingDao {
        override fun getAll(): kotlinx.coroutines.flow.Flow<List<app.marmalade.tts.data.db.AppAliasMapping>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun findByPackage(packageName: String) = null
        override suspend fun upsert(mapping: app.marmalade.tts.data.db.AppAliasMapping) = Unit
        override suspend fun delete(packageName: String) = Unit
        override suspend fun releaseAppsRoutedTo(aliasName: String) = Unit
        override suspend fun deleteOrphans() = Unit
    }

    private object EmptyAliasDao : app.marmalade.tts.data.db.VoiceAliasDao {
        override suspend fun findById(id: String) = null
        override fun getAll(): kotlinx.coroutines.flow.Flow<List<app.marmalade.tts.data.db.VoiceAlias>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun findByName(name: String) = null
        override suspend fun upsert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
        override suspend fun delete(id: String) = Unit
        override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
        override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
    }

    // -- 1. happy path: start → audioAvailable* → done --------------------

    @Test
    fun onSynthesizeText_happyPath_callOrderIsStartAudioAvailableDone() {
        // Explicit Kitten voice → routes to the Kitten engine. Seed the
        // Kitten fake with PCM and assert the synth call order.
        val sampleCount = 48_000
        fakeEngine.nextPcm = ShortArray(sampleCount) { (it and 0xFF).toShort() }

        val callback = FakeSynthesisCallback()
        val request = newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella")

        service.onSynthesizeText(request, callback)

        val events = callback.events
        assertTrue(
            "Expected at least one Start + AudioAvailable + Done, got $events",
            events.size >= 3,
        )
        // First event: exactly one Start with the engine's sampleRate, mono,
        // PCM_16BIT.
        val first = events.first()
        assertTrue("First event should be Start, got $first", first is FakeSynthesisCallback.Event.Start)
        val start = first as FakeSynthesisCallback.Event.Start
        assertEquals(24_000, start.sampleRate)
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, start.format)
        assertEquals(1, start.channels)

        // Last event: exactly one Done.
        assertEquals(
            "Last event should be Done, got ${events.last()}",
            FakeSynthesisCallback.Event.Done,
            events.last(),
        )

        // Exactly one Start, exactly one Done, zero Errors.
        assertEquals(1, events.count { it is FakeSynthesisCallback.Event.Start })
        assertEquals(1, events.count { it == FakeSynthesisCallback.Event.Done })
        assertEquals(0, events.count { it is FakeSynthesisCallback.Event.Error })

        // Middle events: ≥1 AudioAvailable summing to sampleCount * 2 bytes.
        val audioEvents = events.filterIsInstance<FakeSynthesisCallback.Event.AudioAvailable>()
        assertTrue("Expected ≥1 AudioAvailable event", audioEvents.isNotEmpty())
        val totalBytes = audioEvents.sumOf { it.byteCount }
        assertEquals(sampleCount * 2, totalBytes)

        // The Kitten fake was hit; the VITS fake was not.
        assertEquals(
            "kitten voice should route to the kitten engine",
            1,
            fakeEngine.calls.size,
        )
        assertEquals(
            "kitten voice should NOT touch the vits engine",
            0,
            fakeVits.calls.size,
        )
    }

    // -- 2. engine not installed → callback.error() exactly once ----------

    @Test
    fun onSynthesizeText_engineNotInstalled_callsErrorExactlyOnce() {
        // Explicit VITS voice → VITS engine. Configure that fake to throw.
        // (Kitten stays installed, so the service has a voice and gets as far
        // as the engine.)
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        fakeVits.synthesizeException = EngineNotInstalledException(VitsVoiceCatalog.ENGINE)

        val callback = FakeSynthesisCallback()
        val request = newRequestWithVoice("hello world", jennyVoiceId)

        service.onSynthesizeText(request, callback)

        val events = callback.events
        // The service calls callback.start() *before* invoking the engine,
        // so a Start event IS expected on this path — but Done must not
        // fire, and exactly one Error must.
        assertEquals(
            "Expected exactly one Error event, got $events",
            1,
            events.count { it is FakeSynthesisCallback.Event.Error },
        )
        assertEquals(
            "Expected zero Done events on the error path, got $events",
            0,
            events.count { it == FakeSynthesisCallback.Event.Done },
        )
    }

    // -- 3. chunking respects maxBufferSize -------------------------------

    @Test
    fun onSynthesizeText_audioChunkingRespectsMaxBufferSize() {
        // Explicit Kitten voice → Kitten engine.
        val sampleCount = 100_000
        val expectedBytes = sampleCount * 2 // PCM16
        fakeEngine.nextPcm = ShortArray(sampleCount) { (it and 0xFF).toShort() }

        val maxBuf = 8192
        val callback = FakeSynthesisCallback(maxBufferSize = maxBuf)
        val request = newRequestWithVoice("a longer sentence to synthesize", "kitten-direct-v0_8:Bella")

        service.onSynthesizeText(request, callback)

        val audioEvents = callback.events.filterIsInstance<FakeSynthesisCallback.Event.AudioAvailable>()
        assertTrue("Expected several AudioAvailable events", audioEvents.size >= 2)

        for ((i, e) in audioEvents.withIndex()) {
            assertTrue(
                "Chunk $i exceeded maxBufferSize=$maxBuf (got ${e.byteCount})",
                e.byteCount <= maxBuf,
            )
            assertTrue("Chunk $i must be > 0 bytes", e.byteCount > 0)
        }
        val total = audioEvents.sumOf { it.byteCount }
        assertEquals(
            "Sum of audioAvailable bytes should match PCM byte count",
            expectedBytes,
            total,
        )
    }

    // -- 5. engine routing: voice prefix selects the right engine --------

    @Test
    fun onSynthesizeText_kittenVoiceRoutesToKittenDirectEngine() {
        // Explicit kitten voiceName on the request — service must dispatch
        // to the kitten engine, never touching VITS.
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        val request = newRequestWithVoice("hello kitten", "kitten-direct-v0_8:Bella")

        service.onSynthesizeText(request, callback)

        assertEquals(
            "kitten-direct-v0_8:* voiceName should hit the kitten engine exactly once",
            1,
            fakeEngine.calls.size,
        )
        assertEquals(
            "kitten-direct-v0_8:* voiceName should NOT touch the vits engine",
            0,
            fakeVits.calls.size,
        )
        // The voice id passed to the engine must round-trip unchanged.
        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
    }

    // -- Kokoro's voices, gone to other engines (#171, #209) ----------------

    /** Lay out an engine directory, so [liveVoiceId]'s disk check sees it installed. */
    private fun installOnDisk(engine: String) {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines/$engine").mkdirs()
    }

    @After
    fun removeEnginesOnDisk() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines").deleteRecursively()
    }

    @Test
    fun aRetiredKokoroVoiceIsNotListedButAClientThatSavedItStillLoadsIt() {
        fakeDao.rows += PocketVoiceCatalog.voices.associateBy { it.id }
        for (old in listOf(RetiredKokoro.voiceId("af_sky"), RetiredKokoro.voiceId("af_bella"))) {
            assertTrue(service.onGetVoices().none { it.name == old })
            assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(old))
            assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName(old))
        }
    }

    @Test
    fun aRetiredVoiceStillInRoomIsNotListed() {
        // #180: the first start after an upgrade lists voices before start-up's
        // migrateRetiredVoices has deleted the retired rows. The stale rows sit
        // on an installed engine (Kitten's), so only their retired ids keep
        // them off the list.
        val template = KittenDirectVoiceCatalog.voices.first()
        val stale = allRetirements.keys.filter { it.startsWith("${RetiredKokoro.ENGINE}:") }
        assertTrue(stale.isNotEmpty())
        fakeDao.rows += stale.associateWith { template.copy(id = it) }

        val listed = service.onGetVoices().map { it.name }
        assertEquals(emptyList<String>(), listed.filter { it in allRetirements })
        assertTrue(template.id in listed)
    }

    @Test
    fun withoutPocketARequestNamingAKokoroVoiceSpeaksKittenOfTheSameGender() {
        installOnDisk(KittenDirectVoiceCatalog.ENGINE)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(newRequestWithVoice("hello", RetiredKokoro.voiceId("af_bella")), FakeSynthesisCallback())
        service.onSynthesizeText(newRequestWithVoice("hello", RetiredKokoro.voiceId("am_echo")), FakeSynthesisCallback())

        assertEquals(
            listOf(KittenDirectVoiceCatalog.voiceId("Rosie"), KittenDirectVoiceCatalog.voiceId("Bruno")),
            fakeEngine.calls.map { it.second },
        )
    }

    @Test
    fun withPocketARequestNamingAKokoroVoiceResolvesToItsPocketDonor() {
        installOnDisk(KittenDirectVoiceCatalog.ENGINE)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/voices").apply { mkdirs() }
            .let { dir -> for (k in listOf("mary", "stephen")) java.io.File(dir, "$k.wav").writeText("x") }
        fakeDao.rows += PocketVoiceCatalog.voices.associateBy { it.id }

        fun resolved(name: String) = service.resolveSynthParams(newRequestWithVoice("hello", name)).voiceId
        assertEquals(PocketVoiceCatalog.voiceId("mary"), resolved(RetiredKokoro.voiceId("af_heart")))
        assertEquals(PocketVoiceCatalog.voiceId("stephen"), resolved(RetiredKokoro.voiceId("am_adam")))
        // Ramone's files are missing: a British man takes the next fallback, Kitten's Bruno.
        assertEquals(KittenDirectVoiceCatalog.voiceId("Bruno"), resolved(RetiredKokoro.voiceId("bm_lewis")))
    }

    @Test
    fun aRequestNamingAFrenchKokoroVoiceSpeaksItsPickOnPocketFrench() {
        // #209: a French Kokoro voice and Kokoro German's Thorsten speak the
        // table's picks (RetiredKokoro.TARGETS) on Pocket French and German.
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine)

        fun resolved(name: String) = service.resolveSynthParams(newRequestWithVoice("hello", name)).voiceId
        fun pick(name: String) = RetiredKokoro.retirements.getValue(name).target
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val thorsten = "${RetiredKokoro.GERMAN_ENGINE}:thorsten"
        assertEquals(PocketLanguages.FRENCH.engine, pick(siwis).substringBefore(':'))
        assertEquals(pick(siwis), resolved(siwis))
        assertEquals(PocketLanguages.GERMAN.engine, pick(thorsten).substringBefore(':'))
        assertEquals(pick(thorsten), resolved(thorsten))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(RetiredKokoro.voiceId("ff_siwis")))
    }

    // -- voices retired for consent (#160): every engine, by name ------------

    /**
     * Every retired id system TTS offered whose replacement it can speak, by
     * engine (not the developer twin's: its VCTK ids go to production Pocket, #198).
     * Kokoro's included: system TTS offered both Kokoro engines until #209
     * removed them, so a client may have saved one of their voices.
     */
    private fun systemTtsRetirements(): Map<String, String> {
        fakeDao.rows += (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices }).associateBy { it.id }
        return allRetiredVoices.filter { (old, to) ->
            val engine = old.substringBefore(':')
            (EngineRegistry.isSystemTtsEngine(engine) || engine in RetiredKokoro.ENGINES) &&
                EngineRegistry.isSystemTtsEngine(to.substringBefore(':'))
        }
    }

    @Test
    fun anAppThatSavedAVoiceRetiredForConsentStillLoadsItOnEveryEngine() {
        val retired = systemTtsRetirements()
        // Both Kokoros (every voice, #209), English Pocket, each of Kyutai's
        // Pocket languages and VITS all have some; Hindi and Japanese (#172)
        // never had a VCTK voice.
        // (Hindi's own exclusions, #206, aren't consent retirements; they load too, below.)
        assertEquals(
            setOf(PocketVoiceCatalog.ENGINE, VitsVoiceCatalog.ENGINE) + RetiredKokoro.ENGINES +
                PocketLanguages.all.filter { it.ownVoices.isEmpty() }.map { it.engine },
            retired.keys.filterNot(PocketLanguages::isExcluded).map { it.substringBefore(':') }.toSet(),
        )
        val offered = service.onGetVoices().map { it.name }.toSet()
        for (old in retired.keys) {
            assertTrue(old, old !in offered)
            assertEquals(old, TextToSpeech.SUCCESS, service.onLoadVoice(old))
            assertEquals(old, TextToSpeech.SUCCESS, service.onIsValidVoiceName(old))
        }
    }

    @Test
    fun aRequestNamingAVoiceRetiredForConsentResolvesToItsReplacementOnEveryEngine() {
        for ((old, replacement) in systemTtsRetirements()) {
            assertEquals(old, replacement, service.resolveSynthParams(newRequestWithVoice("hello", old)).voiceId)
        }
        // Pocket's VCTK voices go to Mary, Kokoro English and Japanese (#160's four included) to Pocket.
        assertEquals(
            "pocket-tts-en-v2026_04:mary",
            service.resolveSynthParams(newRequestWithVoice("hello", "pocket-tts-en-v2026_04:azelma")).voiceId,
        )
        assertEquals(
            "pocket-tts-ja:fm44",
            service.resolveSynthParams(newRequestWithVoice("hello", RetiredKokoro.voiceId("jm_kumo"))).voiceId,
        )
    }

    @Test
    fun aJapaneseKokoroVoiceSpeaksWithKittenUntilPocketJapaneseArrives() {
        installOnDisk(KittenDirectVoiceCatalog.ENGINE)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(newRequestWithVoice("hello", RetiredKokoro.voiceId("jm_kumo")), FakeSynthesisCallback())

        assertEquals(Retirement.LAST_RESORT, fakeEngine.calls.single().second)
    }

    @Test
    fun aNorwegianVoiceSpeaksWithTheVitsDefault() {
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(
            newRequestWithVoice("hello", "${VitsVoiceCatalog.ENGINE}:no-nvcc-medium#3"),
            FakeSynthesisCallback(),
        )

        assertEquals(VitsVoiceCatalog.DEFAULT_VOICE_ID, fakeVits.calls.single().second)
    }

    // -- primary-alias routing vs auto-filled voiceName --------------------
    //
    // TTS clients auto-fill SynthesisRequest.voiceName from the engine's
    // advertised default (onGetDefaultVoiceNameFor / system Settings).
    // Such an echo must NOT outrank the user's primary alias — that was
    // the "kitten primary alias keeps speaking Bella Kokoro" bug.

    /** Wire a kitten primary alias ("kitty", 1.5×) into the service's router. */
    private fun installKittenPrimary(
        phonemizationLanguage: String? = null,
        expressiveness: Float? = null,
        sentencePauseMs: Int = 0,
    ) {
        installPrimary(
            engine = "kitten-direct-v0_8",
            voiceId = "kitten-direct-v0_8:Bella",
            phonemizationLanguage = phonemizationLanguage,
            expressiveness = expressiveness,
            sentencePauseMs = sentencePauseMs,
        )
    }

    /**
     * Wire a primary alias into the service's router. [fallbackTo], when
     * given, is stored alongside it and named as the primary's offline
     * fallback.
     */
    private fun installPrimary(
        engine: String,
        voiceId: String,
        phonemizationLanguage: String?,
        fallbackTo: app.marmalade.tts.data.db.VoiceAlias? = null,
        expressiveness: Float? = null,
        sentencePauseMs: Int = 0,
    ) {
        val alias = app.marmalade.tts.data.db.VoiceAlias(
            name = "kitty",
            id = "id-test",
            engine = engine,
            voiceId = voiceId,
            speed = 1.5f,
            effectPreset = "NONE",
            createdAt = 0L,
            phonemizationLanguage = phonemizationLanguage,
            fallbackAliasId = fallbackTo?.id,
            expressiveness = expressiveness,
            sentencePauseMs = sentencePauseMs,
        )
        val rows = listOfNotNull(alias, fallbackTo)
        val aliasDao = object : app.marmalade.tts.data.db.VoiceAliasDao {
            override fun getAll(): kotlinx.coroutines.flow.Flow<List<app.marmalade.tts.data.db.VoiceAlias>> =
                kotlinx.coroutines.flow.flowOf(rows)
            override suspend fun findById(id: String) = rows.firstOrNull { it.id == id }
            override suspend fun findByName(name: String) = rows.firstOrNull { it.name == name }
            override suspend fun upsert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
            override suspend fun delete(id: String) = Unit
            override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
            override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
        }
        kotlinx.coroutines.runBlocking { fakeSettings.setPrimaryAliasId(alias.id) }
        setField(service, "router", TtsRouter(
            mappingDao = EmptyMappingDao,
            aliasDao = aliasDao,
            settings = fakeSettings,
        ))
    }

    @Test
    fun onSynthesizeText_autoFilledDefaultVoice_yieldsToPrimaryAlias() {
        installKittenPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        // The request carries the catalog default — the auto-fill echo, not
        // a deliberate pick — so the kitten primary must win.
        val request = newRequestWithVoice("hello", KittenDirectVoiceCatalog.DEFAULT_VOICE_ID)
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
        val (_, voiceId, speed) = fakeEngine.calls.single()
        assertEquals("kitten-direct-v0_8:Bella", voiceId)
        // The alias's 1.5x reaches the listener as a time-stretch, so the
        // engine itself renders at 1.0x — asserted end-to-end in
        // onSynthesizeText_requestedVoiceMatchingPrimary_appliesAliasBundle.
        assertEquals(1.0f, speed)
    }

    @Test
    fun onSynthesizeText_requestedVoiceMatchingPrimary_appliesAliasBundle() {
        installKittenPrimary()
        // One second of tone: the alias's 1.5x has to come back as ~2/3 of
        // it. (Since 2026-09-12 the rate is a time-stretch on the output
        // rather than a speed handed to the engine, so delivered length is
        // the only place the alias's speed is observable.)
        fakeEngine.nextPcm = ShortArray(24_000) { (8_000 * sin(it * 0.05)).toInt().toShort() }

        // Requesting exactly the primary's voice is treated as the alias:
        // its speed (and effects) ride along instead of the bare 1.0×.
        val request = newRequestWithVoice("hello", "kitten-direct-v0_8:Bella")
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(request, callback)

        assertEquals(1.0f, fakeEngine.calls.single().third)
        val ratio = audioBytes(callback).toDouble() / (24_000 * 2)
        assertTrue("1.5x delivered ratio=$ratio, expected ~0.67", ratio in 0.60..0.72)
    }

    @Test
    fun onSynthesizeText_deliberateVoicePick_stillBeatsPrimaryAlias() {
        installKittenPrimary()
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        // Jenny is neither the advertised default nor the primary's
        // voice — a deliberate caller pick, honored at 1.0× with no effect.
        val request = newRequestWithVoice("hello", jennyVoiceId)
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals(0, fakeEngine.calls.size)
        val (_, voiceId, speed) = fakeVits.calls.single()
        assertEquals(jennyVoiceId, voiceId)
        assertEquals(1.0f, speed)
    }

    @Test
    fun onGetDefaultVoiceNameFor_advertisesPrimaryAliasVoice() {
        installKittenPrimary()
        assertEquals(
            "kitten-direct-v0_8:Bella",
            service.onGetDefaultVoiceNameFor("en", "US", ""),
        )
    }

    @Test
    fun onLoadVoice_acceptsBothEnginesAndRejectsUnknown() {
        // Both engines' voices must round-trip — required for the system
        // TTS picker to enumerate them through Settings → Languages → TTS.
        fakeDao.rows += PocketLanguages.FRENCH.voices.associateBy { it.id }
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice("kitten-direct-v0_8:Bella"))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(PocketLanguages.FRENCH.voiceId("siwis")))
        // Unknown engines (or junk) are rejected so the system falls back
        // to the language-level default rather than us silently swallowing
        // a bad voice request.
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice("piper:Alan"))
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice(""))
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice(null))
    }

    // -- client speech rate ---------------------------------------------------

    /**
     * The client speech rate is accessibility-load-bearing: TalkBack users
     * set it and expect it honoured. Since the rate change moved to
     * the time-stretch (2026-09-12) the engine must be asked for 1.0x —
     * the rate now has to show up as SHORTER DELIVERED AUDIO instead,
     * which is what the byte-count assertion below pins. Asserting only
     * "engine got 1.0" would pass just as happily if the rate were
     * dropped on the floor.
     */
    @Test
    fun onSynthesizeText_clientSpeechRateBecomesATimeStretch() {
        val oneSecond = ShortArray(24_000) { (8_000 * sin(it * 0.05)).toInt().toShort() }

        fakeEngine.nextPcm = oneSecond
        val baseline = FakeSynthesisCallback()
        service.onSynthesizeText(
            newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella"),
            baseline,
        )
        assertEquals(1.0f, fakeEngine.calls.single().third)
        val baselineBytes = audioBytes(baseline)
        assertTrue("baseline produced no audio", baselineBytes > 0)

        fakeEngine.calls.clear()
        val fast = newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella")
        // 200 = 2.0x per the framework contract (100 = normal).
        val rateField = SynthesisRequest::class.java.getDeclaredField("mSpeechRate")
        rateField.isAccessible = true
        rateField.set(fast, 200)
        val fastCallback = FakeSynthesisCallback()
        service.onSynthesizeText(fast, fastCallback)

        // The engine renders at 1.0x either way — no native speed tensor.
        assertEquals(1.0f, fakeEngine.calls.single().third)
        // ...and 2.0x arrives as roughly half the audio. The Tempo stage's
        // window latency costs a frame or so at the seams, hence the band
        // rather than an exact half.
        val ratio = audioBytes(fastCallback).toDouble() / baselineBytes
        assertTrue("2.0x delivered ratio=$ratio, expected ~0.5", ratio in 0.45..0.58)
    }

    /** Total PCM bytes the service handed the framework. */
    private fun audioBytes(callback: FakeSynthesisCallback): Int =
        callback.events.filterIsInstance<FakeSynthesisCallback.Event.AudioAvailable>()
            .sumOf { it.byteCount }

    // -- onStop cancellation ------------------------------------------------

    @Test
    fun onStop_cancelsInFlightSynthesisAndClosesCallbackCleanly() {
        fakeEngine.streamForever = true
        val callback = FakeSynthesisCallback()
        val request = newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella")

        val synthThread = Thread { service.onSynthesizeText(request, callback) }
        synthThread.start()
        // Wait for streaming to actually start (first chunk delivered).
        val deadline = System.currentTimeMillis() + 5_000
        while (
            callback.events.none { it is FakeSynthesisCallback.Event.AudioAvailable } &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(
            "stream should have delivered at least one chunk before stop",
            callback.events.any { it is FakeSynthesisCallback.Event.AudioAvailable },
        )

        service.onStop()
        synthThread.join(5_000)

        assertTrue("onSynthesizeText should return after onStop", !synthThread.isAlive)
        // Stop is not an error; the callback must close cleanly.
        assertEquals(0, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    // -- 4. language negotiation for en-US --------------------------------

    @Test
    fun onSynthesizeText_voiceNegotiation_setsLanguageAvailable() {
        // onIsLanguageAvailable is the spec-prescribed entry point for
        // language negotiation; doesn't require any callback infra.
        val locale = Locale("en", "US")
        val result = service.onIsLanguageAvailable(
            locale.language,
            locale.country,
            locale.variant,
        )
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, result)

        // Sanity: ISO-639-3 ("eng") + "USA" should also be COUNTRY_AVAILABLE
        // because the system uses both code paths.
        val iso3 = service.onIsLanguageAvailable("eng", "USA", "")
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, iso3)

        // A language no installed engine ships must report NOT_SUPPORTED —
        // nothing installed here speaks German.
        val notSupported = service.onIsLanguageAvailable("deu", "DEU", "")
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, notSupported)
    }

    // -- language negotiation follows what is installed ---------------------
    //
    // A Pocket language installed makes its locale available. That is the
    // whole point of atom F: the check activity advertised such locales
    // through CHECK_TTS_DATA while the service rejected them.

    @Test
    fun onIsLanguageAvailable_installedPocketLanguageLocalesAreAvailable() {
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine)
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            service.onIsLanguageAvailable("fr", "FR", ""),
        )
        // Android hands us ISO-639-3 / ISO-3166-alpha-3 on most paths.
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            service.onIsLanguageAvailable("ita", "ITA", ""),
        )
        // Japanese and Spanish need their own Pocket, which isn't installed,
        // and en-GB is the language-level English answer (Kitten is en-US).
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            service.onIsLanguageAvailable("jpn", "JPN", ""),
        )
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            service.onIsLanguageAvailable("spa", "ESP", ""),
        )
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.onIsLanguageAvailable("en", "GB", ""),
        )
        // Language matches, region doesn't.
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.onIsLanguageAvailable("fra", "CAN", ""),
        )
    }

    @Test
    fun onIsLanguageAvailable_uninstalledEngineLocalesAreNotSupported() {
        // Only Kitten (English) is installed.
        assertEquals(
            TextToSpeech.LANG_NOT_SUPPORTED,
            service.onIsLanguageAvailable("jpn", "JPN", ""),
        )
        // English stays available regardless — it is the engine's baseline
        // and the framework asks before anything is installed.
        assertEquals(
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            service.onIsLanguageAvailable("eng", "USA", ""),
        )
        // Kitten has no British voice, so en-GB is language-level only.
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.onIsLanguageAvailable("eng", "GBR", ""),
        )
    }

    @Test
    fun onGetVoices_listsEveryInstalledVoiceWithItsLocale() {
        installPocket(PocketLanguages.ITALIAN.engine)
        val voices = service.onGetVoices()
        assertEquals(
            KittenDirectVoiceCatalog.voices.size + PocketLanguages.ITALIAN.voices.size,
            voices.size,
        )
        val italian = voices.single { it.name == PocketLanguages.ITALIAN.voiceId("paola") }
        assertEquals("it", italian.locale.language)
        assertEquals("IT", italian.locale.country)
        // On-device engines never need the network.
        assertTrue(voices.none { it.isNetworkConnectionRequired })
    }

    @Test
    fun onGetVoices_skipsUninstalledEngines() {
        // Pocket Italian's rows are in Room, but the engine isn't on the phone.
        fakeDao.rows += PocketLanguages.ITALIAN.voices.associateBy { it.id }

        val voices = service.onGetVoices()
        assertEquals(KittenDirectVoiceCatalog.voices.size, voices.size)
        assertTrue(voices.all { it.name.startsWith("kitten-direct-v0_8:") })
    }

    @Test
    fun onGetDefaultVoiceNameFor_nonEnglishLocalePicksAVoiceOfThatLanguage() {
        // The primary alias is English; an Italian request must not get it,
        // but its language's first voice (the primary isn't a Pocket voice to keep).
        installKittenPrimary()
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine)

        assertEquals(
            PocketLanguages.ITALIAN.voices.first().id,
            service.onGetDefaultVoiceNameFor("ita", "ITA", ""),
        )
        assertEquals(
            PocketLanguages.FRENCH.voices.first().id,
            service.onGetDefaultVoiceNameFor("fr", "FR", ""),
        )
        // English is unchanged: the user's primary alias.
        assertEquals(
            "kitten-direct-v0_8:Bella",
            service.onGetDefaultVoiceNameFor("eng", "USA", ""),
        )
        // Nothing installed speaks German.
        assertEquals("", service.onGetDefaultVoiceNameFor("deu", "DEU", ""))
    }

    // -- #108: the default voice is always one onGetVoices lists ----------------
    //
    // The framework looks onGetDefaultVoiceNameFor's answer up in the voice
    // list: an unlisted name makes getDefaultVoice()/getVoice() return null
    // and setLanguage() fail, while speaking keeps working (reproduced on the
    // 6a; the suspected cause of Samsung Routines' "Couldn't load voices").

    @Test
    fun onGetDefaultVoiceNameFor_primaryOnAnUnlistedVoice_namesTheCatalogDefault() {
        // Jenny's pack isn't on disk, so onGetVoices doesn't list her.
        installPrimary(engine = VitsVoiceCatalog.ENGINE, voiceId = jennyVoiceId, phonemizationLanguage = null)

        assertEquals(
            KittenDirectVoiceCatalog.DEFAULT_VOICE_ID,
            service.onGetDefaultVoiceNameFor("eng", "USA", ""),
        )
    }

    @Test
    fun onGetDefaultVoiceNameFor_neitherPrimaryNorCatalogDefaultListed_namesAnInstalledEnglishVoice() {
        // Kitten is missing, so the primary on it is unlisted; Jenny's pack
        // is the English voice on disk.
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        installPrimary(engine = KittenDirectVoiceCatalog.ENGINE, voiceId = "kitten-direct-v0_8:Leo", phonemizationLanguage = null)

        val us = service.onGetDefaultVoiceNameFor("eng", "USA", "")
        val gb = service.onGetDefaultVoiceNameFor("eng", "GBR", "")
        val listed = service.onGetVoices().associate { it.name to it.locale }
        assertEquals(jennyVoiceId, us)
        assertEquals(Locale.UK, listed[gb])
    }

    @Test
    fun onGetDefaultVoiceNameFor_noEnglishVoiceInstalled_namesNone() {
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)

        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
    }

    // -- #112: no voice installed yet (the APK carries none) -------------------------
    //
    // A fresh install has no engine until setup downloads one, but the system
    // can bind the service and clients (Samsung Routines, TalkBack, the
    // Settings page) query it. Every answer must be a valid "nothing here
    // yet", agreeing with CheckVoiceDataActivity (English unavailable).

    private fun uninstallEverything() {
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
    }

    @Test
    fun noVoiceInstalled_englishIsMissingData() {
        uninstallEverything()

        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("en", "GB", ""))
        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onLoadLanguage("eng", "USA", ""))
        // Other languages stay as before: nothing installed speaks them.
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("fra", "FRA", ""))
    }

    @Test
    fun noVoiceInstalled_noVoicesAndNoDefault() {
        uninstallEverything()

        assertTrue(service.onGetVoices().isEmpty())
        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        assertEquals("", service.onGetDefaultVoiceNameFor("fra", "FRA", ""))
    }

    @Test
    fun noVoiceInstalled_synthesisReportsNotInstalledYetWithoutStarting() {
        uninstallEverything()
        val callback = FakeSynthesisCallback()

        service.onSynthesizeText(newRequestWithVoice("hello", KittenDirectVoiceCatalog.DEFAULT_VOICE_ID), callback)

        // done() after error(): it is what dispatches the error to the client
        // when start() was never called (AOSP's SynthesisCallback implementations).
        assertEquals(
            listOf(FakeSynthesisCallback.Event.Error(TextToSpeech.ERROR_NOT_INSTALLED_YET), FakeSynthesisCallback.Event.Done),
            callback.events,
        )
        assertTrue(fakeEngine.calls.isEmpty())
    }

    /**
     * #171, pinned for Max, on a phone with only a Pocket language (no
     * English Pocket, no Kitten; it was a Kokoro-only phone until #209).
     * English still reports available (any installed voice reads it), but
     * there is no English voice to name as its default; with no alias yet,
     * English is read by that language's first voice, in its accent; an
     * alias start-up moved to Pocket's Mary fails until Pocket is
     * downloaded. Spanish isn't supported at all.
     */
    @Test
    fun pocketLanguageOnly_englishHasNoVoiceOfItsOwnAndSpanishNone() {
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
        installPocket(PocketLanguages.FRENCH.engine)

        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("en", "GB", ""))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("spa", "ESP", ""))
        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("fra", "FRA", ""))

        assertEquals(
            PocketLanguages.FRENCH.voices.first().id,
            resolve(newRequestWithLanguage("hello world", "eng", "USA")).voiceId,
        )

        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = PocketVoiceCatalog.voiceId("mary"), phonemizationLanguage = null)
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithLanguage("hello world", "eng", "USA"), callback)
        // It fails without audio. (This fixture registers no English Pocket
        // engine, so the error comes by way of the default engine, not
        // Pocket's own not-installed check.)
        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.AudioAvailable })
    }

    @Test
    fun noPrimaryAndKittenMissing_fallsBackToAnInstalledEnglishVoice() {
        // Setup not finished (no primary alias) and Kitten not downloaded:
        // the absolute fallback speaks with what is installed: Jenny's pack.
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(newRequestWithLanguage("hello world", "eng", "USA"), FakeSynthesisCallback())

        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(jennyVoiceId, fakeVits.calls.single().second)
    }

    @Test
    fun onSynthesizeText_autoFilledSubstituteDefault_yieldsToPrimaryAlias() {
        // The primary is unlisted (no Jenny pack) and so is Kitten's catalog
        // default, so the advertised default is English Pocket's. A client
        // echoing it back is auto-fill, not a pick: the primary must still speak.
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
        installPocket(PocketVoiceCatalog.ENGINE)
        installPrimary(engine = VitsVoiceCatalog.ENGINE, voiceId = jennyVoiceId, phonemizationLanguage = null)
        fakeVits.nextPcm = ShortArray(1024) { 0 }
        val substitute = service.onGetDefaultVoiceNameFor("eng", "USA", "")
        assertNotEquals(jennyVoiceId, substitute)
        assertNotEquals(KittenDirectVoiceCatalog.DEFAULT_VOICE_ID, substitute)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, substitute)

        service.onSynthesizeText(newRequestWithVoice("hello", substitute), FakeSynthesisCallback())

        assertEquals(jennyVoiceId, fakeVits.calls.single().second)
    }

    @Test
    fun voiceList_everyDefaultIsListedAndEveryLocaleHasIso3Codes() {
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine)
        for (primary in listOf(null, jennyVoiceId, PocketLanguages.FRENCH.voiceId("siwis"), "pocket-tts-en-v2026_04-dev:alba")) {
            if (primary != null) {
                installPrimary(engine = primary.substringBefore(':'), voiceId = primary, phonemizationLanguage = null)
            }
            val voices = service.onGetVoices()
            val names = voices.map { it.name }
            assertEquals("names are unique", names.size, names.toSet().size)
            for (voice in voices) {
                // A picker groups by these; both throw for a locale they can't map.
                assertTrue(voice.name, voice.locale.isO3Language.length == 3)
                assertTrue(voice.name, voice.locale.isO3Country.length == 3)
            }
            for (locale in voices.map { it.locale }.distinct()) {
                val default = service.onGetDefaultVoiceNameFor(locale.isO3Language, locale.isO3Country, "")
                assertTrue("primary=$primary $locale → $default", default in names)
            }
        }
    }

    @Test
    fun onLoadLanguage_reportsTheLoadedLanguageBack() {
        installPocket(PocketLanguages.ITALIAN.engine)
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onLoadLanguage("ita", "ITA", ""))
        assertEquals(listOf("ita", "ITA", ""), service.onGetLanguage().toList())

        service.onLoadLanguage("eng", "USA", "")
        assertEquals(listOf("eng", "USA", ""), service.onGetLanguage().toList())
    }

    // -- per-utterance language auto-detection ------------------------------
    //
    // Design (Max, 2026-08-07): the phonemization language is detected from
    // the utterance itself, on an alias that opts in (the "auto" sentinel).
    // A null column is left completely alone (on Kokoro it meant auto; that
    // went with Kokoro, #209). Having opted in, a non-English utterance
    // prefers an installed voice of that language (the language's Pocket),
    // with Kitten rendering it itself (accented) when there is none, and a
    // Pocket voice, which has no espeak in its path, keeping its voice. The
    // system request's language is no longer allowed to pick a voice or a
    // language; text that isn't clearly in another language is in the
    // system locale's (#134), or a non-English Pocket voice's own (#44b).
    //
    // An utterance handed to a Pocket language goes to the real engine
    // ([installPocket]), which can't synthesize here, so those tests assert
    // on [resolve].

    @Test
    fun onSynthesizeText_requestLanguageNoLongerSwitchesTheVoice() {
        // An English primary alias with no auto-detect opt-in, exactly as
        // on Max's phone. A Japanese request used to hijack the voice; now
        // a Kitten alias with a null language is left completely alone.
        installKittenPrimary()
        fakeEngine.nextPcm = ShortArray(1024)

        val request = newRequestWithLanguage("こんにちは", "jpn", "JPN")
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
    }

    @Test
    fun autoPocketAlias_detectsFrenchWithoutChangingTheVoice() {
        // A Pocket Portuguese voice on an auto alias, French text, no French
        // voice installed: the voice is untouched, and Pocket, with no espeak
        // in its path, gets no phonemization language.
        installPocket(PocketLanguages.PORTUGUESE.engine)
        val voice = PocketLanguages.PORTUGUESE.voiceId("edresson")
        installPrimary(engine = PocketLanguages.PORTUGUESE.engine, voiceId = voice, phonemizationLanguage = "auto")

        val params = resolve(SynthesisRequest("Votre téléchargement est terminé et le fichier est prêt.", Bundle()))

        assertEquals(voice, params.voiceId)
        assertNull(params.phonemizationLanguage)
        // The alias's 1.5x still rides along.
        assertEquals(1.5f, params.speed)
    }

    @Test
    fun autoAliasUnclearTextFollowsTheRequestLanguage() {
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)

        // "OK" is no evidence of any language: it is the prior's (#134),
        // and on system TTS the request's language is the prior. English
        // Kitten can't speak French, so Pocket French does.
        val params = resolve(newRequestWithLanguage("OK", "fra", "FRA"))

        assertEquals(PocketLanguages.FRENCH.voices.first().id, params.voiceId)
        assertNull(params.phonemizationLanguage)
    }

    @Test
    fun autoAliasUnclearTextWithNoRequestLanguageFollowsTheSystemLocale() {
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)
        systemLocale = Locale.FRANCE

        assertEquals(PocketLanguages.FRENCH.voices.first().id, resolve(SynthesisRequest("OK", Bundle())).voiceId)
    }

    @Test
    fun onSynthesizeText_frenchOnKittenGetsNoEnglishRules() {
        // #136: a French utterance Kitten renders itself (no French voice
        // installed) keeps only the language-neutral rules; "9:30" used to
        // reach the engine as "nine thirty".
        installKittenPrimary(phonemizationLanguage = "auto")
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(
            SynthesisRequest("Le train de ce matin part à 9:30 le 3/11/2026 de la gare.", Bundle()),
            FakeSynthesisCallback(),
        )

        assertEquals("fr-fr", fakeEngine.languages.single())
        assertEquals("Le train de ce matin part à 9:30 le 3/11/2026 de la gare.", fakeEngine.calls.single().first)
    }

    @Test
    fun onSynthesizeText_autoAliasNamesNeverFlipTheLanguage() {
        // #134: "Marco Polo" read as Italian before, "MiMo" as Spanish. Read
        // as either, English Kitten would hand them to Pocket Italian or Spanish.
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.ITALIAN.engine, PocketLanguages.SPANISH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Marco Polo traveled to China.", Bundle()), FakeSynthesisCallback())
        service.onSynthesizeText(SynthesisRequest("Okay to delete MiMo?", Bundle()), FakeSynthesisCallback())

        assertEquals(2, fakeEngine.calls.size)
    }

    @Test
    fun onSynthesizeText_autoKittenNameDoesNotReroute() {
        // A lone name on an auto Kitten alias used to reach a foreign
        // voice (the detector alone read "Chiara sent a photo." as
        // Portuguese).
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.PORTUGUESE.engine, PocketLanguages.ITALIAN.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Chiara sent a photo.", Bundle()), FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
    }

    @Test
    fun onSynthesizeText_autoAliasOnEnglishOnlyEngineReroutesForCapability() {
        // A model trained on the language beats an accent, so an
        // auto-detect Kitten alias hands a non-English utterance to an
        // installed voice of that language — the one case where detection
        // is allowed to change the voice. Chinese is the VITS Chaowen pack's
        // since Kokoro's Mandarin retired (#171, #173).
        installKittenPrimary(phonemizationLanguage = "auto")
        fakeVits.installedPacks = listOf(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        fakeVits.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("今天天气很好，我们去公园散步吧", Bundle())
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals(0, fakeEngine.calls.size)
        assertEquals(VitsVoiceCatalog.voiceId(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id), fakeVits.calls.single().second)
    }

    @Test
    fun onSynthesizeText_autoAliasWithNoVoiceForTheLanguageStaysPut() {
        installKittenPrimary(phonemizationLanguage = "auto")
        // No Chaowen pack installed → no Chinese voice to reroute to.
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("今天天气很好，我们去公园散步吧", Bundle())
        service.onSynthesizeText(request, FakeSynthesisCallback())

        // Kitten keeps the utterance. Chinese is the one detected language
        // that phonemizes as English anyway — espeak-cmn's IPA is unusable
        // and Han runs never reach espeak — so it asks for en-us.
        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals("en-us", fakeEngine.languages.single())
    }

    @Test
    fun onSynthesizeText_autoAliasWithNoVoiceOfTheLanguageRendersItOnKitten() {
        // Max, 2026-08-08: with no voice of the language installed to hand
        // a Spanish utterance to, Kitten attempts it — espeak phonemizes in
        // the detected language and the Kitten voice reads that IPA.
        // Accented and imperfect, and better than Spanish read through
        // English letter rules, which is what used to happen.
        installKittenPrimary(phonemizationLanguage = "auto")
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest(
            "La descarga ha terminado y el archivo está listo para usar.",
            Bundle(),
        )
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals("es", fakeEngine.languages.single())
        // The engine renders at 1.0x — the alias's 1.5x is a time-stretch
        // on the output now, and the language fallback doesn't disturb it.
        assertEquals(1.0f, fakeEngine.calls.single().third)
    }

    @Test
    fun autoAliasWithPocketPortugueseInstalledReroutesPortuguese() {
        // Pocket Portuguese installed: its voice wins over an accented
        // Kitten, and the alias's fallback (another alias, the wrong
        // language) is dropped.
        installPrimary(
            engine = KittenDirectVoiceCatalog.ENGINE,
            voiceId = "kitten-direct-v0_8:Bella",
            phonemizationLanguage = "auto",
            fallbackTo = kittenFallback,
        )
        installPocket(PocketLanguages.PORTUGUESE.engine)

        val params = resolve(SynthesisRequest("O download terminou e o arquivo está pronto para usar.", Bundle()))

        assertEquals(PocketLanguages.PORTUGUESE.voices.first().id, params.voiceId)
        assertNull(params.phonemizationLanguage)
        assertNull(params.fallbackVoiceId)
    }

    private val germanText =
        "Der Download ist abgeschlossen und die Datei ist jetzt bereit zur Verwendung."

    @Test
    fun autoAliasReroutesGermanToPocketGerman() {
        // #60: the reroute used to look only at Kokoro (multilingual)
        // voices, which have no German, so German stayed on accented
        // Kitten even with a German voice installed.
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.GERMAN.engine)

        val params = resolve(SynthesisRequest(germanText, Bundle()))

        assertEquals(PocketLanguages.GERMAN.voices.first().id, params.voiceId)
        // Pocket speaks German whatever it is told: no espeak in its path.
        assertNull(params.phonemizationLanguage)
    }

    @Test
    fun aGermanRequestOnAnEnglishPhoneStillSpeaksGerman() {
        // #155: the user's languages decide only what setup and the Engines
        // tab list. Another app's German request, on a phone whose languages
        // are English only and whose primary alias is English Kitten, is
        // still spoken by the installed Pocket German. The app calls
        // setLanguage(GERMAN); Android asks onGetDefaultVoiceNameFor and
        // puts the answer in the request's voiceName.
        systemLocale = Locale.ENGLISH
        installKittenPrimary()
        installPocket(PocketLanguages.GERMAN.engine)
        val voiceName = service.onGetDefaultVoiceNameFor("deu", "DEU", "")
        assertEquals(PocketLanguages.GERMAN.voices.first().id, voiceName)

        val request = newRequestWithVoice(germanText, voiceName).also { setLanguage(it, "deu", "DEU") }

        assertEquals(voiceName, resolve(request).voiceId)
    }

    @Test
    fun onSynthesizeText_autoAliasKeepsGermanOnKittenWithoutPocketGerman() {
        installKittenPrimary(phonemizationLanguage = "auto")
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest(germanText, Bundle()), FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals("de", fakeEngine.languages.single())
    }

    @Test
    fun onSynthesizeText_autoAliasEnglishTextStaysOnKitten() {
        // The common case: an English utterance on an auto-detect Kitten
        // alias never leaves Kitten, and asks espeak for the model's own
        // en-us.
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("Your download has finished and the file is ready.", Bundle())
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals("en-us", fakeEngine.languages.single())
    }

    @Test
    fun anEchoOfTheAliasVoiceIsStillRerouted() {
        // Android fills voiceName in for any client that calls setLanguage,
        // from onGetDefaultVoiceNameFor: the primary's own voice. That is
        // the alias speaking, not a pick, so its "auto" still reroutes (#60;
        // before, every ordinary app kept the Spanish on Kitten).
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.PORTUGUESE.engine)

        val request = newRequestWithVoice(
            "O download terminou e o arquivo está pronto para usar.",
            "kitten-direct-v0_8:Bella",
        )

        assertEquals(PocketLanguages.PORTUGUESE.voices.first().id, resolve(request).voiceId)
    }

    @Test
    fun onSynthesizeText_aDeliberatelyPickedVoiceIsNeverRerouted() {
        installKittenPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.SPANISH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        // Another voice than the alias's: the caller chose it, so it speaks
        // as itself, with no alias language, even though Pocket Spanish is
        // installed.
        val request = newRequestWithVoice(
            "La descarga ha terminado y el archivo está listo para usar.",
            "kitten-direct-v0_8:Leo",
        )
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Leo", fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
    }

    @Test
    fun onSynthesizeText_unsupportedRequestLanguageKeepsTheDefaultVoice() {
        fakeEngine.nextPcm = ShortArray(1024)

        val request = newRequestWithLanguage("guten Tag", "deu", "DEU")
        service.onSynthesizeText(request, FakeSynthesisCallback())

        // No German voice exists → the default voice speaks: Kitten, installed
        // in this fixture, so it routes to the kitten engine.
        assertEquals(
            KittenDirectVoiceCatalog.DEFAULT_VOICE_ID,
            fakeEngine.calls.single().second,
        )
    }

    // -- a stored language is never overridden by detection ----------------

    @Test
    fun onSynthesizeText_kittenAliasWithAnExplicitLanguageNeverDetects() {
        // Kitten's explicit en-us: French text keeps English phonemes, and
        // is never handed to the installed Pocket French.
        installKittenPrimary(phonemizationLanguage = "en-us")
        installPocket(PocketLanguages.FRENCH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest(
            "Votre téléchargement est terminé et le fichier est prêt.",
            Bundle(),
        )
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals("en-us", fakeEngine.languages.single())
    }

    // -- expressiveness (#36) --------------------------------------------------

    @Test
    fun onSynthesizeText_primaryAliasExpressivenessReachesTheEngine() {
        installKittenPrimary(expressiveness = 0.4f)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Hello there.", Bundle()), FakeSynthesisCallback())

        assertEquals(listOf<Float?>(0.4f), fakeEngine.expressivenesses)
    }

    @Test
    fun onSynthesizeText_aliasWithoutExpressivenessLeavesTheEngineDefault() {
        installKittenPrimary()
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Hello there.", Bundle()), FakeSynthesisCallback())

        assertEquals(listOf<Float?>(null), fakeEngine.expressivenesses)
    }

    // -- pause between sentences (#96) -------------------------------------------

    @Test
    fun onSynthesizeText_primaryAliasSentencePauseReachesTheEngine() {
        installKittenPrimary(sentencePauseMs = 500)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Hello there. Bye now.", Bundle()), FakeSynthesisCallback())

        assertEquals(listOf(500), fakeEngine.sentencePauses)
    }

    @Test
    fun onSynthesizeText_withAPauseParagraphsStayOneEngineRequest() {
        // The engine puts the paragraph pause in itself: no fresh first-audio wait per paragraph.
        installKittenPrimary(sentencePauseMs = 500)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("First one.\n\nSecond one.", Bundle()), FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
        assertTrue(fakeEngine.calls.single().first.contains("\n\n"))
        assertEquals(listOf(500), fakeEngine.sentencePauses)
    }

    @Test
    fun onSynthesizeText_atNaturalTheEngineGetsNoPause() {
        installKittenPrimary()
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("First one.\n\nSecond one.", Bundle()), FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
        assertEquals(listOf(0), fakeEngine.sentencePauses)
    }

    @Test
    fun onSynthesizeText_kittenAliasWithNoStoredLanguageIsUntouched() {
        // The English-only engines are pinned at English in the UI, so a
        // null column there means exactly what it always did: no
        // detection, no reroute (not even with Pocket French installed),
        // Kitten's own English phonemes.
        installKittenPrimary(phonemizationLanguage = null)
        installPocket(PocketLanguages.FRENCH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest(
            "Votre téléchargement est terminé et le fichier est prêt.",
            Bundle(),
        )
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
    }

    // -- alias offline fallback ---------------------------------------------
    //
    // A primary whose voice fails is retried in its fallback alias's voice —
    // but only while nothing has been heard yet. The fallback can only
    // re-speak the whole utterance, so after a partial stream it would
    // repeat the opening to a screen-reader user.

    private val kittenFallback = app.marmalade.tts.data.db.VoiceAlias(
        id = "id-fallback",
        name = "offline",
        engine = "kitten-direct-v0_8",
        voiceId = "kitten-direct-v0_8:Bella",
        speed = 1f,
        effectPreset = "NONE",
        createdAt = 0L,
    )

    @Test
    fun onSynthesizeText_primaryFailsBeforeAnyAudio_fallbackVoiceSpeaks() {
        val cloud = installCloudPrimaryWithKittenFallback()
        cloud.synthesizeException = IllegalStateException("network down")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello world", Bundle()), callback)

        assertEquals("kitten-direct-v0_8:Bella", fakeEngine.calls.single().second)
        assertEquals(0, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    @Test
    fun onSynthesizeText_primaryFailsMidStream_errorsInsteadOfRespeakingInFallback() {
        val cloud = installCloudPrimaryWithKittenFallback()
        cloud.nextPcm = ShortArray(1024) { 0 }
        cloud.failAfterFirstChunk = IllegalStateException("connection reset")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello world", Bundle()), callback)

        assertTrue(
            "the primary's first chunk was delivered",
            callback.events.any { it is FakeSynthesisCallback.Event.AudioAvailable },
        )
        assertEquals("fallback must not re-speak a partly heard utterance", 0, fakeEngine.calls.size)
        assertEquals(1, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        assertEquals(0, callback.events.count { it == FakeSynthesisCallback.Event.Done })
    }

    /** A cloud primary (24 kHz, like Kitten, so the fallback may speak) with a Kitten fallback; returns the cloud fake. */
    private fun installCloudPrimaryWithKittenFallback(): FakeCloudEngine {
        val cloud = installCloudVoices("bf_alice")
        installPrimary(
            engine = CloudApiVoiceCatalog.ENGINE,
            voiceId = cloudAlice.id,
            phonemizationLanguage = null,
            fallbackTo = kittenFallback,
        )
        return cloud
    }

    // -- VITS Marmalade wiring (Letter C) -----------------------------------
    //
    // The pack-based VITS engine had no arms in this service — engineHandleFor
    // silently fell back to the default engine (Kokoro then), and the
    // negotiation path never advertised it. These pin the mirror of MarmaladeSynthService's VITS handling:
    // routing, the pack-based install gate, per-pack sample rate, and the
    // released+installed enumeration filter.

    private val jennyVoiceId = VitsVoiceCatalog.voiceId("en-jenny_dioco-medium")

    @Test
    fun onSynthesizeText_vitsVoiceRoutesToVitsEngineNotTheDefault() {
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        fakeVits.nextPcm = ShortArray(2048) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hello", jennyVoiceId), callback)

        // Routed to VITS, never the default engine (Kitten).
        assertEquals("VITS voice must hit the vits engine exactly once", 1, fakeVits.calls.size)
        assertEquals("VITS voice must NOT touch the kitten engine", 0, fakeEngine.calls.size)
        assertEquals(jennyVoiceId, fakeVits.calls.single().second)
        // Committed rate is the pack's 22.05 kHz, not a 24 kHz engine default.
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(22_050, start.sampleRate)
    }

    @Test
    fun onSynthesizeText_vitsSampleRateIsPerPackNotAnEngineDefault() {
        // Packs differ (16 kHz x_low, 22.05 kHz medium/high), so the service
        // must commit the requested VOICE's rate, not one engine constant. The
        // x_low Ukrainian row is 16 kHz while the fake engine's default is
        // 22.05 kHz — so a Start of 16 kHz proves the per-pack VoiceMeta rate
        // won, exactly as it must in the system stream (streamPcm honours only
        // the committed rate).
        fakeVits.nextPcm = ShortArray(1024) { 0 }
        val ukLadaVoiceId = VitsVoiceCatalog.voiceId("uk-lada-x_low")

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hi", ukLadaVoiceId), callback)

        assertEquals(1, fakeVits.calls.size)
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(16_000, start.sampleRate)
    }

    @Test
    fun onSynthesizeText_vitsPrimaryOnAColdCache_commitsThePacksRate() {
        // The alias path hands back a voice id without touching the routing
        // cache, and in a cold process the onCreate collector hasn't filled
        // it yet (here it never runs). The committed rate must still be the
        // row's, not the engine constant — the fake engine reports 22.05 kHz,
        // so a Start of 16 kHz for the x_low pack proves the row was read.
        // (On device the constant is 16 kHz until a pack loads, which is how
        // a 22.05 kHz Jenny primary spoke slow and low on first use.)
        installPrimary(
            engine = VitsVoiceCatalog.ENGINE,
            voiceId = VitsVoiceCatalog.voiceId("uk-lada-x_low"),
            phonemizationLanguage = null,
        )
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

        assertEquals(1, fakeVits.calls.size)
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(16_000, start.sampleRate)
    }

    @Test
    fun onLoadVoice_acceptsAVitsVoice() {
        // The system voice picker round-trips a VITS voice id — before the
        // wiring, isKnownEngine rejected it and the system dropped the voice.
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(jennyVoiceId))
    }

    @Test
    fun onGetVoices_advertisesAnInstalledReleasedVitsPackWithItsLanguage() {
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")

        val voices = service.onGetVoices()
        val jenny = voices.single { it.name == jennyVoiceId }
        // Advertised to the system with its own language (en-GB), the way the
        // other downloadable engines' voices are — before the wiring the row
        // never reached onGetVoices because the engine wasn't installable here.
        assertEquals("en", jenny.locale.language)
        assertEquals("GB", jenny.locale.country)
        assertFalse("an on-device VITS voice never needs the network", jenny.isNetworkConnectionRequired)
    }

    @Test
    fun onGetVoices_hidesEveryVitsVoiceWhenNoPackIsInstalled() {
        // Engine absent (no pack on disk) → not one VITS voice reaches the
        // system, even though the DAO holds every catalog row.
        fakeVits.installedPacks = emptyList()
        assertTrue(service.onGetVoices().none { it.name.startsWith("${VitsVoiceCatalog.ENGINE}:") })
    }

    @Test
    fun onGetVoices_hidesAStagedPackEvenWhenItIsInstalled() {
        // A developer-sideloaded, unreleased pack (uk-lada) must never be
        // advertised to the OS: the system-TTS surface is user-facing and only
        // ever exposes released voices. Jenny, released and installed, still
        // shows; the staged Ukrainian voice does not.
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium", "uk-lada-x_low")

        val vitsVoiceNames = service.onGetVoices()
            .map { it.name }
            .filter { it.startsWith("${VitsVoiceCatalog.ENGINE}:") }
        assertEquals(listOf(jennyVoiceId), vitsVoiceNames)
    }

    // -- #117 SEC-1a: cloud voices are listed after on-device ones ----------

    /**
     * A saved cloud key: the cloud engine ([cloud], returned) counts as
     * installed and its rows (Venice's hosted Kokoro, whose `bf_` keys are
     * British) sit where the real DAO's `ORDER BY engine` puts them, ahead
     * of every on-device engine ("cloud-api-v1" sorts first).
     */
    private fun installCloudVoices(vararg voices: String, cloud: FakeCloudEngine = FakeCloudEngine()): FakeCloudEngine {
        val cloudRows = voices.map { key ->
            VoiceMeta(
                id = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:$key",
                engine = CloudApiVoiceCatalog.ENGINE,
                displayName = key,
                languageCode = if (key.startsWith("b")) "en-GB" else "en-US",
                sampleRate = 24_000,
                gender = null,
            )
        }
        register(cloud)
        setField(
            service,
            "voiceDao",
            FakeVoiceMetaDao(
                cloudRows + KittenDirectVoiceCatalog.voices + VitsVoiceCatalog.voices,
            ),
        )
        return cloud
    }

    @Test
    fun onGetVoices_listsCloudVoicesAfterOnDeviceOnes() {
        installCloudVoices("af_heart", "bf_alice")

        val voices = service.onGetVoices()
        // A client taking the first US-English voice must get an on-device one.
        assertFalse(voices.first().isNetworkConnectionRequired)
        val firstCloud = voices.indexOfFirst { it.isNetworkConnectionRequired }
        assertEquals(voices.size - 2, firstCloud)
        assertTrue(voices.drop(firstCloud).all { it.isNetworkConnectionRequired })
    }

    @Test
    fun onGetDefaultVoiceNameFor_prefersAnOnDeviceVoiceOverACloudOneOfTheSameLocale() {
        // Only Jenny (en-GB, VITS) is on device and no primary is set, so the
        // English default comes from the locale match. A cloud en-GB voice
        // used to win it by sorting first.
        fakeEngine.synthesizeException = EngineNotInstalledException(KittenDirectVoiceCatalog.ENGINE)
        fakeVits.installedPacks = listOf("en-jenny_dioco-medium")
        installCloudVoices("bf_alice")

        assertEquals(jennyVoiceId, service.onGetDefaultVoiceNameFor("eng", "GBR", ""))
    }

    private val cloudAlice = VoiceMeta(
        id = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:bf_alice",
        engine = CloudApiVoiceCatalog.ENGINE,
        displayName = "Alice",
        languageCode = "en-GB",
        sampleRate = 24_000,
        gender = null,
    )

    @Test
    fun englishDefaultVoiceId_anOnDeviceVoiceOfTheLanguageBeatsACloudVoiceOfTheRegion() {
        // Only en-US voices on device (Pocket) and a cloud en-GB voice: an
        // en-GB request must still get an on-device voice, the in-app rule
        // (VoiceForLanguage.installedVoiceFor). Region matching used to pick
        // the cloud voice before language matching was tried.
        val advertised = listOf(cloudAlice) + PocketVoiceCatalog.voices

        val picked = MarmaladeTtsService.englishDefaultVoiceId(null, "GBR", advertised)
        assertEquals(PocketVoiceCatalog.ENGINE, advertised.single { it.id == picked }.engine)
    }

    @Test
    fun localeDefaultVoice_fallsBackToACloudVoiceOnlyWhenNoOnDeviceVoiceSpeaksTheLanguage() {
        // Whether such a voice should be offered at all is #122; until then
        // a cloud-only language keeps its cloud default.
        assertEquals(cloudAlice, MarmaladeTtsService.localeDefaultVoice("eng", "GBR", listOf(cloudAlice)))
    }

    // ----------------------------------------------------------------------
    // Helpers
    // ----------------------------------------------------------------------

    /**
     * Build a SynthesisRequest that has [voiceName] set on it. The
     * framework class only exposes a String/Bundle constructor; voiceName
     * is set via the package-private mutator, so reflect into it. Used by
     * the engine-routing tests to assert each voice-prefix dispatches to
     * the right engine.
     */
    private fun newRequestWithVoice(text: String, voiceName: String): SynthesisRequest {
        val req = SynthesisRequest(text, Bundle())
        // SynthesisRequest hides the voiceName setter — reflect to set it.
        // (The matching field name on the public API 28+ class is
        // `mVoiceName`; if that ever changes the test will fail loudly.)
        val field = SynthesisRequest::class.java.getDeclaredField("mVoiceName")
        field.isAccessible = true
        field.set(req, voiceName)
        return req
    }

    /**
     * Build a SynthesisRequest carrying a language but no voice name —
     * the shape a client produces when it asks for a locale and leaves
     * the voice to the engine.
     */
    private fun newRequestWithLanguage(
        text: String,
        language: String,
        country: String,
    ): SynthesisRequest = SynthesisRequest(text, Bundle()).also {
        setLanguage(it, language, country)
    }

    /**
     * `SynthesisRequest.setLanguage` is package-private (the framework
     * fills it in for real requests), so reflect into it.
     */
    private fun setLanguage(request: SynthesisRequest, language: String, country: String) {
        val method = SynthesisRequest::class.java.getDeclaredMethod(
            "setLanguage",
            String::class.java,
            String::class.java,
            String::class.java,
        )
        method.isAccessible = true
        method.invoke(request, language, country, "")
    }

    /** A [Watermark] whose "generator" adds [level] to every 16 kHz sample, marking on [executor] (the calling thread by default). */
    private fun watermarkAdding(level: Float, executor: Executor = Executor { it.run() }) =
        Watermark({ WatermarkModel { FloatArray(it.size) { level } } }, { true }, executor, {})

    private fun pcmOf(callback: FakeSynthesisCallback): ShortArray {
        val b = callback.bytes.toByteArray()
        return ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() }
    }

    // -- the watermark is the last step on both paths (#163) ---------------

    @Test
    fun onSynthesizeText_streaming_isWatermarked() {
        fakeEngine.nextPcm = ShortArray(30_000) { (it % 200).toShort() }
        setField(service, "watermark", watermarkAdding(0.01f))
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella"), callback)
        val out = pcmOf(callback)
        assertEquals(30_000, out.size)
        // 0.01 of full scale on every sample; the resampler rings a little at
        // each window's ends (a window holds at most one second, 24_000).
        for (i in 100 until 29_900) if (i % 24_000 !in 100..23_900) continue else assertEquals("sample $i", (i % 200 + 328).toDouble(), out[i].toDouble(), 2.0)
    }

    @Test
    fun onSynthesizeText_streaming_isWatermarkedOnItsOwnThread() {
        // The production shape: marking on a thread of its own, not the caller's.
        val exec = Executors.newSingleThreadExecutor()
        try {
            fakeEngine.nextPcm = ShortArray(30_000) { (it % 200).toShort() }
            setField(service, "watermark", watermarkAdding(0.01f, exec))
            val callback = FakeSynthesisCallback()
            service.onSynthesizeText(newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella"), callback)
            val out = pcmOf(callback)
            assertEquals(30_000, out.size)
            for (i in 100 until 29_900) if (i % 24_000 !in 100..23_900) continue else assertEquals("sample $i", (i % 200 + 328).toDouble(), out[i].toDouble(), 2.0)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun onSynthesizeText_batchedEmotion_isWatermarked() {
        fakeEngine.nextPcm = ShortArray(30_000) { (it % 200).toShort() }
        val plain = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hello world 😭", "kitten-direct-v0_8:Bella"), plain)
        setField(service, "watermark", watermarkAdding(0.01f))
        val marked = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hello world 😭", "kitten-direct-v0_8:Bella"), marked)
        val a = pcmOf(plain)
        val b = pcmOf(marked)
        assertEquals(a.size, b.size)
        assertTrue(a.isNotEmpty())
        for (i in 100 until a.size - 100) if (i % 24_000 !in 100..23_900) continue else assertEquals("sample $i", (a[i] + 328).toDouble(), b[i].toDouble(), 2.0)
    }

    @Test
    fun onSynthesizeText_streaming_engineAllowsForTheMarkingDelay() {
        fakeEngine.nextPcm = ShortArray(2_400)
        service.onSynthesizeText(newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella"), FakeSynthesisCallback())
        assertEquals(listOf<Long?>(MarkingLatency.START_MS), fakeEngine.markingDelays)
    }

    @Test
    fun onSynthesizeText_markingOff_engineSeesNoDelay() {
        setField(service, "watermark", Watermark({ WatermarkModel { FloatArray(it.size) } }, { false }, { it.run() }, {}))
        fakeEngine.nextPcm = ShortArray(2_400)
        service.onSynthesizeText(newRequestWithVoice("hello world", "kitten-direct-v0_8:Bella"), FakeSynthesisCallback())
        assertEquals(listOf<Long?>(null), fakeEngine.markingDelays)
    }

    @Test
    fun onSynthesizeText_cloudVoice_isNotWatermarked() {
        val cloud = installCloudVoices("bf_alice").apply { nextPcm = ShortArray(30_000) { (it % 200).toShort() } }
        setField(service, "watermark", watermarkAdding(0.01f))
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithVoice("hello world", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:bf_alice"), callback)
        // Exactly the provider's audio: no mark added.
        assertArrayEquals(cloud.nextPcm, pcmOf(callback))
    }

    /** Set a (possibly private/lateinit) field by reflection. */
    private fun setField(target: Any, name: String, value: Any) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }
}

// ---------------------------------------------------------------------------
// FakeSynthesisCallback — records every callback call as a typed Event so
// tests can assert call ordering and arguments without depending on
// SynthesisCallback's implementation details.
// ---------------------------------------------------------------------------

internal class FakeSynthesisCallback(
    private val maxBufferSize: Int = 8192,
) : SynthesisCallback {

    sealed class Event {
        data class Start(val sampleRate: Int, val format: Int, val channels: Int) : Event()
        data class AudioAvailable(val byteCount: Int) : Event()
        object Done : Event()
        data class Error(val code: Int) : Event()
        data class RangeStart(val markerInFrames: Int, val start: Int, val end: Int) : Event()
    }

    // CopyOnWriteArrayList: the onStop test polls events from the test
    // thread while the synth thread appends.
    val events: MutableList<Event> = java.util.concurrent.CopyOnWriteArrayList()

    /** Every audio byte handed over, in order. */
    val bytes = java.io.ByteArrayOutputStream()
    private var started = false
    private var finished = false

    override fun getMaxBufferSize(): Int = maxBufferSize

    override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
        events += Event.Start(sampleRateInHz, audioFormat, channelCount)
        started = true
        return TextToSpeech.SUCCESS
    }

    override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
        events += Event.AudioAvailable(length)
        synchronized(bytes) { bytes.write(buffer, offset, length) }
        return TextToSpeech.SUCCESS
    }

    override fun done(): Int {
        events += Event.Done
        finished = true
        return TextToSpeech.SUCCESS
    }

    override fun error() {
        events += Event.Error(0)
        finished = true
    }

    override fun error(errorCode: Int) {
        events += Event.Error(errorCode)
        finished = true
    }

    override fun hasStarted(): Boolean = started
    override fun hasFinished(): Boolean = finished

    override fun rangeStart(markerInFrames: Int, start: Int, end: Int) {
        events += Event.RangeStart(markerInFrames, start, end)
    }
}

// ---------------------------------------------------------------------------
// FakeKittenDirectEngine — JVM-safe subclass of KittenDirectEngine that returns a
// fixed PCM ShortArray (or throws a configured exception) without touching the
// ONNX Runtime session. KittenDirectEngine is declared `open` solely to enable
// this test double — see the prod-code comment above the class declaration.
// ---------------------------------------------------------------------------

internal class FakeKittenDirectEngine(
    ctx: Context,
    settings: SettingsRepository,
) : KittenDirectEngine(ctx, settings, fakeSharedEspeakData()) {

    /** PCM to return from synthesize(); ignored if synthesizeException is set. */
    var nextPcm: ShortArray = ShortArray(0)

    /** If non-null, synthesize() throws this instead of returning audio. */
    var synthesizeException: Throwable? = null

    /** Track invocations for any test that wants to assert how synthesize was called. */
    val calls: MutableList<Triple<String, String, Float>> = mutableListOf()

    /** phonemizationLanguage of each call, index-aligned with [calls]. */
    val languages: MutableList<String?> = mutableListOf()

    /** expressiveness of each call, index-aligned with [calls]. */
    val expressivenesses: MutableList<Float?> = mutableListOf()

    /** sentencePauseMs of each call, index-aligned with [calls]. */
    val sentencePauses: MutableList<Int> = mutableListOf()

    /** The [MarkingDelay] each stream ran under (#163), null for none. */
    val markingDelays: MutableList<Long?> = mutableListOf()

    /**
     * When true, synthesizeStream emits chunks forever (with a small
     * cancellable delay) — lets the onStop test verify cancellation
     * actually tears the collection down.
     */
    var streamForever: Boolean = false

    override val sampleRate: Int get() = 24_000

    override fun isInstalled(): Boolean = synthesizeException !is EngineNotInstalledException

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): SynthAudio {
        calls += Triple(text, voiceId, speed)
        languages += phonemizationLanguage
        expressivenesses += expressiveness
        sentencePauses += sentencePauseMs
        synthesizeException?.let { throw it }
        return SynthAudio(pcm = nextPcm, sampleRate = sampleRate)
    }

    // The service's streaming path collects synthesizeStream; the real
    // override would hit runInference (no ORT session in Robolectric), so
    // emit the fixture PCM as a single chunk instead.
    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        calls += Triple(text, voiceId, speed)
        languages += phonemizationLanguage
        expressivenesses += expressiveness
        sentencePauses += sentencePauseMs
        markingDelays += kotlinx.coroutines.currentCoroutineContext()[MarkingDelay]?.ms?.invoke()
        synthesizeException?.let { throw it }
        if (streamForever) {
            while (true) {
                emit(SynthAudio(pcm = ShortArray(512), sampleRate = sampleRate))
                kotlinx.coroutines.delay(5)
            }
        }
        emit(SynthAudio(pcm = nextPcm, sampleRate = sampleRate))
    }
}

// ---------------------------------------------------------------------------
// FakeVitsDirectEngine — JVM-safe subclass of the pack-based VITS engine.
// Mirrors the Kitten fake but adds pack-level install control: the
// system service advertises a VITS voice only when its own pack is on disk,
// so [installedPacks] drives both isInstalled() and installedPackIds().
// ---------------------------------------------------------------------------

internal class FakeVitsDirectEngine(
    ctx: Context,
) : VitsDirectEngine(ctx, fakeSharedEspeakData()) {

    var nextPcm: ShortArray = ShortArray(0)
    var synthesizeException: Throwable? = null

    /** Pack ids this fake reports as present on disk. Empty = engine absent. */
    var installedPacks: List<String> = emptyList()

    val calls: MutableList<Triple<String, String, Float>> = mutableListOf()
    val languages: MutableList<String?> = mutableListOf()

    // Medium/high VITS packs (Jenny included) render at 22.05 kHz.
    override val sampleRate: Int get() = 22_050

    override fun isInstalled(): Boolean = installedPacks.isNotEmpty()

    override fun installedPackIds(): List<String> = installedPacks

    override fun ensureModelLoaded() { /* no ORT session in Robolectric */ }

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): SynthAudio {
        calls += Triple(text, voiceId, speed)
        languages += phonemizationLanguage
        synthesizeException?.let { throw it }
        return SynthAudio(pcm = nextPcm, sampleRate = sampleRate)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        calls += Triple(text, voiceId, speed)
        languages += phonemizationLanguage
        synthesizeException?.let { throw it }
        emit(SynthAudio(pcm = nextPcm, sampleRate = sampleRate))
    }
}

// ---------------------------------------------------------------------------
// FakeVoiceMetaDao — in-memory VoiceMetaDao for the service's voice lookups.
// The service only calls findById() in the onSynthesizeText path; the other
// methods are implemented as best-effort stubs so the interface contract is
// honoured if a future revision starts using them.
// ---------------------------------------------------------------------------

internal class FakeVoiceMetaDao(seed: List<VoiceMeta>) : VoiceMetaDao {

    val rows: MutableMap<String, VoiceMeta> = seed.associateBy { it.id }.toMutableMap()

    override fun getAll(): Flow<List<VoiceMeta>> = flowOf(rows.values.toList())

    override fun getByEngine(engine: String): Flow<List<VoiceMeta>> =
        flowOf(rows.values.filter { it.engine == engine })

    override suspend fun findById(id: String): VoiceMeta? = rows[id]

    override suspend fun count(): Int = rows.size

    override suspend fun upsert(voice: VoiceMeta) {
        rows[voice.id] = voice
    }

    override suspend fun upsertAll(voices: List<VoiceMeta>) {
        for (v in voices) rows[v.id] = v
    }

    override suspend fun deleteByEngine(engine: String) {
        rows.values.removeAll { it.engine == engine }
    }

    override suspend fun deleteById(id: String) {
        rows.remove(id)
    }
}

// ---------------------------------------------------------------------------
// FakePreprocessSettings — minimal SettingsRepository override that only
// implements the preprocessing-rule lookup. The service reads
// settings.enabledRules("kitten-direct-v0_8") via runBlocking; everything else
// routes to the parent's no-op DataStore (never collected in this test).
// ---------------------------------------------------------------------------

internal class FakePreprocessSettings(
    initialRules: Set<String> = EngineProfiles.defaultsFor("kitten-direct-v0_8"),
) : SettingsRepository(NoOpPreferencesDataStoreForService) {
    private val rules = MutableStateFlow(initialRules)
    override fun enabledRules(engineName: String): Flow<Set<String>> = rules
    override suspend fun setEnabledRules(engineName: String, rules: Set<String>) {
        this.rules.value = rules
    }

    // TtsRouter.resolveAlias calls settings.primaryAliasId.first() —
    // the parent's flow is built on the no-op DataStore which emits
    // nothing, causing first() to fail. Override with a real flow that
    // emits null (= no primary set) so the router falls through to
    // "use engine default."
    private val primary = MutableStateFlow<String?>(null)
    override val primaryAliasId: Flow<String?> = primary
    override suspend fun setPrimaryAliasId(value: String?) { primary.value = value }
}

private val NoOpPreferencesDataStoreForService =
    object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
        override val data: Flow<androidx.datastore.preferences.core.Preferences> =
            kotlinx.coroutines.flow.emptyFlow()

        override suspend fun updateData(
            transform: suspend (
                androidx.datastore.preferences.core.Preferences,
            ) -> androidx.datastore.preferences.core.Preferences,
        ): androidx.datastore.preferences.core.Preferences =
            throw UnsupportedOperationException("test stub")
    }

/**
 * [SharedEspeakData] stand-in for the fake engines. They never load, so
 * ensure() is never called — a temp target + no-op copy satisfies the
 * constructor without touching AssetManager.
 */
private fun fakeSharedEspeakData(): app.marmalade.tts.phonemizer.SharedEspeakData =
    app.marmalade.tts.phonemizer.SharedEspeakData(
        targetDir = java.io.File(System.getProperty("java.io.tmpdir"), "espeak-test"),
        dataVersion = "test",
        copyAssets = {},
    )

/** A cloud engine with a saved key: installed; the negotiation tests never ask it to speak. */
internal class FakeCloudEngine : TtsEngine {
    override val engineName: String = CloudApiVoiceCatalog.ENGINE
    override val sampleRate: Int = 24_000

    /** What a synthesis returns; nothing by default (the negotiation tests never synthesize). */
    var nextPcm: ShortArray? = null

    /** If non-null, a synthesis throws this before any audio (the network is down). */
    var synthesizeException: Throwable? = null

    /**
     * If non-null, synthesizeStream emits [nextPcm] as one chunk and THEN
     * throws this — a cloud voice dropping mid-utterance.
     */
    var failAfterFirstChunk: Throwable? = null

    override fun isInstalled(): Boolean = true
    override fun isLoaded(): Boolean = true
    override fun ensureModelLoaded() = Unit
    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): SynthAudio {
        synthesizeException?.let { throw it }
        return SynthAudio(pcm = nextPcm ?: error("not used"), sampleRate = sampleRate)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        expressiveness: Float?,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        emit(synthesize(text, voiceId, speed, phonemizationLanguage, expressiveness, sentencePauseMs))
        failAfterFirstChunk?.let { throw it }
    }

    override fun release() = Unit
}
