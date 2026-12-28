package app.marmalade.tts.service

import android.app.Application
import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.data.liveVoiceId
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.data.PrimaryPointers
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.applyChain
import app.marmalade.tts.audio.shapeWhole
import app.marmalade.tts.audio.watermark.MarkingLatency
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.audio.watermark.WatermarkModel
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.allRetiredVoices
import app.marmalade.tts.data.allRetirements
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.engine.EngineNotInstalledException
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsTest
import app.marmalade.tts.engine.vits.VitsDirectEngine
import app.marmalade.tts.install.VoicePackCatalog
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.Preprocessor
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.sin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.MarkingDelay
import app.marmalade.tts.engine.RenderMeter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
//     * FakePocketEngine    — English Pocket, a JVM-safe subclass overriding
//                             synthesize() so we never touch the ONNX Runtime
//                             session (which won't load in Robolectric). Its
//                             voice files sit on disk (setUp), so the voices
//                             it lists are the real engine's.
//     * FakeVoiceMetaDao    — in-memory stub seeded with PocketVoiceCatalog.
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

// The plain Application: these tests inject by reflection, and each Hilt component the real one
// builds stays in the test JVM's memory (about 1 MB a test).
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MarmaladeTtsServiceTest {

    private companion object {
        const val CALLER = "com.example.reader"
        const val CALLER_UID = 10_999
    }

    private lateinit var service: MarmaladeTtsService
    private lateinit var fakeEngine: FakePocketEngine
    private lateinit var fakeVits: FakeVitsDirectEngine
    private lateinit var fakeDao: FakeVoiceMetaDao
    private lateinit var fakeSettings: FakePreprocessSettings
    private lateinit var preprocessor: Preprocessor

    /** The system locale [LanguageRoute] reads (#134); English unless a test sets it. */
    private var systemLocale: Locale = Locale.ENGLISH

    /** The phone's languages in its order, [systemLocale] first; empty: only it. */
    private var phoneLocales: List<Locale> = emptyList()

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        fakeSettings = FakePreprocessSettings()
        fakeEngine = FakePocketEngine(ctx, fakeSettings)
        // English Pocket installed (a v35 download's speaker projection): what
        // its voice list (installedVoiceKeys) and liveVoiceId's disk check read.
        java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}").apply { mkdirs() }
            .resolve(PocketVoiceLatents.PROJECTION).writeBytes(projection)
        fakeVits = FakeVitsDirectEngine(ctx)
        // Seed both catalogs so the engine-routing tests can resolve a
        // pocket-tts-en-v2026_04:* or vits-marmalade-v1:* voice through the
        // DAO lookup. The VITS rows stay out of the negotiation surfaces until
        // the fake reports a pack installed — see the VITS suite below.
        // Pocket languages' rows come with installPocket, cloud rows with
        // installCloudVoices.
        fakeDao = FakeVoiceMetaDao(
            PocketVoiceCatalog.voices +
                VitsVoiceCatalog.voices,
        )
        preprocessor = Preprocessor()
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
        // registry holding the two fakes most tests route to (English Pocket,
        // VITS), the DAO/preprocessor/settings/router, and effectResolver.
        // Tests that need a Pocket language or the cloud engine add it
        // ([register]).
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
        // Asked whether a download hint's engine is being fetched (#334); nothing is.
        setField(
            service,
            "installer",
            app.marmalade.tts.install.EngineInstaller(
                { java.io.File(ctx.filesDir, "engines") },
                object : app.marmalade.tts.install.NativeEngineHandle { override fun release(engineName: String) = Unit },
                { error("no downloads in these tests") },
            ),
        )
        // effectResolver is only touched on the alias-routing branch, which
        // these tests don't hit (explicit voices / no primary alias). Set a
        // dry resolver anyway so the lateinit is initialised defensively.
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = emptyList()
        })
        // Real detector against the shipped table — the auto-detect tests
        // are about the service's routing decisions, and a fake detector
        // would only pin the fake. Read off disk rather than through
        // Robolectric's asset manager, which doesn't serve this module's
        // assets to unit tests.
        setField(service, "languageRoute", languageRoute)
        // No alias and no app route: an installed voice speaks (row 6).
        wireAliases(EmptyMappingDao, EmptyAliasDao)
        // The binder's caller when a test asks for a default name: the app its requests come from.
        service.callingUid = { CALLER_UID }
        // onLoadLanguage fires the background warm-up; the fakes' own
        // ensureModelLoaded loads nothing.
        // onSynthesizeText brackets every synthesis with residency
        // begin/end. Nothing to evict here — an empty releaser map keeps
        // the policy inert while the lateinit stays satisfied.
        setField(service, "residency", EngineResidency(
            releasers = emptyMap(),
            keepaliveMode = { KeepaliveMode.Off },
            clock = { 0L },
        ))
        setField(
            service,
            "engineWarmup",
            EngineWarmup(
                EngineRegistry(listOf(fakeEngine, fakeVits)),
            ),
        )
    }

    private val languageRoute =
        LanguageRoute(LangDetector(java.io.File("src/main/assets/langdetect.tab").readLines(), systemCjk = null)) { systemLocale }

    private var wiredMappings: app.marmalade.tts.data.db.AppAliasMappingDao = EmptyMappingDao
    private var wiredAliases: app.marmalade.tts.data.db.VoiceAliasDao = EmptyAliasDao

    /** The aliases and app routes the service sees; [fakeSettings] holds the primary pointers. */
    private fun wireAliases(mappingDao: app.marmalade.tts.data.db.AppAliasMappingDao, aliasDao: app.marmalade.tts.data.db.VoiceAliasDao) {
        wiredMappings = mappingDao
        wiredAliases = aliasDao
        val files = ApplicationProvider.getApplicationContext<Context>().filesDir
        val primaryAliases = PrimaryAliasRepository(
            fakeSettings, aliasDao, mappingDao, fakeDao, EngineFilesSignal(),
            works = { emptyVoiceOf(it, files) == null },
            live = { liveVoiceId(it, files) },
            home = languageRoute::localeLanguage,
            spokenByUser = { setOf(languageRoute.localeLanguage()) },
            phoneLanguages = { phoneLocales.ifEmpty { listOf(systemLocale) }.map { it.language } },
        )
        setField(service, "primaryAliases", primaryAliases)
    }

    /** Engines a test added beside the English Pocket and VITS fakes ([register]). */
    private val extraEngines = mutableListOf<TtsEngine>()

    /** Put [engine] in the service's registry beside the fakes setUp wires. */
    private fun register(engine: TtsEngine) {
        extraEngines += engine
        registerEngines()
    }

    private fun registerEngines() {
        setField(service, "engines", EngineRegistry(listOf(fakeEngine, fakeVits) + extraEngines))
    }

    private val projection = PocketVoiceLatentsTest.npy(intArrayOf(32, 1024), FloatArray(32 * 1024))

    /**
     * Model a build with no latent for [key] (a withheld voice): no Pocket
     * engine can speak it (#241: a download no longer lacks single voices).
     */
    private fun dropLatent(key: String) {
        PocketVoiceLatents.keys -= key
    }

    /** How many of [rows] have a latent in the APK, so a v35 download can speak them. */
    private fun withLatent(rows: List<VoiceMeta>): Int = rows.count { it.id.substringAfter(':') in PocketVoiceLatents.keys }

    private val englishDefault = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID
    private val ramone = PocketVoiceCatalog.voiceId("ramone")

    /** The primary alias's voice in [installPocketPrimary]: English Pocket, not its default. */
    private val kathleen = PocketVoiceCatalog.voiceId("kathleen")

    /**
     * Pocket language [engines] installed: a v35 download laid out on disk the
     * way [PocketEngine.isInstalled] checks it (graphs, tokenizer, bundle.json,
     * the speaker projection), the real engine in the registry, its rows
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
            dir.mkdirs()
            for (name in listOf("tokenizer.model", "bos_before_voice.npy")) java.io.File(dir, name).writeText("x")
            for (g in listOf("text_conditioner", "mimi_decoder", "flow_lm_main_int8", "flow_lm_flow")) {
                java.io.File(dir, "$g.onnx").writeText("x")
            }
            java.io.File(dir, "bundle.json").writeText(
                """{"sample_rate": 24000, "frame_rate": 12.5, "samples_per_frame": 1920, "latent_dim": 32,
                   "conditioning_dim": 1024, "max_token_per_chunk": 50, "model_recommended_frames_after_eos": null,
                   "onnx_files": {"text_conditioner": "text_conditioner.onnx",
                   "mimi_decoder": "mimi_decoder.onnx", "flow_lm_main": "flow_lm_main_int8.onnx",
                   "flow_lm_flow": "flow_lm_flow.onnx"},
                   "flow_lm_state_manifest": [], "mimi_state_manifest": []}""",
            )
            java.io.File(dir, PocketVoiceLatents.PROJECTION).writeBytes(projection)
            val rows = PocketLanguages.byEngine(engine)?.voices ?: PocketVoiceCatalog.voices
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
        service.resolveSpeaker(request)

    private object EmptyMappingDao : app.marmalade.tts.data.db.AppAliasMappingDao {
        override fun getAll(): kotlinx.coroutines.flow.Flow<List<app.marmalade.tts.data.db.AppAliasMapping>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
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
        override suspend fun insert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
        override suspend fun update(alias: app.marmalade.tts.data.db.VoiceAlias) = 0
        override suspend fun delete(id: String) = Unit
        override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
        override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
    }

    // -- 1. happy path: start → audioAvailable* → done --------------------

    @Test
    fun onSynthesizeText_happyPath_callOrderIsStartAudioAvailableDone() {
        // Explicit Pocket voice → routes to the Pocket engine. Seed the
        // Pocket fake with PCM and assert the synth call order.
        val sampleCount = 48_000
        fakeEngine.nextPcm = ShortArray(sampleCount) { (it and 0xFF).toShort() }

        val callback = FakeSynthesisCallback()
        val request = pickedAlias("hello world", englishDefault)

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

        // The Pocket fake was hit; the VITS fake was not.
        assertEquals(
            "a Pocket voice should route to the Pocket engine",
            1,
            fakeEngine.calls.size,
        )
        assertEquals(
            "a Pocket voice should NOT touch the vits engine",
            0,
            fakeVits.calls.size,
        )
    }

    // -- 2. engine not installed → callback.error() exactly once ----------

    @Test
    fun onSynthesizeText_engineNotInstalled_callsErrorExactlyOnce() {
        // An app's alias on a VITS voice → VITS engine. Configure that fake to throw.
        onlyAVitsVoiceCanSpeak()
        fakeVits.installedPacks = listOf(chaowenPack)
        fakeVits.synthesizeException = EngineNotInstalledException(VitsVoiceCatalog.ENGINE)

        val callback = FakeSynthesisCallback()
        val request = pickedAlias("hello world", chaowenVoiceId)

        service.onSynthesizeText(request, callback)

        val events = callback.events
        // An alias's start() waits for its first audio (StartAtFirstAudio:
        // a stand-in may speak at another rate, q11). Nobody stands in here,
        // so exactly one Error, no Start, and the done() that tells the
        // client when nothing started.
        assertEquals(
            "Expected exactly one Error event, got $events",
            1,
            events.count { it is FakeSynthesisCallback.Event.Error },
        )
        assertTrue("no start, got $events", events.none { it is FakeSynthesisCallback.Event.Start })
        assertEquals(FakeSynthesisCallback.Event.Done, events.last())
    }

    // -- 3. chunking respects maxBufferSize -------------------------------

    @Test
    fun onSynthesizeText_audioChunkingRespectsMaxBufferSize() {
        // Explicit Pocket voice → Pocket engine.
        val sampleCount = 100_000
        val expectedBytes = sampleCount * 2 // PCM16
        fakeEngine.nextPcm = ShortArray(sampleCount) { (it and 0xFF).toShort() }

        val maxBuf = 8192
        val callback = FakeSynthesisCallback(maxBufferSize = maxBuf)
        val request = pickedAlias("a longer sentence to synthesize", englishDefault)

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
    fun onSynthesizeText_pocketVoiceRoutesToThePocketEngine() {
        // Explicit Pocket voiceName on the request — service must dispatch
        // to the Pocket engine, never touching VITS.
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        val request = pickedAlias("hello pocket", ramone)

        service.onSynthesizeText(request, callback)

        assertEquals(
            "a pocket-tts-en-v2026_04:* voiceName should hit the Pocket engine exactly once",
            1,
            fakeEngine.calls.size,
        )
        assertEquals(
            "a pocket-tts-en-v2026_04:* voiceName should NOT touch the vits engine",
            0,
            fakeVits.calls.size,
        )
        // The voice id passed to the engine must round-trip unchanged.
        assertEquals(ramone, fakeEngine.calls.single().second)
    }

    // -- Kokoro's and Kitten's voices, gone to other engines (#171, #209, #235)

    @After
    fun removeEnginesOnDisk() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines").deleteRecursively()
        PocketVoiceLatents.keys = PocketVoiceLatentsData.voices.keys
    }

    /**
     * q10 (Max 2026-12-05): a voice an app saved that is no listed alias (a
     * 1.3.x voice id, a voice id 2.0.0 test builds listed, #328's cloud
     * `@language` name) doesn't load, and a request naming one gets normal
     * routing: the app's routed alias, else the language's primary. No
     * gender-matched stand-in.
     */
    @Test
    fun q10_aVoiceNameThatIsNoAliasDoesNotLoad_andARequestNamingOneIsRoutedAsNoName() {
        installPocketPrimary()
        val names = listOf(
            RetiredKokoro.voiceId("af_sky"), RetiredKitten.voiceId("Bruno"), RetiredKitten.voiceId("Bella"),
            englishDefault, ramone, "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy@de",
        )
        for (name in names) {
            assertEquals(name, TextToSpeech.ERROR, service.onLoadVoice(name))
            assertEquals(name, TextToSpeech.ERROR, service.onIsValidVoiceName(name))
            assertEquals(name, kathleen, resolve(newRequestWithVoice("hello", name)).voiceId)
        }
        assertEquals(listOf("primary"), service.onGetVoices().map { it.name })
        // An app routed to an alias: that alias.
        installRoutes(alias("alba", englishDefault), alias("kath", kathleen))
        for (name in names) assertEquals(name, englishDefault, resolve(fromCaller().also { setVoiceName(it, name) }).voiceId)
    }

    /** #180: a retired voice still in Room (before start-up's migration deletes it) is no voice system TTS may use. */
    @Test
    fun aRetiredVoiceStillInRoomIsNotOnThePhone() {
        val stale = allRetirements.keys.filter {
            it.startsWith("${RetiredKokoro.ENGINE}:") || it.startsWith("${RetiredKitten.ENGINE}:")
        }
        assertTrue(stale.any { it.startsWith("${RetiredKitten.ENGINE}:") })
        val rows = stale.map { cloudAlice.copy(id = it) } + cloudAlice
        val usable = MarmaladeTtsService.advertisableVoices(rows, { true }, { emptySet() }, { emptySet() }).map { it.id }
        assertEquals(listOf(cloudAlice.id), usable)
    }

    @Test
    fun anAliasOnAKokoroVoiceIsSpokenByItsPickOnPocket() {
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        val names = listOf(RetiredKokoro.voiceId("af_bella"), RetiredKokoro.voiceId("am_echo"))

        for (name in names) service.onSynthesizeText(pickedAlias("hello", name), FakeSynthesisCallback())

        assertEquals(names.map { RetiredKokoro.retirements.getValue(it).target }, fakeEngine.calls.map { it.second })
        assertTrue(fakeEngine.calls.all { it.second.startsWith("${PocketVoiceCatalog.ENGINE}:") })
    }

    @Test
    fun anAliasOnAKokoroVoiceSpeaksEnglishsDefaultForItsGender() {
        fun resolved(name: String) = service.resolveSpeaker(pickedAlias("hello", name)).voiceId
        // #269: English women Kathleen, men Alba (the app's default voice), American and British alike.
        assertEquals(kathleen, resolved(RetiredKokoro.voiceId("af_heart")))
        assertEquals(englishDefault, resolved(RetiredKokoro.voiceId("am_adam")))
        assertEquals(englishDefault, resolved(RetiredKokoro.voiceId("bm_lewis")))
    }

    /** #235: an alias still on one of 1.3.x's Kitten voices speaks the voice its retirement picked. */
    @Test
    fun anAliasOnARetiredKittenVoiceIsSpokenByItsReplacement() {
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        val bruno = RetiredKitten.voiceId("Bruno")

        service.onSynthesizeText(pickedAlias("hello", bruno), FakeSynthesisCallback())

        // #269: a Kitten man speaks Alba, a woman Kathleen.
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(kathleen, service.resolveSpeaker(pickedAlias("hello", RetiredKitten.voiceId("Luna"))).voiceId)
    }

    @Test
    fun anAliasOnAFrenchKokoroVoiceSpeaksItsPickOnPocketFrench() {
        // #209: a French Kokoro voice and Kokoro German's Thorsten speak the
        // same speaker on Pocket French and German (RetiredKokoro's SAME_SPEAKER).
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine)

        fun resolved(name: String) = service.resolveSpeaker(pickedAlias("hello", name)).voiceId
        fun pick(name: String) = RetiredKokoro.retirements.getValue(name).target
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val thorsten = "${RetiredKokoro.GERMAN_ENGINE}:thorsten"
        assertEquals(PocketLanguages.FRENCH.engine, pick(siwis).substringBefore(':'))
        assertEquals(pick(siwis), resolved(siwis))
        assertEquals(PocketLanguages.GERMAN.engine, pick(thorsten).substringBefore(':'))
        assertEquals(pick(thorsten), resolved(thorsten))
    }

    // -- voices retired for consent (#160): every engine, by name ------------

    /**
     * Every retired id system TTS offered whose replacement it can speak, by
     * engine (not the developer twin's: its VCTK ids go to production Pocket, #198).
     * Kokoro's and Kitten's included: system TTS offered both Kokoro engines
     * until #209 removed them, and Kitten until #235, so a client may have
     * saved one of their voices.
     */
    private fun systemTtsRetirements(): Map<String, String> {
        fakeDao.rows += PocketLanguages.all.flatMap { it.voices }.associateBy { it.id }
        return allRetiredVoices.filter { (old, to) ->
            val engine = old.substringBefore(':')
            (EngineRegistry.isSystemTtsEngine(engine) || engine in RetiredKokoro.ENGINES || engine in RetiredKitten.ENGINES) &&
                EngineRegistry.isSystemTtsEngine(to.substringBefore(':'))
        }
    }

    /** q10: a voice an app saved that was retired for consent (#160), on any engine, is no alias: it doesn't load. */
    @Test
    fun anAppThatSavedAVoiceRetiredForConsentGetsError() {
        val all = systemTtsRetirements()
        // Both Kokoros (every voice, #209), Kitten (every voice, #235), English
        // Pocket, every Pocket language (#259: the voices of other languages) and VITS all have some.
        assertEquals(
            setOf(PocketVoiceCatalog.ENGINE, VitsVoiceCatalog.ENGINE, RetiredKitten.ENGINE) + RetiredKokoro.ENGINES +
                PocketLanguages.all.map { it.engine },
            all.keys.map { it.substringBefore(':') }.toSet(),
        )
        installPocket(*PocketLanguages.all.map { it.engine }.toTypedArray())
        for (old in all.keys) {
            assertEquals(old, TextToSpeech.ERROR, service.onLoadVoice(old))
            assertEquals(old, TextToSpeech.ERROR, service.onIsValidVoiceName(old))
        }
    }

    /**
     * #294, #343: an alias that can't speak here isn't listed, so its name
     * gets ERROR and the client's framework keeps the voice it had.
     */
    @Test
    fun onLoadVoice_refusesAnAliasThatCannotSpeakHere() {
        fakeDao.rows += PocketLanguages.all.flatMap { it.voices }.associateBy { it.id }
        aliasesOn(
            // A 1.3.x Kokoro Hindi voice: it maps onto Pocket Hindi, hidden in 2.0.0 (#264).
            alias("Asha", RetiredKokoro.voiceId("hf_alpha")),
            // A voice whose engine isn't downloaded: French Pocket's Estelle, French not installed.
            alias("Estelle", PocketLanguages.FRENCH.voiceId("estelle")),
            alias("Alba", englishDefault),
        )
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice("Asha"))
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice("Estelle"))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice("Alba"))
        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
    }

    // -- #294: what's listed must load ------------------------------------------
    //
    // The framework's setLanguage asks onGetDefaultVoiceNameFor, then loads that
    // voice, and reports LANG_NOT_SUPPORTED if the load fails. So every alias
    // onGetVoices lists, and every default answer, must pass onLoadVoice.

    private fun assertEveryAdvertisedVoiceLoads(state: String) {
        val listed = service.onGetVoices()
        assertTrue("$state: something is listed", listed.isNotEmpty())
        for (voice in listed) {
            assertEquals("$state: ${voice.name}", TextToSpeech.SUCCESS, service.onLoadVoice(voice.name))
        }
        val locales = listed.map { it.locale }.distinct() + listOf(Locale.US, Locale.UK, Locale.FRANCE, Locale.GERMANY, Locale.JAPAN)
        for (locale in locales) {
            val country = runCatching { locale.isO3Country }.getOrDefault("")
            val name = service.onGetDefaultVoiceNameFor(locale.isO3Language, country, "")
            if (name.isNotEmpty()) assertEquals("$state: default for $locale, $name", TextToSpeech.SUCCESS, service.onLoadVoice(name))
        }
    }

    @Test
    fun everyListedVoiceLoads_withPocketLanguagesAndAVitsPack() {
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines/${VitsVoiceCatalog.ENGINE}/packs/$chaowenPack").mkdirs()
        fakeVits.installedPacks = listOf(chaowenPack)
        aliasesOn(
            alias("Alba", englishDefault), alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId),
            alias("Thorsten", PocketLanguages.GERMAN.defaultVoiceId), alias("Chaowen", chaowenVoiceId),
        )
        assertEveryAdvertisedVoiceLoads("English, French, German Pocket + a VITS pack")
        // Chaowen's pack is hidden with Chinese (#264), so its alias isn't listed.
        assertEquals(setOf("Alba", "Estelle", "Thorsten"), service.onGetVoices().map { it.name }.toSet())
    }

    @Test
    fun everyListedVoiceLoads_withCloudVoices() {
        installCloudVoices("af_heart", "bf_alice")
        fakeSettings.keys.value = mapOf("venice" to "k")
        aliasesOn(alias("Alba", englishDefault), alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("de"))
        assertEveryAdvertisedVoiceLoads("cloud key")
        assertEquals(setOf("Alba", "Heart"), service.onGetVoices().map { it.name }.toSet())
    }

    @Test
    fun everyListedVoiceLoads_forAScreenReaderGraceUser_keptKittenAndSiwis() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        val siwis = KokoroDirectVoiceCatalog.voiceId("ff_siwis")
        try {
            // A grace user has no English Pocket that speaks: one would be Bella's replacement and end her (#342).
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/${PocketVoiceLatents.PROJECTION}").delete()
            for (engine in listOf(KittenDirectVoiceCatalog.ENGINE, KokoroDirectVoiceCatalog.ENGINE)) {
                java.io.File(ctx.filesDir, "engines/$engine").mkdirs()
                register(FakeDiskEngine(engine))
            }
            app.marmalade.tts.data.ScreenReaderGrace.write(ctx.filesDir, setOf(bella, siwis))
            fakeDao.rows += (KittenDirectVoiceCatalog.voices + KokoroDirectVoiceCatalog.voices).associateBy { it.id }
            aliasesOn(alias("Bella", bella), alias("Siwis", siwis))

            assertEquals(setOf("Bella", "Siwis"), service.onGetVoices().map { it.name }.toSet())
            assertEveryAdvertisedVoiceLoads("grace: Kitten Bella and Siwis kept")
            // A kept Kitten voice loads by its alias's name; apps load aliases, never a voice id (#343).
            assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice("Bella"))
            assertEquals(TextToSpeech.ERROR, service.onLoadVoice(bella))
            assertEquals(TextToSpeech.ERROR, service.onLoadVoice(KittenDirectVoiceCatalog.voiceId("Leo")))
            // Siwis's alias counts for every language she reads (#267).
            assertEquals("Siwis", service.onGetDefaultVoiceNameFor("ita", "", ""))
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.SIWIS_LANGUAGES_FILE).delete()
        }
    }

    /** Small Pocket (developer-only, so never listed to apps today) lists a voice only with its files, as canSpeakOnDisk asks. */
    @Test
    fun smallPocketIsListedPerVoiceLikeEveryPocket() {
        val rows = SmallPocket.voices
        val key = rows.first().id.substringAfter(':')
        fun listed(present: Set<String>) = MarmaladeTtsService.advertisableVoices(rows, { true }, { present }, { emptySet() }).map { it.id }
        assertEquals(emptyList<String>(), listed(emptySet()))
        assertEquals(listOf(rows.first().id), listed(setOf(key)))
    }

    private fun alias(id: String, voiceId: String) = app.marmalade.tts.data.db.VoiceAlias(
        name = id, id = id, engine = voiceId.substringBefore(':'), voiceId = voiceId,
        speed = 1f, effectPreset = "NONE", createdAt = 0L,
    )

    /**
     * What Android says about [CALLER_UID]: one app, or the [packages] it can
     * tell us of that share a user id (`sharedUserId`), whose name is
     * "<id>:<app id>" and no package's.
     */
    private fun behindCallerUid(vararg packages: String, shared: Boolean = packages.size > 1, uid: Int = CALLER_UID) {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        org.robolectric.Shadows.shadowOf(ctx.packageManager).apply {
            setNameForUid(uid, if (shared) "com.example.shared:$uid" else packages.single())
            setPackagesForUid(uid, *packages)
        }
    }

    /**
     * An app (uid [CALLER_UID], package [CALLER]) routed to [perApp]; [primary]
     * set as the primary when given; [others] after them in the alias list.
     */
    private fun installRoutes(
        perApp: app.marmalade.tts.data.db.VoiceAlias,
        primary: app.marmalade.tts.data.db.VoiceAlias?,
        others: List<app.marmalade.tts.data.db.VoiceAlias> = emptyList(),
    ) {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        behindCallerUid(CALLER)
        val rows = (listOfNotNull(perApp, primary) + others).sortedBy { it.createdAt }
        val aliasDao = object : app.marmalade.tts.data.db.VoiceAliasDao {
            override fun getAll() = kotlinx.coroutines.flow.flowOf(rows)
            override suspend fun findById(id: String) = rows.firstOrNull { it.id == id }
            override suspend fun findByName(name: String) = rows.firstOrNull { it.name == name }
            override suspend fun upsert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
            override suspend fun insert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
            override suspend fun update(alias: app.marmalade.tts.data.db.VoiceAlias) = 0
            override suspend fun delete(id: String) = Unit
            override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
            override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
        }
        val mapping = app.marmalade.tts.data.db.AppAliasMapping(CALLER, perApp.id, null, 0L)
        val mappingDao = object : app.marmalade.tts.data.db.AppAliasMappingDao {
            override fun getAll() = kotlinx.coroutines.flow.flowOf(listOf(mapping))
            override suspend fun upsert(mapping: app.marmalade.tts.data.db.AppAliasMapping) = Unit
            override suspend fun delete(packageName: String) = Unit
            override suspend fun releaseAppsRoutedTo(aliasName: String) = Unit
            override suspend fun deleteOrphans() = Unit
        }
        primary?.let { fakeSettings.setOldPrimary(it.id) }
        wireAliases(mappingDao, aliasDao)
    }

    /** A request from the routed app ([installRoutes]). */
    private fun fromCaller(text: String = "hello", uid: Int = CALLER_UID): SynthesisRequest =
        SynthesisRequest(text, Bundle()).also { req ->
            SynthesisRequest::class.java.getDeclaredField("mCallerUid").apply { isAccessible = true }.setInt(req, uid)
        }

    private val hindiVoice = RetiredKokoro.voiceId("hf_alpha")

    /** #302C (Max 2026-12-01): an app's alias that can't speak falls back to a working primary. */
    @Test
    fun anAppsAliasWithNoVoiceFallsBackToAWorkingPrimary() {
        val greta = alias("greta", hindiVoice)
        val alba = alias("alba", englishDefault)
        installRoutes(greta, alba)
        val params = service.resolveSpeaker(fromCaller())
        assertEquals(englishDefault, params.voiceId)
        assertEquals(SpeechNotices.FellBack(greta, alba.name), params.fellBack)
        assertNull(params.emptyAlias)
    }

    /**
     * A German request on an English phone with no German voice (or no
     * request language at all) is unclear text, so the phone's language
     * decides (#319): an installed English voice speaks for the app's empty
     * alias. Until then nobody did.
     */
    @Test
    fun anAppsAliasWithNoVoice_anInstalledVoiceOfThePhonesLanguageSpeaks() {
        val greta = alias("greta", hindiVoice)
        installRoutes(greta, null)
        for (request in listOf(fromCaller(), fromCallerIn("deu", "DEU"))) {
            val params = service.resolveSpeaker(request)
            assertEquals(englishDefault, params.voiceId)
            assertEquals(greta, params.fellBack?.from)
            assertNull(params.emptyAlias)
        }
    }

    /** #302C: with no working voice nothing stands in; the app's alias speaks, fails, and is named for its notice (#302B). */
    @Test
    fun anAppsAliasWithNoVoiceAndNoWorkingPrimarySpeaksItselfAndIsNamed() {
        uninstallEverything()
        val greta = alias("greta", hindiVoice)
        for (primary in listOf(null, alias("rasa", RetiredKokoro.voiceId("hm_omega")))) {
            installRoutes(greta, primary)
            val params = service.resolveSpeaker(fromCaller())
            // Greta's own voice (as its replacement on hidden Hindi), not English.
            assertEquals(app.marmalade.tts.data.liveVoiceId(hindiVoice, ApplicationProvider.getApplicationContext<Context>().filesDir), params.voiceId)
            assertEquals(greta, params.emptyAlias)
            assertNull(params.fellBack)
        }
    }

    /** An app's alias that speaks is used as before, with nothing to report. */
    @Test
    fun anAppsWorkingAliasIsUsedWithNothingToReport() {
        val ramoneAlias = alias("ramone", ramone)
        installRoutes(ramoneAlias, alias("alba", englishDefault))
        val params = service.resolveSpeaker(fromCaller())
        assertEquals(ramone, params.voiceId)
        assertNull(params.fellBack)
        assertNull(params.emptyAlias)
    }

    // -- #305 L2/L3: a stop before synthesis starts, a failure before the try --

    /** #305 L2: a stop while the engine's residency is being set up (it can wait on a release) cancels the request. */
    @Test
    fun aStopDuringBeginSynthCancelsTheRequest() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        var stopped = false
        setField(service, "residency", EngineResidency(
            releasers = emptyMap(),
            keepaliveMode = { KeepaliveMode.Off },
            clock = { if (!stopped) { stopped = true; service.onStop() }; 0L },
        ))
        val callback = FakeSynthesisCallback()

        service.onSynthesizeText(pickedAlias("hello", ramone), callback)

        assertTrue(stopped)
        assertTrue(fakeEngine.calls.isEmpty())
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.AudioAvailable })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    /** #305 L2: a stop while the request is still resolving its voice (before synthJob exists) cancels it too. */
    @Test
    fun aStopDuringVoiceResolutionCancelsTheRequest() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        installPocketPrimary()
        var stopped = false
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> {
                stopped = true
                service.onStop()
                return emptyList()
            }
        })
        val callback = FakeSynthesisCallback()

        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

        assertTrue(stopped)
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    /** #305 L2: a stop of the last request doesn't cancel the next one. */
    @Test
    fun aStopOfTheLastRequestDoesNotCancelTheNext() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        service.onStop()

        service.onSynthesizeText(pickedAlias("hello", ramone), FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
    }

    /** #305 L3: a failure while resolving the voice (a DB read) fails the request instead of crashing. */
    @Test
    fun aFailureBeforeSynthesisFailsTheRequest() {
        installPocketPrimary()
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> =
                throw android.database.sqlite.SQLiteException("disk I/O error")
        })
        val callback = FakeSynthesisCallback()

        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

        assertTrue(callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
        assertTrue(fakeEngine.calls.isEmpty())
    }

    // -- #302E: who stands in for an alias that can't speak ------------------

    /** A request from the routed app ([installRoutes]) in [language] (ISO-639-3, as the framework sends it). */
    private fun fromCallerIn(language: String, country: String = ""): SynthesisRequest =
        fromCaller().also { setLanguage(it, language, country) }

    private val germanDefault get() = PocketLanguages.GERMAN.defaultVoiceId

    /** Step 1: the primary works and speaks the request's language. */
    @Test
    fun standIn_step1_thePrimaryWhenItSpeaksTheLanguage() {
        val greta = alias("greta", hindiVoice)
        val alba = alias("alba", englishDefault)
        installPocket(PocketLanguages.GERMAN.engine)
        installRoutes(greta, alba)
        val params = service.resolveSpeaker(fromCallerIn("eng", "USA"))
        assertEquals(englishDefault, params.voiceId)
        assertEquals(SpeechNotices.FellBack(greta, "alba"), params.fellBack)
    }

    /** Step 2: the primary doesn't speak the language, an installed engine's default voice does, with the alias's speed. */
    @Test
    fun standIn_step2_anInstalledEnginesDefaultVoiceOfTheLanguage() {
        val greta = alias("greta", hindiVoice).copy(speed = 1.3f)
        installPocket(PocketLanguages.GERMAN.engine)
        installRoutes(greta, alias("alba", englishDefault))
        val params = service.resolveSpeaker(fromCallerIn("deu", "DEU"))
        assertEquals(germanDefault, params.voiceId)
        assertEquals(1.3f, params.speed)
        val name = fakeDao.rows.getValue(germanDefault).displayName
        assertEquals(SpeechNotices.FellBack(greta, name), params.fellBack)
        assertNull(params.emptyAlias)
    }

    /**
     * Step 1b (#314, Max 2026-12-01): the primary doesn't speak the language,
     * the user's own Spanish alias does: it stands in with its own voice and
     * speed before Pocket Spanish's default voice, and the notice names it.
     */
    @Test
    fun standIn_step1b_theUsersOwnAliasOfTheLanguage() {
        val greta = alias("greta", hindiVoice).copy(speed = 1.3f)
        val spanish = languageAlias("lucia", spanishOthers.first(), createdAt = 1, speed = 0.9f)
        installPocket(PocketLanguages.SPANISH.engine)
        installRoutes(greta, alias("alba", englishDefault), others = listOf(spanish))
        val params = service.resolveSpeaker(fromCallerIn("spa", "ESP"))
        assertEquals(spanish.voiceId, params.voiceId)
        assertEquals(0.9f, params.speed)
        assertEquals(SpeechNotices.FellBack(greta, "lucia"), params.fellBack)
        assertNull(params.emptyAlias)
    }

    /** Step 1b never picks a cloud alias, nor one whose voice can't speak: Pocket Spanish's default stands in. */
    @Test
    fun standIn_step1b_neverACloudAliasNorOneThatCantSpeak() {
        register(FakeCloudEngine())
        fakeDao.rows[cloudFrench.id] = cloudFrench
        val greta = alias("greta", hindiVoice)
        val cloud = languageAlias("cloud", cloudFrench.id, createdAt = 1)
        // Both before the first request: the service lists the DAO's rows once.
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.SPANISH.engine)
        installRoutes(greta, alias("alba", englishDefault), others = listOf(cloud))
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, service.resolveSpeaker(fromCallerIn("fra", "FRA")).voiceId)

        val silentVoice = spanishOthers.first()
        dropLatent(silentVoice.substringAfter(':'))
        installRoutes(greta, alias("alba", englishDefault), others = listOf(languageAlias("silent", silentVoice, createdAt = 1)))
        assertEquals(PocketLanguages.SPANISH.defaultVoiceId, service.resolveSpeaker(fromCallerIn("spa", "ESP")).voiceId)
    }

    /** A Spanish request with an empty Hindi primary: Spanish's own primary is asked, so it speaks for nobody (#319). */
    @Test
    fun standIn_forAnEmptyPrimary_theUsersAliasOfTheLanguage() {
        val spanish = languageAlias("lucia", spanishOthers.first(), createdAt = 1)
        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = hindiVoice, phonemizationLanguage = null, others = listOf(spanish))
        installPocket(PocketLanguages.SPANISH.engine)
        val params = service.resolveSpeaker(newRequestWithLanguage(spanishText, "spa", "ESP"))
        assertEquals(spanish.voiceId, params.voiceId)
        assertNull(params.fellBack)
    }

    /** Step 3: no engine speaks the language; the working primary speaks it anyway (an accent beats silence). */
    @Test
    fun standIn_step3_thePrimaryInAnyLanguage() {
        val greta = alias("greta", hindiVoice)
        installRoutes(greta, alias("alba", englishDefault))
        val params = service.resolveSpeaker(fromCallerIn("deu", "DEU"))
        assertEquals(englishDefault, params.voiceId)
        assertEquals(SpeechNotices.FellBack(greta, "alba"), params.fellBack)
    }

    /** Step 4: no voice at all; the alias speaks, fails and is named for "has no voice". */
    @Test
    fun standIn_step4_noneAndTheRequestFails() {
        uninstallEverything()
        val greta = alias("greta", hindiVoice)
        installRoutes(greta, null)
        val params = service.resolveSpeaker(fromCallerIn("deu", "DEU"))
        assertEquals(greta, params.emptyAlias)
        assertNull(params.fellBack)
    }

    /** The primary itself can't speak: no alias stands in for it, an engine's default voice of the language does. */
    @Test
    fun standIn_forAnEmptyPrimary_anEnginesDefaultVoice_andTheSilentNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        val german = "${PocketLanguages.GERMAN.engine}:${app.marmalade.tts.data.SharedVoices.forEngine(PocketLanguages.GERMAN.engine).first().key}"
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = german, phonemizationLanguage = null)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(newRequestWithLanguage("hello", "eng", "USA"), FakeSynthesisCallback())

        assertEquals(englishDefault, fakeEngine.calls.single().second)
        val name = fakeDao.rows.getValue(englishDefault).displayName
        assertEquals("$name is speaking for primary", org.robolectric.Shadows.shadowOf(shade.allNotifications.single()).contentTitle)
    }

    /**
     * #304 review H1: a TalkBack user whose 1.3.x primary is on English
     * Pocket (its old download can't speak until updated) and whose grace
     * period kept Kitten's Bella hears Bella, with the grace warning first,
     * instead of silence.
     */
    @Test
    fun standIn_h1_aGraceUsersKeptBellaSpeaksForAPrimaryOnAnOldEnglishPocket() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        try {
            // The 1.3.x English Pocket download: no speaker projection, so it can't speak.
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/${PocketVoiceLatents.PROJECTION}").delete()
            java.io.File(ctx.filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            app.marmalade.tts.data.ScreenReaderGrace.write(ctx.filesDir, setOf(bella))
            val kitten = RecordingEngine(KittenDirectVoiceCatalog.ENGINE)
            val warning = app.marmalade.tts.engine.GraceWarning(
                filesDir = ctx.filesDir,
                textFor = { app.marmalade.tts.engine.GraceWarning.WarningText("please install the new engine", null) },
                inCall = { false },
                screenReaders = { emptySet() },
                textLanguage = { "en" },
            )
            register(warning.wrap(kitten))
            fakeDao.rows += KittenDirectVoiceCatalog.voices.associateBy { it.id }
            installPocketPrimary()

            val request = newRequestWithLanguage("hello", "eng", "USA")
            assertEquals(bella, service.resolveSpeaker(request).voiceId)
            service.onSynthesizeText(request, FakeSynthesisCallback())

            // The grace warning plays first, as when Bella speaks directly, then the speech.
            assertEquals("please install the new engine", kitten.texts.first())
            assertEquals(2, kitten.texts.size)
            assertTrue(kitten.texts[1].startsWith("hello"))
            assertTrue(kitten.voices.all { it == bella })
            assertTrue(fakeEngine.calls.isEmpty())
            // The silent notice names the stand-in voice by its display name.
            val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
            assertEquals("Bella is speaking for primary", org.robolectric.Shadows.shadowOf(shade.allNotifications.single()).contentTitle)
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
            java.io.File(ctx.filesDir, app.marmalade.tts.engine.GraceWarning.HEARD_FILE).delete()
        }
    }

    /**
     * #442 1-10: a voice standing in for one that failed runs under the
     * request's own job, as the main path does, so a grace warning the user
     * swiped away isn't stored as heard because its render had finished.
     */
    @Test
    fun standIn_442_aGraceVoiceStandingInRunsUnderTheRequestsJob() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        try {
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}").deleteRecursively()
            java.io.File(ctx.filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            app.marmalade.tts.data.ScreenReaderGrace.write(ctx.filesDir, setOf(bella))
            fakeDao.rows += KittenDirectVoiceCatalog.voices.associateBy { it.id }
            // Italian Pocket is installed and fails to load (no ONNX Runtime here).
            installPocket(PocketLanguages.ITALIAN.engine)
            installPrimary(PocketLanguages.ITALIAN.engine, "${PocketLanguages.ITALIAN.engine}:paola", null)
            val requests = mutableListOf<app.marmalade.tts.engine.SpeechRequest?>()
            val spoken = RecordingEngine(KittenDirectVoiceCatalog.ENGINE)
            register(object : TtsEngine by spoken {
                override fun synthesizeStream(
                    text: String,
                    voiceId: String,
                    speed: Float,
                    phonemizationLanguage: String?,
                    playbackRate: Float,
                    sentencePauseMs: Int,
                ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
                    requests += kotlinx.coroutines.currentCoroutineContext()[app.marmalade.tts.engine.SpeechRequest]
                    // The user swipes on.
                    service.onStop()
                    emit(SynthAudio(ShortArray(2_400) { 1_000 }, sampleRate))
                }
            })

            service.onSynthesizeText(newRequestWithLanguage(italianParagraph, "ita", "ITA"), FakeSynthesisCallback())

            assertEquals("Bella stood in once", 1, requests.size)
            assertNotNull("under the request's job", requests.single())
            assertTrue("the job a stop cancels", requests.single()!!.job.isCancelled)
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
        }
    }

    /**
     * #302G (Max 2026-12-01, "Keep Bella for them"): a TalkBack user set up
     * on 1.3.4 with a Pocket voice (stored as the default too, so nothing
     * names Kitten) and an old English Pocket download. Start-up's decision
     * keeps Bella, and she speaks for the primary, the grace warning first.
     */
    @Test
    fun standIn_302g_aScreenReaderUserWithNoSpeakingVoiceKeepsBellaAndHearsHer() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        try {
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/${PocketVoiceLatents.PROJECTION}").delete()
            java.io.File(ctx.filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            val talkBack = true
            val start = app.marmalade.tts.data.ScreenReaderGrace.updateAtStart(
                ctx.filesDir,
                app.marmalade.tts.data.ScreenReaderGrace.withBellaWhenNothingSpeaks(setOf(kathleen, englishDefault), ctx.filesDir),
                { talkBack },
            )
            assertEquals(setOf(bella), start.kept)

            val kitten = RecordingEngine(KittenDirectVoiceCatalog.ENGINE)
            val warning = app.marmalade.tts.engine.GraceWarning(
                filesDir = ctx.filesDir,
                textFor = { app.marmalade.tts.engine.GraceWarning.WarningText("please install the new engine", null) },
                inCall = { false },
                screenReaders = { emptySet() },
                textLanguage = { "en" },
            )
            register(warning.wrap(kitten))
            fakeDao.rows += KittenDirectVoiceCatalog.voices.associateBy { it.id }
            installPocketPrimary()

            service.onSynthesizeText(newRequestWithLanguage("hello", "eng", "USA"), FakeSynthesisCallback())

            assertEquals("please install the new engine", kitten.texts.first())
            assertTrue(kitten.texts.last().startsWith("hello"))
            assertTrue(kitten.voices.all { it == bella })
            assertTrue(fakeEngine.calls.isEmpty())
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
            java.io.File(ctx.filesDir, app.marmalade.tts.engine.GraceWarning.HEARD_FILE).delete()
        }
    }

    /**
     * #302G step 3b (Max 2026-11-30: grace accents are acceptable): a
     * German-phone TalkBack user whose primary is on an un-updated German
     * Pocket hears the kept Bella reading German (#306 L10),
     * the English warning first, and gets the silent notice.
     */
    @Test
    fun standIn_302g_step3b_aKeptGraceVoiceSpeaksAnyLanguage() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        try {
            // A grace user has no English Pocket that speaks: one would be Bella's replacement and end her (#342).
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/${PocketVoiceLatents.PROJECTION}").delete()
            installPocket(PocketLanguages.GERMAN.engine)
            // The 1.3.x German Pocket download: no speaker projection.
            java.io.File(ctx.filesDir, "engines/${PocketLanguages.GERMAN.engine}/${PocketVoiceLatents.PROJECTION}").delete()
            java.io.File(ctx.filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            app.marmalade.tts.data.ScreenReaderGrace.write(ctx.filesDir, setOf(bella))
            val kitten = RecordingEngine(KittenDirectVoiceCatalog.ENGINE)
            val warning = app.marmalade.tts.engine.GraceWarning(
                filesDir = ctx.filesDir,
                textFor = { app.marmalade.tts.engine.GraceWarning.WarningText("please install the new engine", null) },
                inCall = { false },
                screenReaders = { emptySet() },
                textLanguage = { "en" },
            )
            register(warning.wrap(kitten))
            fakeDao.rows += KittenDirectVoiceCatalog.voices.associateBy { it.id }
            installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = PocketLanguages.GERMAN.defaultVoiceId, phonemizationLanguage = null)

            val request = newRequestWithLanguage("Guten Tag, wie geht es dir heute? Das Wetter ist schön.", "deu", "DEU")
            val params = service.resolveSpeaker(request)
            assertEquals(bella, params.voiceId)
            assertEquals("de", params.phonemizationLanguage) // the resolver has the language already (#319)
            service.onSynthesizeText(request, FakeSynthesisCallback())

            assertEquals("please install the new engine", kitten.texts.first())
            assertNull(kitten.readings.first())
            assertTrue(kitten.texts.last().startsWith("Guten Tag"))
            assertEquals(LangDetector.espeakCodeFor("de", KittenDirectVoiceCatalog.ESPEAK_VOICE), kitten.readings.last())
            assertTrue(kitten.voices.all { it == bella })
            assertEquals("Bella is speaking for primary", org.robolectric.Shadows.shadowOf(shade.allNotifications.single()).contentTitle)
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
            java.io.File(ctx.filesDir, app.marmalade.tts.engine.GraceWarning.HEARD_FILE).delete()
        }
    }

    /** Step 3b's pick, on [MarmaladeTtsService.graceStandIn] itself. */
    @Test
    fun graceStandIn_prefersAKeptVoiceOfTheLanguage_thenBella_andOnlyGraceVoicesThatSpeak() {
        val bellaRow = KittenDirectVoiceCatalog.voices.single { it.id == KittenDirectVoiceCatalog.DEFAULT_VOICE_ID }
        val rosieRow = KittenDirectVoiceCatalog.voices.single { it.id == KittenDirectVoiceCatalog.voiceId("Rosie") }
        val pocket = PocketVoiceCatalog.voices
        assertEquals(bellaRow.id, MarmaladeTtsService.graceStandIn("deu", pocket + rosieRow + bellaRow) { true }?.id)
        assertEquals(rosieRow.id, MarmaladeTtsService.graceStandIn("deu", pocket + rosieRow) { true }?.id)
        assertEquals(rosieRow.id, MarmaladeTtsService.graceStandIn(null, listOf(rosieRow)) { true }?.id)
        // Never a voice that can't speak, never a non-grace voice.
        assertNull(MarmaladeTtsService.graceStandIn("eng", pocket + bellaRow) { false })
        assertNull(MarmaladeTtsService.graceStandIn("eng", pocket) { true })
        if (app.marmalade.tts.data.ScreenReaderGrace.SIWIS_CLEARED) {
            val siwisRow = KokoroDirectVoiceCatalog.voices.single { it.id == app.marmalade.tts.data.ScreenReaderGrace.SIWIS }
            // Siwis reads German (#267): she beats Bella for it, not for English.
            assertEquals(siwisRow.id, MarmaladeTtsService.graceStandIn("deu", listOf(bellaRow, siwisRow)) { true }?.id)
            assertEquals(bellaRow.id, MarmaladeTtsService.graceStandIn("eng", listOf(siwisRow, bellaRow)) { true }?.id)
        }
    }

    /** Step 2's order and gates, on [MarmaladeTtsService.languageStandIn] itself. */
    @Test
    fun languageStandIn_prefersTheOldVoicesEngine_thenCatalogOrder_andKeepsToOfferedEngines() {
        val english = PocketVoiceCatalog.voices
        val kittenBella = KittenDirectVoiceCatalog.voices.first { it.id == KittenDirectVoiceCatalog.voiceId("Bella") }
        val advertised = english + kittenBella
        fun pick(prefer: List<String>, flavor: String = "fdroid", rows: List<VoiceMeta> = advertised, speaks: (String) -> Boolean = { true }) =
            MarmaladeTtsService.languageStandIn("eng", "USA", rows, prefer, speaks, flavor)?.id
        // Catalog order: English Pocket first, its default voice (Alba).
        assertEquals(englishDefault, pick(emptyList()))
        // The old voice's engine first: a grace user's Kitten.
        assertEquals(kittenBella.id, pick(listOf(KittenDirectVoiceCatalog.ENGINE)))
        // An engine whose voices can't speak is skipped.
        assertEquals(kittenBella.id, pick(emptyList(), speaks = { !it.startsWith(PocketVoiceCatalog.ENGINE) }))
        // A hidden language's engine is never a stand-in, even preferred: Pocket Hindi.
        val hindi = PocketLanguages.HINDI
        val hindiRow = VoiceMeta(id = hindi.defaultVoiceId, engine = hindi.engine, displayName = "x", languageCode = "hi-IN", sampleRate = 24_000, gender = null)
        assertNull(MarmaladeTtsService.languageStandIn("hin", "IND", listOf(hindiRow), listOf(hindi.engine), { true }, "fdroid"))
        // Cloud voices are no installed engine.
        val cloudRow = VoiceMeta(id = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "alloy"), engine = CloudApiVoiceCatalog.ENGINE, displayName = "Alloy", languageCode = "en-US", sampleRate = 24_000, gender = null)
        assertNull(pick(listOf(CloudApiVoiceCatalog.ENGINE), rows = listOf(cloudRow)))
        // Play: an F-Droid-only engine is never one, even preferred.
        val fdroidOnly = app.marmalade.tts.install.EngineCatalog.all.firstOrNull { it.fdroidOnly }
        if (fdroidOnly != null) {
            val row = VoiceMeta(id = "${fdroidOnly.name}:x", engine = fdroidOnly.name, displayName = "x", languageCode = "en-US", sampleRate = 24_000, gender = null)
            assertNull(pick(listOf(fdroidOnly.name), flavor = "play", rows = listOf(row)))
        }
    }

    /** #302C end to end: the primary speaks and the silent notice names both aliases. */
    @Test
    fun aFallBackSpeaksWithThePrimaryAndPostsTheSilentNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        installRoutes(alias("greta", hindiVoice), alias("alba", englishDefault))
        fakeEngine.nextPcm = ShortArray(1024)
        service.onSynthesizeText(fromCaller(), FakeSynthesisCallback())
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        val posted = shade.allNotifications.single()
        assertEquals("alba is speaking for greta", org.robolectric.Shadows.shadowOf(posted).contentTitle)
    }

    /** #302A: a system-TTS request with text is a speech attempt; the upgrade notice comes back while its intro is due. */
    @Test
    fun aSpeechAttemptWhileTheUpgradeIntroIsDuePostsTheUpgradeNoticeAgain() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        java.io.File(ctx.filesDir, app.marmalade.tts.install.AppUpgrade.VERSION_FILE).writeText("10030044")
        app.marmalade.tts.install.AppUpgrade.recordStart(ctx.filesDir, 10040000, hadDatabase = true)
        try {
            fakeEngine.nextPcm = ShortArray(1024)
            // A blank request isn't an attempt.
            service.onSynthesizeText(pickedAlias(" ", englishDefault), FakeSynthesisCallback())
            assertTrue(shade.allNotifications.isEmpty())
            service.onSynthesizeText(pickedAlias("hello", englishDefault), FakeSynthesisCallback())
            assertEquals(1, shade.allNotifications.size)
            // It still speaks.
            assertEquals(1, fakeEngine.calls.size)
            service.onSynthesizeText(pickedAlias("hello", englishDefault), FakeSynthesisCallback())
            assertEquals(1, shade.allNotifications.size)
        } finally {
            app.marmalade.tts.install.AppUpgrade.clearIntro(ctx.filesDir)
        }
    }

    /**
     * #302B: a request routed to an alias with no voice names it for the
     * "has no voice" notice, which replaces engine-missing for that request;
     * a deliberate pick of another voice never reached the alias.
     */
    @Test
    fun aRequestRoutedToAPrimaryWithNoVoicePostsItsNoticeNotEngineMissing() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        // An upgraded install, intro done: engine-missing could post.
        app.marmalade.tts.install.AppUpgrade.recordStart(ctx.filesDir, 10040010, hadDatabase = true)
        app.marmalade.tts.install.AppUpgrade.clearIntro(ctx.filesDir)
        FirstVoiceNotification.resetRateLimit(ctx)
        systemLocale = Locale.GERMANY // the empty alias is the phone language's primary
        // It is on Pocket German, which isn't installed.
        val german = "${PocketLanguages.GERMAN.engine}:${app.marmalade.tts.data.SharedVoices.forEngine(PocketLanguages.GERMAN.engine).first().key}"
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = german, phonemizationLanguage = null)
        assertEquals("id-test", service.resolveSpeaker(SynthesisRequest("hello", Bundle())).emptyAlias?.id)

        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), FakeSynthesisCallback())
        val posted = shade.allNotifications.single()
        assertEquals("primary has no voice", org.robolectric.Shadows.shadowOf(posted).contentTitle)
        // An app's pick of an alias that speaks doesn't reach the primary.
        assertNull(service.resolveSpeaker(pickedAlias("hello", ramone)).emptyAlias)
    }

    /**
     * #302 review F5: an empty primary whose offline fallback alias then
     * speaks did speak, so it gets the silent "spoke instead" notice, not
     * "has no voice"; with no fallback that speaks, "has no voice".
     */
    @Test
    fun anEmptyPrimaryWhoseFallbackSpeaksPostsTheSilentNoticeNotTheDing() {
        systemLocale = Locale.GERMANY // the empty alias is the phone language's primary
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        val german = "${PocketLanguages.GERMAN.engine}:${app.marmalade.tts.data.SharedVoices.forEngine(PocketLanguages.GERMAN.engine).first().key}"
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = german, phonemizationLanguage = null, fallbackTo = pocketFallback)
        // Pocket German in the registry but not downloaded: it fails before any audio, as on a phone.
        register(PocketEngine(ctx, fakeSettings, PocketLanguages.GERMAN.engine))
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), FakeSynthesisCallback())

        // The fallback alias spoke.
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, fakeEngine.calls.single().second)
        val posted = shade.allNotifications.single()
        assertEquals("offline is speaking for primary", org.robolectric.Shadows.shadowOf(posted).contentTitle)
    }

    /**
     * q11 (Max 2026-12-05): an on-device engine that fails to load is handled
     * "in accordance with the other rules", as a failed cloud voice is: its
     * alias's stand-in (here the primary's offline fallback) speaks the whole
     * utterance, never on the engine that failed, with the failed voice's
     * notice (#371: "Offline voice for primary failed", "offline spoke instead.").
     */
    @Test
    fun q11_anOnDeviceEngineThatFailsToLoad_itsAliasesStandInSpeaks_withTheNotice() {
        systemLocale = Locale.GERMANY // the alias is the phone language's primary
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        installPocket(PocketLanguages.GERMAN.engine)
        val german = FakePocketEngine(ctx, fakeSettings, PocketLanguages.GERMAN.engine)
            .apply { synthesizeException = IllegalStateException("the model failed to load") }
        register(german)
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = PocketLanguages.GERMAN.defaultVoiceId, phonemizationLanguage = null, fallbackTo = pocketFallback)
        fakeEngine.nextPcm = ShortArray(1024)

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, german.calls.single().second)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, fakeEngine.calls.single().second)
        assertEquals(0, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        // Started once, at the stand-in's first audio.
        assertEquals(1, callback.events.count { it is FakeSynthesisCallback.Event.Start })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
        val posted = shade.allNotifications.single()
        assertEquals("Offline voice for primary failed", org.robolectric.Shadows.shadowOf(posted).contentTitle)
        assertEquals("offline spoke instead.", org.robolectric.Shadows.shadowOf(posted).contentText)
    }

    /** #371: the on-device engine and its stand-in both fail: the request fails, and the notice says nothing else could read it. */
    @Test
    fun q11_anOnDeviceEngineThatFailsToLoad_itsStandInFailsToo_nothingElseCouldReadIt() {
        systemLocale = Locale.GERMANY // the alias is the phone language's primary
        val ctx: Context = ApplicationProvider.getApplicationContext()
        installPocket(PocketLanguages.GERMAN.engine)
        register(
            FakePocketEngine(ctx, fakeSettings, PocketLanguages.GERMAN.engine)
                .apply { synthesizeException = IllegalStateException("the model failed to load") },
        )
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = PocketLanguages.GERMAN.defaultVoiceId, phonemizationLanguage = null, fallbackTo = pocketFallback)
        fakeEngine.synthesizeException = IllegalStateException("the stand-in failed to load too")

        val callback = speak(SynthesisRequest("hello", Bundle()))

        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertEquals(listOf("Offline voice for primary failed"), shade())
        assertEquals("Nothing else could read it.", noticeText(SpeechNotices.FELL_BACK_ID))
    }

    /** An alias still on a voice retired for consent (start-up's migration not run yet) speaks its replacement, on every engine. */
    @Test
    fun anAliasOnAVoiceRetiredForConsentSpeaksItsReplacementOnEveryEngine() {
        // Nothing on disk, so nobody stands in: what's asked is each alias's own voice, as it is now.
        uninstallEverything()
        val all = systemTtsRetirements()
        aliasesOn(*all.keys.map { alias("on $it", it) }.toTypedArray())
        for ((old, replacement) in all) {
            assertEquals(old, replacement, service.resolveSpeaker(newRequestWithVoice("hello", "on $old")).voiceId)
        }
        // Pocket's VCTK voices go to Kathleen, Kokoro English and Japanese (#160's four included) to Pocket.
        assertEquals("pocket-tts-en-v2026_04:kathleen", all["pocket-tts-en-v2026_04:azelma"])
        assertEquals("pocket-tts-ja:mahiro", all[RetiredKokoro.voiceId("jm_kumo")]) // no Japanese man since #385 held Matsukaze: its default
    }

    @Test
    fun aJapaneseKokoroVoiceWaitsForPocketJapaneseInsteadOfSpeakingEnglish() {
        // #235: no last resort. Before, Kitten spoke it (accented) until Pocket
        // Japanese arrived; now the not-installed Japanese engine fails it,
        // and English Pocket, though installed, never speaks it.
        val ctx: Context = ApplicationProvider.getApplicationContext()
        register(PocketEngine(ctx, fakeSettings, PocketLanguages.JAPANESE.engine))
        fakeDao.rows += PocketLanguages.JAPANESE.voices.associateBy { it.id }
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        val kumo = RetiredKokoro.voiceId("jm_kumo")
        // Japanese text: Latin letters its voice can't read go to the English primary, as for any app's alias.
        val text = "こんにちは"
        assertEquals(RetiredKokoro.retirements.getValue(kumo).target, service.resolveSpeaker(pickedAlias(text, kumo)).voiceId)

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias(text, kumo), callback)

        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(1, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.AudioAvailable })
    }

    @Test
    fun aRetiredNorwegianVitsVoiceSpeaksEnglishPocketsDefault() {
        // Its language has no other voice in the app (VitsVoiceCatalog.retiredVoices;
        // it went to Jenny, the VITS default, until #235).
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(
            pickedAlias("hello", "${VitsVoiceCatalog.ENGINE}:no-nvcc-medium#3"),
            FakeSynthesisCallback(),
        )

        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertTrue(fakeVits.calls.isEmpty())
    }

    // -- primary-alias routing vs auto-filled voiceName --------------------
    //
    // TTS clients auto-fill SynthesisRequest.voiceName from the engine's
    // advertised default (onGetDefaultVoiceNameFor / system Settings).
    // Such an echo must NOT outrank the user's primary alias — that was
    // the "Kitten primary alias keeps speaking Bella Kokoro" bug.

    /** Wire an English Pocket primary alias (Kathleen, 1.5×) into the service's router. */
    private fun installPocketPrimary(
        phonemizationLanguage: String? = null,
        expressiveness: Float? = null,
        sentencePauseMs: Int = 0,
    ) {
        installPrimary(
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = kathleen,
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
        others: List<app.marmalade.tts.data.db.VoiceAlias> = emptyList(),
    ) {
        val alias = app.marmalade.tts.data.db.VoiceAlias(
            name = "primary",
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
        // The real DAO's order: createdAt (stable, so ties keep this order).
        val rows = (listOfNotNull(alias, fallbackTo) + others).sortedBy { it.createdAt }
        val aliasDao = object : app.marmalade.tts.data.db.VoiceAliasDao {
            override fun getAll(): kotlinx.coroutines.flow.Flow<List<app.marmalade.tts.data.db.VoiceAlias>> =
                kotlinx.coroutines.flow.flowOf(rows)
            override suspend fun findById(id: String) = rows.firstOrNull { it.id == id }
            override suspend fun findByName(name: String) = rows.firstOrNull { it.name == name }
            override suspend fun upsert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
            override suspend fun insert(alias: app.marmalade.tts.data.db.VoiceAlias) = Unit
            override suspend fun update(alias: app.marmalade.tts.data.db.VoiceAlias) = 0
            override suspend fun delete(id: String) = Unit
            override suspend fun repointEngine(fromEngine: String, toEngine: String) = Unit
            override suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String) = Unit
        }
        fakeSettings.setOldPrimary(alias.id)
        wireAliases(EmptyMappingDao, aliasDao)
    }

    /** A request of the app (uid [uid]) naming [name]. */
    private fun named(name: String, text: String = "hello", uid: Int = CALLER_UID): SynthesisRequest =
        newRequestWithVoice(text, name).also {
            SynthesisRequest::class.java.getDeclaredField("mCallerUid").apply { isAccessible = true }.setInt(it, uid)
        }

    /**
     * #343: Android stamps the default we name into an app's requests by
     * itself (at connection, and on setLanguage). That name is our echo, not
     * the app's pick: once the user makes another alias primary, the app's
     * requests follow, even a long-lived one still carrying the old name.
     * Another app that picked that alias itself keeps it.
     */
    @Test
    fun theDefaultNamedForAnAppIsAnEcho_anotherAppsPickOfItIsAPick() {
        aliasesOn(alias("Kath", kathleen), alias("Alba", englishDefault))
        fakeSettings.setPrimaries(mapOf("en" to "Kath"))
        assertEquals("Kath", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        assertEquals(setOf("$CALLER_UID:Kath"), fakeSettings.namedDefaultsOnDisk.value)
        assertEquals(kathleen, resolve(named("Kath")).voiceId)

        fakeSettings.setPrimaries(mapOf("en" to "Alba"))
        assertEquals(englishDefault, resolve(named("Kath")).voiceId)
        assertEquals(kathleen, resolve(named("Kath", uid = CALLER_UID + 1)).voiceId)
    }

    /**
     * #325 review M1, kept by #343: a cloud alias named as an app's default
     * gets none of that app's text once it is no longer the primary of the
     * text's language, though the app keeps sending its name.
     */
    @Test
    fun aCloudAliasNamedAsADefaultGetsNoTextOnceItIsNoPrimary() {
        val cloud = installCloudVoices("af_heart")
        cloud.nextPcm = ShortArray(2_400) { 1_000 }
        fakeSettings.keys.value = mapOf("venice" to "k")
        val heart = alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en")
        aliasesOn(alias("Alba", englishDefault), heart)
        fakeSettings.setPrimaries(mapOf("en" to "Heart"))
        assertEquals("Heart", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        val text = "hello there, the weather is nice today and we are going out"
        speak(named("Heart", text))
        assertEquals(1, cloud.calls)

        fakeSettings.setPrimaries(mapOf("en" to "Alba")) // the switch turned off
        fakeEngine.nextPcm = ShortArray(1024)
        speak(named("Heart", text))
        assertEquals("the provider isn't asked again", 1, cloud.calls)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        // An app that picked it itself still has it.
        speak(named("Heart", text, uid = CALLER_UID + 1))
        assertEquals(2, cloud.calls)
    }

    /** Alba is English's primary and told to the app as its default; then the user makes the cloud's Heart primary. */
    private fun albaToldThenCloudPrimary() {
        installCloudVoices("af_heart")
        fakeSettings.keys.value = mapOf("venice" to "k")
        val heart = alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en")
        aliasesOn(alias("Alba", englishDefault), heart)
        fakeSettings.setPrimaries(mapOf("en" to "Alba"))
        setLanguage("eng", "USA")
        fakeSettings.setPrimaries(mapOf("en" to "Heart"))
    }

    /** What Android's `TextToSpeech.setLanguage` asks of us (AOSP 9 to 16): our default, then to load it. */
    private fun setLanguage(lang: String, country: String): String =
        service.onGetDefaultVoiceNameFor(lang, country, "").also { assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName(it)) }

    private val longEnglish = "hello there, the weather is nice today and we are going out"

    /** #465: the app's user picks Alba, on the phone, once a cloud alias is primary: the text stays there. */
    @Test
    fun anOnDeviceAliasPickedWhileACloudOneIsPrimaryKeepsTheText() {
        albaToldThenCloudPrimary()
        assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName("Alba")) // setVoice
        assertEquals(englishDefault, resolve(named("Alba", longEnglish)).voiceId)

        // Also from an app that connected since, and was told Heart.
        assertEquals("Heart", setLanguage("eng", "USA"))
        assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName("Alba"))
        assertEquals(englishDefault, resolve(named("Alba", longEnglish)).voiceId)
    }

    /** ... while an app that never picked anything gets the cloud voice the user chose, whichever default it still names. */
    @Test
    fun anAppThatOnlyUsesTheDefaultFollowsTheUserToTheCloudVoice() {
        albaToldThenCloudPrimary()
        assertTrue(resolve(named("Alba", longEnglish)).voiceId.endsWith("af_heart"))
        assertEquals("Heart", setLanguage("eng", "USA"))
        assertTrue(resolve(named("Heart", longEnglish)).voiceId.endsWith("af_heart"))
    }

    /** Told Alba again since its pick, the app may only carry Android's stamp. */
    @Test
    fun aPickEndsWhenTheAppIsToldThatNameAsItsDefaultAgain() {
        albaToldThenCloudPrimary()
        service.onIsValidVoiceName("Alba")
        fakeSettings.setPrimaries(mapOf("en" to "Alba"))
        setLanguage("eng", "USA")
        fakeSettings.setPrimaries(mapOf("en" to "Heart"))
        assertTrue(resolve(named("Alba", longEnglish)).voiceId.endsWith("af_heart"))
    }

    /**
     * #370 (Max's rule, 2026-12-08), on #366's phone: English (and Japanese)
     * set on the phone, English's engine uninstalled, so Alba has no voice;
     * French Estelle, German Thorsten and Japanese Mahiro do. A TalkBack-like
     * client calls setLanguage(en-US): Android asks the default, stamps that
     * alias's name and locale on every request. The voice apps are told for
     * English is the one that reads all English, short or long, as English
     * for Alba (the silent notice), not as French: Pocket reads the same
     * either way, so the notice is what shows it. Before #370 short lines
     * went to Estelle as French (no notice) and long ones to Thorsten.
     */
    @Test
    fun aLanguageWithNoVoiceHasOneStandIn_theOneAppsAreTold() {
        uninstallEverything()
        phoneLocales = listOf(Locale.US, Locale.JAPAN)
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine, PocketLanguages.JAPANESE.engine)
        val alba = alias("Alba", englishDefault)
        aliasesOn(
            alba, alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId),
            alias("Thorsten", PocketLanguages.GERMAN.defaultVoiceId), alias("Mahiro", PocketLanguages.JAPANESE.defaultVoiceId),
        )
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
        val told = service.onGetDefaultVoiceNameFor("eng", "USA", "")
        assertEquals("Estelle", told)
        val stamp = service.onGetVoices().single { it.name == told }.locale
        assertEquals("fr", stamp.language)
        for (text in listOf("ok, thanks", "the weather is nice today and we are going to the park with the children")) {
            val request = named(told, text).also { setLanguage(it, stamp.isO3Language, runCatching { stamp.isO3Country }.getOrDefault("")) }
            val params = resolve(request)
            assertEquals(text, PocketLanguages.FRENCH.defaultVoiceId, params.voiceId)
            assertEquals(text, SpeechNotices.FellBack(alba, "Estelle"), params.fellBack)
        }
        // The asked language outlives the process, like the name.
        assertEquals(setOf("en-US $CALLER_UID:Estelle"), fakeSettings.namedDefaultAsksOnDisk.value)
    }

    /** #370: the phone language's voice stands in first: German on a German phone, for apps and for the text. */
    @Test
    fun aLanguageWithNoVoice_onAGermanPhone_isReadByTheGermanVoice() {
        uninstallEverything()
        systemLocale = Locale.GERMANY
        phoneLocales = listOf(Locale.GERMANY, Locale.US)
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine)
        aliasesOn(alias("Alba", englishDefault), alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId), alias("Thorsten", PocketLanguages.GERMAN.defaultVoiceId))
        val told = service.onGetDefaultVoiceNameFor("eng", "USA", "")
        assertEquals("Thorsten", told)
        for (text in listOf("ok, thanks", "the weather is nice today and we are going to the park with the children")) {
            val request = named(told, text).also { setLanguage(it, "deu", "DEU") }
            val params = resolve(request)
            assertEquals(text, PocketLanguages.GERMAN.defaultVoiceId, params.voiceId)
            assertEquals(text, "Alba", params.fellBack?.from?.name)
        }
        // The same app asking for German now: its own voice, reading German.
        assertEquals("Thorsten", service.onGetDefaultVoiceNameFor("deu", "DEU", ""))
        val german = resolve(named("Thorsten", "guten Tag").also { setLanguage(it, "deu", "DEU") })
        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, german.voiceId)
        assertNull(german.fellBack)
    }

    /**
     * The review of #370 (Fable finding 3): `setVoice(Thorsten)` and our echo
     * of him look the same. A reader app connects on an English phone with
     * only German Thorsten (told Thorsten for English), then the user picks
     * Thorsten for a German book. While English still has no voice and we'd
     * still tell Thorsten, short lines count as English and he reads them
     * (one voice either way). Once English has a voice, or another voice
     * would be told, the request's own German counts again, as before #370:
     * short German lines stay with Thorsten.
     */
    @Test
    fun anEchoAsksForItsLanguageOnlyWhileWeWouldStillTellThatName() {
        uninstallEverything()
        installPocket(PocketLanguages.GERMAN.engine)
        val thorsten = alias("Thorsten", germanDefault)
        aliasesOn(thorsten)
        assertEquals("Thorsten", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        fun short() = resolve(named("Thorsten", "Ja.").also { setLanguage(it, "deu", "DEU") })
        assertEquals(germanDefault, short().voiceId)

        // English downloaded since (Alba speaks): the short German line is German, Thorsten's.
        installPocket(PocketVoiceCatalog.ENGINE)
        setField(service, "voiceSnapshot", emptyList<VoiceMeta>()) // the voice list re-read, as the service's follower would
        aliasesOn(thorsten, alias("Alba", englishDefault))
        assertEquals(germanDefault, short().voiceId)
        assertNull(short().fellBack)

        // Or a French voice ahead of German in the phone's order: Estelle would be told for English now.
        uninstallEverything()
        installPocket(PocketLanguages.GERMAN.engine, PocketLanguages.FRENCH.engine)
        phoneLocales = listOf(Locale.US, Locale.FRANCE)
        setField(service, "voiceSnapshot", emptyList<VoiceMeta>())
        aliasesOn(thorsten, alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId))
        assertTrue("Estelle is listed, so she'd be told for English", service.onGetVoices().any { it.name == "Estelle" })
        assertEquals(germanDefault, short().voiceId)
    }

    /** Review 5b and 5c: a caller's country that is no region code isn't stored; a failed write keeps memory as disk has it. */
    @Test
    fun theAskedLanguageIsStoredOnlyWhenValidAndWritten() {
        uninstallEverything()
        installPocket(PocketLanguages.FRENCH.engine)
        val alba = alias("Alba", englishDefault)
        aliasesOn(alba, alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId))
        fakeSettings.asksFail = true
        assertEquals("Estelle", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        assertEquals(emptySet<String>(), fakeSettings.namedDefaultAsksOnDisk.value)
        // Not in memory either: the short line follows the stamp, as before #370 (no notice).
        assertNull(resolve(named("Estelle", "ok, thanks").also { setLanguage(it, "fra", "FRA") }).fellBack)

        fakeSettings.asksFail = false
        assertEquals("Estelle", service.onGetDefaultVoiceNameFor("eng", "U S", ""))
        assertEquals(setOf("en $CALLER_UID:Estelle"), fakeSettings.namedDefaultAsksOnDisk.value)
        assertEquals(alba, resolve(named("Estelle", "ok, thanks").also { setLanguage(it, "fra", "FRA") }).fellBack?.from)
    }

    /** Review N1, kept: the defaults named before the service process died still count (a client keeps its name). */
    @Test
    fun aDefaultNamedBeforeTheProcessDiedIsStillAnEcho() {
        aliasesOn(alias("Kath", kathleen), alias("Alba", englishDefault))
        fakeSettings.setPrimaries(mapOf("en" to "Alba"))
        fakeSettings.namedDefaultsOnDisk.value = setOf("$CALLER_UID:Kath")
        assertEquals(englishDefault, resolve(named("Kath")).voiceId)
    }

    @Test
    fun onSynthesizeText_requestedVoiceMatchingPrimary_appliesAliasBundle() {
        installPocketPrimary()
        // One second of tone: the alias's 1.5x has to come back as ~2/3 of
        // it. (Since 2026-09-12 the rate is a time-stretch on the output
        // rather than a speed handed to the engine, so delivered length is
        // the only place the alias's speed is observable.)
        fakeEngine.nextPcm = ShortArray(24_000) { (8_000 * sin(it * 0.05)).toInt().toShort() }

        // Requesting exactly the primary's voice is treated as the alias:
        // its speed (and effects) ride along instead of the bare 1.0×.
        val request = pickedAlias("hello", kathleen)
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(request, callback)

        assertEquals(1.0f, fakeEngine.calls.single().third)
        val ratio = audioBytes(callback).toDouble() / (24_000 * 2)
        assertTrue("1.5x delivered ratio=$ratio, expected ~0.67", ratio in 0.60..0.72)
    }

    @Test
    fun onSynthesizeText_deliberateAliasPick_stillBeatsPrimaryAlias() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        // An alias on Ramone is not the primary (Kathleen at 1.5×): an app's
        // pick of it speaks Ramone, at that alias's own 1.0×.
        service.onSynthesizeText(pickedAlias("hello", ramone), FakeSynthesisCallback())

        val (_, voiceId, speed) = fakeEngine.calls.single()
        assertEquals(ramone, voiceId)
        assertEquals(1.0f, speed)
    }

    @Test
    fun onGetDefaultVoiceNameFor_namesThePrimaryAlias() {
        installPocketPrimary()
        assertEquals("primary", service.onGetDefaultVoiceNameFor("en", "US", ""))
    }

    /** #343: the aliases load by their names; voice ids and junk don't. */
    @Test
    fun onLoadVoice_acceptsTheAliasesNamesAndRejectsTheRest() {
        installPocket(PocketLanguages.FRENCH.engine)
        aliasesOn(alias("Alba", englishDefault), alias("Estelle", PocketLanguages.FRENCH.voiceId("estelle")))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice("Alba"))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice("Estelle"))
        assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName("Estelle"))
        for (other in listOf(englishDefault, PocketLanguages.FRENCH.voiceId("estelle"), "alba", "piper:Alan", "", null)) {
            assertEquals("$other", TextToSpeech.ERROR, service.onLoadVoice(other))
        }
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
            pickedAlias("hello world", englishDefault),
            baseline,
        )
        assertEquals(1.0f, fakeEngine.calls.single().third)
        val baselineBytes = audioBytes(baseline)
        assertTrue("baseline produced no audio", baselineBytes > 0)

        fakeEngine.calls.clear()
        val fast = pickedAlias("hello world", englishDefault)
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
        val request = pickedAlias("hello world", englishDefault)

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
        aliasesOn(alias("Alba", englishDefault))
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

    // -- language negotiation follows the aliases (#343) ---------------------
    //
    // A language is available when an alias that can speak speaks it ("we
    // expose aliases to apps", Max 2026-12-05), the same answer the check
    // activity gives through CHECK_TTS_DATA (they disagreed once: atom F).

    private val alba get() = alias("Alba", englishDefault)
    private val paola get() = alias("Paola", PocketLanguages.ITALIAN.voiceId("paola"))
    private val estelle get() = alias("Estelle", PocketLanguages.FRENCH.voiceId("estelle"))

    @Test
    fun onIsLanguageAvailable_aliasesLanguagesAreAvailable_anInstalledLanguageWithNoAliasIsNot() {
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine, PocketLanguages.GERMAN.engine)
        aliasesOn(alba, estelle, paola)
        // Pocket German is installed, but no alias speaks German.
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("deu", "DEU", ""))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onLoadLanguage("deu", "DEU", ""))
        assertEquals("", service.onGetDefaultVoiceNameFor("deu", "DEU", ""))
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
        // and en-GB is the language-level English answer (English Pocket is en-US).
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
        // Only English Pocket is installed.
        aliasesOn(alba)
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
        // English Pocket has no British voice, so en-GB is language-level only.
        assertEquals(
            TextToSpeech.LANG_AVAILABLE,
            service.onIsLanguageAvailable("eng", "GBR", ""),
        )
    }

    /** #343: apps see the aliases, each by its own name in its one language; no bare voice. */
    @Test
    fun onGetVoices_listsTheAliasesByName() {
        installPocket(PocketLanguages.ITALIAN.engine)
        aliasesOn(alba, paola)
        val voices = service.onGetVoices()
        assertEquals(listOf("Alba", "Paola"), voices.map { it.name })
        val italian = voices.single { it.name == "Paola" }
        assertEquals("it", italian.locale.language)
        assertEquals("IT", italian.locale.country)
        assertEquals(Voice.QUALITY_NORMAL, italian.quality)
        // On-device aliases never need the network.
        assertTrue(voices.none { it.isNetworkConnectionRequired })
    }

    /** No alias, no voice listed, however many are installed. */
    @Test
    fun onGetVoices_noAliasNoVoice() {
        installPocket(PocketLanguages.ITALIAN.engine)
        assertEquals(emptyList<String>(), service.onGetVoices().map { it.name })
        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("ita", "ITA", ""))
    }

    /**
     * #357 (q24): the same phone after start-up's [app.marmalade.tts.data.EngineAliasRepository.ensure]:
     * the engine on it has an alias, so apps see Italian, and English through it.
     */
    @Test
    fun onGetVoices_anEngineWithNoAlias_getsOneAtStartUp_andAppsSeeIt() {
        installPocket(PocketLanguages.ITALIAN.engine)
        val aliases = app.marmalade.tts.ui.screen.FakeAliasDao()
        wireAliases(EmptyMappingDao, aliases)
        val files = ApplicationProvider.getApplicationContext<Context>().filesDir
        val made = kotlinx.coroutines.runBlocking {
            app.marmalade.tts.ui.screen.fakeEngineAliases(
                aliases, fakeDao, works = { emptyVoiceOf(it, files) == null }, live = { liveVoiceId(it, files) },
            ).ensure()
        }
        val italian = made.single { it.engine == PocketLanguages.ITALIAN.engine }

        assertEquals(made.map { it.name }.toSet(), service.onGetVoices().map { it.name }.toSet())
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("ita", "ITA", ""))
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(italian.name, service.onGetDefaultVoiceNameFor("ita", "ITA", ""))
    }

    @Test
    fun onGetVoices_skipsAnAliasWhoseEngineIsntOnThePhone() {
        // Pocket Italian's rows are in Room, but the engine isn't on the phone.
        fakeDao.rows += PocketLanguages.ITALIAN.voices.associateBy { it.id }
        aliasesOn(alba, paola)
        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("ita", "ITA", ""))
    }

    @Test
    fun onGetDefaultVoiceNameFor_nonEnglishLocalePicksAVoiceOfThatLanguage() {
        // The primary alias is English; an Italian request must not get it,
        // but a voice of that language: its default, since no Pocket voice is
        // offered in two languages (#259; up to then the primary's own voice
        // there, #68).
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine)
        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen, phonemizationLanguage = null, others = listOf(paola, estelle))

        assertEquals("Paola", service.onGetDefaultVoiceNameFor("ita", "ITA", ""))
        assertEquals("Estelle", service.onGetDefaultVoiceNameFor("fr", "FR", ""))
        // English is unchanged: the user's primary alias.
        assertEquals("primary", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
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
    fun onGetDefaultVoiceNameFor_primaryOnAnUnlistedVoice_namesAnotherAliasOfTheLanguage() {
        // Ramone's files aren't in this download, so his alias isn't listed.
        dropLatent("ramone")
        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = ramone, phonemizationLanguage = null, others = listOf(alba))
        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
        assertEquals("Alba", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
    }

    @Test
    fun englishDefaultVoiceId_neitherPrimaryNorCatalogDefaultListed_namesAnotherEnglishVoice() {
        // Neither the primary's voice (Ramone) nor the catalog default is advertised: another English voice.
        // Through the companion only: since #269 the catalog default is Alba, English Pocket's install-check
        // voice, so an installed English Pocket always lists it.
        val advertised = PocketVoiceCatalog.voices.filter { it.id != englishDefault && it.id != ramone }
        assertEquals(advertised.first().id, MarmaladeTtsService.englishDefaultVoiceId(ramone, "USA", advertised))
        assertEquals("en", advertised.single { it.id == MarmaladeTtsService.englishDefaultVoiceId(ramone, "GBR", advertised) }.languageCode.substringBefore('-'))
    }

    @Test
    fun onGetDefaultVoiceNameFor_noEnglishVoiceInstalled_namesNone() {
        uninstallEverything()

        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
    }

    // -- #112: no voice installed yet (the APK carries none) -------------------------
    //
    // A fresh install has no engine until setup downloads one, but the system
    // can bind the service and clients (Samsung Routines, TalkBack, the
    // Settings page) query it. Every answer must be a valid "nothing here
    // yet", agreeing with CheckVoiceDataActivity (English unavailable).

    /** No engine and no voice on the phone: English Pocket not installed, nothing under `engines/`. */
    private fun uninstallEverything() {
        fakeEngine.synthesizeException = EngineNotInstalledException(PocketVoiceCatalog.ENGINE)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines").deleteRecursively()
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

        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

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
     * English Pocket; it was a Kokoro-only phone until #209) and its alias.
     * English still reports available (the baseline: any alias reads it), and
     * its default is that alias, which reads it in its accent; an alias
     * start-up moved to Pocket's Kathleen fails until Pocket is downloaded.
     * Spanish isn't supported at all.
     */
    @Test
    fun pocketLanguageOnly_englishHasNoVoiceOfItsOwnAndSpanishNone() {
        uninstallEverything()
        installPocket(PocketLanguages.FRENCH.engine)
        aliasesOn(estelle)

        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("en", "GB", ""))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("spa", "ESP", ""))
        assertEquals("Estelle", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("fra", "FRA", ""))

        assertEquals(estelle.voiceId, resolve(newRequestWithLanguage("hello world", "eng", "USA")).voiceId)

        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen, phonemizationLanguage = null)
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithLanguage("hello world", "eng", "USA"), callback)
        // It fails without audio: English Pocket isn't installed.
        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.AudioAvailable })
    }

    @Test
    fun noPrimaryAndOnlyAHiddenLanguagesPack_isNoVoiceAtAll() {
        // Setup not finished (no primary alias) and English Pocket not
        // downloaded: the absolute fallback spoke with what was installed, the
        // Chaowen pack. Hidden with Chinese for now (#264), it is no voice: the
        // service answers "not installed", as with nothing on disk.
        uninstallEverything()
        fakeVits.installedPacks = listOf(chaowenPack)
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(newRequestWithLanguage("hello world", "eng", "USA"), callback)

        assertTrue(fakeEngine.calls.isEmpty())
        assertTrue(fakeVits.calls.isEmpty())
        assertEquals(1, callback.events.count { it is FakeSynthesisCallback.Event.Error })
    }

    /**
     * The primary is unlisted (no Chaowen pack) and so is the catalog default
     * (no English Pocket). The advertised default used to be a cloud English
     * voice, which a client echoed back. Changed by #325 review H1 (Max
     * 2026-12-03 21:53, "cloud voices aren't used as fallbacks"): a cloud
     * voice that is no language's primary is never named, so there is no
     * default to name, and the primary still speaks the client's request.
     */
    @Test
    fun onSynthesizeText_noListedEnglishDefault_namesNoCloudVoice_andThePrimarySpeaks() {
        uninstallEverything()
        installCloudVoices("af_heart")
        installPrimary(engine = VitsVoiceCatalog.ENGINE, voiceId = chaowenVoiceId, phonemizationLanguage = null)
        fakeVits.nextPcm = ShortArray(1024) { 0 }
        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))

        service.onSynthesizeText(newRequestWithLanguage("hello", "eng", "USA"), FakeSynthesisCallback())

        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(chaowenVoiceId, fakeVits.calls.single().second)
    }

    @Test
    fun voiceList_everyDefaultIsListedAndEveryLocaleHasIso3Codes() {
        fakeVits.installedPacks = listOf(chaowenPack)
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.ITALIAN.engine)
        for (primary in listOf(null, chaowenVoiceId, PocketLanguages.FRENCH.voiceId("estelle"), SmallPocket.voiceId("alba"))) {
            val others = listOf(alba, paola, alias("Jeanne", PocketLanguages.FRENCH.defaultVoiceId).copy(createdAt = 1L))
            if (primary != null) {
                installPrimary(engine = primary.substringBefore(':'), voiceId = primary, phonemizationLanguage = null, others = others)
            } else {
                aliasesOn(*others.toTypedArray())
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
        aliasesOn(alba, paola)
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
    // prefers an installed voice of that language (the language's Pocket,
    // in the alias's own voice when it is a Pocket voice to keep, #68); with
    // none the voice stands, and with no espeak anywhere since #235 (Kitten
    // rendered it accented before) no engine is handed a language. The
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
        // an alias with a null language is left completely alone.
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(newRequestWithLanguage("Hello", "jpn", "JPN"), FakeSynthesisCallback())

        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())

        // Japanese text keeps the voice too, and it stays quiet: she can't read it (#295).
        val japanese = newRequestWithLanguage("こんにちは", "jpn", "JPN")
        assertEquals(kathleen, resolve(japanese).voiceId)
        service.onSynthesizeText(japanese, FakeSynthesisCallback())
        assertEquals(1, fakeEngine.calls.size)
    }

    @Test
    fun autoPocketAlias_detectsFrenchWithoutChangingTheVoice() {
        // A Pocket Portuguese voice on an auto alias, French text, no French
        // voice installed: the voice is untouched, and Pocket, with no espeak
        // in its path, gets no phonemization language.
        installPocket(PocketLanguages.PORTUGUESE.engine)
        val voice = PocketLanguages.PORTUGUESE.voiceId("cadu")
        installPrimary(engine = PocketLanguages.PORTUGUESE.engine, voiceId = voice, phonemizationLanguage = "auto")

        val params = resolve(SynthesisRequest("Votre téléchargement est terminé et le fichier est prêt.", Bundle()))

        assertEquals(voice, params.voiceId)
        assertNull(params.phonemizationLanguage)
        // The alias's 1.5x still rides along.
        assertEquals(1.5f, params.speed)
    }

    @Test
    fun autoAliasUnclearTextFollowsTheRequestLanguage() {
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)

        // "OK" is no evidence of any language: it is the prior's (#134),
        // and on system TTS the request's language is the prior. English
        // Pocket can't speak French, so Pocket French does, in its default voice (#259).
        val params = resolve(newRequestWithLanguage("OK", "fra", "FRA"))

        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, params.voiceId)
        assertNull(params.phonemizationLanguage)
    }

    @Test
    fun autoAliasUnclearTextWithNoRequestLanguageFollowsTheSystemLocale() {
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)
        systemLocale = Locale.FRANCE

        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, resolve(SynthesisRequest("OK", Bundle())).voiceId)
    }

    @Test
    fun onSynthesizeText_autoAliasNamesNeverFlipTheLanguage() {
        // #134: "Marco Polo" read as Italian before, "MiMo" as Spanish. Read
        // as either, English Pocket would hand them to Pocket Italian or Spanish.
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.ITALIAN.engine, PocketLanguages.SPANISH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Marco Polo traveled to China.", Bundle()), FakeSynthesisCallback())
        service.onSynthesizeText(SynthesisRequest("Okay to delete MiMo?", Bundle()), FakeSynthesisCallback())

        assertEquals(2, fakeEngine.calls.size)
    }

    @Test
    fun onSynthesizeText_autoAliasNameDoesNotReroute() {
        // A lone name on an auto English alias used to reach a foreign
        // voice (the detector alone read "Chiara sent a photo." as
        // Portuguese).
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.PORTUGUESE.engine, PocketLanguages.ITALIAN.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Chiara sent a photo.", Bundle()), FakeSynthesisCallback())

        assertEquals(kathleen, fakeEngine.calls.single().second)
    }

    @Test
    fun onSynthesizeText_autoAliasNeverReroutesToAHiddenLanguagesVoice() {
        // An auto-detect English Pocket alias hands a non-English utterance to
        // an installed voice of that language (the Portuguese and German cases
        // below). Chinese went to the VITS Chaowen pack (#173) until #264 hid
        // Chinese: Chaowen on disk is no Chinese voice, so the primary keeps it,
        // and stays quiet: it can't read Chinese (#295).
        installPocketPrimary(phonemizationLanguage = "auto")
        fakeVits.installedPacks = listOf(VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id)
        fakeVits.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("今天天气很好，我们去公园散步吧", Bundle())
        assertEquals(kathleen, resolve(request).voiceId)
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals(0, fakeVits.calls.size)
        assertEquals(0, fakeEngine.calls.size)
    }

    @Test
    fun onSynthesizeText_autoAliasWithNoVoiceForTheLanguageStaysPut() {
        installPocketPrimary(phonemizationLanguage = "auto")
        // No Chaowen pack installed → no Chinese voice to reroute to. The
        // English name is the part this voice can read (#295).
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("今天天气很好，我们去公园散步吧 Anna", Bundle())
        service.onSynthesizeText(request, FakeSynthesisCallback())

        // The alias's voice keeps the utterance, handed no language: Pocket
        // phonemizes nothing through espeak, and no engine has since #235.
        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
        // The engine renders at 1.0x — the alias's 1.5x is a time-stretch
        // on the output now, and the language fallback doesn't disturb it.
        assertEquals(1.0f, fakeEngine.calls.single().third)
    }

    @Test
    fun autoAliasWithPocketPortugueseInstalledReroutesPortuguese() {
        // Pocket Portuguese installed: its voice (its default, #259)
        // wins over English Pocket, and the alias's fallback (another alias,
        // the wrong language) is dropped.
        installPrimary(
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = kathleen,
            phonemizationLanguage = "auto",
            fallbackTo = pocketFallback,
        )
        installPocket(PocketLanguages.PORTUGUESE.engine)

        val params = resolve(SynthesisRequest("O download terminou e o arquivo está pronto para usar.", Bundle()))

        assertEquals(PocketLanguages.PORTUGUESE.defaultVoiceId, params.voiceId)
        assertNull(params.phonemizationLanguage)
        assertNull(params.cloudAlias)
    }

    private val germanText =
        "Der Download ist abgeschlossen und die Datei ist jetzt bereit zur Verwendung."

    @Test
    fun autoAliasReroutesGermanToPocketGerman() {
        // #60: the reroute used to look only at Kokoro (multilingual)
        // voices, which have no German, so German stayed on accented
        // Kitten even with a German voice installed.
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.GERMAN.engine)

        val params = resolve(SynthesisRequest(germanText, Bundle()))

        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, params.voiceId)
        // Pocket speaks German whatever it is told: no espeak in its path.
        assertNull(params.phonemizationLanguage)
    }

    @Test
    fun aGermanRequestOnAnEnglishPhoneStillSpeaksGerman() {
        // #155: the user's languages decide only what setup and the Engines
        // tab list. Another app's German request, on a phone whose languages
        // are English only and whose primary alias is English Pocket, is
        // still spoken by the installed Pocket German (row 4). With no German
        // alias, German isn't available to apps (#343), so the app's
        // setLanguage(GERMAN) fails and its request names no voice.
        systemLocale = Locale.ENGLISH
        installPocketPrimary()
        installPocket(PocketLanguages.GERMAN.engine)
        assertEquals("", service.onGetDefaultVoiceNameFor("deu", "DEU", ""))

        assertEquals(PocketLanguages.GERMAN.defaultVoiceId, resolve(newRequestWithLanguage(germanText, "deu", "DEU")).voiceId)
    }

    // -- #314: the user's own alias of a language before an engine's voice --

    /** Pocket Spanish voices that are neither its default nor the primary's (Kathleen's) key, so a pick of one is the alias's. */
    private val spanishOthers: List<String>
        get() = PocketLanguages.SPANISH.voices.map { it.id }
            .filter { it != PocketLanguages.SPANISH.defaultVoiceId && it.substringAfter(':') != "kathleen" }

    /**
     * The same for Pocket French (Julien, Erick): the tests that need two such voices use French since #385 left
     * Spanish one (Chujus beside its default, Javier).
     */
    private val frenchOthers: List<String>
        get() = PocketLanguages.FRENCH.voices.map { it.id }
            .filter { it != PocketLanguages.FRENCH.defaultVoiceId && it.substringAfter(':') != "kathleen" }

    private val spanishText = "La descarga ha terminado y el archivo ya está listo para usar."

    /** An alias the user made for a language, after the primary in the alias list. */
    private fun languageAlias(id: String, voiceId: String, createdAt: Long, speed: Float = 1f) =
        alias(id, voiceId).copy(createdAt = createdAt, speed = speed)

    /**
     * #314 (Max 2026-12-01): an auto-detect alias's Spanish utterance goes to
     * the user's own Spanish alias, with its voice, speed, effect and pause,
     * before Pocket Spanish's default voice. Its offline fallback is dropped.
     */
    @Test
    fun autoAliasReroutesSpanishToTheUsersSpanishAlias() {
        val greta = languageAlias("greta", spanishOthers.first(), createdAt = 1, speed = 1.2f)
            .copy(effectId = "cave", sentencePauseMs = 300)
        installPrimary(
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = kathleen,
            phonemizationLanguage = "auto",
            fallbackTo = pocketFallback,
            others = listOf(greta),
        )
        installPocket(PocketLanguages.SPANISH.engine)
        val cave = listOf(EffectBlock.Reverb(50f))
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = if (effectId == "cave") cave else emptyList()
        })

        val params = resolve(SynthesisRequest(spanishText, Bundle()))

        assertEquals(greta.voiceId, params.voiceId)
        assertEquals(1.2f, params.speed)
        assertEquals(cave, params.effectBlocks)
        assertEquals(300, params.sentencePauseMs)
        assertNull(params.phonemizationLanguage)
        assertNull(params.cloudAlias)

        // The client's speech rate still scales the alias's speed.
        val faster = SynthesisRequest(spanishText, Bundle()).also { req ->
            SynthesisRequest::class.java.getDeclaredField("mSpeechRate").apply { isAccessible = true }.setInt(req, 200)
        }
        assertEquals(2.4f, resolve(faster).speed, 0.001f)
    }

    /**
     * #314, German (one voice offered, Thorsten, Pocket German's default):
     * the user's German alias on him speaks at its own speed with its own
     * effect, not as the engine's default voice at the English alias's.
     */
    @Test
    fun autoAliasReroutesGermanToTheUsersGermanAlias() {
        val thorsten = languageAlias("thorsten", germanDefault, createdAt = 1, speed = 0.8f).copy(effectId = "cave")
        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, "auto", others = listOf(thorsten))
        installPocket(PocketLanguages.GERMAN.engine)
        val cave = listOf(EffectBlock.Reverb(50f))
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = if (effectId == "cave") cave else emptyList()
        })

        val params = resolve(SynthesisRequest(germanText, Bundle()))

        assertEquals(germanDefault, params.voiceId)
        assertEquals(0.8f, params.speed)
        assertEquals(cave, params.effectBlocks)
    }

    /** #314: a French alias whose voice can't speak (no latent in this build) is skipped for the next French alias (Spanish until #385). */
    @Test
    fun autoAliasSkipsAFrenchAliasWhoseVoiceCantSpeak() {
        val (silentVoice, workingVoice) = frenchOthers.take(2)
        dropLatent(silentVoice.substringAfter(':'))
        val silent = languageAlias("silent", silentVoice, createdAt = 1)
        val working = languageAlias("working", workingVoice, createdAt = 2)
        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, "auto", others = listOf(silent, working))
        installPocket(PocketLanguages.FRENCH.engine)

        assertEquals(workingVoice, resolve(SynthesisRequest(frenchText, Bundle())).voiceId)
    }

    /**
     * #314 review F4: English text on a German auto-detect alias goes to the
     * user's English alias like any other language; with none, to the
     * installed English voice (since #319 English has that step too).
     */
    @Test
    fun autoAliasReroutesEnglishToTheUsersEnglishAlias() {
        val english = languageAlias("ramone", ramone, createdAt = 1, speed = 1.1f)
        installPocket(PocketLanguages.GERMAN.engine)
        val text = "Your download has finished and the file is ready to use."

        installPrimary(PocketLanguages.GERMAN.engine, germanDefault, "auto", others = listOf(english))
        val params = resolve(SynthesisRequest(text, Bundle()))
        assertEquals(ramone, params.voiceId)
        assertEquals(1.1f, params.speed)

        installPrimary(PocketLanguages.GERMAN.engine, germanDefault, "auto")
        assertEquals(englishDefault, resolve(SynthesisRequest(text, Bundle())).voiceId)
    }

    /**
     * #314 review F2: an app's alias that can't speak, stood in for by an
     * English auto-detect primary on an English request; the text is
     * Spanish, so the user's Spanish alias speaks, and the silent notice
     * names it, not the primary. With no Spanish alias, Pocket Spanish's
     * default voice speaks and is named.
     */
    @Test
    fun aRerouteAfterAStandInNamesWhoSpokeInTheNotice() {
        val greta = alias("greta", hindiVoice)
        val primary = alias("alba", kathleen).copy(phonemizationLanguage = LangDetector.AUTO)
        val lucia = languageAlias("lucia", spanishOthers.first(), createdAt = 1)
        installPocket(PocketLanguages.SPANISH.engine)
        fun request() = fromCaller(spanishText).also { setLanguage(it, "eng", "USA") }

        installRoutes(greta, primary, others = listOf(lucia))
        val params = resolve(request())
        assertEquals(lucia.voiceId, params.voiceId)
        assertEquals(SpeechNotices.FellBack(greta, "lucia"), params.fellBack)

        installRoutes(greta, primary)
        val installed = resolve(request())
        assertEquals(PocketLanguages.SPANISH.defaultVoiceId, installed.voiceId)
        assertEquals(SpeechNotices.FellBack(greta, fakeDao.rows.getValue(installed.voiceId).displayName), installed.fellBack)
    }

    /**
     * #314 review F3: an auto-detect app alias that can't speak, with no
     * stand-in (no primary): the reroute finds the user's Spanish alias, so
     * the request posts the silent "lucia is speaking for greta", not
     * "greta has no voice".
     */
    @Test
    fun aRerouteForAnAliasThatCantSpeakPostsSpokeInsteadNotNoVoice() {
        val greta = alias("greta", hindiVoice).copy(phonemizationLanguage = LangDetector.AUTO)
        val lucia = languageAlias("lucia", spanishOthers.first(), createdAt = 1)
        installPocket(PocketLanguages.SPANISH.engine)
        installRoutes(greta, null, others = listOf(lucia))

        val params = resolve(fromCaller(spanishText))

        assertEquals(lucia.voiceId, params.voiceId)
        assertNull(params.emptyAlias)
        assertEquals(SpeechNotices.FellBack(greta, "lucia"), params.fellBack)
    }

    /**
     * #314 review F3, as #319 has it: an empty Hindi primary isn't asked in
     * other languages. Spanish goes to Spanish's primary, and Chinese, which
     * nobody here speaks, to the phone language's (English); each speaks for
     * itself.
     */
    @Test
    fun anEmptyPrimaryOfAnotherLanguageIsNotAsked_andNobodySpeaksForIt() {
        val lucia = languageAlias("lucia", spanishOthers.first(), createdAt = 1)
        installPocket(PocketLanguages.SPANISH.engine)
        installPrimary(PocketVoiceCatalog.ENGINE, hindiVoice, "auto", fallbackTo = pocketFallback, others = listOf(lucia))

        val spanish = resolve(SynthesisRequest(spanishText, Bundle()))
        assertEquals(lucia.voiceId, spanish.voiceId)
        assertNull(spanish.emptyAlias)
        assertNull(spanish.fellBack)

        // Chinese: no alias or installed voice speaks it.
        val chinese = resolve(SynthesisRequest("今天天气很好，我们去公园散步吧", Bundle()))
        assertEquals(pocketFallback.voiceId, chinese.voiceId)
        assertNull(chinese.fellBack)
    }

    /**
     * #314 review F6: a routed alias keeps its own explicit language setting
     * (an older alias's stored "es"); one that detects, or has none, gets the
     * detected language's reading (null on Pocket).
     */
    @Test
    fun aRoutedAliasKeepsItsOwnLanguageSetting() {
        installPocket(PocketLanguages.SPANISH.engine)
        for ((stored, expected) in listOf("es" to "es", LangDetector.AUTO to null, null to null)) {
            val lucia = languageAlias("lucia", spanishOthers.first(), createdAt = 1).copy(phonemizationLanguage = stored)
            installPrimary(PocketVoiceCatalog.ENGINE, kathleen, "auto", others = listOf(lucia))
            assertEquals("stored=$stored", expected, resolve(SynthesisRequest(spanishText, Bundle())).phonemizationLanguage)
        }
    }

    /**
     * #314 review F1: an app that calls setLanguage(fr) on an English
     * primary (Spanish until #385 left it one spare voice). Android stamps
     * onGetDefaultVoiceNameFor's answer into the request; it is now the user's
     * French alias's voice, and the request speaks as that alias (speed,
     * effect, pause), as does one stamped with Pocket French's default voice
     * (the answer before #314) or with no voice name. Another French alias the
     * app picked by name stays its pick.
     */
    @Test
    fun aFrenchRequestOnAnEnglishPrimaryReachesTheUsersFrenchAlias() {
        val (aliasVoice, otherVoice) = frenchOthers.take(2)
        val lucia = languageAlias("lucia", aliasVoice, createdAt = 1, speed = 1.2f).copy(effectId = "cave", sentencePauseMs = 300)
        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, null, others = listOf(lucia, languageAlias("otro", otherVoice, createdAt = 2)))
        installPocket(PocketLanguages.FRENCH.engine)
        val cave = listOf(EffectBlock.Reverb(50f))
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = if (effectId == "cave") cave else emptyList()
        })

        val voiceName = service.onGetDefaultVoiceNameFor("fra", "FRA", "")
        assertEquals("lucia", voiceName)
        assertEquals(TextToSpeech.SUCCESS, service.onIsValidVoiceName(voiceName))
        assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(voiceName))
        assertTrue(service.onGetVoices().any { it.name == voiceName })

        fun spanish(voice: String?) = (if (voice == null) SynthesisRequest(frenchText, Bundle()) else named(voice, frenchText))
            .also { setLanguage(it, "fra", "FRA") }
        for (stamped in listOf(voiceName, PocketLanguages.FRENCH.defaultVoiceId, null)) {
            val params = resolve(spanish(stamped))
            assertEquals("stamped=$stamped", aliasVoice, params.voiceId)
            assertEquals(1.2f, params.speed)
            assertEquals(cave, params.effectBlocks)
            assertEquals(300, params.sentencePauseMs)
        }

        val picked = resolve(spanish("otro"))
        assertEquals(otherVoice, picked.voiceId)
        assertEquals(1.0f, picked.speed)
        assertEquals(emptyList<EffectBlock>(), picked.effectBlocks)

        // An English request still gets the English primary.
        assertEquals("primary", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
    }

    /** #314 review F1, German: Thorsten is Pocket German's default too, so only the alias's speed tells; it is the alias's. */
    @Test
    fun aGermanRequestOnAnEnglishPrimarySpeaksAtTheGermanAliasSpeed() {
        val thorsten = languageAlias("thorsten", germanDefault, createdAt = 1, speed = 0.8f)
        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, null, others = listOf(thorsten))
        installPocket(PocketLanguages.GERMAN.engine)
        val voiceName = service.onGetDefaultVoiceNameFor("deu", "DEU", "")
        assertEquals("thorsten", voiceName)

        val params = resolve(named(voiceName, germanText).also { setLanguage(it, "deu", "DEU") })
        assertEquals(germanDefault, params.voiceId)
        assertEquals(0.8f, params.speed)
    }

    /**
     * #314 review F1: a primary that speaks the request's language keeps it,
     * with another alias of that language first in the list: it is the one
     * named for Spanish, and a request stamped with it, or with Pocket
     * Spanish's default voice (the answer before #314), gets it.
     */
    @Test
    fun aRequestInThePrimarysLanguageKeepsThePrimary() {
        val (own, other) = frenchOthers.take(2)
        installPrimary(PocketLanguages.FRENCH.engine, own, null, others = listOf(languageAlias("other", other, createdAt = -1)))
        installPocket(PocketLanguages.FRENCH.engine)
        val voiceName = service.onGetDefaultVoiceNameFor("fra", "FRA", "")
        assertEquals("primary", voiceName)
        for (stamped in listOf(voiceName, PocketLanguages.FRENCH.defaultVoiceId)) {
            val params = resolve(named(stamped, frenchText).also { setLanguage(it, "fra", "FRA") })
            assertEquals("stamped=$stamped", own, params.voiceId)
            assertEquals(1.5f, params.speed)
        }
    }

    /** A Venice Kokoro French voice (a known language: `ff_`), as a provider with a key lists it. */
    private val cloudFrench = VoiceMeta(
        id = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:ff_siwis",
        engine = CloudApiVoiceCatalog.ENGINE,
        displayName = "Siwis (cloud)",
        languageCode = "fr-FR",
        sampleRate = 24_000,
        gender = null,
    )

    private val frenchText = "Le téléchargement est terminé et le fichier est prêt à être utilisé."

    /**
     * #314 and the privacy rule (Max 2026-09-28): an auto-detect alias never
     * sends text to a cloud alias, even one first in the list that speaks
     * the language; the next on-device alias does, else Pocket French.
     */
    @Test
    fun autoAliasNeverReroutesToACloudAlias() {
        register(FakeCloudEngine())
        fakeDao.rows[cloudFrench.id] = cloudFrench
        val cloud = languageAlias("cloud", cloudFrench.id, createdAt = 1)
        val frenchOther = PocketLanguages.FRENCH.voices.map { it.id }
            .first { it != PocketLanguages.FRENCH.defaultVoiceId && it.substringAfter(':') != "kathleen" }
        val onDevice = languageAlias("amelie", frenchOther, createdAt = 2)
        installPocket(PocketLanguages.FRENCH.engine)

        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, "auto", others = listOf(cloud))
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, resolve(SynthesisRequest(frenchText, Bundle())).voiceId)

        installPrimary(PocketVoiceCatalog.ENGINE, kathleen, "auto", others = listOf(cloud, onDevice))
        assertEquals(frenchOther, resolve(SynthesisRequest(frenchText, Bundle())).voiceId)
    }

    /**
     * #314 review F5 and the privacy rule (Max 2026-09-28): the stay-put and
     * reroute paths never move text TO a cloud voice. A Spanish auto-detect
     * alias reading Spanish stays on its own voice with a cloud Spanish alias
     * first in the list; English with only a cloud English alias, which the
     * user didn't make primary, goes to the installed English voice.
     */
    @Test
    fun autoAliasNeverMovesTextToACloudVoice() {
        fun cloudRow(key: String, tag: String) = VoiceMeta(
            id = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:$key",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = key,
            languageCode = tag,
            sampleRate = 24_000,
            gender = null,
        )
        val dora = cloudRow("ef_dora", "es-ES")
        val heart = cloudRow("af_heart", "en-US")
        register(FakeCloudEngine())
        fakeDao.rows[dora.id] = dora
        fakeDao.rows[heart.id] = heart
        installPocket(PocketLanguages.SPANISH.engine)
        val own = spanishOthers.first()
        installPrimary(
            PocketLanguages.SPANISH.engine, own, "auto",
            others = listOf(languageAlias("dora", dora.id, createdAt = -2), languageAlias("heart", heart.id, createdAt = -1)),
        )

        assertEquals(own, resolve(SynthesisRequest(spanishText, Bundle())).voiceId)
        assertEquals(englishDefault, resolve(SynthesisRequest("Your download has finished and the file is ready to use.", Bundle())).voiceId)
    }

    /** #314: an auto-detect alias whose own voice speaks the language keeps it, even with another alias of that language first. */
    @Test
    fun autoAliasWhoseVoiceSpeaksTheLanguageKeepsIt() {
        val (own, other) = frenchOthers.take(2)
        installPrimary(PocketLanguages.FRENCH.engine, own, "auto", others = listOf(languageAlias("other", other, createdAt = -1)))
        installPocket(PocketLanguages.FRENCH.engine)

        val params = resolve(SynthesisRequest(frenchText, Bundle()))
        assertEquals(own, params.voiceId)
        assertEquals(1.5f, params.speed)
    }

    @Test
    fun onSynthesizeText_autoAliasEnglishTextStaysOnItsVoice() {
        // The common case: an English utterance on an auto-detect English
        // Pocket alias never leaves its voice, and hands the engine no language.
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.FRENCH.engine)
        fakeEngine.nextPcm = ShortArray(1024)

        val request = SynthesisRequest("Your download has finished and the file is ready.", Bundle())
        service.onSynthesizeText(request, FakeSynthesisCallback())

        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
    }

    @Test
    fun anEchoOfTheDefaultIsStillRerouted() {
        // Android fills voiceName in for any client that calls setLanguage,
        // from onGetDefaultVoiceNameFor: the primary. That is our echo, not
        // a pick, so clearly Portuguese text still goes to Portuguese (#60;
        // before, every ordinary app kept the Spanish on Kitten).
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.PORTUGUESE.engine)
        val name = service.onGetDefaultVoiceNameFor("eng", "USA", "")

        val request = named(name, "O download terminou e o arquivo está pronto para usar.")

        assertEquals(PocketLanguages.PORTUGUESE.defaultVoiceId, resolve(request).voiceId)
    }

    /**
     * #343: an alias an app picked by name is the app's own, as a route is
     * (row 1): it keeps short text, and clearly other-language text goes on
     * to that language's voice. (A voice picked by name used to keep every
     * text, row 2.)
     */
    @Test
    fun anAppsPickedAliasHandsClearlyOtherLanguageTextOn_likeARoute() {
        installPocketPrimary(phonemizationLanguage = "auto")
        installPocket(PocketLanguages.SPANISH.engine)

        val long = resolve(pickedAlias("La descarga ha terminado y el archivo está listo para usar.", ramone))
        assertEquals(PocketLanguages.SPANISH.defaultVoiceId, long.voiceId)
        assertEquals(ramone, resolve(pickedAlias("hola", ramone)).voiceId)
    }

    @Test
    fun onSynthesizeText_unsupportedRequestLanguageKeepsTheDefaultVoice() {
        fakeEngine.nextPcm = ShortArray(1024)

        val request = newRequestWithLanguage("guten Tag", "deu", "DEU")
        service.onSynthesizeText(request, FakeSynthesisCallback())

        // No German voice exists → the default voice speaks: English
        // Pocket's, installed in this fixture.
        assertEquals(
            PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            fakeEngine.calls.single().second,
        )
    }

    // -- an alias's stored reading doesn't hold text of another language (#319) --

    /**
     * French text goes to French whatever reading the English primary stored
     * (until #319 an explicit "en-us" or none kept it); the stored reading
     * applies to what the alias itself speaks.
     */
    @Test
    fun onSynthesizeText_anAliasWithAnExplicitLanguageKeepsItForItsOwnText() {
        installPocket(PocketLanguages.FRENCH.engine)
        installPocketPrimary(phonemizationLanguage = "en-us")
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, resolve(SynthesisRequest(frenchText, Bundle())).voiceId)

        fakeEngine.nextPcm = ShortArray(1024)
        service.onSynthesizeText(SynthesisRequest("Hello there.", Bundle()), FakeSynthesisCallback())
        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertEquals("en-us", fakeEngine.languages.single())
    }

    // -- expressiveness (#36; unused since #232) ---------------------------------

    @Test
    fun onSynthesizeText_aSavedAliasExpressivenessChangesNothingTheEngineIsHanded() {
        fakeEngine.nextPcm = ShortArray(1024)
        installPocketPrimary()
        service.onSynthesizeText(SynthesisRequest("Hello there.", Bundle()), FakeSynthesisCallback())
        installPocketPrimary(expressiveness = 0.7f)
        service.onSynthesizeText(SynthesisRequest("Hello there.", Bundle()), FakeSynthesisCallback())

        assertEquals(2, fakeEngine.calls.size)
        assertEquals(fakeEngine.calls[0], fakeEngine.calls[1])
        assertEquals(fakeEngine.languages[0], fakeEngine.languages[1])
        assertEquals(fakeEngine.sentencePauses[0], fakeEngine.sentencePauses[1])
    }

    // -- pause between sentences (#96) -------------------------------------------

    @Test
    fun onSynthesizeText_primaryAliasSentencePauseReachesTheEngine() {
        installPocketPrimary(sentencePauseMs = 500)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("Hello there. Bye now.", Bundle()), FakeSynthesisCallback())

        assertEquals(listOf(500), fakeEngine.sentencePauses)
    }

    @Test
    fun onSynthesizeText_withAPauseParagraphsStayOneEngineRequest() {
        // The engine puts the paragraph pause in itself: no fresh first-audio wait per paragraph.
        installPocketPrimary(sentencePauseMs = 500)
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("First one.\n\nSecond one.", Bundle()), FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
        assertTrue(fakeEngine.calls.single().first.contains("\n\n"))
        assertEquals(listOf(500), fakeEngine.sentencePauses)
    }

    @Test
    fun onSynthesizeText_atNaturalTheEngineGetsNoPause() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024)

        service.onSynthesizeText(SynthesisRequest("First one.\n\nSecond one.", Bundle()), FakeSynthesisCallback())

        assertEquals(1, fakeEngine.calls.size)
        assertEquals(listOf(0), fakeEngine.sentencePauses)
    }

    /** The same with no stored reading; with no French voice here, the English primary reads it, with no language for the engine. */
    @Test
    fun onSynthesizeText_anAliasWithNoStoredLanguage() {
        installPocketPrimary(phonemizationLanguage = null)
        fakeEngine.nextPcm = ShortArray(1024)
        service.onSynthesizeText(SynthesisRequest(frenchText, Bundle()), FakeSynthesisCallback())
        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertNull(fakeEngine.languages.single())
    }

    @Test
    fun anAliasWithNoStoredLanguage_frenchTextGoesToTheInstalledFrenchVoice() {
        installPocket(PocketLanguages.FRENCH.engine)
        installPocketPrimary(phonemizationLanguage = null)
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, resolve(SynthesisRequest(frenchText, Bundle())).voiceId)
    }

    // -- alias offline fallback ---------------------------------------------
    //
    // A primary whose voice fails is retried in its fallback alias's voice —
    // but only while nothing has been heard yet. The fallback can only
    // re-speak the whole utterance, so after a partial stream it would
    // repeat the opening to a screen-reader user.

    private val pocketFallback = app.marmalade.tts.data.db.VoiceAlias(
        id = "id-fallback",
        name = "offline",
        engine = PocketVoiceCatalog.ENGINE,
        voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed = 1f,
        effectPreset = "NONE",
        createdAt = 0L,
    )

    @Test
    fun onSynthesizeText_primaryFailsBeforeAnyAudio_fallbackVoiceSpeaks() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = IllegalStateException("network down")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello world", Bundle()), callback)

        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(0, callback.events.count { it is FakeSynthesisCallback.Event.Error })
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    @Test
    fun onSynthesizeText_primaryFailsMidStream_errorsInsteadOfRespeakingInFallback() {
        val cloud = installCloudPrimaryWithPocketFallback()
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

    /**
     * #306 L7: the fallback got the failed voice's text rules, so a cloud
     * voice's English time rule wrote "nine thirty" for a fallback whose
     * engine has it off (a German Pocket fallback read "nine thirty Uhr").
     */
    @Test
    fun onSynthesizeText_fallbackVoiceGetsItsOwnEnginesTextRules() {
        fakeSettings.rulesByEngine[CloudApiVoiceCatalog.ENGINE] = setOf("time")
        fakeSettings.rulesByEngine[PocketVoiceCatalog.ENGINE] = emptySet()
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = IllegalStateException("network down")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        service.onSynthesizeText(SynthesisRequest("Meet at 9:30", Bundle()), FakeSynthesisCallback())

        val text = fakeEngine.calls.single().first
        assertTrue(text, "9:30" in text && "nine" !in text)
    }

    private val connectivity get() = ApplicationProvider.getApplicationContext<Context>().getSystemService(android.net.ConnectivityManager::class.java)

    /** #317.1: the provider answered with an error: the fallback speaks, with the silent notice (#371: "Cloud voice for primary failed", "offline spoke instead."; "has no voice" would be wrong). */
    @Test
    fun cloudFailure_anErrorFromTheProvider_theFallbackSpeaksWithTheSilentTitleOnlyNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }

        assertTrue(audioBytes(speak(SynthesisRequest("hello world", Bundle()))) > 0)

        assertEquals(englishDefault, fakeEngine.calls.single().second)
        val posted = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).allNotifications.single()
        assertEquals("Cloud voice for primary failed", org.robolectric.Shadows.shadowOf(posted).contentTitle)
        assertEquals("offline spoke instead.", org.robolectric.Shadows.shadowOf(posted).contentText)
        assertNull(posted.sound)
    }

    /** #317.1: no internet: the fallback speaks and nothing is posted. */
    @Test
    fun cloudFailure_noInternet_theFallbackSpeaksWithNoNotice() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = java.net.UnknownHostException("api.example")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        assertTrue(audioBytes(speak(SynthesisRequest("hello world", Bundle()))) > 0)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(emptyList<String>(), shade())
    }

    /** Android says there's no network: the provider isn't tried at all. */
    @Test
    fun cloudFailure_withNoNetworkTheCloudIsSkipped() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.nextPcm = ShortArray(1024)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        org.robolectric.Shadows.shadowOf(connectivity).setDefaultNetworkActive(false)
        assertTrue(audioBytes(speak(SynthesisRequest("hello world", Bundle()))) > 0)
        assertEquals(0, cloud.calls)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(emptyList<String>(), shade())
    }

    /** Review L5: a stop after the cloud voice failed and before its stand-in starts: nothing speaks, and no notice says it did. */
    @Test
    fun cloudFailure_aStopBeforeTheStandInStarts_isCleanAndSaysNothing() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(500)
        cloud.whenAsked = { service.onStop() }
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        val callback = speak(SynthesisRequest("hello world", Bundle()))
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(0, audioBytes(callback))
        assertEquals(1, callback.events.count { it == FakeSynthesisCallback.Event.Done })
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.Error })
        assertEquals(emptyList<String>(), shade())
        // The next request is spoken.
        cloud.whenAsked = {}
        assertTrue(audioBytes(speak(SynthesisRequest("hello again", Bundle()))) > 0)
    }

    /**
     * Review H1: nothing picked, and the cloud primary's text in a language no
     * voice here speaks: an on-device voice speaks, as on main. The cloud
     * alias is Spanish's primary: Max's ruling of 2026-12-03 21:53 (#325)
     * keeps text of a language it isn't primary for away from it, and since
     * 22:00 it speaks that one language.
     */
    @Test
    fun cloudFailure_onAutomatic_inALanguageNoVoiceSpeaks_anOnDeviceAliasSpeaks() {
        val cloud = installCloudVoices("bf_alice")
        val alloy = cloudAlice.copy(id = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy")
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = alloy.id, phonemizationLanguage = "es", others = listOf(pocketFallback))
        fakeSettings.setPrimaries(mapOf("es" to "id-test"))
        cloud.synthesizeException = java.net.UnknownHostException("api.example")
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        assertTrue(audioBytes(speak(SynthesisRequest(spanishText, Bundle()))) > 0)
        assertEquals(1, cloud.calls)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(emptyList<String>(), shade())
    }

    /** The same with the provider answering an error: the silent notice names both. */
    @Test
    fun cloudFailure_onAutomatic_anErrorFromTheProvider_theStandInSpeaksWithTheNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val cloud = installCloudVoices("bf_alice")
        val alloy = cloudAlice.copy(id = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy")
        // Spanish's primary: see the test above (#325).
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = alloy.id, phonemizationLanguage = "es", others = listOf(pocketFallback))
        fakeSettings.setPrimaries(mapOf("es" to "id-test"))
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(500)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        assertTrue(audioBytes(speak(SynthesisRequest(spanishText, Bundle()))) > 0)
        assertEquals(1, cloud.calls)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(listOf("Cloud voice for primary failed"), shade())
        assertNull(org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).allNotifications.single().sound)
    }

    // -- The primaries kept in memory (#319) ----------------------------------

    /** [installRoutes]' app routed to Kathleen, Alba the primary, over DAOs that change; [reads]: times the aliases were opened. */
    private inner class Followed(failing: () -> Boolean = { false }) {
        val aliases = app.marmalade.tts.ui.screen.FakeAliasDao(listOf(alias("alba", englishDefault), alias("kath", kathleen), alias("nova", cloudAlice.id)))
        val routes = app.marmalade.tts.ui.screen.FakeAppAliasMappingDao(listOf(app.marmalade.tts.data.db.AppAliasMapping(CALLER, "kath", null, 0L)))
        val reads = java.util.concurrent.atomic.AtomicInteger()

        init {
            val ctx: Context = ApplicationProvider.getApplicationContext()
            behindCallerUid(CALLER)
            installCloudVoices("bf_alice")
            fakeSettings.setPrimaries(mapOf("en" to "alba"))
            val dao = object : app.marmalade.tts.data.db.VoiceAliasDao by aliases {
                override fun getAll() = aliases.getAll().onStart { reads.incrementAndGet() }.onEach { check(!failing()) { "the database went away" } }
            }
            wireAliases(routes, dao)
        }

        val repository = service.primaryAliases
        fun voice(): String = resolve(SynthesisRequest("hello", Bundle())).voiceId
        fun routedVoice(): String = resolve(fromCaller()).voiceId

        fun eventually(expected: String, actual: () -> String) {
            val until = System.nanoTime() + 5_000_000_000
            while (actual() != expected && System.nanoTime() < until) Thread.sleep(5)
            assertEquals(expected, actual())
        }

        fun follow(): kotlinx.coroutines.Job {
            val job = service.followPrimaries()
            val until = System.nanoTime() + 5_000_000_000
            while (snapshot() == null && System.nanoTime() < until) Thread.sleep(5)
            checkNotNull(snapshot())
            return job
        }

        fun snapshot(): Any? = MarmaladeTtsService::class.java.getDeclaredField("primariesSnapshot").apply { isAccessible = true }.get(service)
    }

    // -- #442 1-8: the voice-sample renderer speaks through an alias per voice --

    /** Its line must stay with the alias: text clearly in another language would go to that language's voice. */
    @Test
    fun sampleLines_eachVoicesLineIsSpokenByTheAliasOnIt() {
        val voices = app.marmalade.tts.data.VoiceSampleSet.voices
        installPocket(*voices.map { it.engine }.distinct().toTypedArray())
        assertTrue(voices.isNotEmpty())
        for (v in voices) {
            aliasesOn(alias("sample", v.id))
            assertEquals(v.id, resolve(newRequestWithVoice(app.marmalade.tts.data.PreviewLines.lineFor(v), "sample")).voiceId)
        }
    }

    // -- #442 1-4: an app with a shared user id ------------------------------

    /** [Followed]'s app routed to Kathleen, with a user id that others may share. */
    @Test
    fun sharedUserId_anAppAloneWithItsId_getsItsOwnVoice() {
        val f = Followed()
        behindCallerUid(CALLER, shared = true)
        assertEquals(kathleen, f.routedVoice())
    }

    /** Which of the two is asking can't be told: the companion must not get a voice the user gave the other app. */
    @Test
    fun sharedUserId_withAnAppTheUserChoseNothingFor_keepsThePrimary() {
        val f = Followed()
        behindCallerUid(CALLER, "com.example.companion")
        assertEquals(englishDefault, f.routedVoice())
    }

    @Test
    fun sharedUserId_appsWithTheSameVoice_getIt_andWithDifferentOnesThePrimary() {
        val f = Followed()
        behindCallerUid(CALLER, "com.example.companion")
        runBlocking { f.routes.upsert(app.marmalade.tts.data.db.AppAliasMapping("com.example.companion", "kath", null, 0L)) }
        assertEquals(kathleen, f.routedVoice())
        runBlocking { f.routes.upsert(app.marmalade.tts.data.db.AppAliasMapping("com.example.companion", "nova", null, 0L)) }
        assertEquals(englishDefault, f.routedVoice())
    }

    /** Android's own ids (Settings' `android.uid.system`) are shared by system packages of all kinds. */
    @Test
    fun sharedUserId_ofTheSystem_keepsThePrimary() {
        val f = Followed()
        val system = android.os.Process.SYSTEM_UID
        behindCallerUid(CALLER, shared = true, uid = system)
        assertEquals(englishDefault, resolve(fromCaller(uid = system)).voiceId)
    }

    /** What [CALLER_UID]'s text is spoken with when a cloud alias is English's primary and [CALLER] is routed to Alba, on the phone. */
    private fun keptOnPhone(vararg behind: String, uid: Int = CALLER_UID, name: String? = null): MarmaladeTtsService.SynthParams {
        installCloudVoices("af_heart")
        fakeSettings.keys.value = mapOf("venice" to "k")
        val alba = alias("Alba", englishDefault)
        val heart = alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en")
        installRoutes(perApp = alba, primary = null, others = listOf(heart))
        fakeSettings.setPrimaries(mapOf("en" to "Heart"))
        behindCallerUid(*behind, shared = true, uid = uid)
        val text = "hello there, the weather is nice today and we are going out"
        return resolve(if (name == null) fromCaller(text, uid) else named(name, text, uid))
    }

    /** #472: one of the apps behind the id is kept on the phone, so no cloud voice gets what may be its text. */
    @Test
    fun sharedUserId_withAnAppRoutedToThePhone_neverReachesACloudVoice() {
        assertEquals(englishDefault, keptOnPhone(CALLER, "com.example.companion").voiceId)
        assertEquals("nor by name", englishDefault, keptOnPhone(CALLER, "com.example.companion", name = "Heart").voiceId)
    }

    @Test
    fun sharedUserId_ofTheSystem_withAnAppRoutedToThePhone_neverReachesACloudVoice() {
        assertEquals(englishDefault, keptOnPhone(CALLER, uid = android.os.Process.SYSTEM_UID).voiceId)
    }

    /** The user chose the cloud voice, and nothing behind this id is kept on the phone. */
    @Test
    fun sharedUserId_withNoRouteAtAll_keepsTheCloudPrimary() {
        assertTrue(keptOnPhone("com.example.one", "com.example.companion").voiceId.endsWith("af_heart"))
    }

    /** Before the first emission a request reads them itself. */
    @Test
    fun primaries_aRequestBeforeTheFirstEmissionReadsThem() {
        val f = Followed()
        assertEquals(null, f.snapshot())
        assertEquals(englishDefault, f.voice())
        assertEquals(kathleen, f.routedVoice())
        assertEquals(2, f.reads.get())
    }

    @Test
    fun primaries_aRequestSeesEveryChangeMadeInTheApp_withoutReadingThemAgain() {
        val f = Followed()
        val job = f.follow()
        assertEquals(englishDefault, f.voice())
        assertEquals(kathleen, f.routedVoice())

        runBlocking { f.routes.delete(CALLER) } // the route removed
        f.eventually(englishDefault, f::routedVoice)
        fakeSettings.setPrimaries(mapOf("en" to "kath")) // the primary moved
        f.eventually(kathleen, f::voice)
        fakeSettings.setPrimaries(mapOf("en" to "nova"))
        f.eventually(cloudAlice.id, f::voice)
        assertEquals("only the follower opened them", 1, f.reads.get())

        runBlocking { assertTrue(f.repository.release("en")) } // the cloud primary's switch off
        val opened = f.reads.get()
        f.eventually(englishDefault, f::voice)
        runBlocking { f.aliases.delete("alba") } // an alias deleted
        f.eventually(kathleen, f::voice)
        assertEquals(opened, f.reads.get())
        job.cancel()
    }

    /** A follower that failed must not leave an old snapshot behind, and the next request starts it again. */
    @Test
    fun primaries_areReadByTheRequestAfterFollowingThemFailed_whichFollowsThemAgain() {
        var failing = false
        val f = Followed { failing }
        val job = f.follow()
        failing = true
        runBlocking {
            f.aliases.upsert(alias("new", kathleen))
            job.join()
        }
        failing = false
        assertEquals(null, f.snapshot())
        fakeSettings.setPrimaries(mapOf("en" to "kath"))
        assertEquals(kathleen, f.voice())
        f.eventually("following") { if (f.snapshot() == null) "not following" else "following" }
    }

    @Test
    fun primaries_aFollowerThatStoppedLeavesNoSnapshot() {
        val f = Followed()
        val job = f.follow()
        runBlocking { job.cancel(); job.join() }
        assertEquals(null, f.snapshot())
    }

    /** No fallback picked: the installed English voice speaks, even at another sample rate than the cloud voice's (#319). */
    @Test
    fun cloudFailure_withNoPickedFallback_anInstalledVoiceSpeaksAtItsOwnRate() {
        val cloud = FakeCloudEngine().apply { synthesizeException = java.net.UnknownHostException("api.example") }
        register(cloud)
        fakeDao.rows[cloudAlice.id] = cloudAlice.copy(sampleRate = 44_100)
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = null)
        fakeEngine.nextPcm = ShortArray(1024) { 0 }
        val callback = speak(SynthesisRequest("hello world", Bundle()))
        assertEquals(1, cloud.calls)
        assertEquals(englishDefault, fakeEngine.calls.single().second)
        assertEquals(24_000, callback.events.filterIsInstance<FakeSynthesisCallback.Event.Start>().single().sampleRate)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    /**
     * q9 (Max 2026-12-05): "voice not installed" only when an app tries to
     * speak, or speech fails; never from a plain availability check: not
     * Android's start-up load of the phone's language, not an app's
     * isLanguageAvailable or setLanguage (which asks for the default name).
     */
    @Test
    fun q9_noLanguageQueryPostsVoiceNotInstalled() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        app.marmalade.tts.install.AppUpgrade.recordStart(ctx.filesDir, 10040010, hadDatabase = true)
        app.marmalade.tts.install.AppUpgrade.clearIntro(ctx.filesDir)
        FirstVoiceNotification.resetRateLimit(ctx)

        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onLoadLanguage("deu", "DEU", ""))
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("deu", "DEU", ""))
        assertEquals("", service.onGetDefaultVoiceNameFor("deu", "DEU", ""))
        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals(emptyList<String>(), shade())
        assertFalse(java.io.File(ctx.filesDir, FirstVoiceNotification.MISSING_FILE).exists())
    }

    /** #317.3: a new install with setup done and no voice at all gets the "voice not installed" notice; not during setup. */
    @Test
    fun aNewInstallSetUpWithNoVoice_getsTheVoiceNotInstalledNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        app.marmalade.tts.install.AppUpgrade.recordStart(ctx.filesDir, 10040000, hadDatabase = false)
        FirstVoiceNotification.resetRateLimit(ctx)
        uninstallEverything()
        val request = newRequestWithLanguage("hello", "eng", "USA")
        speak(request)
        assertEquals(emptyList<String>(), shade())
        kotlinx.coroutines.runBlocking { fakeSettings.setOnboarded(true) }
        speak(request)
        assertEquals(listOf("English voice not installed"), shade())
    }

    /** A cloud primary with a Pocket fallback; returns the cloud fake. */
    private fun installCloudPrimaryWithPocketFallback(): FakeCloudEngine {
        val cloud = installCloudVoices("bf_alice")
        installPrimary(
            engine = CloudApiVoiceCatalog.ENGINE,
            voiceId = cloudAlice.id,
            phonemizationLanguage = null,
            fallbackTo = pocketFallback,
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

    private val chaowenPack = VoicePackCatalog.ZH_CHAOWEN_MEDIUM.id
    private val chaowenVoiceId = VitsVoiceCatalog.voiceId(chaowenPack)

    /**
     * Every VITS pack is hidden in 2.0.0 (Chinese with Chaowen, #264), so an
     * alias on one speaks only when nobody can stand in for it: no Pocket
     * voice on disk, and a cloud catalog voice so system TTS has a voice at all.
     */
    private fun onlyAVitsVoiceCanSpeak() {
        uninstallEverything()
        installCloudVoices("af_heart")
    }

    /** The Ukrainian pack: unreleased (developer-only), multi-speaker. */
    private val ukrainianPack = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.id

    @Test
    fun onSynthesizeText_vitsVoiceRoutesToVitsEngineNotTheDefault() {
        onlyAVitsVoiceCanSpeak()
        fakeVits.installedPacks = listOf(chaowenPack)
        fakeVits.nextPcm = ShortArray(2048) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias("hello", chaowenVoiceId), callback)

        // Routed to VITS, never the default engine (English Pocket).
        assertEquals("VITS voice must hit the vits engine exactly once", 1, fakeVits.calls.size)
        assertEquals("VITS voice must NOT touch the Pocket engine", 0, fakeEngine.calls.size)
        assertEquals(chaowenVoiceId, fakeVits.calls.single().second)
        // Committed rate is the pack's 22.05 kHz, not a 24 kHz engine default.
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(22_050, start.sampleRate)
    }

    @Test
    fun onSynthesizeText_vitsSampleRateIsPerPackNotAnEngineDefault() {
        // Packs differ (16 kHz x_low, 22.05 kHz medium/high), so the service
        // must commit the requested VOICE's rate, not one engine constant. The
        // Chaowen row is 22.05 kHz while the fake engine's constant is 16 kHz
        // — so a Start of 22.05 kHz proves the per-pack VoiceMeta rate won,
        // exactly as it must in the system stream (streamPcm honours only the
        // committed rate).
        onlyAVitsVoiceCanSpeak()
        fakeVits.engineRate = 16_000
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias("hi", chaowenVoiceId), callback)

        assertEquals(1, fakeVits.calls.size)
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(22_050, start.sampleRate)
    }

    @Test
    fun onSynthesizeText_vitsPrimaryOnAColdCache_commitsThePacksRate() {
        // The alias path hands back a voice id without touching the routing
        // cache, and in a cold process the onCreate collector hasn't filled
        // it yet (here it never runs). The committed rate must still be the
        // row's, not the engine constant — the fake engine reports 16 kHz, as
        // on device until a pack loads (which is how a 22.05 kHz Jenny primary
        // spoke slow and low on first use), so a Start of 22.05 kHz for
        // Chaowen proves the row was read.
        installPrimary(
            engine = VitsVoiceCatalog.ENGINE,
            voiceId = chaowenVoiceId,
            phonemizationLanguage = null,
        )
        // English Pocket would speak the English text; a cloud voice keeps system TTS from having no voice at all.
        uninstallEverything()
        installCloudVoices("af_heart")
        fakeVits.engineRate = 16_000
        fakeVits.nextPcm = ShortArray(1024) { 0 }

        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(SynthesisRequest("hello", Bundle()), callback)

        assertEquals(1, fakeVits.calls.size)
        val start = callback.events.first() as FakeSynthesisCallback.Event.Start
        assertEquals(22_050, start.sampleRate)
    }

    @Test
    fun onLoadVoice_refusesAnAliasOnAHiddenLanguagesVitsVoiceEvenOnDisk() {
        // Both packs are hidden in 2.0.0, Chaowen with Chinese (#264) and the
        // Ukrainian one with Ukrainian (#307, Lada included), so an alias on
        // either isn't listed or loaded, even with its pack on disk (#294).
        val ctx: Context = ApplicationProvider.getApplicationContext()
        for (pack in listOf(ukrainianPack, chaowenPack)) {
            java.io.File(ctx.filesDir, "engines/${VitsVoiceCatalog.ENGINE}/packs/$pack").mkdirs()
        }
        fakeVits.installedPacks = listOf(ukrainianPack, chaowenPack)
        val ukrainian = VitsVoiceCatalog.voiceId(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.voices.first().voiceKey)
        aliasesOn(alias("Lada", ukrainian), alias("Chaowen", chaowenVoiceId))
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice("Lada"))
        assertEquals(TextToSpeech.ERROR, service.onLoadVoice("Chaowen"))
        assertEquals(emptyList<String>(), service.onGetVoices().map { it.name })
    }

    @Test
    fun onGetVoices_advertisesNoInstalledPackOfAHiddenLanguage() {
        // An installed released pack was advertised with its own language
        // (zh-CN); Chaowen, the one released pack, is hidden with Chinese for
        // now (#264), so not even its download on disk reaches the system.
        fakeVits.installedPacks = listOf(chaowenPack)
        aliasesOn(alba, alias("Chaowen", chaowenVoiceId))

        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("zho", "CHN", ""))
    }

    @Test
    fun onGetVoices_hidesEveryVitsVoiceWhenNoPackIsInstalled() {
        // Engine absent (no pack on disk) → not one VITS voice reaches the
        // system, even though the DAO holds every catalog row.
        fakeVits.installedPacks = emptyList()
        aliasesOn(alba, alias("Chaowen", chaowenVoiceId))
        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
    }

    @Test
    fun onGetVoices_hidesAStagedPackEvenWhenItIsInstalled() {
        // A developer-sideloaded, unreleased pack (Ukrainian) must never be
        // advertised to the OS: the system-TTS surface is user-facing and only
        // ever exposes released voices. The staged Ukrainian voices don't show
        // (nor does Chaowen, released but hidden with Chinese for now, #264).
        fakeVits.installedPacks = listOf(chaowenPack, ukrainianPack)
        val ukrainian = VitsVoiceCatalog.voiceId(VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM.voices.first().voiceKey)
        aliasesOn(alba, alias("Lada", ukrainian), alias("Chaowen", chaowenVoiceId))

        assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
    }

    // -- #117 SEC-1a: cloud aliases are listed after on-device ones ----------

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
                cloudRows + PocketVoiceCatalog.voices + VitsVoiceCatalog.voices,
            ),
        )
        return cloud
    }

    @Test
    fun onGetVoices_listsCloudAliasesAfterOnDeviceOnes() {
        installCloudVoices("af_heart", "bf_alice")
        fakeSettings.keys.value = mapOf("venice" to "k")
        aliasesOn(alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en"), alba)

        val voices = service.onGetVoices()
        // A client taking the first English voice must get an on-device one.
        assertEquals(listOf(false, true), voices.map { it.isNetworkConnectionRequired })
    }

    @Test
    fun onGetDefaultVoiceNameFor_prefersAnOnDeviceAliasOverACloudOne() {
        // English Pocket is on device and no pointer is stored: the on-device
        // alias is English's primary by itself, a cloud one never (#319).
        installCloudVoices("bf_alice")
        fakeSettings.keys.value = mapOf("venice" to "k")
        aliasesOn(alias("Alice", cloudAlice.id).withLanguage("en"), alba)

        assertEquals("Alba", service.onGetDefaultVoiceNameFor("eng", "GBR", ""))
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
        // Without the catalog default (it would answer first): the locale match decides.
        val advertised = listOf(cloudAlice) + PocketVoiceCatalog.voices.filter { it.id != englishDefault }

        val picked = MarmaladeTtsService.englishDefaultVoiceId(null, "GBR", advertised)
        assertEquals(PocketVoiceCatalog.ENGINE, advertised.single { it.id == picked }.engine)
    }

    @Test
    fun localeDefaultVoice_fallsBackToACloudVoiceOnlyWhenNoOnDeviceVoiceSpeaksTheLanguage() {
        // Whether such a voice should be offered at all is #122; until then
        // a cloud-only language keeps its cloud default.
        assertEquals(cloudAlice, MarmaladeTtsService.localeDefaultVoice("eng", "GBR", listOf(cloudAlice)))
    }

    // #240: onLoadLanguage warms the engine that would speak the loaded
    // language, not always the English primary's; #370: who SpeakerResolver
    // has speak it, the stand-in for a language with no voice, else nothing.

    private fun warmUpVoice(lang: String?, country: String? = null) = runBlocking { service.warmUpVoiceFor(lang, country) }

    @Test
    fun warmUp_aGermanLoadWarmsTheGermanVoice_notTheEnglishPrimary() {
        installPocket(PocketLanguages.GERMAN.engine)
        aliasesOn(alias("Alba", englishDefault), alias("Thorsten", germanDefault))
        assertEquals(germanDefault, warmUpVoice("deu", "DEU"))
        assertEquals(germanDefault, warmUpVoice("de"))
    }

    @Test
    fun warmUp_anEnglishLoadWarmsTheEnglishPrimary() {
        aliasesOn(alias("Kath", kathleen), alias("Alba", englishDefault))
        fakeSettings.setPrimaries(mapOf("en" to "Kath"))
        assertEquals(kathleen, warmUpVoice("eng", "USA"))
        assertEquals(kathleen, warmUpVoice(null))
    }

    @Test
    fun warmUp_aLanguageWithNoVoiceOnThePhoneWarmsItsStandIn() {
        aliasesOn(alias("Alba", englishDefault))
        assertEquals(PocketVoiceCatalog.ENGINE, warmUpVoice("fra")?.substringBefore(':'))
    }

    /** #370: English with no voice (#366's phone) warms its stand-in, the voice that reads it, not voiceless Alba. */
    @Test
    fun warmUp_englishWithNoVoiceWarmsItsStandIn_orNothing() {
        uninstallEverything()
        installPocket(PocketLanguages.FRENCH.engine, PocketLanguages.GERMAN.engine)
        aliasesOn(alias("Alba", englishDefault), alias("Estelle", PocketLanguages.FRENCH.defaultVoiceId), alias("Thorsten", germanDefault))
        assertEquals(PocketLanguages.FRENCH.defaultVoiceId, warmUpVoice("eng", "USA"))
        // Nobody to stand in: nothing is warmed.
        aliasesOn(alias("Alba", englishDefault))
        assertNull(warmUpVoice("eng", "USA"))
    }

    // ----------------------------------------------------------------------
    // Helpers
    // ----------------------------------------------------------------------

    /**
     * Build a SynthesisRequest that has [voiceName] set on it, as Android
     * does from what the client set (`setVoice`) or was given (our default).
     * The framework class only exposes a String/Bundle constructor; voiceName
     * is set via the package-private mutator, so reflect into it. Apps see
     * aliases (#343): a name that is no alias's is routed as no name.
     */
    private fun newRequestWithVoice(text: String, voiceName: String): SynthesisRequest {
        // SynthesisRequest hides the voiceName setter (`mVoiceName` on the API 28+
        // class; if that ever changes the test will fail loudly).
        return SynthesisRequest(text, Bundle()).also { setVoiceName(it, voiceName) }
    }

    /**
     * A request from an app that picked an alias on [voiceId] by name (#343:
     * apps see aliases, not voices): the user's first alias on that voice,
     * else one added here, named `picked <voice id>`, at 1.0x and dry.
     */
    private fun pickedAlias(text: String, voiceId: String): SynthesisRequest {
        val rows = runBlocking { wiredAliases.getAll().first() }
        val alias = rows.firstOrNull { it.voiceId == voiceId }
            ?: alias("picked $voiceId", voiceId).also { added ->
                wireAliases(wiredMappings, app.marmalade.tts.ui.screen.FakeAliasDao(rows + added))
            }
        return newRequestWithVoice(text, alias.name)
    }

    /** The user's aliases are [aliases] (in this order), with no app routed. */
    private fun aliasesOn(vararg aliases: app.marmalade.tts.data.db.VoiceAlias) {
        wireAliases(EmptyMappingDao, app.marmalade.tts.ui.screen.FakeAliasDao(aliases.toList()))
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

    /** Set [request]'s voice name, as Android does from the client's params. */
    private fun setVoiceName(request: SynthesisRequest, voiceName: String) {
        SynthesisRequest::class.java.getDeclaredField("mVoiceName").apply { isAccessible = true }.set(request, voiceName)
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
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), callback)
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
            service.onSynthesizeText(pickedAlias("hello world", englishDefault), callback)
            val out = pcmOf(callback)
            assertEquals(30_000, out.size)
            for (i in 100 until 29_900) if (i % 24_000 !in 100..23_900) continue else assertEquals("sample $i", (i % 200 + 328).toDouble(), out[i].toDouble(), 2.0)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun onSynthesizeText_emotionEmoji_isWatermarked() {
        fakeEngine.nextPcm = ShortArray(30_000) { (it % 200).toShort() }
        val plain = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias("hello world 😭", englishDefault), plain)
        setField(service, "watermark", watermarkAdding(0.01f))
        val marked = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias("hello world 😭", englishDefault), marked)
        val a = pcmOf(plain)
        val b = pcmOf(marked)
        assertEquals(a.size, b.size)
        assertTrue(a.isNotEmpty())
        for (i in 100 until a.size - 100) if (i % 24_000 !in 100..23_900) continue else assertEquals("sample $i", (a[i] + 328).toDouble(), b[i].toDouble(), 2.0)
    }

    // -- an emotion emoji streams like any other text (#120 CORRECT-7) -------

    /** [request]'s speech rate in percent, as Android sets it. */
    private fun setRate(request: SynthesisRequest, percent: Int) {
        SynthesisRequest::class.java.getDeclaredField("mSpeechRate").apply { isAccessible = true }.setInt(request, percent)
    }

    private val emotionEmoji = listOf("😍", "😡", "😎", "😭", "🙄", "😁", "🙂", "🤣", "😮", "😅", "🤔")

    @Test
    fun onSynthesizeText_emotionEmoji_isHeardBeforeTheEngineFinishes() {
        val callback = FakeSynthesisCallback()
        var heardMeanwhile = false
        fakeEngine.slices = listOf(ShortArray(24_000) { (it % 200).toShort() }, ShortArray(24_000) { (it % 150).toShort() })
        fakeEngine.beforeSlice = { i ->
            if (i == 1) {
                heardMeanwhile = kotlinx.coroutines.withTimeoutOrNull(2_000) {
                    while (audioBytes(callback) == 0) kotlinx.coroutines.delay(5)
                } != null
            }
        }
        service.onSynthesizeText(pickedAlias("What a day 😍 and more to say.", englishDefault), callback)
        assertTrue("no audio until the engine had rendered everything", heardMeanwhile)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
    }

    /** The audio is what shaping the finished render gave, whatever the slices, with a speed and an effect after it. */
    @Test
    fun onSynthesizeText_emotionEmoji_soundsAsItDidWhenRenderedWhole() {
        val voice = ShortArray(30_000) { (8_000 * kotlin.math.sin(it * 0.05) + it % 37).toInt().toShort() }
        val blocks = listOf(EffectBlock.Echo(0.8f, 0.7f, 60f, 0.4f))
        setField(service, "effectResolver", object : EffectResolver {
            override suspend fun blocksFor(effectId: String?): List<EffectBlock> = blocks
        })
        // A slice too short to give a shaped sample, and one of nothing, among them.
        val cuts = listOf(0, 7_001, 7_002, 7_002, 19_999, 30_000)
        fakeEngine.slices = cuts.zipWithNext { a, b -> voice.copyOfRange(a, b) }
        for (emoji in emotionEmoji) {
            val shaped = app.marmalade.tts.preprocessing.ProsodyApplier.shapeWhole(voice, 24_000, app.marmalade.tts.preprocessing.EmojiProsody.detect(emoji).emotion)
            for (rate in listOf(100, 150)) {
                val request = pickedAlias("Well now $emoji there.", englishDefault).also { setRate(it, rate) }
                val chain = listOfNotNull(EffectBlock.Tempo(1.5f).takeIf { rate == 150 }) + blocks
                assertArrayEquals("$emoji at $rate%", app.marmalade.tts.audio.EffectChain.applyChain(shaped, 24_000, chain), pcmOf(speak(request)))
            }
        }
    }

    /** The emotion plays the audio faster or slower too, and chunk mode counts on the played rate. */
    @Test
    fun onSynthesizeText_emotionEmoji_engineKnowsHowFastItPlays() {
        // Long enough that the speed change's own tail (~15 ms) doesn't count.
        fakeEngine.nextPcm = ShortArray(240_000) { 1 }
        for (emoji in listOf("", "😮", "😭")) {
            val request = pickedAlias("Oh $emoji really.", englishDefault).also { setRate(it, 200) }
            val played = pcmOf(speak(request)).size
            assertEquals(emoji, 240_000.0 / played, fakeEngine.playbackRates.last().toDouble(), 0.02)
        }
    }

    @Test
    fun onSynthesizeText_emotionEmoji_isMeasuredLikeAnyRequest() {
        fakeEngine.nextPcm = ShortArray(2_400)
        fakeEngine.loaded = true
        fakeEngine.onRender = { it.firstSlice(700.0, 480.0); it.pieceDone(2_500.0, 2_480.0) }
        service.onSynthesizeText(pickedAlias("hello world 😭", englishDefault), FakeSynthesisCallback())
        assertEquals(0.9, fakeSettings.recordedRtfs.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.second, 1e-9)
    }

    @Test
    fun onSynthesizeText_streaming_engineAllowsForTheMarkingDelay() {
        fakeEngine.nextPcm = ShortArray(2_400)
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        assertEquals(listOf<Long?>(MarkingLatency.START_MS), fakeEngine.markingDelays)
    }

    @Test
    fun onSynthesizeText_markingOff_engineSeesNoDelay() {
        setField(service, "watermark", Watermark({ WatermarkModel { FloatArray(it.size) } }, { false }, { it.run() }, {}))
        fakeEngine.nextPcm = ShortArray(2_400)
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        assertEquals(listOf<Long?>(null), fakeEngine.markingDelays)
    }

    // -- the measured render speed chunk mode decides on (#404) --------------

    @Test
    fun onSynthesizeText_warmRequest_recordsItsMeasuredRtf() {
        fakeEngine.nextPcm = ShortArray(2_400)
        fakeEngine.loaded = true
        // 480 ms, then 2 s more in 1.8 s; the 700 ms before the first slice don't count.
        fakeEngine.onRender = { it.firstSlice(700.0, 480.0); it.pieceDone(2_500.0, 2_480.0) }
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        val (engine, rtf) = fakeSettings.recordedRtfs.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals(PocketVoiceCatalog.ENGINE, engine)
        assertEquals(0.9, rtf, 1e-9)
        assertEquals("the average starts from what requests decided on so far", listOf(0.4), fakeSettings.rtfSeeds.toList())
    }

    @Test
    fun onSynthesizeText_requestThatLoadsTheEngine_orMeasuresTooLittle_recordsNoRtf() {
        fakeEngine.nextPcm = ShortArray(2_400)
        fakeEngine.onRender = { it.firstSlice(0.0, 480.0); it.pieceDone(1_800.0, 2_480.0) }
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        fakeEngine.loaded = true
        fakeEngine.onRender = { it.firstSlice(0.0, 480.0); it.pieceDone(900.0, 1_000.0) }
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        assertNull(fakeSettings.recordedRtfs.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun onSynthesizeText_requestThatFails_stillRecordsThePiecesItRendered() {
        fakeEngine.loaded = true
        fakeEngine.onRender = {
            it.firstSlice(0.0, 480.0)
            it.pieceDone(1_800.0, 2_480.0)
            throw kotlinx.coroutines.CancellationException("stopped")
        }
        service.onSynthesizeText(pickedAlias("hello world", englishDefault), FakeSynthesisCallback())
        assertEquals(0.9, fakeSettings.recordedRtfs.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.second, 1e-9)
    }

    @Test
    fun onSynthesizeText_cloudVoice_isNotWatermarked() {
        val cloud = installCloudVoices("bf_alice").apply { nextPcm = ShortArray(30_000) { (it % 200).toShort() } }
        setField(service, "watermark", watermarkAdding(0.01f))
        val callback = FakeSynthesisCallback()
        service.onSynthesizeText(pickedAlias("hello world", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:bf_alice"), callback)
        // Exactly the provider's audio: no mark added.
        assertArrayEquals(cloud.nextPcm, pcmOf(callback))
    }

    // -- text the voice can't read (#295, Max 2026-12-02) --------------------

    private val devanagari = "यह फ़ाइल तैयार है।"

    private fun shade(): List<String> {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        return org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
            .allNotifications.map { org.robolectric.Shadows.shadowOf(it).contentTitle.toString() }
    }

    // -- #334: a clear paragraph in a language with no voice -------------------

    private val italianParagraph = "oggi il tempo è molto bello e andiamo al parco con i bambini della nostra vicina"

    /** Max 2026-12-05: the English voice reads it, accent and all, and the silent hint offers Italian. */
    @Test
    fun downloadHint_aClearItalianParagraphOnAnEnglishOnlyPhone_isReadByEnglish_andPostsTheHint() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertTrue(audioBytes(speak(SynthesisRequest(italianParagraph, Bundle()))) > 0)
        assertEquals(kathleen, fakeEngine.calls.single().second)
        assertEquals(listOf("Looks like you're reading Italian"), shade())
    }

    /** #339: a German-only phone reading a clear English article; the hint names English. */
    @Test
    fun downloadHint_aClearEnglishParagraphOnAGermanOnlyPhone_isReadByGerman_andAsksForEnglish() {
        systemLocale = Locale.GERMANY
        // No English: setUp's English Pocket download is gone.
        val ctx: Context = ApplicationProvider.getApplicationContext()
        java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}").deleteRecursively()
        installPocket(PocketLanguages.GERMAN.engine)
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = germanDefault, phonemizationLanguage = null)
        val params = service.resolveSpeaker(SynthesisRequest("the weather is nice today and we are going to the park with the children", Bundle()))
        assertEquals(germanDefault, params.voiceId)
        assertEquals("en", params.foreignLanguage)
    }

    /** "Bonjour" inside English text is just read, as before. */
    @Test
    fun downloadHint_aFrenchWordInEnglishText_postsNothing() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(SynthesisRequest("She smiled and said Bonjour to the baker, then walked home through the rain with her bread", Bundle()))
        assertEquals(1, fakeEngine.calls.size)
        assertEquals(emptyList<String>(), shade())
    }

    @Test
    fun downloadHint_notForALanguageTheUserSaidNotToBeRemindedOf() {
        installPocketPrimary()
        fakeSettings.mutedHints.value = setOf("it")
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertTrue(audioBytes(speak(SynthesisRequest(italianParagraph, Bundle()))) > 0)
        assertEquals(emptyList<String>(), shade())
    }

    private val unreadTitle = "Marmalade TTS couldn't read some text"

    private fun speak(request: SynthesisRequest) = FakeSynthesisCallback().also { service.onSynthesizeText(request, it) }

    /** Success with no audio: start and done, no error. */
    private fun assertSilentSuccess(callback: FakeSynthesisCallback) {
        assertEquals(2, callback.events.size)
        assertTrue(callback.events[0] is FakeSynthesisCallback.Event.Start)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events[1])
    }

    @Test
    fun unreadText_mixedTextIsSpokenWithoutIt_andPostsNothing() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        val callback = speak(pickedAlias("Play 東京 for me.", englishDefault))
        assertEquals("Play for me.", fakeEngine.calls.single().first)
        assertTrue(audioBytes(callback) > 0)
        assertEquals(emptyList<String>(), shade())
        // Range callbacks point into the client's text; this service sends none.
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.RangeStart })
    }

    @Test
    fun unreadText_noneReadableIsASilentSuccess_whateverTheRequestsLanguage_andPostsOnce() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        for (language in listOf("eng", "hin")) {
            val request = pickedAlias(devanagari, englishDefault).also { setLanguage(it, language, "") }
            assertSilentSuccess(speak(request))
        }
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(listOf(unreadTitle), shade())
        // English text labelled Hindi is read as ever.
        speak(pickedAlias("Hello there.", englishDefault).also { setLanguage(it, "hin", "IND") })
        assertEquals("Hello there.", fakeEngine.calls.single().first)
    }

    @Test
    fun unreadText_punctuationAndEmojiAloneAreSilent_withNoNotice() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        for (text in listOf("…", "—", "?!", "😭", "😭 …")) assertSilentSuccess(speak(pickedAlias(text, englishDefault)))
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(emptyList<String>(), shade())
    }

    /** Text with an emotion emoji is filtered too. */
    @Test
    fun unreadText_withAnEmotionEmojiSkipsItToo() {
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(pickedAlias("So sad 東京 today 😭", englishDefault))
        assertEquals("So sad today", fakeEngine.calls.single().first.trimEnd('.'))
        assertSilentSuccess(speak(pickedAlias("$devanagari 😭", englishDefault)))
        assertEquals(1, fakeEngine.calls.size)
    }

    /**
     * A cloud voice gets all of its language's text; the offline fallback that
     * then speaks, only what it reads. Changed by Max's ruling of 2026-12-03
     * 21:53 (#325), "cloud voices aren't used as fallbacks": Devanagari text,
     * in no language the cloud voice is primary for, went to it until then.
     */
    @Test
    fun unreadText_theFilterIsTheOneOfTheVoiceThatFinallySpeaks_cloudToOfflineFallback() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.nextPcm = ShortArray(1024) { 1 }
        assertTrue(audioBytes(speak(SynthesisRequest("Play 東京 for me.", Bundle()))) > 0)
        assertEquals(1, cloud.calls)
        assertEquals(emptyList<String>(), shade())

        cloud.synthesizeException = java.io.IOException("offline")
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(SynthesisRequest("Play 東京 for me.", Bundle()))
        assertEquals("Play for me.", fakeEngine.calls.single().first)
        assertEquals(emptyList<String>(), shade())
        assertSilentSuccess(speak(SynthesisRequest(devanagari, Bundle())))
        assertEquals(1, fakeEngine.calls.size)
        assertEquals(listOf(unreadTitle), shade())
    }

    /**
     * #325 (Max 2026-12-03 21:53): Japanese turned off on the cloud primary of
     * English, no Japanese voice. The text never reaches the provider: the
     * offline alias can't read it, so it's quiet with #295's notice.
     */
    @Test
    fun cloudNeverFallsBack_aLanguageTheCloudPrimaryIsntPrimaryFor_isQuietWithTheNotice() {
        val cloud = installCloudVoices("bf_alice")
        val alloy = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy"
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = alloy, phonemizationLanguage = null, fallbackTo = pocketFallback)
        fakeSettings.setPrimaries(mapOf("en" to "id-test"))
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        for (text in listOf("今日はとても天気がいいです", "Сегодня очень хорошая погода", devanagari)) {
            assertSilentSuccess(speak(SynthesisRequest(text, Bundle()).also { setLanguage(it, "jpn", "") }))
        }
        assertEquals(0, cloud.calls)
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(listOf(unreadTitle), shade())
        // English is still its.
        assertTrue(audioBytes(speak(SynthesisRequest("hello there, how are you today", Bundle()))) > 0)
        assertEquals(1, cloud.calls)
    }

    /** #325: only cloud aliases and no on-device voice: text in a language they aren't primary for is quiet, with the notice. */
    @Test
    fun cloudNeverFallsBack_noOnDeviceVoiceAtAll_isQuietWithTheNotice() {
        uninstallEverything()
        val cloud = installCloudVoices("bf_alice")
        val alloy = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy"
        // A cloud alias speaking German (one language per alias), kept in the column installPrimary sets.
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = alloy, phonemizationLanguage = "de")
        fakeSettings.setPrimaries(mapOf("de" to "id-test"))
        cloud.nextPcm = ShortArray(1024) { 1 }
        assertSilentSuccess(speak(SynthesisRequest("hello there, the weather is nice today and we are going out", Bundle())))
        assertEquals(0, cloud.calls)
        assertEquals(listOf(unreadTitle), shade())
        // German is its.
        assertTrue(audioBytes(speak(SynthesisRequest("das Wetter ist heute sehr schön und wir gehen in den Park", Bundle()))) > 0)
        assertEquals(1, cloud.calls)
    }

    /** Review B M9: a German cloud primary's text keeps "50%" for the provider's model, never English "percent". */
    @Test
    fun aGermanCloudPrimarysTextGetsOnlyTheStructuralRules() {
        uninstallEverything()
        val cloud = installCloudVoices("bf_alice")
        fakeSettings.rulesByEngine[CloudApiVoiceCatalog.ENGINE] = EngineProfiles.defaultsFor(CloudApiVoiceCatalog.ENGINE)
        val alloy = "${CloudApiVoiceCatalog.ENGINE}:openai:gpt-4o-mini-tts:alloy"
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = alloy, phonemizationLanguage = "de")
        fakeSettings.setPrimaries(mapOf("de" to "id-test"))
        cloud.nextPcm = ShortArray(1024) { 1 }
        speak(SynthesisRequest("das Wetter ist heute sehr schön, 50% Regen, und wir gehen trotzdem in den Park", Bundle()))
        val sent = cloud.texts.single()
        assertTrue(sent, "50%" in sent)
        assertFalse(sent, "percent" in sent)
    }

    /**
     * Review H1 (#325, Max 2026-12-03 21:53): a cloud alias that is no
     * language's primary, and no on-device voice. The default-voice answer
     * never names a cloud voice then (only a primary's may be), and the text
     * ends at row 6: quiet, with #295's notice, never at the provider.
     */
    @Test
    fun cloudNeverFallsBack_noPrimaryAtAll_noCloudDefault_andQuiet() {
        uninstallEverything()
        val cloud = installCloudVoices("af_heart")
        val heart = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart"
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = heart, phonemizationLanguage = "en")
        fakeSettings.setPrimaries(emptyMap())
        fakeSettings.keys.value = mapOf("venice" to "k")
        // Listed, as apps may pick it, but it counts for no language: it is no primary.
        assertEquals(listOf("primary"), service.onGetVoices().map { it.name })
        assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("eng", "USA", ""))
        assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        cloud.nextPcm = ShortArray(1024) { 1 }
        assertSilentSuccess(speak(SynthesisRequest("hello there, the weather is nice today and we are going out", Bundle())))
        assertEquals(0, cloud.calls)
        assertEquals(listOf(unreadTitle), shade())
    }

    // -- #328: a cloud primary's language counts as available -------------------------

    /** [block] on another thread than the test's, which Robolectric runs as the main one. */
    private fun <T> offMain(block: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try {
            return executor.submit(java.util.concurrent.Callable(block)).get()
        } finally {
            executor.shutdown()
        }
    }

    /** A cloud alias on Alice (listed en-GB) set to [language] and made its primary; [others] beside it. */
    private fun installCloudPrimaryOf(language: String, key: Boolean = true, others: Map<String, app.marmalade.tts.data.db.VoiceAlias> = emptyMap()): FakeCloudEngine {
        val cloud = installCloudVoices("bf_alice")
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = language, others = others.values.toList())
        fakeSettings.setPrimaries(mapOf(language to "id-test") + others.mapValues { it.value.id })
        if (key) fakeSettings.keys.value = mapOf("venice" to "made-up-key")
        cloud.nextPcm = ShortArray(1024) { 1 }
        return cloud
    }

    /**
     * Max 2026-12-04 (#328): a cloud provider the user set up "should be
     * factored into the mix". A cloud alias that is Hindi's primary makes
     * Hindi available, loaded and reported; a provider's other languages
     * don't count (asked of Max), nor a cloud alias that is no primary.
     */
    @Test
    fun cloudPrimaryLanguage_isAvailable_loaded_andReported() {
        installCloudPrimaryOf("hi")
        offMain {
            assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("hin", "IND", ""))
            assertEquals(TextToSpeech.LANG_AVAILABLE, service.onLoadLanguage("hin", "IND", ""))
            assertEquals("hin", service.onGetLanguage()[0])
            // A language the provider could speak, with no alias of it: not counted.
            assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("jpn", "JPN", ""))
        }
        // No longer a primary: Hindi isn't available, though apps may still pick the alias.
        fakeSettings.setPrimaries(emptyMap())
        offMain {
            assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("hin", "IND", ""))
            assertEquals(listOf("primary"), service.onGetVoices().map { it.name })
        }
    }

    /**
     * #328 review M1, #343: Android stamps a client's requests with the locale
     * of the voice the default names. A cloud alias is listed in its own
     * language (German, though its catalog voice is en-GB), so after
     * setLanguage(GERMAN) short German text ("Guten Tag": no 30 letters of
     * evidence) still reaches it, as the language the app asked for (row 3),
     * with an on-device English primary beside it.
     */
    @Test
    fun cloudPrimaryLanguage_keepsTheAskedLanguageThroughSetLanguage() {
        val narrator = alias("narrator", kathleen)
        val cloud = installCloudPrimaryOf("de", others = mapOf("en" to narrator))
        val name = offMain {
            assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("deu", "", ""))
            val name = service.onGetDefaultVoiceNameFor("deu", "", "")
            assertEquals("primary", name)
            val voice = service.onGetVoices().single { it.name == name }
            assertEquals("de", voice.locale.language)
            assertTrue(voice.isNetworkConnectionRequired)
            assertEquals(Voice.LATENCY_HIGH, voice.latency)
            assertEquals(TextToSpeech.SUCCESS, service.onLoadVoice(name))
            assertEquals(listOf("narrator", "primary"), service.onGetVoices().map { it.name })
            name
        }
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        val request = named(name, "Guten Tag").also { setLanguage(it, "deu", "") }
        assertTrue(audioBytes(speak(request)) > 0)
        assertEquals(1, cloud.calls)
        assertTrue(fakeEngine.calls.isEmpty())
    }

    /** #328 review L2: a cloud primary whose provider has no key makes nothing available. */
    @Test
    fun cloudPrimaryLanguage_withoutItsProvidersKey_isNotAvailable() {
        installCloudPrimaryOf("de", key = false)
        offMain {
            assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("deu", "", ""))
            assertTrue(service.onGetVoices().none { it.name == "primary" })
        }
        // A key for another provider doesn't count either.
        fakeSettings.keys.value = mapOf("openai" to "made-up-key")
        offMain { assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("deu", "", "")) }
    }

    /**
     * #328 re-check F1, review L3: on the main thread before the snapshots
     * arrive (onCreate's onLoadLanguage), a cloud-only phone language still
     * loads, with no install notice, and the Keystore isn't waited on: any key
     * stored counts there.
     */
    @Test
    fun cloudPrimaryLanguage_loadsOnTheMainThreadBeforeTheSnapshots_withoutTheKeystore() {
        installCloudPrimaryOf("de")
        assertEquals(TextToSpeech.LANG_AVAILABLE, service.onLoadLanguage("deu", "DEU", ""))
        assertEquals("deu", service.onGetLanguage()[0])
        offMain { assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("deu", "", "")) }
        assertEquals(0, fakeSettings.keysNowOnMain)
    }

    /** #328 re-check F1: with no key stored at all, the main thread's answer is still "not supported". */
    @Test
    fun cloudPrimaryLanguage_withNoKeyStored_isNotAvailableOnTheMainThread() {
        installCloudPrimaryOf("de", key = false)
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable("deu", "", ""))
    }

    /** #343: a cloud alias is listed once, by its own name, in its own language; no catalog voice is. */
    @Test
    fun aCloudAliasIsListedByItsName_noCloudCatalogVoice() {
        installCloudPrimaryOf("en")
        val voices = offMain { service.onGetVoices() }
        assertEquals(listOf("primary"), voices.map { it.name })
        assertEquals("en", voices.single().locale.language)
    }

    // -- #351: follow-ups from the review of #343 ---------------------------------------

    /**
     * #351 M1 (review L2, #325 review H1, kept from before #343): a cloud
     * primary counts for its own language only. With only a cloud German
     * primary, English isn't available by itself and its default names
     * nothing, so a client's setLanguage(US) fails and its short English text
     * keeps its language: it never reaches the German alias's provider.
     */
    @Test
    fun onlyACloudPrimary_englishIsNotAvailable_andNamesNoDefault() {
        val cloud = installCloudPrimaryOf("de")
        offMain {
            assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("eng", "USA", ""))
            assertEquals(TextToSpeech.LANG_MISSING_DATA, service.onIsLanguageAvailable("en", "GB", ""))
            assertEquals("", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
            // German, its own language, still is.
            assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("deu", "", ""))
            assertEquals("primary", service.onGetDefaultVoiceNameFor("deu", "", ""))
        }
        speak(newRequestWithLanguage("Settings", "eng", "USA"))
        assertEquals(0, cloud.calls)
    }

    /** #351 M1: a cloud English primary still makes English available (as its own language). */
    @Test
    fun aCloudEnglishPrimary_makesEnglishAvailable() {
        installCloudPrimaryOf("en")
        offMain {
            assertEquals(TextToSpeech.LANG_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
            assertEquals("primary", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        }
    }

    /**
     * #351 M1: with an on-device alias of another language listed, English
     * stays the baseline, but its default is an on-device alias, never a
     * cloud primary of another language (the main alias here).
     */
    @Test
    fun englishBaseline_defaultIsNeverACloudPrimaryOfAnotherLanguage() {
        installPocket(PocketLanguages.ITALIAN.engine)
        // The cloud primary comes first in the list, so it is the main alias (no English primary).
        installCloudPrimaryOf("de", others = mapOf("it" to paola))
        setField(service, "voiceDao", FakeVoiceMetaDao(PocketVoiceCatalog.voices + PocketLanguages.ITALIAN.voices))
        offMain {
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
            assertEquals("Paola", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        }
    }

    /**
     * #351 L3: the keys failing to read off the main thread (the Keystore
     * busy as the service starts) costs only the cloud aliases; the on-device
     * ones stay listed and English stays available.
     */
    @Test
    fun aKeyReadFailure_unlistsOnlyTheCloudAliases() {
        installCloudVoices("af_heart")
        fakeSettings.keys.value = mapOf("venice" to "k")
        aliasesOn(alba, alias("Heart", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en"))
        offMain { assertEquals(listOf("Alba", "Heart"), service.onGetVoices().map { it.name }) }
        fakeSettings.keysFail = true
        offMain {
            assertEquals(listOf("Alba"), service.onGetVoices().map { it.name })
            assertEquals(TextToSpeech.LANG_COUNTRY_AVAILABLE, service.onIsLanguageAvailable("eng", "USA", ""))
            assertEquals("Alba", service.onGetDefaultVoiceNameFor("eng", "USA", ""))
        }
    }

    /**
     * #351 L2: the echo is the name Android stamped for that app, whatever
     * alias holds the name now. "Bob" (on-device, English primary) was named
     * as the app's default; the user renames him "Rob" and gives "Bob" to a
     * cloud alias that is no primary. The long-lived client still sends
     * "Bob": that is no pick, so its text never reaches the provider; the
     * English primary (Rob) reads it.
     */
    @Test
    fun theStampedNameIsAnEcho_evenOnceAnotherAliasHasIt() {
        val cloud = installCloudVoices("af_heart")
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeSettings.keys.value = mapOf("venice" to "k")
        aliasesOn(alias("idA", kathleen).copy(name = "Bob"), alba)
        fakeSettings.setPrimaries(mapOf("en" to "idA"))
        assertEquals("Bob", service.onGetDefaultVoiceNameFor("eng", "USA", ""))

        val heart = alias("idB", "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:af_heart").withLanguage("en").copy(name = "Bob")
        aliasesOn(alias("idA", kathleen).copy(name = "Rob"), alba, heart)
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(named("Bob", "Settings"))
        assertEquals(0, cloud.calls)
        assertEquals(kathleen, fakeEngine.calls.single().second)
        // Another app that picks the cloud "Bob" itself gets it.
        speak(named("Bob", "Settings", uid = CALLER_UID + 1))
        assertEquals(1, cloud.calls)
    }

    // -- #327: a screen reader whose text nothing reads hears a line ------------------

    private val talkBack = NoVoiceLine.TALKBACK
    /** The line as the engine gets it: the English rules end the sentence with a period. */
    private val line = "TalkBack requested a language with no voice set up."

    /** A request from [caller], a screen reader that is on unless [screenReader] is false. */
    private fun fromScreenReader(text: String, caller: String = talkBack, screenReader: Boolean = true): SynthesisRequest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        behindCallerUid(caller)
        service.screenReaderLabelOf = { if (screenReader && it == caller) "TalkBack" else null }
        return SynthesisRequest(text, Bundle()).also { req ->
            SynthesisRequest::class.java.getDeclaredField("mCallerUid").apply { isAccessible = true }.setInt(req, CALLER_UID)
        }
    }

    private fun assertSpokeWithoutError(callback: FakeSynthesisCallback) {
        assertTrue(callback.events.first() is FakeSynthesisCallback.Event.Start)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.Error })
        assertTrue(audioBytes(callback) > 0)
    }

    /** Max 2026-12-04: TalkBack asks for Hindi, nobody here reads it: the English primary says the line; the notice stays. */
    @Test
    fun noVoiceLine_talkBackAsksForHindi_theEnglishPrimarySaysTheLine_andTheNoticeStays() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        val callback = speak(fromScreenReader(devanagari))
        assertSpokeWithoutError(callback)
        assertEquals(line, fakeEngine.calls.single().first)
        assertEquals(listOf(unreadTitle), shade())
        // With the primary's own speed (Pocket applies it after the engine call, so the params say it).
        assertEquals(1.5f, resolve(fromScreenReader(devanagari)).noVoiceLine(talkBack, "TalkBack")!!.speed)
    }

    /** Any other caller: quiet, as before #327. */
    @Test
    fun noVoiceLine_notAScreenReader_staysQuiet() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertSilentSuccess(speak(fromScreenReader(devanagari, screenReader = false)))
        assertSilentSuccess(speak(fromScreenReader(devanagari, caller = CALLER, screenReader = false)))
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(listOf(unreadTitle), shade())
    }

    /** Partly readable text is read without the rest, as before; text with no letters stays quiet. */
    @Test
    fun noVoiceLine_partlyReadableOrLetterlessText_isUnchanged() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(fromScreenReader("Play 東京 for me."))
        assertEquals("Play for me.", fakeEngine.calls.single().first)
        for (text in listOf("…", "😭")) assertSilentSuccess(speak(fromScreenReader(text)))
        assertEquals(1, fakeEngine.calls.size)
        assertEquals(emptyList<String>(), shade())
    }

    /** A cloud primary of the phone's language: the provider gets only the line, never the text; failing, its fallback says it; its own line is kept. */
    @Test
    fun noVoiceLine_aCloudPrimarySaysOnlyTheLine_andFailingItsFallbackDoes() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = java.io.IOException("offline")
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        assertEquals(line, fakeEngine.calls.single().first)
        assertEquals(listOf(line), cloud.texts)

        // The stand-in's line isn't kept as the cloud voice's: the next one asks the provider again.
        cloud.synthesizeException = null
        cloud.nextPcm = ShortArray(1024) { 1 }
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        assertEquals(listOf(line, line), cloud.texts)

        // Its own line is (review N1): played again without a request.
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        assertEquals(listOf(line, line), cloud.texts)
        assertEquals(1, fakeEngine.calls.size)
    }

    /** The line's voice failing with nobody to stand in: still no error to the screen reader. */
    @Test
    fun noVoiceLine_aFailingLineIsAQuietSuccess() {
        installPocketPrimary()
        fakeEngine.synthesizeException = IllegalStateException("broken")
        val callback = speak(fromScreenReader(devanagari))
        assertTrue(callback.events.first() is FakeSynthesisCallback.Event.Start)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.Error })
    }

    /** Review N1: the same line again is played from memory, not rendered (or sent to a provider) again. */
    @Test
    fun noVoiceLine_theSameLineAgainIsPlayedFromMemory() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(4096) { (it % 100).toShort() }
        val first = speak(fromScreenReader(devanagari))
        val second = speak(fromScreenReader(devanagari))
        assertEquals(1, fakeEngine.calls.size)
        assertSpokeWithoutError(second)
        assertEquals(audioBytes(first), audioBytes(second))
    }

    /** #404: a request's measured speed is a settings write, and every settings flow emits again after one. */
    @Test
    fun noVoiceLine_staysInMemoryWhenAMeasuredSpeedIsFiled() {
        installPocketPrimary()
        service.onLoadLanguage("eng", "USA", "") // follows the engines' rules
        val following = service.followPrimaries()
        fakeEngine.nextPcm = ShortArray(4096) { (it % 100).toShort() }
        Thread.sleep(300) // their first emissions, which clear the lines
        speak(fromScreenReader(devanagari))
        assertEquals(1, fakeEngine.calls.size)
        runBlocking { fakeSettings.recordSystemTtsRtf(PocketVoiceCatalog.ENGINE, 0.5, seed = null) }
        Thread.sleep(300)
        speak(fromScreenReader(devanagari))
        assertEquals("said again from memory", 1, fakeEngine.calls.size)
        // A real change still drops it.
        runBlocking { fakeSettings.setEnabledRules(PocketVoiceCatalog.ENGINE, emptySet()) }
        Thread.sleep(300)
        speak(fromScreenReader(devanagari))
        assertEquals(2, fakeEngine.calls.size)
        following.cancel()
    }

    /**
     * #327 re-check F4: what changes the rendered line is in the cache's key:
     * the alias's reading language, and whether audio is marked.
     */
    @Test
    fun noVoiceLine_aChangedReadingLanguageOrMarkIsRenderedAgain() {
        installPocketPrimary()
        fakeEngine.nextPcm = ShortArray(4096) { (it % 100).toShort() }
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        installPocketPrimary(phonemizationLanguage = "en")
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        assertEquals(2, fakeEngine.calls.size)
        setField(service, "watermark", Watermark({ WatermarkModel { FloatArray(it.size) } }, { false }, Executor { it.run() }, {}))
        assertSpokeWithoutError(speak(fromScreenReader(devanagari)))
        assertEquals(3, fakeEngine.calls.size)
    }

    /** Review L1: the line's start-up failing (a DataStore read) closes quietly, never an error to the screen reader. */
    @Test
    fun noVoiceLine_aStartUpFailureIsNoError() {
        val cloud = installCloudVoices("bf_alice")
        installRoutes(alias("sky", cloudAlice.id), primary = alias("narrator", kathleen))
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeSettings.rulesFail = true
        val callback = speak(fromScreenReader("das Wetter ist heute sehr schön und wir gehen mit den Kindern in den großen Park", caller = CALLER))
        assertTrue(callback.events.first() is FakeSynthesisCallback.Event.Start)
        assertEquals(FakeSynthesisCallback.Event.Done, callback.events.last())
        assertTrue(callback.events.none { it is FakeSynthesisCallback.Event.Error })
        assertEquals(0, cloud.calls)
    }

    /**
     * Max 2026-12-04: an app routed to a cloud alias sends clearly German
     * text, no voice here speaks German: the cloud alias never reads it. A
     * screen reader hears the line from the phone language's primary; any
     * other app is quiet with the notice.
     */
    @Test
    fun noVoiceLine_aRoutedCloudAliasNeverReadsALanguageNobodySpeaks() {
        val cloud = installCloudVoices("bf_alice")
        installRoutes(alias("sky", cloudAlice.id), primary = alias("narrator", kathleen))
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        val german = "das Wetter ist heute sehr schön und wir gehen mit den Kindern in den großen Park"
        assertSilentSuccess(speak(fromCaller(german)))
        assertEquals(0, cloud.calls)
        assertEquals(listOf(unreadTitle), shade())

        assertSpokeWithoutError(speak(fromScreenReader(german, caller = CALLER)))
        assertEquals(0, cloud.calls)
        assertEquals(line, fakeEngine.calls.single().first)
        // English is still the cloud alias's.
        speak(fromCaller("hello there, the weather is nice today and we are going out"))
        assertEquals(1, cloud.calls)
    }

    // -- #335 A: a script rules a language out (Max 2026-12-05) ---------------------

    /**
     * Max 2026-12-05: text entirely in letters English is never written in
     * "is confidently NOT English, even when short". An app routed to an
     * English cloud alias sends "Привет": the provider never gets it. Any
     * other app is quiet with the notice; a screen reader hears #327's line.
     */
    @Test
    fun scriptVeto_aRoutedCloudAliasNeverReadsShortRussian() {
        val cloud = installCloudVoices("bf_alice")
        installRoutes(alias("sky", cloudAlice.id), primary = alias("narrator", kathleen))
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertSilentSuccess(speak(fromCaller("Привет")))
        assertEquals(0, cloud.calls)
        assertEquals(listOf(unreadTitle), shade())

        assertSpokeWithoutError(speak(fromScreenReader("Привет", caller = CALLER)))
        assertEquals(0, cloud.calls)
        assertEquals(line, fakeEngine.calls.single().first)
        // A short name is still the routed alias's.
        speak(fromCaller("Max"))
        assertEquals(1, cloud.calls)
    }

    // -- #335 B2: "…whose online voice isn't available" (Max 2026-12-05) -----------

    /** The line as the engine gets it, with the English rules' period. */
    private val onlineLine = "TalkBack requested a language whose online voice isn't available."

    /** A cloud alias that is [language]'s primary, Alba ([pocketFallback]) English's; no voice of [language] on the phone. */
    private fun installCloudPrimaryWithoutAVoiceOfItsLanguage(language: String): FakeCloudEngine {
        val cloud = installCloudVoices("bf_alice")
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = language, others = listOf(pocketFallback))
        fakeSettings.setPrimaries(mapOf(language to "id-test", "en" to pocketFallback.id))
        cloud.nextPcm = ShortArray(1024) { 1 }
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        return cloud
    }

    /**
     * Review F1, decided by Max 2026-12-05 ("if they have the German offline
     * voice it should just read"): a Spanish cloud primary offline, no
     * Spanish voice here, but Alba reads the letters: she reads the text,
     * accent and all, for a screen reader as for any app (no notice
     * offline). Changed from the first #335 build, which said the line.
     */
    @Test
    fun onlineVoiceUnavailable_offline_aVoiceThatReadsTheLettersReadsIt_noLine() {
        val cloud = installCloudPrimaryWithoutAVoiceOfItsLanguage("es")
        org.robolectric.Shadows.shadowOf(connectivity).setDefaultNetworkActive(false)
        for (screenReader in listOf(true, false)) speak(fromScreenReader(spanishText, screenReader = screenReader))
        assertEquals(2, fakeEngine.calls.size)
        assertTrue(fakeEngine.calls.toString(), fakeEngine.calls.all { it.first.startsWith("La descarga") })
        assertEquals(0, cloud.calls)
        assertEquals(emptyList<String>(), shade())
    }

    /** Review F1 online: its call fails, Alba reads the Spanish with the usual silent notice. */
    @Test
    fun onlineVoiceUnavailable_itsCallFails_aVoiceThatReadsTheLettersReadsIt_withTheUsualNotice() {
        val cloud = installCloudPrimaryWithoutAVoiceOfItsLanguage("es")
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        assertSpokeWithoutError(speak(fromScreenReader(spanishText)))
        assertTrue(fakeEngine.calls.single().first, fakeEngine.calls.single().first.startsWith("La descarga"))
        assertEquals(listOf("Cloud voice for primary failed"), shade())
        assertEquals("offline spoke instead.", noticeText(SpeechNotices.FELL_BACK_ID))
    }

    /** Japanese text Alba can't read: the same line; any other app is quiet with the notice, as before. */
    @Test
    fun onlineVoiceUnavailable_offline_lettersNobodyHereReads() {
        val cloud = installCloudPrimaryWithoutAVoiceOfItsLanguage("ja")
        org.robolectric.Shadows.shadowOf(connectivity).setDefaultNetworkActive(false)
        val japanese = "今日はとても天気がいいです"
        assertSilentSuccess(speak(fromScreenReader(japanese, screenReader = false)))
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(listOf(unreadTitle), shade())
        assertSpokeWithoutError(speak(fromScreenReader(japanese)))
        assertEquals(onlineLine, fakeEngine.calls.single().first)
        assertEquals(0, cloud.calls)
    }

    /** The silent notice of a cloud alias whose provider failed with nobody speaking for it (review F5, #371's wording). */
    private val cloudFailedTitle = "Cloud voice for primary failed"

    /**
     * Online, its call fails (a made-up key), and Alba can't read Japanese:
     * the line, never sent to the provider. Review F5 (Max 2026-12-02: other
     * cloud failures get a notice): the cloud-failure notice posts, never
     * "offline is speaking for primary" (nobody spoke for it), and the same
     * when the line replays from memory.
     */
    @Test
    fun onlineVoiceUnavailable_itsCallFails_aScreenReaderHearsTheLine_andTheCloudFailureNotice() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val cloud = installCloudPrimaryWithoutAVoiceOfItsLanguage("ja")
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        val japanese = "今日はとても天気がいいです"
        assertSpokeWithoutError(speak(fromScreenReader(japanese)))
        assertEquals(onlineLine, fakeEngine.calls.single().first)
        assertEquals(1, cloud.calls)
        assertTrue(cloud.texts.toString(), cloud.texts.none { "TalkBack" in it })
        assertEquals(listOf(cloudFailedTitle), shade())
        assertEquals("Nothing else could read it.", noticeText(SpeechNotices.FELL_BACK_ID))
        // Again, its six hours over: the line from memory, the same notice.
        ctx.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        java.io.File(ctx.filesDir, SpeechNotices.CLOUD_FAILED_FILE).delete()
        assertSpokeWithoutError(speak(fromScreenReader(japanese)))
        assertEquals(1, fakeEngine.calls.size)
        assertEquals(listOf(cloudFailedTitle), shade())
    }

    /**
     * Review F6: only cloud aliases, and the Spanish one's call fails. With
     * no stand-in at all, the line is still tried before any error: the
     * phone language's cloud primary says it, and the screen reader gets no
     * error.
     */
    @Test
    fun onlineVoiceUnavailable_noStandInAtAll_anotherCloudVoiceSaysTheLine() {
        uninstallEverything()
        val cloud = installCloudVoices("bf_alice")
        val spanish = alias("es-cloud", cloudAlice.id).copy(phonemizationLanguage = "es", createdAt = 1L)
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = "en", others = listOf(spanish))
        fakeSettings.setPrimaries(mapOf("en" to "id-test", "es" to spanish.id))
        fakeSettings.keys.value = mapOf("venice" to "made-up-key")
        cloud.nextPcm = ShortArray(1024) { 1 }
        // The provider refuses everything but the line.
        cloud.whenAsked = { if ("TalkBack" !in cloud.texts.last()) throw app.marmalade.tts.engine.api.CloudHttpException(401) }
        assertSpokeWithoutError(speak(fromScreenReader(spanishText)))
        assertEquals(2, cloud.calls)
        assertTrue(cloud.texts.toString(), cloud.texts.last().startsWith("TalkBack requested a language whose online voice"))
        assertEquals(listOf("Cloud voice for es-cloud failed"), shade())
    }

    // -- #354: speech notices from the #326 battery (B3) -----------------------

    /** The text of the notification on [id]. */
    private fun noticeText(id: Int): String? {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val notice = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java)).getNotification(id)
        return org.robolectric.Shadows.shadowOf(notice).contentText?.toString()
    }

    /** Only a cloud alias, English's primary, on a key its provider refuses: no voice on the phone to stand in. */
    private fun installOnlyACloudAliasThatFails(): FakeCloudEngine {
        uninstallEverything()
        val cloud = installCloudVoices("bf_alice")
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = "en")
        fakeSettings.setPrimaries(mapOf("en" to "id-test"))
        fakeSettings.keys.value = mapOf("venice" to "made-up-key")
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        return cloud
    }

    /**
     * #354 F3 (Max 2026-12-02: "any other cloud failure ... there should be a
     * notification attached to it"): with nobody to speak for it, the request
     * still fails, and now with the failure's notice, as when a line was said.
     */
    @Test
    fun cloudFailure_withNoStandInAtAll_failsWithTheCouldntSpeakNotice() {
        val cloud = installOnlyACloudAliasThatFails()
        val callback = speak(SynthesisRequest("hello world", Bundle()))
        assertEquals(1, cloud.calls)
        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertEquals(listOf(cloudFailedTitle), shade())
        assertEquals("Nothing else could read it.", noticeText(SpeechNotices.FELL_BACK_ID))
    }

    /** #354 F3, offline (Max 2026-12-02: "when it's just offline ... I don't think it needs notification"): no notice. */
    @Test
    fun cloudFailure_withNoStandInAtAll_offline_failsWithNoNotice() {
        installOnlyACloudAliasThatFails().synthesizeException = java.net.UnknownHostException("offline")
        org.robolectric.Shadows.shadowOf(connectivity).setDefaultNetworkActive(false)
        val callback = speak(SynthesisRequest("hello world", Bundle()))
        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertEquals(emptyList<String>(), shade())
    }

    /** #354 F3: its stand-in failing too means nobody spoke: the same notice. */
    @Test
    fun cloudFailure_itsStandInFailsToo_failsWithTheCouldntSpeakNotice() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        fakeEngine.synthesizeException = IllegalStateException("model failed to load")
        val callback = speak(SynthesisRequest("hello world", Bundle()))
        assertTrue(callback.events.toString(), callback.events.any { it is FakeSynthesisCallback.Event.Error })
        assertEquals(listOf(cloudFailedTitle), shade())
    }

    /**
     * #354 F2: B3's Hindi got the "letters" text because a Venice key lists
     * Venice's Kokoro voices, Hindi ones among them, and those counted as a
     * Hindi voice on the phone. Cloud voices speak only through an alias
     * (#343): the notice says Hindi isn't supported.
     */
    @Test
    fun unreadText_aCloudProvidersHindiVoicesDontMakeHindiSupported() {
        installPocketPrimary()
        val hindiCloud = VoiceMeta(
            id = "${CloudApiVoiceCatalog.ENGINE}:venice:tts-kokoro:hf_alpha",
            engine = CloudApiVoiceCatalog.ENGINE,
            displayName = "hf_alpha",
            languageCode = "hi-IN",
            sampleRate = 24_000,
            gender = "female",
        )
        register(FakeCloudEngine())
        setField(service, "voiceDao", FakeVoiceMetaDao(listOf(hindiCloud) + PocketVoiceCatalog.voices + VitsVoiceCatalog.voices))
        assertSilentSuccess(speak(SynthesisRequest(devanagari, Bundle())))
        assertEquals(listOf(unreadTitle), shade())
        assertEquals("Hindi isn't supported yet.", noticeText(SpeechNotices.UNREAD_ID))
    }

    /**
     * #354 F1: an app routed to an English cloud alias sends clearly Italian
     * text nobody here speaks: nobody reads it (Max 2026-12-04), and the
     * notice offers Italian, as #334's hint would, not "letters this voice
     * can't read".
     */
    @Test
    fun unreadText_clearItalianNobodyMayRead_offersItalian() {
        val nova = alias("nova", cloudAlice.id).copy(phonemizationLanguage = "en")
        installCloudVoices("bf_alice")
        installRoutes(nova, alias("alba", englishDefault))
        assertSilentSuccess(speak(fromCaller(italianParagraph)))
        assertEquals(listOf(unreadTitle), shade())
        val text = noticeText(SpeechNotices.UNREAD_ID).orEmpty()
        assertTrue(text, text.startsWith("Tap to download a voice for Italian ("))
    }

    /**
     * q23 (decided 2026-12-06): an alias an app picks by name works like a
     * route. Clear other-language text goes to that language's voice, but
     * from an on-device pick never to a cloud alias, not even the language's
     * cloud primary (Max 2026-12-03 21:43): it stays with the pick. An
     * unpicked request's does go to the cloud primary.
     */
    @Test
    fun q23_anOnDevicePicksClearOtherLanguageTextNeverGoesToACloudPrimary() {
        installCloudVoices("bf_alice")
        val cloudGerman = alias("de-cloud", cloudAlice.id).copy(phonemizationLanguage = "de", createdAt = 1L)
        val ramoneAlias = alias("ramone", ramone).copy(createdAt = 2L)
        installPrimary(engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen, phonemizationLanguage = null, others = listOf(cloudGerman, ramoneAlias))
        fakeSettings.setPrimaries(mapOf("en" to "id-test", "de" to cloudGerman.id))
        fakeSettings.keys.value = mapOf("venice" to "a-key")
        val german = "Das Wetter ist heute sehr schön, deshalb gehen wir zu Fuß zum Markt und kaufen frisches Brot."
        assertEquals(ramone, resolve(newRequestWithVoice(german, ramoneAlias.name)).voiceId)
        assertEquals(cloudAlice.id, resolve(SynthesisRequest(german, Bundle())).voiceId)
        // Its own language stays with it.
        assertEquals(ramone, resolve(newRequestWithVoice("Your download has finished and the file is ready to use.", ramoneAlias.name)).voiceId)
    }

    /** q23: the user's route for an app beats the alias the app picked by name. */
    @Test
    fun q23_theUsersRouteBeatsTheAppsPick() {
        val kath = alias("kath", kathleen)
        val ramoneAlias = alias("ramone", ramone)
        installRoutes(kath, alias("alba", englishDefault), others = listOf(ramoneAlias))
        val request = fromCaller("hello").also { setVoiceName(it, ramoneAlias.name) }
        assertEquals(kathleen, resolve(request).voiceId)
        // Without the route, the pick holds.
        assertEquals(ramone, resolve(newRequestWithVoice("hello", ramoneAlias.name)).voiceId)
    }

    /**
     * Review F4: the line's sayer is a cloud voice that fails too (a German
     * phone, German and Japanese cloud primaries on one bad key, Alba the
     * only voice here, who can't read Japanese). The line goes to Alba, in
     * English, never silence.
     */
    @Test
    fun onlineVoiceUnavailable_aCloudSayerThatFailsToo_leavesTheLineToAnOnDeviceVoice() {
        systemLocale = Locale.GERMANY
        val cloud = installCloudVoices("bf_alice")
        val japaneseCloud = alias("ja-cloud", cloudAlice.id).copy(phonemizationLanguage = "ja", createdAt = 1L)
        installPrimary(engine = CloudApiVoiceCatalog.ENGINE, voiceId = cloudAlice.id, phonemizationLanguage = "de", others = listOf(japaneseCloud, pocketFallback))
        fakeSettings.setPrimaries(mapOf("de" to "id-test", "ja" to japaneseCloud.id, "en" to pocketFallback.id))
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertSpokeWithoutError(speak(fromScreenReader("今日はとても天気がいいです")))
        assertEquals(onlineLine, fakeEngine.calls.single().first)
        assertTrue(cloud.texts.toString(), cloud.texts.last().startsWith("TalkBack hat eine Sprache angefordert"))
    }

    /** "with an offline fallback, the fallback just reads it as usual": Alba is English's, so an English cloud primary's text is hers. */
    @Test
    fun onlineVoiceUnavailable_aFallbackOfItsLanguageReadsIt_noLine() {
        val cloud = installCloudPrimaryWithPocketFallback()
        cloud.synthesizeException = app.marmalade.tts.engine.api.CloudHttpException(401)
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        speak(fromScreenReader("hello world"))
        assertEquals("hello world", fakeEngine.calls.single().first.trimEnd('.').lowercase())
        org.robolectric.Shadows.shadowOf(connectivity).setDefaultNetworkActive(false)
        speak(fromScreenReader("hello world"))
        assertEquals(2, fakeEngine.calls.size)
        assertEquals("hello world", fakeEngine.calls[1].first.trimEnd('.').lowercase())
    }

    /** #302C's stand-in that could read nothing spoke for nobody: no "is speaking for", and its six hours aren't used up. */
    @Test
    fun unreadText_aStandInThatReadsNothingIsntSpeakingForAnyone() {
        installRoutes(alias("greta", hindiVoice), alias("alba", englishDefault))
        fakeEngine.nextPcm = ShortArray(1024) { 1 }
        assertSilentSuccess(speak(fromCaller(devanagari)))
        assertEquals(listOf(unreadTitle), shade())
        speak(fromCaller("hello"))
        assertEquals(setOf(unreadTitle, "alba is speaking for greta"), shade().toSet())
    }

    /**
     * An alias with no voice whose picked fallback reads nothing: like any
     * stand-in that reads nothing, it spoke for nobody. Until #319 a picked
     * fallback came after the failure, so this was "has no voice".
     */
    @Test
    fun unreadText_anEmptyPrimaryWhoseFallbackReadsNothing_postsTheUnreadNotice() {
        systemLocale = Locale.GERMANY // the empty alias is the phone language's primary
        val german = PocketLanguages.GERMAN.defaultVoiceId
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = german, phonemizationLanguage = null, fallbackTo = pocketFallback)
        register(PocketEngine(ApplicationProvider.getApplicationContext(), fakeSettings, PocketLanguages.GERMAN.engine))
        assertSilentSuccess(speak(SynthesisRequest(devanagari, Bundle())))
        assertTrue(fakeEngine.calls.isEmpty())
        assertEquals(listOf(unreadTitle), shade())
    }

    /** Errors stay for engine state: a voice that isn't downloaded still fails, also on text it couldn't read. */
    @Test
    fun unreadText_aVoiceThatIsntDownloadedStillFails() {
        systemLocale = Locale.GERMANY // the empty alias is the phone language's primary
        installPrimary(engine = PocketLanguages.GERMAN.engine, voiceId = PocketLanguages.GERMAN.defaultVoiceId, phonemizationLanguage = null)
        register(PocketEngine(ApplicationProvider.getApplicationContext(), fakeSettings, PocketLanguages.GERMAN.engine))
        // Punctuation alone too, which a voice that is here keeps quiet about.
        for (text in listOf(devanagari, "…", "#")) {
            val callback = speak(SynthesisRequest(text, Bundle()))
            assertTrue("$text ${callback.events}", callback.events.any { it is FakeSynthesisCallback.Event.Error })
        }
        assertEquals(listOf("primary has no voice"), shade())
    }

    /** A screen-reader grace user's Bella reads through espeak: she still gets every script, and nothing is posted. */
    @Test
    fun unreadText_aGraceVoiceGetsEveryScript() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val bella = KittenDirectVoiceCatalog.voiceId("Bella")
        try {
            // A grace user has no English Pocket that speaks: one would be Bella's replacement and end her (#342).
            java.io.File(ctx.filesDir, "engines/${PocketVoiceCatalog.ENGINE}/${PocketVoiceLatents.PROJECTION}").delete()
            java.io.File(ctx.filesDir, "engines/${KittenDirectVoiceCatalog.ENGINE}").mkdirs()
            app.marmalade.tts.data.ScreenReaderGrace.write(ctx.filesDir, setOf(bella))
            val kitten = RecordingEngine(KittenDirectVoiceCatalog.ENGINE)
            register(kitten)
            fakeDao.rows += KittenDirectVoiceCatalog.voices.associateBy { it.id }
            installPrimary(engine = KittenDirectVoiceCatalog.ENGINE, voiceId = bella, phonemizationLanguage = null)
            for (text in listOf(devanagari, "Привет мир", "…")) speak(SynthesisRequest(text, Bundle()))
            assertEquals(3, kitten.texts.size)
            assertTrue(kitten.texts[0], "फ़ाइल" in kitten.texts[0])
            assertTrue(kitten.texts[1], "Привет мир" in kitten.texts[1])
            assertEquals(emptyList<String>(), shade())
        } finally {
            java.io.File(ctx.filesDir, app.marmalade.tts.data.ScreenReaderGrace.STATE_FILE).delete()
        }
    }

    /** The answers apps get about languages don't change: skipping doesn't make Hindi or Chinese available. */
    @Test
    fun unreadText_hindiAndChineseStayNotSupported() {
        for (language in listOf("hin", "zho")) {
            assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onIsLanguageAvailable(language, "", ""))
            assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, service.onLoadLanguage(language, "", ""))
        }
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
// FakePocketEngine — JVM-safe subclass of English Pocket that returns a fixed
// PCM ShortArray (or throws a configured exception) without touching the ONNX
// Runtime session. Its voice list (installedVoiceKeys) is the real engine's,
// read from the voice files on disk.
// ---------------------------------------------------------------------------

internal class FakePocketEngine(
    ctx: Context,
    settings: SettingsRepository,
    engine: String = PocketVoiceCatalog.ENGINE,
) : PocketEngine(ctx, settings, engine) {

    /** PCM to return from synthesize(); ignored if synthesizeException is set. */
    var nextPcm: ShortArray = ShortArray(0)

    /** If non-null, synthesize() throws this instead of returning audio. */
    var synthesizeException: Throwable? = null

    /** Track invocations for any test that wants to assert how synthesize was called. */
    val calls: MutableList<Triple<String, String, Float>> = mutableListOf()

    /** phonemizationLanguage of each call, index-aligned with [calls]. */
    val languages: MutableList<String?> = mutableListOf()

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

    /** If set, a render emits these instead of [nextPcm], each after [beforeSlice]. */
    var slices: List<ShortArray>? = null
    var beforeSlice: suspend (Int) -> Unit = {}

    /** playbackRate of each stream. */
    val playbackRates: MutableList<Float> = mutableListOf()

    /** Whether the engine reads as loaded before a request (#404: only warm requests are measured). */
    var loaded: Boolean = false

    /** What the render reports to the request's [RenderMeter] (#404). */
    var onRender: (RenderMeter) -> Unit = {}

    override val sampleRate: Int get() = 24_000

    override fun isLoaded(): Boolean = loaded

    override fun isInstalled(): Boolean = synthesizeException !is EngineNotInstalledException

    override fun ensureModelLoaded() {
        if (!isInstalled()) throw EngineNotInstalledException(engineName)
    }

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): SynthAudio {
        // As the real engine: the stream, whole.
        var pcm = ShortArray(0)
        synthesizeStream(text, voiceId, speed, phonemizationLanguage, sentencePauseMs = sentencePauseMs).collect { pcm += it.pcm }
        return SynthAudio(pcm = pcm, sampleRate = sampleRate)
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
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        calls += Triple(text, voiceId, speed)
        languages += phonemizationLanguage
        sentencePauses += sentencePauseMs
        playbackRates += playbackRate
        markingDelays += kotlinx.coroutines.currentCoroutineContext()[MarkingDelay]?.ms?.invoke()
        kotlinx.coroutines.currentCoroutineContext()[RenderMeter]?.let(onRender)
        synthesizeException?.let { throw it }
        if (streamForever) {
            while (true) {
                emit(SynthAudio(pcm = ShortArray(512), sampleRate = sampleRate))
                kotlinx.coroutines.delay(5)
            }
        }
        (slices ?: listOf(nextPcm)).forEachIndexed { i, pcm ->
            beforeSlice(i)
            emit(SynthAudio(pcm = pcm, sampleRate = sampleRate, resumePoint = i == 0))
        }
    }
}

// ---------------------------------------------------------------------------
// FakeVitsDirectEngine — JVM-safe subclass of the pack-based VITS engine.
// Mirrors the Pocket fake but adds pack-level install control: the
// system service advertises a VITS voice only when its own pack is on disk,
// so [installedPacks] drives both isInstalled() and installedPackIds().
// ---------------------------------------------------------------------------

internal class FakeVitsDirectEngine(
    ctx: Context,
) : VitsDirectEngine(ctx) {

    var nextPcm: ShortArray = ShortArray(0)
    var synthesizeException: Throwable? = null

    /** Pack ids this fake reports as present on disk. Empty = engine absent. */
    var installedPacks: List<String> = emptyList()

    val calls: MutableList<Triple<String, String, Float>> = mutableListOf()
    val languages: MutableList<String?> = mutableListOf()

    /**
     * The engine's own constant. The shipped packs (medium) render at
     * 22.05 kHz, the rate their rows carry; a test that pins the per-pack
     * rate sets 16 kHz, the constant on device before any pack has loaded.
     */
    var engineRate: Int = 22_050

    override val sampleRate: Int get() = engineRate

    override fun isInstalled(): Boolean = installedPacks.isNotEmpty()

    override fun installedPackIds(): List<String> = installedPacks

    override fun ensureModelLoaded() { /* no ORT session in Robolectric */ }

    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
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
// settings.enabledRules(engine) via runBlocking, the same set for every engine
// here; everything else routes to the parent's no-op DataStore (never
// collected in this test).
// ---------------------------------------------------------------------------

internal open class FakePreprocessSettings(
    initialRules: Set<String> = EngineProfiles.defaultsFor(PocketVoiceCatalog.ENGINE),
) : SettingsRepository(NoOpPreferencesDataStoreForService) {
    private val rules = MutableStateFlow(initialRules)

    /** An engine's own rule set, where a test gives one; every other engine gets [rules]. */
    val rulesByEngine = HashMap<String, Set<String>>()
    override fun enabledRules(engineName: String): Flow<Set<String>> {
        if (rulesFail) throw java.io.IOException("rules unreadable")
        return (rulesByEngine[engineName]?.let { MutableStateFlow(it) } ?: rules).again()
    }
    override suspend fun setEnabledRules(engineName: String, rules: Set<String>) {
        this.rules.value = rules
    }

    /** Every measured render speed filed, engine to RTF (#404). */
    val recordedRtfs = java.util.concurrent.LinkedBlockingQueue<Pair<String, Double>>()
    /** The averages' starting points asked for with them. */
    val rtfSeeds = java.util.concurrent.LinkedBlockingQueue<Double>()
    override suspend fun recordSystemTtsRtf(engineName: String, sampleRtf: Double, seed: Double?): Double {
        seed?.let { rtfSeeds += it }
        writes.value++
        recordedRtfs += engineName to sampleRtf
        return sampleRtf
    }
    /** What the app measured itself: where system TTS's average starts. */
    override val engineRtf: Flow<Map<String, Double>> = flowOf(mapOf(PocketVoiceCatalog.ENGINE to 0.4))

    /**
     * Writes of settings this fake keeps apart. The real ones share a
     * DataStore, so every flow emits again after any write, unchanged or not:
     * the flows the service follows do here too ([again]).
     */
    private val writes = MutableStateFlow(0)
    private fun <T> Flow<T>.again(): Flow<T> = combine(writes) { value, _ -> value }

    /** The cloud providers' keys, in memory. */
    val keys = MutableStateFlow(emptyMap<String, String>())
    override val cloudApiKeys: Flow<Map<String, String>> = keys
    /** Key reads on the main thread, where the Keystore must not be waited on (#328 review L3). */
    var keysNowOnMain = 0
    /** Key reads throw while set: the Keystore busy ([app.marmalade.tts.data.cloud.KeysUnavailable]). */
    var keysFail = false
    override suspend fun cloudApiKeysNow(): Map<String, String> {
        if (keysFail) throw app.marmalade.tts.data.cloud.KeysUnavailable(IllegalStateException("keystore busy"))
        return keys.value.also {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) keysNowOnMain++
        }
    }
    override fun anyCloudApiKeyStored(): Boolean = keys.value.isNotEmpty()

    /** Rule reads throw while set: a DataStore failure. */
    var rulesFail = false

    /** The defaults named per app, on "disk" (#343). */
    val namedDefaultsOnDisk = MutableStateFlow(emptySet<String>())
    override val namedDefaults: Flow<Set<String>> = namedDefaultsOnDisk
    override suspend fun addNamedDefault(entry: String) {
        namedDefaultsOnDisk.value = namedDefaultsOnDisk.value + entry
    }

    /** The languages asked for with them (#370), on "disk". */
    private val pickedDefaultsOnDisk = MutableStateFlow(emptySet<String>()) // #465
    override val pickedDefaults: Flow<Set<String>> = pickedDefaultsOnDisk // #465
    override suspend fun setPickedDefault(entry: String, picked: Boolean) { pickedDefaultsOnDisk.value = pickedDefaultsOnDisk.value.let { if (picked) it + entry else it - entry } } // #465

    val namedDefaultAsksOnDisk = MutableStateFlow(emptySet<String>())
    override val namedDefaultAsks: Flow<Set<String>> = namedDefaultAsksOnDisk
    /** Writes of [namedDefaultAsks] throw while set: a DataStore failure. */
    var asksFail = false
    override suspend fun setNamedDefaultAsk(entry: String, tag: String) {
        if (asksFail) throw java.io.IOException("disk full")
        namedDefaultAsksOnDisk.value = namedDefaultAsksOnDisk.value.filterNot { it.substringAfter(' ') == entry }.toSet() + "$tag $entry"
    }

    // In memory: the parent's flow is on the no-op DataStore, which never emits.
    private val pointers = MutableStateFlow(PrimaryPointers())
    override val primaryPointers: Flow<PrimaryPointers> = pointers.again()
    override suspend fun updatePrimaryPointers(change: suspend (PrimaryPointers) -> PrimaryPointers) {
        pointers.value = change(pointers.value)
    }

    /** The one primary an install from before #319 has stored. */
    fun setOldPrimary(id: String) {
        pointers.value = PrimaryPointers(legacyId = id)
    }

    /** Primaries chosen per language (#319), on an install that has one language per alias already. */
    fun setPrimaries(byLanguage: Map<String, String>) {
        pointers.value = PrimaryPointers(byLanguage, oneLanguage = true)
    }

    /** "Don't remind me for <language>" (#334), in memory. */
    val mutedHints = MutableStateFlow(emptySet<String>())
    override val downloadHintMuted: Flow<Set<String>> = mutedHints
    override suspend fun muteDownloadHint(language: String) {
        mutedHints.value = mutedHints.value + language
    }

    private val onboardedState = MutableStateFlow(false)
    override val onboarded: Flow<Boolean> = onboardedState
    override suspend fun setOnboarded(value: Boolean) {
        onboardedState.value = value
    }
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

/** A cloud engine with a saved key: installed; the negotiation tests never ask it to speak. */
/** An installed engine that only exists by name (a screen-reader grace user's Kitten or Kokoro, #294's listing tests). */
internal class FakeDiskEngine(override val engineName: String) : TtsEngine {
    override val sampleRate: Int = 24_000
    override fun isInstalled(): Boolean = true
    override fun isLoaded(): Boolean = true
    override fun ensureModelLoaded() = Unit
    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): SynthAudio = error("not used")

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = error("not used")

    override fun release() = Unit
}

internal class FakeCloudEngine : TtsEngine {
    override val engineName: String = CloudApiVoiceCatalog.ENGINE
    override val sampleRate: Int = 24_000

    /** How often the provider was asked. */
    var calls = 0

    /** What the provider was sent, one text per call. */
    val texts = mutableListOf<String>()

    /** Runs when the provider is asked. */
    var whenAsked: () -> Unit = {}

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
        sentencePauseMs: Int,
    ): SynthAudio {
        calls++
        texts += text
        whenAsked()
        synthesizeException?.let { throw it }
        return SynthAudio(pcm = nextPcm ?: error("not used"), sampleRate = sampleRate)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        emit(synthesize(text, voiceId, speed, phonemizationLanguage, sentencePauseMs))
        failAfterFirstChunk?.let { throw it }
    }

    override fun release() = Unit
}

/** An on-device engine that records what it was asked to speak and answers with audio (#302E's grace tests). */
internal class RecordingEngine(override val engineName: String) : TtsEngine {
    val texts = mutableListOf<String>()
    val voices = mutableListOf<String>()
    val readings = mutableListOf<String?>()
    override val sampleRate: Int = 24_000
    override fun isInstalled(): Boolean = true
    override fun isLoaded(): Boolean = true
    override fun ensureModelLoaded() = Unit
    override suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        sentencePauseMs: Int,
    ): SynthAudio {
        texts += text
        voices += voiceId
        readings += phonemizationLanguage
        return SynthAudio(ShortArray(2_400) { 1_000 }, sampleRate)
    }

    override fun synthesizeStream(
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String?,
        playbackRate: Float,
        sentencePauseMs: Int,
    ): Flow<SynthAudio> = kotlinx.coroutines.flow.flow {
        texts += text
        voices += voiceId
        readings += phonemizationLanguage
        emit(SynthAudio(ShortArray(2_400) { 1_000 }, sampleRate))
    }

    override fun release() = Unit
}
