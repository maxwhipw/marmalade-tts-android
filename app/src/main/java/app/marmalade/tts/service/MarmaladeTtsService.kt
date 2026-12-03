package app.marmalade.tts.service

import android.os.SystemClock
import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.PipelineResult
import app.marmalade.tts.audio.runSynthesisPipeline
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceLatencyTracker
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.RetiredKitten
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.allRetirements
import app.marmalade.tts.data.liveVoiceId
import app.marmalade.tts.data.emptyVoiceOf
import app.marmalade.tts.data.isRetiredOnDisk
import app.marmalade.tts.data.isVoiceReleased
import app.marmalade.tts.engine.vits.VitsDirectEngine
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FirstVoice
import app.marmalade.tts.install.InstalledBundle
import app.marmalade.tts.audio.StreamingEffectChain
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.audio.watermark.markedInOrder
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.engine.SpeechRequest
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.lang.UtteranceLanguage
import app.marmalade.tts.lang.VoiceForLanguage
import app.marmalade.tts.preprocessing.EmojiProsody
import app.marmalade.tts.preprocessing.Emotion
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.PreparedText
import app.marmalade.tts.preprocessing.Preprocessor
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   Android system  ── onSynthesizeText(request, callback) ──▶  this service
//      │
//      ├── request.voiceName  →  pickVoiceFromRequest  ──► voiceId
//      │      │                                           e.g. "pocket-tts-de:thorsten"
//      │      ▼                                           or "pocket-tts-en-v2026_04:alba"
//      │   VoiceMetaDao.findById(voiceId)  (suspend, runBlocking)
//      │      │
//      │      ▼                                           fallback when no
//      │   engineNameFor(voiceId)  ──► EngineRegistry name    match: English Pocket
//      │
//      ├── if voiceName is absent OR merely echoes our advertised default
//      │    (clients auto-fill it from onGetDefaultVoiceNameFor): routing fires
//      │      packageManager.getNameForUid(request.callerUid) ──► pkg?
//      │      TtsRouter.resolveAlias(pkg)  (suspend, runBlocking)
//      │        ├── per-app mapping (com.spotify → "narrator") wins, OR
//      │        ├── primary alias is the next fallback, OR
//      │        └── null → engine default voice (existing behaviour)
//      │      Resolved alias supplies voiceId + speed + effectPreset.
//      │
//      ├── request.charSequenceText  → String (raw, may contain emojis)
//      │      │
//      │      ├── EmojiProsody.detect(raw) ──► ProsodyHint(emotion, intensity)
//      │      ├── settings.enabledRules(engineName).first()  (runBlocking)
//      │      │     ──► Set<String> of enabled preprocessing rule names
//      │      └── Preprocessor.prepare(raw, …) ──► text for the engine:
//      │              the rules (HTML decode, currency, numbers→words, etc.),
//      │              emotion emoji stripped (so 🤣 isn't read out as "rolling
//      │              on the floor laughing face"), and what the voice can't
//      │              read skipped (#295).
//      ▼
//   callback.start(sampleRateFor(engineName), ENCODING_PCM_16BIT, mono)
//      │
//      ▼
//   synthesizeForEngine(engineName, text, voiceId)   (runBlocking)
//      │   └── EngineRegistry[engineName].synthesize(...)
//      │  produces SynthAudio(pcm: ShortArray, sampleRate)
//      ▼
//   ProsodyApplier.apply(pcm, sampleRate, detectedEmotion)
//      │  pitch/rate/volume/extras per emotion; Neutral is identity.
//      ▼
//   EffectChain.applyChain(pcm, sampleRate, effectBlocks)
//      │  the chain resolved from the alias's effectId via EffectResolver.
//      │  An empty chain is identity (no allocation).
//      ▼
//   Watermark (#163, on-device engines only): AudioSeal's inaudible mark,
//      │  the last step, on its own thread, pipelined with the engine
//      │  (audio/watermark/, markedInOrder).
//      ▼
//   pcm → little-endian ByteArray → chunked writes via
//          callback.audioAvailable(buf, offset, n)  while
//          n <= callback.maxBufferSize on each iteration.
//      │
//      ▼
//   callback.done()   (or callback.error() on any exception)
//
//   Voice negotiation (onLoadVoice / onGetVoices) accepts any voice
//   belonging to a known engine so the system can enumerate every
//   catalog through Settings → Languages → TTS.
//
//   Language negotiation (onIsLanguageAvailable / onGetDefaultVoiceNameFor)
//   answers from the languages of the *installed* voices — English always,
//   plus whatever else is on disk (the Pocket languages, VITS packs).
//   A request that names no voice but does name a non-English language is
//   redirected to a voice of that language by applyRequestLanguage.
//
//   onLoadLanguage additionally fires a background warm-up — calling
//   ensureModelLoaded() off-thread — so that the first onSynthesizeText
//   doesn't pay the ~2–5 s cold-start tax for loading model bytes. Under Persistent keepalive that warms every
//   installed engine; otherwise only the engine backing the routed voice,
//   since EngineResidency evicts the rest anyway. Engines that aren't
//   installed throw EngineNotInstalledException, which the warm-up absorbs.
// -----------------------------------------------------------------------------

/**
 * System TTS engine implementation.
 *
 * Registered in `AndroidManifest.xml` with the
 * `android.intent.action.TTS_SERVICE` intent-filter so Android Settings
 * → Languages → Text-to-speech can select Marmalade as the device TTS
 * engine.
 *
 * Wires the system synthesis callback contract to the engines in
 * [EngineRegistry], routing each request to the engine the requested voice
 * belongs to:
 *
 * 1. `onSynthesizeText` resolves the requested voice against [VoiceMetaDao],
 *    picks the engine from `voice.engine`, asks that engine for PCM, and
 *    streams it through the callback in `callback.maxBufferSize` chunks.
 * 2. `onIsLanguageAvailable` / `onLoadLanguage` answer for English plus
 *    every language an installed engine ships a voice for.
 * 3. `onLoadVoice` accepts any voice ID seeded for a known engine, and
 *    `onGetVoices` enumerates them all.
 *
 * Failures (missing model, JNI crash, etc.) surface as `callback.error()`
 * with a logged reason. The system retries or falls back to its default
 * engine, which is the documented behaviour and never produces fake
 * audio.
 */
@AndroidEntryPoint
class MarmaladeTtsService : TextToSpeechService() {

    @Inject lateinit var engines: EngineRegistry
    /** VITS's per-pack install state; dispatch goes through [engines]. */
    @Inject lateinit var vits: VitsDirectEngine

    @Inject lateinit var voiceDao: VoiceMetaDao

    @Inject lateinit var preprocessor: Preprocessor

    @Inject lateinit var settings: SettingsRepository

    @Inject lateinit var router: TtsRouter

    @Inject lateinit var effectResolver: EffectResolver

    @Inject lateinit var engineWarmup: EngineWarmup

    @Inject lateinit var residency: EngineResidency

    @Inject lateinit var latency: VoiceLatencyTracker

    @Inject lateinit var languageRoute: LanguageRoute

    @Inject lateinit var installer: EngineInstaller

    /** The last step of every on-device synthesis (#163): see [markedInOrder]. */
    @Inject lateinit var watermark: Watermark

    // Bound to the service lifecycle (cancelled in onDestroy). Used for the
    // background model warm-up kicked off from onLoadLanguage. Dispatchers.IO
    // because ensureModelLoaded() reads ~44 MB off disk before handing to JNI.
    private val serviceScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // --- Hot-path caches -----------------------------------------------------
    //
    // Pre-resolved at onCreate / onLoadLanguage to keep onSynthesizeText off
    // the four-runBlocking spin it used through v0.1.15. On cold start with
    // Room/DataStore checkpointing under load, that spin flirted with
    // Android's ~10 s synthesis watchdog; the cache lookups are O(1) and
    // never block. A single defensive runBlocking fallback remains in
    // resolveSynthParams for voices that arrive after the service started
    // (e.g. a freshly-installed engine seeds new rows), so correctness is
    // preserved even on a cache miss.
    //
    // voiceId → (engine name, sample rate), populated from voiceDao.getAll()
    // in onCreate. The rate rides along because onSynthesizeText must commit
    // to one in callback.start() *before* any audio exists, and cloud voices
    // are no longer all 24 kHz (Venice serves 24/32/44.1/48 kHz across its
    // catalog). Reading it here keeps the synth worker off a Room hit on the
    // hot path — the same reason the engine name is cached.
    private val voiceEngineCache: ConcurrentHashMap<String, VoiceRouting> = ConcurrentHashMap()

    /** What the hot path needs to know about a voice before synthesizing. */
    private data class VoiceRouting(val engine: String, val sampleRate: Int)

    /**
     * Last catalog snapshot, kept alongside [voiceEngineCache] because
     * the language-negotiation callbacks need each voice's *language*,
     * which the routing cache deliberately doesn't carry. Empty until the
     * onCreate collector runs — see [installedVoices], which falls back to
     * a blocking read for the binder-thread calls that can beat it.
     */
    @Volatile
    private var voiceSnapshot: List<VoiceMeta> = emptyList()

    /**
     * The `[language, country, variant]` triple last loaded through
     * [onLoadLanguage], reported back by [onGetLanguage]. Defaults to
     * en-US: it's the engine's baseline language and what we answered
     * unconditionally before locale negotiation existed.
     */
    @Volatile
    private var loadedLanguage: Array<String> = DEFAULT_LANGUAGE

    // engineName → enabled preprocessing rules. Populated lazily from
    // onLoadLanguage (the framework's documented warm-up hook). Reads in
    // onSynthesizeText fall back to the default set if the cache hasn't
    // been populated yet, then trigger an async refresh.
    private val rulesCache: ConcurrentHashMap<String, Set<String>> = ConcurrentHashMap()

    /** One-shot guard for [warmUpEngine]'s collect-forever rule collectors. */
    private val rulesCacheSeeded = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Brought up by the in-app reader's own session ([TopAppHold]), which only
     * wants the fast cores: the default-language load in `super.onCreate()`
     * then skips the model warm-up, which would load the system-TTS voice's
     * engine next to the reader's.
     */
    private var createdForTopAppHold = false

    /**
     * Job driving the in-flight [onSynthesizeText] runBlocking, if any.
     * [onStop] cancels it from the binder thread. One synthesis at a time
     * per the TextToSpeechService contract, so a plain field suffices.
     */
    @Volatile
    private var synthJob: Job? = null

    /**
     * The client stopped the request in progress (#305 L2). [onStop] can
     * come while the request is still resolving its voice, before
     * [synthJob] exists; the synthesis checks this once it has set
     * [synthJob], so such a stop isn't lost. Reset as each request starts.
     */
    @Volatile
    private var stopRequested = false

    /**
     * Whether the current request has handed the framework any audio yet —
     * set by [streamPcm], reset per [onSynthesizeText]. [speakFallback]
     * reads it: once the primary voice has been heard, re-speaking the
     * whole utterance in the fallback voice would repeat its opening.
     */
    @Volatile
    private var audioDelivered = false

    override fun onCreate() {
        createdForTopAppHold = TopAppHold.connecting
        super.onCreate()
        createdForTopAppHold = false
        // Mirror voice catalog into the engine-routing cache. Collection runs
        // on the service scope so it stays in sync with later upserts (e.g.
        // an engine install seeds new rows after launch).
        serviceScope.launch {
            voiceDao.getAll().collect { voices ->
                // Rebuild rather than incrementally update — the catalog is
                // tiny (≤ 20 entries) and a full replace keeps removals
                // honest if a future revision deletes voices.
                voiceEngineCache.clear()
                for (v in voices) {
                    voiceEngineCache[v.id] = VoiceRouting(v.engine, v.sampleRate)
                }
                voiceSnapshot = voices
            }
        }
        // Which download each engine on disk came from, once per start: the
        // release gate reads these lines to refuse timing an outdated bundle (#51).
        serviceScope.launch {
            for (bundle in installer.installedBundles()) Log.i(InstalledBundle.LOG_TAG, bundle.logLine())
        }
    }

    /**
     * Language negotiation, answered from what is actually installed.
     *
     * English is available once any voice is installed, and
     * `LANG_MISSING_DATA` before that ([TtsLocales.BASELINE_LANGUAGE]: a
     * fresh install has no voice until setup downloads one, #112). Every
     * other language is available exactly when an installed engine ships a
     * voice for it (the Pocket languages, in practice), so
     * this can no longer contradict what [CheckVoiceDataActivity]
     * advertises through CHECK_TTS_DATA. A screen-reader grace user's Siwis
     * counts for every language she reads (#267, [ScreenReaderGrace.languagesOf]).
     *
     * Both ISO-639-1 ("es") and -3 ("spa") arrive here depending on the
     * caller; [TtsLocales] handles both.
     *
     * Widened to public so MarmaladeTtsServiceTest can exercise the
     * negotiation logic without subclassing the framework type.
     */
    public override fun onIsLanguageAvailable(
        lang: String?,
        country: String?,
        variant: String?,
    ): Int = TtsLocales.availability(lang, country, installedVoices().flatMap(ScreenReaderGrace::languagesOf)).also {
        // A client asking for a language no installed voice speaks (#267, #269):
        // setLanguage only asks this for one, it never loads it.
        if (it == TextToSpeech.LANG_NOT_SUPPORTED || it == TextToSpeech.LANG_MISSING_DATA) engineMissing(lang)
    }

    /**
     * Called by the framework when the user selects this engine in
     * Settings → Languages → Text-to-speech, and again on engine start.
     *
     * Returns the same `LANG_*` code as [onIsLanguageAvailable] (the
     * contract is identical — same inputs, same outputs). On any positive
     * match we additionally fire a background warm-up so the first
     * [onSynthesizeText] does not pay the ~2–5 s cold-start tax of loading
     * the model. Some clients
     * (screen readers especially) treat a slow `callback.start()` as an
     * engine fault.
     *
     * Widened to public for MarmaladeTtsServiceTest, like
     * [onIsLanguageAvailable].
     */
    public override fun onLoadLanguage(
        lang: String?,
        country: String?,
        variant: String?,
    ): Int {
        val result = onIsLanguageAvailable(lang, country, variant)
        val supported = result == TextToSpeech.LANG_AVAILABLE ||
            result == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            result == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        if (supported) {
            // Report back whatever we'd actually speak this request with,
            // so onGetLanguage stops claiming en-US for a Japanese load.
            loadedLanguage = localeDefaultVoice(lang, country, installedVoices())
                ?.let { voice ->
                    // Siwis answering another language reads it (#267): that language is what's loaded.
                    val asked = TtsLocales.toIso2Language(lang)?.let { l -> TtsLocales.toIso2Region(country)?.let { "$l-$it" } ?: l }
                    if (voice.id == ScreenReaderGrace.SIWIS && asked != null) TtsLocales.iso3TripleFor(asked)
                    else TtsLocales.iso3TripleFor(voice.languageCode)
                }
                ?: DEFAULT_LANGUAGE
            warmUpEngine(lang, country)
        }
        return result
    }

    /**
     * Speech, or a language load, failed for want of [language]'s Pocket
     * engine: an upgraded install gets the install-Pocket notification
     * ([FirstVoiceNotification.engineMissingFor], rate-limited there).
     */
    private fun engineMissing(language: String?) {
        FirstVoiceNotification.engineMissingFor(this, language, ::isEngineInstalled)
    }

    /** The language [voiceId]'s Pocket engine speaks, else the request's. */
    private fun missingLanguageFor(voiceId: String, request: SynthesisRequest): String? {
        val engine = engineNameFor(voiceId)
        return if (engine == PocketVoiceCatalog.ENGINE) TtsLocales.BASELINE_LANGUAGE
        else PocketLanguages.byEngine(engine)?.code ?: request.language
    }

    /**
     * Pre-load the engine the next [onSynthesizeText] will most likely need,
     * on a background coroutine. Safe to call repeatedly — each engine's
     * `ensureModelLoaded` is idempotent. Failures are logged and swallowed;
     * the synthesis path's own catch will still surface
     * `EngineNotInstalledException` correctly if a warm-up failed.
     *
     * Which engines get warmed follows the residency policy: everything
     * installed under [KeepaliveMode.Persistent], otherwise just the one
     * that would speak [lang] ([warmUpVoiceFor]: the routed voice for
     * English, the language's default voice otherwise). Warming all of them
     * in Smart/Off mode loaded engines [EngineResidency] would evict on the
     * next sweep, and queued the user's actual request behind those loads.
     *
     * The framework calls [onLoadLanguage] from `super.onCreate()` with the
     * phone's TTS language, so a cold start warms that language's engine
     * before any client has asked: the bet for TalkBack and most clients.
     * A client's `setLanguage` reaches [onLoadVoice], not this.
     */
    private fun warmUpEngine(lang: String?, country: String?) {
        // Seed the per-engine preprocessing-rule cache off the synth-worker
        // thread so onSynthesizeText doesn't have to runBlocking on the
        // DataStore round-trip. Each engine is collected independently and
        // the cache stays live for later edits (a Settings → Engine detail
        // toggle re-emits, refreshing the entry). Once per service
        // lifetime: warmUpEngine fires on EVERY positive onLoadLanguage,
        // and these are collect-forever coroutines — without the guard
        // they accumulated on serviceScope for as long as the service
        // lived. (The model warm-up below stays unguarded on purpose: an
        // engine installed after the first call still gets warmed by a
        // later onLoadLanguage, and ensureModelLoaded is idempotent.)
        if (rulesCacheSeeded.compareAndSet(false, true)) {
            // Cloud belongs here too even though it has no model to warm:
            // without it the rules cache never gets a cloud entry, so every
            // cloud utterance paid a blocking DataStore read on the synth
            // worker — on top of network latency, the case most likely to
            // trip the ~10 s watchdog.
            for (engineName in EngineRegistry.SYSTEM_TTS_ENGINE_NAMES) {
                serviceScope.launch {
                    settings.enabledRules(engineName).collect { rules ->
                        rulesCache[engineName] = rules
                    }
                }
            }
        }
        // Model warm-up. Only Persistent keepalive warms everything (shared
        // with KeepaliveCoordinator via EngineWarmup); otherwise warm just
        // the engine this device would actually route to, because a warm-all
        // loads engines residency is about to evict — and each engine's
        // ensureModelLoaded holds a load lock, so a speculative one can put
        // itself in front of the utterance the user is waiting on.
        if (createdForTopAppHold) {
            Log.d(TAG, "warm-up skipped: created for the in-app reader's session")
            return
        }
        serviceScope.launch {
            try {
                if (settings.keepaliveMode.first() == KeepaliveMode.Persistent) {
                    engineWarmup.warmInstalledAsync()
                    return@launch
                }
                val routedVoiceId = router.resolveAlias(callerPackage = null)?.voiceId
                    ?: settings.defaultVoiceId.first()
                // The alias for the language (#314 review F1): the primary, or the user's alias of it.
                val voiceId = aliasForLanguage(lang, router.resolvePrimary())?.voiceId?.let(::liveVoiceName)
                    ?: warmUpVoiceFor(lang, country, routedVoiceId, installedVoices())
                val routed = engineNameFor(voiceId)
                Log.i(TAG, "warm-up: $routed for lang=$lang (voice $voiceId)")
                // The marker too (#163), unless the voice is a cloud one; a
                // Persistent warm-up gets it from EngineWarmup.
                if (routed != CloudApiVoiceCatalog.ENGINE) watermark.warmUpAsync()
                engineHandleFor(routed).ensureModelLoaded()
            } catch (ex: Exception) {
                // Not-installed is the common case; a real failure resurfaces
                // with context on the first synthesis.
                Log.d(TAG, "warm-up skipped: ${ex.message}")
            }
        }
    }

    /**
     * Engine handle for a catalog engine name — the load/release side of
     * [engineNameFor]. Narrowed again so a name that bypassed [engineNameFor]
     * still can't reach an engine system TTS doesn't offer.
     */
    private fun engineHandleFor(engineName: String): TtsEngine =
        engines[EngineRegistry.systemTtsEngineOrDefault(engineName)]

    /** Widened to public for MarmaladeTtsServiceTest. */
    public override fun onGetLanguage(): Array<String> = loadedLanguage

    /**
     * Every voice of every installed engine, so clients that enumerate
     * voices (`TextToSpeech.getVoices`, the system's per-language voice
     * picker) see the same catalog Marmalade shows in-app. Without this
     * override the framework synthesises a single voice per advertised
     * locale and no caller can reach a specific one.
     *
     * Cloud voices declare `requiresNetworkConnection` and the higher
     * latency band — they are a round trip to a provider, and a client
     * choosing a voice for a screen reader deserves to know that.
     *
     * Widened to public for MarmaladeTtsServiceTest.
     */
    public override fun onGetVoices(): MutableList<Voice> =
        installedVoices().map { meta ->
            val network = meta.engine == CloudApiVoiceCatalog.ENGINE
            Voice(
                meta.id,
                TtsLocales.localeFor(meta.languageCode),
                Voice.QUALITY_NORMAL,
                if (network) Voice.LATENCY_HIGH else Voice.LATENCY_NORMAL,
                network,
                emptySet(),
            )
        }.toMutableList()

    /**
     * Called by the system when a voice is selected. Accept any voice ID
     * the catalog knows about, and a retired one a client
     * saved before it went ([liveVoiceName]); reject the rest so the system
     * falls back to the language-level default.
     *
     * Rejected too: a voice that can't speak here ([emptyVoiceOf], #294, Max
     * 2026-11-30: apps mustn't route to a voice that stays silent), such as a
     * saved 1.3.x Kokoro Hindi voice, whose replacement is hidden, or one
     * whose engine isn't downloaded. The framework then leaves the client's
     * voice unset (`TextToSpeech.setVoice` returns ERROR) instead of the client
     * believing it has a working voice.
     */
    override fun onLoadVoice(voiceName: String?): Int {
        if (voiceName.isNullOrEmpty()) return TextToSpeech.ERROR
        if (emptyVoiceOf(voiceName, filesDir) != null) return TextToSpeech.ERROR
        val live = liveVoiceName(voiceName)
        // Cache-first: every voice the catalog ships gets seeded into
        // voiceEngineCache by the onCreate collector. Defensive runBlocking
        // fallback covers the race where the framework asks about a voice
        // that arrived since the service started.
        val cached = voiceEngineCache[live]?.engine
        val engineName = cached ?: runBlocking { voiceDao.findById(live) }
            ?.also { voiceEngineCache[it.id] = VoiceRouting(it.engine, it.sampleRate) }
            ?.engine
        return if (engineName != null && isKnownEngine(engineName)) {
            TextToSpeech.SUCCESS
        } else {
            TextToSpeech.ERROR
        }
    }

    override fun onIsValidVoiceName(voiceName: String?): Int = onLoadVoice(voiceName)

    /**
     * [voiceName], or its replacement when its catalog retired it: the voice
     * its aliases were moved to, on another engine for Kokoro's (#171), and
     * a fallback when this install lacks that one ([liveVoiceId]). A client
     * that saved the old name keeps speaking.
     */
    private fun liveVoiceName(voiceName: String): String = liveVoiceId(voiceName, filesDir)

    public override fun onGetDefaultVoiceNameFor(
        lang: String?,
        country: String?,
        variant: String?,
    ): String {
        if (onIsLanguageAvailable(lang, country, variant) == TextToSpeech.LANG_NOT_SUPPORTED) {
            return ""
        }
        // The alias for the language: the primary when it speaks it, else the
        // user's own alias of it (#314 review F1). Android stamps this answer
        // into every request of a client that calls setLanguage, and
        // resolveSynthParams reads it back as an echo, so the alias speaks
        // with its speed and effect. Only a voice onGetVoices lists.
        runBlocking { aliasForLanguage(lang, router.resolvePrimary()) }
            ?.let { liveVoiceName(it.voiceId) }
            ?.takeIf { voice -> installedVoices().any { it.id == voice } }
            ?.let { return it }
        // Otherwise a non-English request → answer from the catalog: handing
        // a French request the English primary's voice is how the engine
        // ends up reading French with an American voice.
        if (TtsLocales.toIso2Language(lang) != TtsLocales.BASELINE_LANGUAGE) {
            // A Pocket primary keeps its voice when the language's Pocket answers (#68).
            val primaryPocketKey = TtsLocales.pocketVoiceKeyOf(runBlocking { router.resolveAlias(null)?.voiceId })
            localeDefaultVoice(lang, country, installedVoices(), primaryPocketKey)
                ?.let { return it.id }
        }
        // English request → the user's primary alias voice when one is
        // set, falling back to the catalog-recommended default, each only
        // when onGetVoices lists it (englishDefaultVoiceId, #108). Clients
        // auto-fill SynthesisRequest.voiceName from this answer, so
        // advertising the hardcoded Kokoro default here while the user
        // had a (say) Pocket primary alias made every request arrive
        // pre-stamped with Kokoro Bella — and the primary never fired.
        // runBlocking is fine: this is a rare negotiation callback on a
        // binder thread, not the per-utterance synthesis hot path.
        val primaryVoiceId = runBlocking { router.resolveAlias(null)?.voiceId }
        return englishDefaultVoiceId(primaryVoiceId, country, installedVoices()).orEmpty()
    }

    // Widened to public so MarmaladeTtsServiceTest can exercise the
    // synthesis orchestration without subclassing the framework type.
    public override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopRequested = false
        try {
            synthesizeText(request, callback)
        } catch (e: Exception) {
            // What escapes [synthesizeText]: its voice resolution and set-up
            // (Room and DataStore reads) run before its own try (#305 L3).
            // Thrown on the framework's synthesis thread it would crash the
            // process on every request, so the request fails instead.
            Log.e(TAG, "onSynthesizeText failed before synthesis", e)
            callback.error()
            callback.done()
        }
    }

    private fun synthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val rawText = request.charSequenceText?.toString().orEmpty()

        // Voice negotiation. Order of precedence (most-specific wins):
        //   1. Per-app mapping for the caller's package name.
        //   2. Caller-specified voice, when a deliberate pick (not an
        //      auto-filled echo of the default).
        //   2b. The user's alias of the request's language, when the primary
        //      doesn't speak it and the requested voice is none or an echo.
        //   3. Primary alias.
        //   4. An installed default voice (Pocket's Alba when installed).
        // resolveSynthParams encodes this; see the helper kdoc.
        // resolveUtteranceLanguage then resolves an "auto" phonemization
        // alias against the text itself — before the sample rate commits,
        // so a capability reroute still lands in time.
        val params = resolveUtteranceLanguage(request, resolveSynthParams(request), rawText)
        val voiceId = params.voiceId
        val engineName = engineNameFor(voiceId)
        val activeSampleRate = sampleRateFor(voiceId, engineName)

        if (rawText.isBlank()) {
            // Open + close so the system isn't left waiting on us.
            callback.start(activeSampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }
        // The text this voice gets, before the notices: a stand-in that finds
        // nothing it can read didn't speak for anyone (#295).
        val voiceInstalled = anyVoiceInstalled(voiceId)
        val prepared = if (voiceInstalled) textFor(rawText, engineName, voiceId, params.phonemizationLanguage) else PreparedText("")
        // A speech attempt (#302): the upgrade notice comes back while its
        // intro is due; an alias with no voice gets its own notice, which
        // replaces engine-missing for this request, and one the primary
        // spoke for gets the silent one.
        // An empty alias whose offline fallback alias may still speak: its
        // notice waits for the outcome (#302 review F5): the silent "spoke
        // instead" when the fallback spoke, "has no voice" when nothing did.
        // The upgrade notice doesn't wait.
        val noticeAfter = params.emptyAlias?.takeIf { params.fallbackAlias != null }
        speechNotices(
            params.emptyAlias.takeIf { noticeAfter == null },
            voiceInstalled,
            params.fellBack.takeIf { prepared.text.isNotBlank() },
            prepared.unread,
        )
        val engineMissingMayPost = SpeechNotices.engineMissingMayPost(params.emptyAlias, voiceInstalled)
        if (!voiceInstalled) {
            // No voice yet (the APK carries none, #112): the framework's code
            // for "voice data not downloaded", without a start(). error() only
            // records it; done() is what tells the client (AOSP's Playback-
            // and FileSynthesisCallback dispatch onError from done(), and the
            // framework calls done() for us only after a start()).
            Log.i(TAG, "onSynthesizeText: no voice installed")
            engineMissing(request.language)
            callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            callback.done()
            return
        }

        // Info, so release builds keep it: the release gate checks that each
        // row was spoken by the voice it asked for, at its rate (#50: a
        // request for Kitten's default voice is an auto-fill echo and goes
        // to the primary alias, so the gate's "Kitten" rows were Pocket).
        // lang is the label the request carries, which says nothing sure
        // about the text (#295); last, after what the gate's pattern reads.
        Log.i(
            TAG,
            "onSynthesizeText: asked=${request.voiceName.orEmpty().ifBlank { "-" }} voice=$voiceId " +
                "engine=$engineName speed=${params.speed} effectBlocks=${params.effectBlocks.size} " +
                "chars=${rawText.length} lang=${request.language.orEmpty().ifBlank { "-" }}-${request.country.orEmpty().ifBlank { "-" }}",
        )

        val startResult = callback.start(
            activeSampleRate,
            AudioFormat.ENCODING_PCM_16BIT,
            1, // mono
        )
        if (startResult != TextToSpeech.SUCCESS) {
            Log.w(TAG, "callback.start() returned $startResult — aborting")
            callback.error()
            return
        }

        audioDelivered = false
        try {
            // Streaming eligibility mirrors Synthesizer.speak: effects run
            // on the streaming path (StreamingEffectChain carries DSP state
            // across chunk seams); only non-neutral emotion still needs the
            // batched path, because ProsodyApplier shapes the whole PCM and
            // has no streaming form yet.
            val emotion = EmojiProsody.detect(rawText).emotion
            // The screen-reader grace warning (#266) reads this request's
            // job, which onStop cancels, to tell a heard warning from a
            // cut-off one, and the caller when it warns screen readers only.
            val caller = if (ScreenReaderGrace.WARN_ON_ANY_CALLER) null else resolveCallerPackage(request)
            runBlocking {
                val job = coroutineContext[Job]!!
                // Set before anything that can wait, so onStop can cancel it;
                // a stop that came before it ([stopRequested]) cancels it here
                // (#305 L2).
                synthJob = job
                if (stopRequested) job.cancel()
                try {
                    ensureActive()
                    // Marks this engine resident for the residency window — the
                    // system-TTS route has no in-app selection, so a synthesis is
                    // the only signal that this engine is the one in use. It
                    // can wait while the engine is being released.
                    residency.beginSynth(engineName)
                    try {
                        ensureActive()
                        withContext(SpeechRequest(caller, job)) {
                            if (emotion == Emotion.Neutral) {
                                streamingSynthesis(callback, prepared.text, engineName, params, activeSampleRate)
                            } else {
                                batchedSynthesis(callback, rawText, prepared.text, engineName, params)
                            }
                        }
                    } finally {
                        residency.endSynth(engineName)
                    }
                } finally {
                    synthJob = null
                }
            }
        } catch (e: CancellationException) {
            // onStop() fired mid-synthesis. Not an error — close the
            // callback cleanly; the framework discards anything after stop.
            Log.d(TAG, "Synthesis stopped by client")
            callback.done()
        } catch (e: ChunkRejectedException) {
            // audioAvailable started returning non-SUCCESS mid-stream. In
            // practice that's a client stop/disconnect (e.g. backing out of
            // Settings during the example) — the framework has already torn
            // the request down and error() is a no-op. A genuine sink
            // failure (file-synthesis IO error) takes the same path, where
            // error() does report it. Either way it's routine, not a
            // synthesis fault — one warning line, no stack trace.
            Log.w(TAG, "${e.message} — aborting synthesis (client stop or sink failure)")
            callback.error()
        } catch (e: Exception) {
            // Covers IllegalStateException from either engine (assets
            // missing / corrupt / JNI failure) and any other synthesis
            // exception. The system retries or falls back to its default
            // engine — never produces fake audio.
            //
            // Before giving up, try the alias's offline fallback. This is
            // what makes a cloud voice safe to set as the system engine: a
            // dead network otherwise means silence, which for a screen
            // reader is the worst outcome available.
            val fallbackText = speakFallback(callback, rawText, params, activeSampleRate, e)
            if (fallbackText != null) {
                if (fallbackText.text.isBlank()) {
                    // Nothing the fallback could read (#295): nobody spoke, and
                    // an alias with no voice still has none.
                    speechNotices(noticeAfter, voiceInstalled, null, fallbackText.unread)
                } else if (noticeAfter != null) {
                    speechNotices(null, voiceInstalled, SpeechNotices.FellBack(noticeAfter, params.fallbackAlias!!.name))
                }
                return
            }
            if (noticeAfter != null) speechNotices(noticeAfter, voiceInstalled, null)
            Log.e(TAG, "Synthesis failed", e)
            // A voice whose engine isn't installed (an alias or a client's saved voice, #269).
            if (engineMissingMayPost && FirstVoice.isPocket(engineName) && !isEngineInstalled(engineName)) {
                engineMissing(missingLanguageFor(voiceId, request))
            }
            callback.error()
        }
    }

    /** [SpeechNotices.onSpeechAttempt]; a notice is optional, so its failure (a binder call) never costs the speech. */
    private fun speechNotices(
        emptyAlias: VoiceAlias?,
        voiceInstalled: Boolean,
        fellBack: SpeechNotices.FellBack?,
        unread: String? = null,
    ) {
        val unreadText = unread?.let { SpeechNotices.UnreadText(it) { installedVoices().flatMap(ScreenReaderGrace::languagesOf) } }
        runCatching { SpeechNotices.onSpeechAttempt(this, emptyAlias, voiceInstalled, fellBack, unreadText) }
            .onFailure { Log.w(TAG, "speech notices failed", it) }
    }

    /**
     * [rawText] as [voiceId], the voice that speaks, gets it
     * ([Preprocessor.prepare]), with its engine's own rules: looked up per
     * engine, so a user who curates Pocket's ruleset separately from VITS's
     * gets the right behaviour. The rules come from the cache the
     * onLoadLanguage warm-up fills; a miss (onLoadLanguage hasn't fired for
     * this engine yet) costs one blocking read.
     *
     * A voice that can't speak here ([emptyVoiceOf]: not downloaded, hidden)
     * never turns text into silence: its engine's failure is engine state,
     * which still errors or reaches the offline fallback, whose own voice may
     * read the text (#295).
     */
    private fun textFor(rawText: String, engineName: String, voiceId: String, phonemizationLanguage: String?): PreparedText {
        val rules = EngineProfiles.forUtterance(
            engineName,
            voiceId,
            rulesCache[engineName]
                ?: runBlocking { settings.enabledRules(engineName).first() }
                    .also { rulesCache[engineName] = it },
            phonemizationLanguage,
        )
        val prepared = preprocessor.prepare(rawText, rules, engineName, voiceId)
        if (prepared.text.isNotBlank() || emptyVoiceOf(voiceId, filesDir) == null) return prepared
        return preprocessor.unfiltered(rawText, rules)
    }

    /**
     * Retry [params]'s utterance with its fallback voice. Returns the text it
     * was given when the callback is closed, else null: the fallback spoke
     * (or could read none of the text: blank), or the client stopped it,
     * by a cancellation or by the sink rejecting audio (#308 L6, #312: a
     * stop is not a failure).
     *
     * **Only retries when the primary voice delivered no audio.** The
     * fallback can only re-speak the whole utterance — the framework has no
     * notion of "resume from here", and chunk boundaries don't map back to
     * text offsets — so a cloud voice that dropped mid-sentence would have a
     * screen-reader user hear the opening twice. A truncated utterance with
     * an error is the lesser harm; the client moves on to the next one.
     *
     * **Only retries when the fallback's rate matches what was already
     * committed** in `callback.start()`. The framework gives no way to
     * revise that rate mid-request, so speaking 24 kHz audio into a stream
     * declared at 48 kHz would play the whole utterance at the wrong pitch —
     * strictly worse than the error we'd otherwise report. In practice the
     * rates match, because on-device engines are all 24 kHz and so are most
     * cloud voices; a 48 kHz cloud voice (Gradium, Inworld) simply can't be
     * rescued on this path today. Lifting that needs deferred `start()`,
     * which is a bigger change to the streaming sequencing.
     */
    private fun speakFallback(
        callback: SynthesisCallback,
        rawText: String,
        params: SynthParams,
        activeSampleRate: Int,
        cause: Exception,
    ): PreparedText? {
        val fallbackVoiceId = params.fallbackVoiceId ?: return null
        if (audioDelivered) {
            Log.w(TAG, "primary voice failed mid-utterance — not re-speaking it with $fallbackVoiceId")
            return null
        }
        val fallbackEngine = engineNameFor(fallbackVoiceId)
        val fallbackRate = sampleRateFor(fallbackVoiceId, fallbackEngine)
        if (fallbackRate != activeSampleRate) {
            Log.w(
                TAG,
                "fallback $fallbackVoiceId is ${fallbackRate}Hz but the stream is " +
                    "${activeSampleRate}Hz — cannot retry without a pitch shift",
            )
            return null
        }
        Log.w(TAG, "synthesis failed (${cause.message}); falling back to $fallbackVoiceId")
        // The fallback's own engine's rules, not the failed voice's (#306 L7):
        // a cloud voice's English time rule made "9:30 Uhr" "nine thirty Uhr"
        // for a German Pocket fallback.
        val prepared = textFor(rawText, fallbackEngine, fallbackVoiceId, params.phonemizationLanguage)
        return try {
            residency.beginSynth(fallbackEngine)
            runBlocking {
                synthJob = coroutineContext[Job]
                try {
                    streamingSynthesis(
                        callback,
                        prepared.text,
                        fallbackEngine,
                        params.copy(voiceId = fallbackVoiceId, fallbackVoiceId = null),
                        activeSampleRate,
                    )
                } finally {
                    synthJob = null
                    residency.endSynth(fallbackEngine)
                }
            }
            prepared
        } catch (e: CancellationException) {
            // onStop() fired while the fallback spoke, as on the main path.
            Log.d(TAG, "Fallback synthesis stopped by client")
            callback.done()
            prepared
        } catch (e: ChunkRejectedException) {
            // The client stopped or disconnected while the fallback spoke (or
            // a file sink failed): routine, as on the main path (#312).
            Log.w(TAG, "${e.message} — aborting the fallback (client stop or sink failure)")
            callback.error()
            prepared
        } catch (fallbackError: Exception) {
            // Both voices failed — report the original cause, which is the
            // one the user can act on.
            Log.e(TAG, "fallback voice also failed", fallbackError)
            null
        }
    }

    /**
     * Streaming synthesis (the common, emotion-neutral case): collect the
     * engine's chunk flow and hand each chunk to the framework as soon as
     * it exists. First audio reaches the client after the first chunk's
     * inference instead of after the whole utterance, the utterance never
     * sits on the heap in full, and [onStop] gets a real cancellation
     * point between chunks (per AR frame on Pocket).
     *
     * [text] is the voice's text ([textFor]); blank (emoji-only input, or
     * nothing the voice can read, #295) finishes successfully with no audio.
     *
     * [committedRate] is what `callback.start()` declared. Chunks are
     * written raw whatever their own rate, so a mismatch is only logged —
     * it is a [sampleRateFor] bug, audible as a pitch/tempo shift.
     */
    private suspend fun streamingSynthesis(
        callback: SynthesisCallback,
        text: String,
        engineName: String,
        params: SynthParams,
        committedRate: Int,
    ) {
        if (text.isBlank()) {
            callback.done()
            return
        }
        // The chain is built lazily on the first chunk (its filter
        // coefficients need the sample rate). Empty chain = pass-through.
        var chain: StreamingEffectChain? = null
        val plan = applySpeedFallback(engineHandleFor(engineName), params.speed, params.effectBlocks)
        // Where each piece (a sentence or clause: a chunk flagged as a resume
        // point) starts in the audio handed to the client, in samples, for
        // the release gate: a wait at one of these is between pieces, any
        // other is a stall inside one (#54).
        var sent = 0L
        val pieceStarts = StringBuilder()
        // A piece whose first chunk the chain held back entirely starts with
        // the next audio that comes out.
        var pieceStartHeld = false
        // The watermark is the last step, after speed and effects (#163),
        // pipelined: the engine keeps rendering while earlier audio is marked.
        markedInOrder(
            stage = { ready -> markStage(engineName, committedRate, ready) },
            delayMs = watermark::delayMs,
            produce = { emit ->
                // The alias's pause between sentences (#96): the engine adds it, and
                // the paragraph pause at a blank line, all in this one request.
                streamForEngine(
                    engineName,
                    text,
                    params.voiceId,
                    plan.speed,
                    params.phonemizationLanguage,
                    plan.playbackRate,
                    pauseFor(engineName, params),
                ).collect { audio ->
                    val c = chain ?: StreamingEffectChain(plan.blocks, audio.sampleRate).also {
                        chain = it
                        if (audio.sampleRate != committedRate) {
                            Log.w(
                                TAG,
                                "${params.voiceId} emits ${audio.sampleRate}Hz but the stream " +
                                    "committed ${committedRate}Hz — playback will be pitch-shifted",
                            )
                        }
                    }
                    val shaped = c.process(audio.pcm)
                    val pieceStart = audio.resumePoint || pieceStartHeld
                    pieceStartHeld = pieceStart && shaped.isEmpty()
                    if (shaped.isNotEmpty()) emit(shaped, pieceStart)
                }
                // Drain the effect tail (e.g. reverb ring-out) as a final chunk.
                chain?.flush()?.takeIf { it.isNotEmpty() }?.let { tail -> emit(tail, pieceStartHeld) }
            },
            consume = { pcm, pieceStart, first ->
                if (pieceStart && first) {
                    if (pieceStarts.isNotEmpty()) pieceStarts.append(',')
                    pieceStarts.append(sent)
                }
                streamPcm(callback, pcm)
                sent += pcm.size
            },
        )
        // Info, so release builds keep it: the release gate reads it.
        Log.i(TAG, "pieces: starts=$pieceStarts samples=$sent")
        callback.done()
    }

    /**
     * Batched synthesis — only for non-neutral emotion, where
     * ProsodyApplier needs the complete PCM before shaping.
     */
    private suspend fun batchedSynthesis(
        callback: SynthesisCallback,
        rawText: String,
        text: String,
        engineName: String,
        params: SynthParams,
    ) {
        val plan = applySpeedFallback(engineHandleFor(engineName), params.speed, params.effectBlocks)
        val result = runSynthesisPipeline(
            rawText = rawText,
            text = text,
            voiceId = params.voiceId,
            speed = plan.speed,
            effectBlocks = plan.blocks,
            synthesize = { t, v, s ->
                synthesizeForEngine(engineName, t, v, s, params.phonemizationLanguage, pauseFor(engineName, params))
            },
        )
        when (result) {
            is PipelineResult.Empty -> callback.done()
            is PipelineResult.Audio -> {
                markedInOrder(
                    stage = { ready -> markStage(engineName, result.sampleRate, ready) },
                    produce = { emit -> emit(result.pcm, Unit) },
                    consume = { pcm, _, _ -> streamPcm(callback, pcm) },
                )
                callback.done()
            }
        }
    }

    // Widened to public for MarmaladeTtsServiceTest, like onSynthesizeText.
    public override fun onStop() {
        // Cancels the runBlocking job driving the current synthesis.
        // Engines observe cancellation between chunks (Pocket checks per
        // AR frame), so a long utterance stops burning CPU within ~one
        // chunk instead of running to completion.
        Log.d(TAG, "onStop: client requested stop")
        // The flag first: a synthesis that sets synthJob after this read
        // sees it (#305 L2).
        stopRequested = true
        synthJob?.cancel()
    }

    override fun onDestroy() {
        // Tear down the warm-up scope before the framework releases us.
        serviceScope.cancel()
        super.onDestroy()
    }

    // -- helpers --------------------------------------------------------------

    /**
     * Bundle of synthesis parameters resolved for the current request.
     * Returned from [resolveSynthParams] so the precedence rule lives in
     * exactly one place.
     */
    internal data class SynthParams(
        val voiceId: String,
        val speed: Float,
        val effectBlocks: List<EffectBlock>,
        /** See [app.marmalade.tts.data.db.VoiceAlias.phonemizationLanguage]. Null = engine default. */
        val phonemizationLanguage: String? = null,
        /**
         * Voice to retry with if [voiceId] fails — resolved from the alias's
         * [app.marmalade.tts.data.db.VoiceAlias.fallbackAliasId]. Null when
         * the alias has no fallback, or when the request didn't come from an
         * alias at all.
         */
        val fallbackVoiceId: String? = null,
        /** The alias [fallbackVoiceId] comes from, for the notice when it speaks (#302 review F5). */
        val fallbackAlias: VoiceAlias? = null,
        /** See [app.marmalade.tts.data.db.VoiceAlias.sentencePauseMs]. 0 = Natural. */
        val sentencePauseMs: Int = 0,
        /**
         * The alias this request was routed to (an app's alias, else the
         * primary) when its voice can't speak here ([emptyVoiceOf], #294)
         * and nothing spoke in its place: the request speaks it and fails,
         * and the "has no voice" notice names it (#302B).
         */
        val emptyAlias: VoiceAlias? = null,
        /**
         * An app's alias whose voice can't speak here, and the working
         * primary alias that speaks for it (this request's voice; #302C,
         * Max 2026-12-01): the silent "spoke instead" notice names both.
         */
        val fellBack: SpeechNotices.FellBack? = null,
    )

    /**
     * Resolve the voice/speed/effect bundle for this synthesis request.
     *
     * Order of precedence (most-specific wins):
     *   1. **Per-app mapping** for the caller's package name — voice +
     *      speed + effect from the mapped alias. Beats the caller-
     *      specified voice on purpose: most TTS clients auto-fill
     *      `request.voiceName` from system Settings, so without this
     *      precedence the user's "this app gets this voice" choice
     *      would never fire for ordinary apps. When the mapped alias's
     *      voice can't speak here ([emptyVoiceOf]) and the primary alias's
     *      can, the primary speaks instead (#302C, Max 2026-12-01;
     *      [SynthParams.fellBack]); when neither can, the mapped alias
     *      speaks and fails ([SynthParams.emptyAlias]).
     *   2. Caller-specified [SynthesisRequest.getVoiceName] when it is a
     *      **deliberate pick** — engine-default speed (1.0×) and no
     *      effect, because the caller asked for that exact voice. A
     *      requested voice is NOT deliberate when it merely echoes what
     *      we advertise as the default (the primary alias's voice, or the
     *      catalog default while a primary exists, or the listed English
     *      voice [englishDefaultVoiceId] names in its place, or, for a
     *      request with a language, the alias-for-the-language's voice or
     *      that language's default voice (step 2b); a caller can't
     *      pick that one voice on purpose while a primary is set, the same
     *      trade-off as the catalog default): clients auto-fill
     *      `voiceName` from [onGetDefaultVoiceNameFor] / system Settings,
     *      and before this distinction the auto-filled Kokoro default
     *      outranked the primary alias on every request, so a Kitten
     *      primary could never fire ("it keeps speaking Bella Kokoro").
     *   2b. **The alias for the request's language** ([aliasForLanguage],
     *      #314 review F1): the primary when it speaks it, else the user's
     *      alias of it. Taken when the requested voice is none or an echo
     *      (its own voice, the language's default voice, or an echo of step
     *      2), so a client that calls setLanguage reaches it; a voice picked
     *      by name stays step 2. For the primary this is step 3.
     *   3. Primary alias — same fields from the user-designated primary.
     *      Also taken when the caller requested exactly the primary's
     *      voice, so the alias's speed/effect ride along.
     *   4. An installed default voice + 1.0× speed + no effect (English
     *      Pocket's default when it is installed). Also honors a
     *      caller-requested voice when no primary alias is set. With no
     *      voice installed at all, [onSynthesizeText] never gets here: it
     *      answers ERROR_NOT_INSTALLED_YET (#112, #235).
     *
     * Runs blocking on the synth-worker thread per the TextToSpeechService
     * contract (the system explicitly calls `onSynthesizeText` off the
     * main thread).
     */
    internal fun resolveSynthParams(request: SynthesisRequest): SynthParams {
        val requested = request.voiceName?.takeIf { it.isNotBlank() }?.let(::liveVoiceName)
        val callerPackage = resolveCallerPackage(request)

        // 1. Per-app mapping wins over the caller-specified voice. Single
        // runBlocking that also covers the caller-voice DAO lookup on a
        // cache miss, so we still issue one blocking pull at most.
        // resolveCallerPackage returns null when the UID can't be resolved
        // (shared UID, etc.); resolvePerApp returns null for that too.
        // An alias on the way whose voice can't speak (#302): a stand-in
        // speaks for it ([standIn], [fellBack]), else it speaks and fails
        // ([emptyAlias]): an app's alias, or the primary reached at step 3.
        var emptyAlias: VoiceAlias? = null
        var fellBack: SpeechNotices.FellBack? = null
        val resolved: SynthParams? = runBlocking {
            router.resolvePerApp(callerPackage)?.let { perApp ->
                if (!isEmptyAlias(perApp)) return@runBlocking aliasParams(perApp, withFallback = false)
                standIn(perApp, router.resolvePrimary(), request)?.let { (params, standInFor) ->
                    fellBack = standInFor
                    return@runBlocking params
                }
                emptyAlias = perApp
                return@runBlocking aliasParams(perApp, withFallback = false)
            }

            // Resolve the primary up front — it decides whether the
            // caller-supplied voiceName is a deliberate pick or an
            // auto-filled echo of our advertised default.
            val primary: VoiceAlias? = router.resolvePrimary()

            // 2. Caller-specified voice, when deliberate (see kdoc). With
            // no primary set, every requested voice is honored — there is
            // nothing for the auto-fill to mask. Cache-first so the common
            // "request specifies a voice that was seeded at install" path
            // stays off the synth-worker's blocking road.
            val deliberate = requested != null && (
                primary == null ||
                    (requested != primary.voiceId &&
                        requested != PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID &&
                        // 1.3.x advertised Kitten's Bella as the default, and a
                        // client that saved that auto-fill still sends it (#235).
                        requested != RetiredKitten.voiceId("Bella") &&
                        requested != englishDefaultVoiceId(primary.voiceId, request.country, installedVoices()))
                )
            // A request in a language speaks as the alias for it (#314 review
            // F1, Max 2026-12-01: every path): the primary when it speaks
            // it, else the user's own alias of it, with its voice, speed,
            // effect and pause, when the requested voice is none or an echo:
            // the alias's voice (what onGetDefaultVoiceNameFor answers), the
            // language's default voice (what it answered before #314, and a
            // client may have saved), or one of the echoes above. A
            // different voice an app picked by name stays deliberate.
            val language = request.language?.takeIf { it.isNotBlank() }
            val languageAlias = aliasForLanguage(language, primary)
            val echo = languageAlias != null && (
                requested == null || !deliberate || requested == liveVoiceName(languageAlias.voiceId) ||
                    requested == localeDefaultVoice(language, request.country, installedVoices(), TtsLocales.pocketVoiceKeyOf(primary?.voiceId))?.id
                )
            if (echo && languageAlias != null && languageAlias.id != primary?.id) {
                Log.d(TAG, "language alias: lang=$language requested=$requested → alias=${languageAlias.id} voice=${languageAlias.voiceId} speed=${languageAlias.speed}")
                return@runBlocking aliasParams(languageAlias, withFallback = false)
            }
            // An echo for the primary goes on to step 3.
            if (requested != null && deliberate && !echo) {
                val cachedEngine = voiceEngineCache[requested]?.engine
                if (cachedEngine != null && isKnownEngine(cachedEngine)) {
                    return@runBlocking SynthParams(
                        voiceId = requested,
                        speed = 1.0f,
                        effectBlocks = emptyList(),
                    )
                }
                val hit = voiceDao.findById(requested)
                if (hit != null && isKnownEngine(hit.engine)) {
                    voiceEngineCache[hit.id] = VoiceRouting(hit.engine, hit.sampleRate)
                    return@runBlocking SynthParams(
                        voiceId = hit.id,
                        speed = 1.0f,
                        effectBlocks = emptyList(),
                    )
                }
            }

            // 3. Primary alias fallback. One that can't speak gets a stand-in
            // (#302E), unless its own offline fallback alias speaks (#302
            // review F5: the user's pick, tried after it fails); with
            // neither it speaks and fails.
            if (primary != null) {
                if (isEmptyAlias(primary)) {
                    val ownFallbackSpeaks = router.fallbackAliasFor(primary)?.let { !isEmptyAlias(it) } == true
                    if (!ownFallbackSpeaks) {
                        standIn(primary, primary, request)?.let { (params, standInFor) ->
                            fellBack = standInFor
                            return@runBlocking params
                        }
                    }
                    emptyAlias = primary
                }
                aliasParams(primary, withFallback = true)
            } else {
                null
            }
        }
        // An alias or per-app route still on a retired voice (start-up's
        // migration hasn't run yet) speaks its replacement too.
        if (resolved != null) {
            val live = resolved.copy(
                voiceId = liveVoiceName(resolved.voiceId),
                fallbackVoiceId = resolved.fallbackVoiceId?.let(::liveVoiceName),
                emptyAlias = emptyAlias,
                fellBack = fellBack,
            )
            return applyClientRate(request, live)
        }

        // 4. Absolute fallback (no primary alias yet: setup unfinished) — an
        // installed voice with unchanged speed and no effect: the advertised
        // English default (Pocket's, #171), else any installed voice.
        // onSynthesizeText answers "not installed" before asking when there
        // is none (#112), so the last default is only a routing answer.
        val advertised = installedVoices()
        return applyClientRate(
            request,
            SynthParams(
                voiceId = englishDefaultVoiceId(null, request.country, advertised)
                    ?: advertised.firstOrNull()?.id
                    ?: PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
                speed = 1.0f,
                effectBlocks = emptyList(),
            ),
        )
    }

    /** [alias]'s voice, speed, effect and pause; [withFallback]: with its offline fallback voice (the primary's role). */
    private suspend fun aliasParams(alias: VoiceAlias, withFallback: Boolean): SynthParams {
        val fallback = if (withFallback) router.fallbackAliasFor(alias) else null
        return SynthParams(
            voiceId = alias.voiceId,
            speed = alias.speed,
            effectBlocks = effectResolver.blocksFor(alias.effectId),
            phonemizationLanguage = alias.phonemizationLanguage,
            fallbackVoiceId = fallback?.voiceId,
            fallbackAlias = fallback,
            sentencePauseMs = alias.sentencePauseMs,
        )
    }

    /**
     * Who speaks for [empty], an alias whose voice can't speak here (#302E,
     * Max 2026-12-01: "failed requests fall back to an engine default voice
     * if that engine supports the language and do the silent
     * notification"), in this order:
     *  1. [primary], when its voice speaks and speaks the request's language;
     *  1b. the user's first other alias (the alias list's order) whose
     *     on-device voice works and speaks that language ([userAliasFor],
     *     #314), with its own voice, speed, effect, pause and language;
     *  2. the default voice for that language of an installed engine
     *     ([languageStandIn]: the old voice's engine first, then the
     *     primary's, then catalog order; a screen-reader grace user's kept
     *     voice counts), with [empty]'s speed, effect and pause;
     *  3. [primary] when its voice speaks, in any language (Max 12-01: an
     *     accented voice beats silence);
     *  3b. a screen-reader grace user's kept voice, in any language
     *     ([graceStandIn], #302G; Max 2026-11-30: grace accents are
     *     acceptable), reading the text through auto-detect (#306 L10), with
     *     [empty]'s speed, effect and pause;
     * else null, and the request speaks [empty] and fails. The pair's
     * second half names who spoke, for the silent notice.
     */
    private suspend fun standIn(
        empty: VoiceAlias,
        primary: VoiceAlias?,
        request: SynthesisRequest,
    ): Pair<SynthParams, SpeechNotices.FellBack>? {
        val working = primary?.takeIf { it.id != empty.id && !isEmptyAlias(it) }
        val advertised = installedVoices()
        val language = request.language?.takeIf { it.isNotBlank() }
        if (working != null && (language == null || speaksLanguage(liveVoiceName(working.voiceId), language, advertised))) {
            return aliasParams(working, withFallback = true) to SpeechNotices.FellBack(empty, working.name)
        }
        if (language != null) {
            // The user's own alias of the language (#314), the reader's rule.
            userAliasFor(language, advertised)?.let { alias ->
                return aliasParams(alias, withFallback = false) to SpeechNotices.FellBack(empty, alias.name)
            }
            val voice = languageStandIn(
                language,
                request.country,
                advertised,
                preferEngines = listOfNotNull(EngineRegistry.enginePrefixOf(empty.voiceId), primary?.voiceId?.let(EngineRegistry::enginePrefixOf)),
                speaks = { emptyVoiceOf(it, filesDir) == null },
            )
            if (voice != null) {
                return SynthParams(
                    voiceId = voice.id,
                    speed = empty.speed,
                    effectBlocks = effectResolver.blocksFor(empty.effectId),
                    sentencePauseMs = empty.sentencePauseMs,
                ) to SpeechNotices.FellBack(empty, voice.displayName)
            }
        }
        if (working != null) return aliasParams(working, withFallback = true) to SpeechNotices.FellBack(empty, working.name)
        val grace = graceStandIn(language, advertised, speaks = { emptyVoiceOf(it, filesDir) == null }) ?: return null
        return SynthParams(
            voiceId = grace.id,
            speed = empty.speed,
            effectBlocks = effectResolver.blocksFor(empty.effectId),
            phonemizationLanguage = LangDetector.AUTO,
            sentencePauseMs = empty.sentencePauseMs,
        ) to SpeechNotices.FellBack(empty, grace.displayName)
    }

    /** Whether [voiceId] (as listed in [advertised]) reads [language] (ISO-639-1 or -3): its own, or Siwis's set. */
    private fun speaksLanguage(voiceId: String, language: String, advertised: List<VoiceMeta>): Boolean {
        val meta = advertised.firstOrNull { it.id == voiceId } ?: return false
        val wanted = TtsLocales.toIso2Language(language) ?: return false
        return ScreenReaderGrace.languagesOf(meta).any { TtsLocales.toIso2Language(it.substringBefore('-').substringBefore('_')) == wanted }
    }

    /**
     * The user's first alias (the alias list's order) whose voice is listed
     * in [advertised], on-device, speaks [language] (ISO-639-1 or -3) and
     * can speak here, with its voice id the live one; null when none
     * ([VoiceForLanguage.aliasSpeaking], the reader's rule, #314).
     */
    private suspend fun userAliasFor(language: String, advertised: List<VoiceMeta>): VoiceAlias? {
        val wanted = TtsLocales.toIso2Language(language) ?: return null
        // The primary first, as the reader keeps a primary that speaks the language.
        val primaryId = router.resolvePrimary()?.id
        val aliases = router.aliases().sortedBy { it.id != primaryId }.map { it.copy(voiceId = liveVoiceName(it.voiceId)) }
        return VoiceForLanguage.aliasSpeaking(wanted, aliases, advertised) { !isEmptyAlias(it) }
    }

    /**
     * The alias a request in [language] speaks with (#314 review F1, the
     * reader's rule): [primary] when its voice works and speaks it, else the
     * user's alias of that language ([userAliasFor]), else null. Null too
     * with no language, and when the primary's language is unknown (a
     * multilingual cloud voice, no catalog row) or its voice can't speak (its
     * stand-in decides, with its notice). Cheap when the primary speaks the
     * language, the common case: one catalog lookup, no file scan.
     */
    private suspend fun aliasForLanguage(language: String?, primary: VoiceAlias?): VoiceAlias? {
        val wanted = TtsLocales.toIso2Language(language?.takeIf { it.isNotBlank() }) ?: return null
        if (primary != null) {
            val row = voiceRows().firstOrNull { it.id == liveVoiceName(primary.voiceId) } ?: return null
            val spoken = VoiceForLanguage.spokenLanguage(row) ?: return null
            if (isEmptyAlias(primary)) return null
            if (VoiceForLanguage.speaks(spoken, wanted)) return primary
        }
        return userAliasFor(wanted, installedVoices())
    }

    /** Whether [alias]'s voice can't speak here ([emptyVoiceOf]: stat calls only). */
    private fun isEmptyAlias(alias: VoiceAlias): Boolean = emptyVoiceOf(alias.voiceId, filesDir) != null

    /**
     * Scale the resolved speed by the client's requested speech rate
     * (Android Settings → Text-to-speech → Speech rate, or a client's
     * `TextToSpeech.setSpeechRate`). 100 = normal per the framework
     * contract; <= 0 (unset on a hand-built request) is treated as
     * normal. The multiplier composes with the alias speed — "this
     * alias speaks at 1.2x" and "the user's system rate is 2x" stack —
     * and the product is clamped to a range every engine tolerates.
     *
     * `request.pitch` remains unhonored: no engine exposes a native
     * pitch knob, and a DSP pitch-shift stage would add latency for a
     * parameter few clients set. Documented gap.
     */
    private fun applyClientRate(request: SynthesisRequest, params: SynthParams): SynthParams {
        val rate = request.speechRate.let { if (it > 0) it / 100f else 1f }
        if (rate == 1f) return params
        return params.copy(speed = (params.speed * rate).coerceIn(MIN_SPEED, MAX_SPEED))
    }

    /**
     * Resolve auto-detected phonemization against the utterance's own
     * [text].
     *
     * The design (Max, 2026-08-07): **phonemization language is orthogonal
     * to voice.** Detecting French does not change who is speaking — it
     * changes which rules their mouth follows, and a French sentence read
     * by an American voice is accented French, which is the desirable
     * outcome, not a bug to route around.
     *
     * Which means:
     * - A null column is left completely alone: no detection, no reroute.
     *   The alias has to opt in ([LangDetector.AUTO]). (On a Kokoro voice,
     *   detection was the default until #209 removed Kokoro.)
     * - Having opted in, an utterance its voice doesn't speak goes, as the
     *   reader's does, to the user's first on-device alias of that language
     *   whose voice can speak (#314, English too: its voice, speed, effect
     *   and pause), else, for a non-English one, an installed on-device
     *   voice of that language, the language's Pocket first; with neither
     *   the voice stands and reads it in its own language, except a
     *   screen-reader grace user's kept Kitten voice, which reads it in the
     *   detected language, accented (Max 2026-08-08; restored by #306 L10).
     * - A voice the caller picked on purpose is never rerouted: it arrives
     *   with no language, so it never opts in. A voice name that echoes the
     *   alias's own (Android's auto-fill) does not stop the reroute.
     * - The **request's** language no longer picks a voice or a language.
     *   Text that isn't clearly in another language is in its prior's
     *   (#134, [LanguageRoute]): the voice's own when it speaks one
     *   non-English language (a Pocket German voice), else the request's
     *   (which is the system locale's for a client that sets none). A lone
     *   name or loanword never moves it.
     * - Detection is per utterance, never per chunk, and never guesses a
     *   region: the en-US / en-GB split comes from the voice's own
     *   catalog default, via `LangDetector.espeakCodeFor`.
     */
    internal fun resolveUtteranceLanguage(
        request: SynthesisRequest,
        params: SynthParams,
        text: String,
    ): SynthParams {
        val engine = engineNameFor(params.voiceId)
        val stored = params.phonemizationLanguage
        if (!UtteranceLanguage.isAuto(stored)) return params

        val prior = languageRoute.priorFor(
            engine,
            stored,
            base = languageRoute.requestOrLocale(TtsLocales.toIso2Language(request.language)),
        )
        val language = languageRoute.utteranceLanguage(text, prior)

        // What the voice we already have would do with this language: a
        // kept Kitten voice phonemizes it, accented (#306 L10); every other
        // engine gets null and reads in its own.
        val selfRendered = params.copy(
            phonemizationLanguage = UtteranceLanguage.espeakFor(engine, params.voiceId, language),
        )
        // No check of request.voiceName here: a caller's deliberate pick
        // never reaches this point (resolveSynthParams gives it no
        // phonemization language, so isAuto is false above). A named voice
        // that does is the alias's: Android fills voiceName in for every
        // client that calls setLanguage, from onGetDefaultVoiceNameFor (the
        // primary's voice; seen on the emulator, #60), and checking it
        // blocked this reroute for ordinary apps.
        //
        // The voice already speaks it (a Spanish alias on Chujus reading
        // Spanish): it stays, as the reader keeps a primary that speaks the
        // text's language (#314). Before, it went to the language's default
        // voice (Rita).
        if (ownVoiceSpeaks(params.voiceId, language)) return selfRendered
        // The reader's "another alias" step (#314, Max 2026-12-01), English
        // included: the user's first on-device alias of that language that
        // can speak, with its own voice, speed, effect, pause and language
        // setting. Its offline
        // fallback is dropped like the alias's below.
        val advertised = installedVoices()
        runBlocking { userAliasFor(language, advertised)?.let { it to aliasParams(it, withFallback = false) } }?.let { (alias, routed) ->
            Log.d(TAG, "auto language: prior=$prior → $language on ${params.voiceId} → alias=${alias.id} voice=${alias.voiceId}")
            return applyClientRate(
                request,
                routed.copy(
                    // The alias's own language setting, unless it has none or
                    // detects (#314 review F6): then the detected one.
                    phonemizationLanguage = routed.phonemizationLanguage?.takeUnless(UtteranceLanguage::isAuto)
                        ?: UtteranceLanguage.espeakFor(engineNameFor(alias.voiceId), alias.voiceId, language),
                ).withNoticesAfterReroute(params, alias.name),
            )
        }
        // English text with no English alias stays on its voice. A
        // non-English utterance prefers an installed voice of that language,
        // a model trained on it beats an accent. With none installed the
        // voice stands and reads it itself (Max, 2026-08-08, of Kitten's
        // accented non-English: "not good but not unusable — better than
        // nothing").
        if (language == TtsLocales.BASELINE_LANGUAGE) {
            return selfRendered
        }
        // The reader's "installed voice of that language" step
        // (VoiceForLanguage.installedVoiceFor): the language's own Pocket
        // (#68; a Pocket voice keeps its voice there) first, any other
        // on-device engine that speaks it next, never a cloud voice. An English-only voice can't match a
        // non-English language, so this never swaps one accent for another.
        val voice = VoiceForLanguage.installedVoiceFor(
            language,
            advertised,
            TtsLocales.pocketVoiceKeyOf(params.voiceId),
        )
            ?: return selfRendered
        val voiceEspeak = UtteranceLanguage.espeakFor(voice.engine, voice.id, language)
        Log.d(
            TAG,
            "auto language: prior=$prior → $language on ${params.voiceId} → " +
                "voice=${voice.id} phonemization=$voiceEspeak",
        )
        // The alias's offline fallback is dropped: it points at another
        // alias, which would speak the wrong language.
        return params.copy(
            voiceId = voice.id,
            phonemizationLanguage = voiceEspeak,
            fallbackVoiceId = null,
            fallbackAlias = null,
        ).withNoticesAfterReroute(params, voice.displayName)
    }

    /**
     * These params, with the notices [before]'s reroute to [speaker] (an
     * alias's name, a voice's display name) calls for: a stand-in's notice
     * names who speaks now (#314 review F2), and an alias that can't speak
     * and had no stand-in gets the silent "<speaker> is speaking for <alias>"
     * instead of "has no voice", because something speaks after all (F3).
     */
    private fun SynthParams.withNoticesAfterReroute(before: SynthParams, speaker: String): SynthParams =
        copy(
            emptyAlias = null,
            fellBack = before.emptyAlias?.let { SpeechNotices.FellBack(it, speaker) } ?: before.fellBack?.copy(to = speaker),
        )

    /**
     * Catalog rows the system may be offered — see [advertisableVoices],
     * which [CheckVoiceDataActivity] shares so the two surfaces agree.
     *
     * Negotiation callbacks can arrive on a binder thread before the
     * onCreate collector has filled [voiceSnapshot], so an empty snapshot
     * falls back to one blocking DAO read — the same defensive pattern
     * [onLoadVoice] uses. The filter itself stats each engine's files and
     * scans the VITS packs (a few ms), so the synthesis path calls this
     * only off its common case: an auto-detect reroute (its voice doesn't
     * speak the text's language), a
     * requested voice that is neither the primary's nor the catalog default
     * ([resolveSynthParams]), an alias that needs a stand-in ([standIn]),
     * and the "any voice installed?" check when the voice about to speak
     * can't ([anyVoiceInstalled]).
     */
    private fun installedVoices(): List<VoiceMeta> {
        return advertisableVoices(voiceRows(), ::isEngineInstalled, ::installedPocketVoices, { vits.installedPackIds() }) {
            isRetiredOnDisk(it, filesDir)
        }
    }

    /** Every catalog row, from [voiceSnapshot] (one blocking DAO read while it is still empty; see [installedVoices]). */
    private fun voiceRows(): List<VoiceMeta> = voiceSnapshot.ifEmpty {
        runBlocking { voiceDao.getAll().first() }.also { voiceSnapshot = it }
    }

    /**
     * Whether [voiceId] speaks [language] (ISO-639-1) and can speak here:
     * its own catalog language ([VoiceForLanguage.spokenLanguage]) and
     * [emptyVoiceOf], no file scan, so English text on an English alias
     * stays on its cheap path (#314).
     */
    private fun ownVoiceSpeaks(voiceId: String, language: String): Boolean {
        val spoken = voiceRows().firstOrNull { it.id == voiceId }?.let(VoiceForLanguage::spokenLanguage)
        return VoiceForLanguage.speaks(spoken, language) && emptyVoiceOf(voiceId, filesDir) == null
    }

    /**
     * Whether any voice is installed, for a request about to speak with
     * [voiceId]: yes when that voice speaks ([emptyVoiceOf], stat calls
     * only), the common case; else the full list decides ([installedVoices]).
     * A cloud voice always asks the list: [emptyVoiceOf] calls every cloud
     * voice speakable, while the list holds one only when its provider is set
     * up. Not cached: an install changes the answer, and a stale "no" would
     * silence a screen reader.
     */
    private fun anyVoiceInstalled(voiceId: String): Boolean =
        (CloudApiVoiceCatalog.parseVoiceId(voiceId) == null && emptyVoiceOf(voiceId, filesDir) == null) ||
            installedVoices().isNotEmpty()

    /** A Pocket engine's built-in voices on disk; see [advertisableVoices]. */
    private fun installedPocketVoices(engine: String): Set<String> =
        (engines.find(engine) as? PocketEngine)?.installedVoiceKeys().orEmpty()

    /**
     * On-disk install state of the engine named [engineName]. VITS is
     * absent on purpose: its voices are judged per pack by
     * [advertisableVoices].
     */
    private fun isEngineInstalled(engineName: String): Boolean =
        // Developer-only rows (Pocket dev) and anything else unknown are
        // never advertised to the system.
        engineName != VitsVoiceCatalog.ENGINE &&
            EngineRegistry.isSystemTtsEngine(engineName) &&
            engines.find(engineName)?.isInstalled() == true

    /**
     * Look up the calling app's package name from
     * [SynthesisRequest.getCallerUid]. Returns null when the UID is
     * shared between multiple apps (PackageManager returns null in that
     * case) — the router treats null as "skip per-app routing, use the
     * primary directly".
     *
     * Wrapped in a try/catch because PackageManager can throw on hostile
     * input; we degrade gracefully rather than crashing the synth worker.
     */
    private fun resolveCallerPackage(request: SynthesisRequest): String? {
        return try {
            packageManager.getNameForUid(request.callerUid)
        } catch (t: Throwable) {
            Log.w(TAG, "getNameForUid failed for uid=${request.callerUid}", t)
            null
        }
    }

    /**
     * Resolve the voice ID for this synthesis request (legacy shape).
     *
     * Retained as a thin wrapper over [resolveSynthParams] so existing
     * call sites that only want the voice ID don't have to deal with the
     * triple-bundle. Tests still pin this via reflection on the older
     * shape — see MarmaladeTtsServiceTest.
     */
    internal fun pickVoiceFromRequest(request: SynthesisRequest): String =
        resolveSynthParams(request).voiceId

    /**
     * Engine name embedded in [voiceId] (everything before the first `:`).
     * Defaults to English Pocket ([EngineRegistry.DEFAULT_ENGINE]) when the form doesn't match — the catch-all
     * keeps the synthesis path robust against junk input from third-party
     * TTS clients that bypass the voice negotiation contract.
     */
    private fun engineNameFor(voiceId: String): String = EngineRegistry.systemTtsEngineNameFor(voiceId)

    /**
     * The rate to commit to in `callback.start()` for [voiceId].
     *
     * Per-voice, not per-engine: the on-device engines each ship one fixed
     * rate, but the cloud engine fronts models that emit 24, 32, 44.1 and
     * 48 kHz. Getting this wrong is uniquely nasty — [streamPcm] writes raw
     * PCM and honours whatever was committed here, ignoring the chunk's own
     * rate, so a mismatch is not an error but a silent pitch/tempo shift.
     * (The in-app Speak path builds its AudioTrack from the chunk rate and
     * is therefore self-correcting, which means a bug here is invisible
     * there and only audible through system TTS.)
     *
     * A cache miss reads the row (the same defensive runBlocking
     * [onLoadVoice] and [resolveSynthParams] use): the cache fills
     * asynchronously from onCreate, and the alias paths hand back a voice id
     * without touching it, so a cold process's first utterance used to miss
     * here. For VITS that meant the engine constant — the last-loaded pack's
     * rate, 16 kHz before any has loaded — under a 22.05 kHz pack. The
     * per-engine constant is left for a voice with no catalog row at all.
     */
    private fun sampleRateFor(voiceId: String, engineName: String): Int {
        voiceEngineCache[voiceId]?.let { return it.sampleRate }
        val row = runBlocking { voiceDao.findById(voiceId) } ?: return engineDefaultSampleRate(engineName)
        voiceEngineCache[row.id] = VoiceRouting(row.engine, row.sampleRate)
        return row.sampleRate
    }

    /**
     * Per-engine default rate, used when the voice row isn't cached.
     *
     * VITS packs differ (16 kHz x_low, 22.05 kHz medium/high), so for VITS
     * the per-voice VoiceMeta.sampleRate in [sampleRateFor]'s cache is the
     * real answer; this fallback is what a not-yet-cached VITS voice commits
     * to — vits.sampleRate is the last-loaded pack's rate, else its fallback.
     */
    private fun engineDefaultSampleRate(engineName: String): Int = engineHandleFor(engineName).sampleRate

    /** [params]' pause between sentences, or 0 for an engine it doesn't apply to (cloud). */
    private fun pauseFor(engineName: String, params: SynthParams): Int =
        if (SentencePause.appliesTo(engineName)) params.sentencePauseMs else 0

    /**
     * Route synthesis to the engine identified by [engineName]. Suspending
     * because each engine hands off to `Dispatchers.Default` internally,
     * which the caller `runBlocking`s on the system-TTS worker thread.
     *
     * Unknown engine names degrade to English Pocket — same fallback as
     * [pickVoiceFromRequest]; the upstream voice-negotiation paths already
     * filtered out engines we don't know about.
     */
    private suspend fun synthesizeForEngine(
        engineName: String,
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String? = null,
        sentencePauseMs: Int = 0,
    ): SynthAudio {
        val startedAt = SystemClock.elapsedRealtime()
        val audio = engineHandleFor(engineName)
            .synthesize(text, voiceId, speed, phonemizationLanguage, sentencePauseMs)
        recordLatency(engineName, voiceId, text, SystemClock.elapsedRealtime() - startedAt)
        return audio
    }

    /**
     * Streaming counterpart of [synthesizeForEngine] — same routing, but
     * returns the engine's chunk flow for [streamingSynthesis] to collect.
     */
    private fun streamForEngine(
        engineName: String,
        text: String,
        voiceId: String,
        speed: Float,
        phonemizationLanguage: String? = null,
        playbackRate: Float = 1f,
        sentencePauseMs: Int = 0,
    ): Flow<SynthAudio> {
        val stream = engineHandleFor(engineName)
            .synthesizeStream(text, voiceId, speed, phonemizationLanguage, playbackRate, sentencePauseMs)
        var startedAt = 0L
        var recorded = false
        return stream
            .onStart { startedAt = SystemClock.elapsedRealtime() }
            .onEach {
                if (!recorded) {
                    recorded = true
                    recordLatency(engineName, voiceId, text, SystemClock.elapsedRealtime() - startedAt)
                }
            }
    }

    /**
     * File a metered time-to-first-audio sample for speech another app
     * asked us to speak.
     *
     * Passive by construction: it times work that was going to happen
     * anyway and never issues a request of its own, so no provider is
     * billed for a measurement. [VoiceLatencyTracker.recordMetered] then
     * caps it at three samples per model per week, so a heavy reader's
     * afternoon can't take over the badge.
     */
    private fun recordLatency(engineName: String, voiceId: String, text: String, millis: Long) {
        serviceScope.launch {
            runCatching { latency.recordMetered(voiceId, engineName, millis, text.length) }
        }
    }

    /**
     * The watermark stage for one request at [sampleRate] (#163); none for the
     * cloud engine (cloud voices aren't marked). Whole engine slices go in, so
     * no minimum window; a second of audio at most per window keeps the
     * first sound and the marker's memory small. (A shorter first window,
     * debug knob `watermarkFirstMs`, sped the first sound up but made Kokoro
     * stutter in its second sentence on the 6a: #163.)
     */
    private fun <T> markStage(engineName: String, sampleRate: Int, ready: () -> Unit) =
        if (engineName == CloudApiVoiceCatalog.ENGINE) {
            null
        } else {
            watermark.stage<T>(sampleRate, minWindowMs = 0, maxWindowMs = MARK_MAX_WINDOW_MS, onReady = ready)
        }

    /** True for any engine system TTS may route to. */
    private fun isKnownEngine(name: String): Boolean = EngineRegistry.isSystemTtsEngine(name)

    /**
     * Stream [pcm] through the synthesis callback in chunks of at most
     * `callback.maxBufferSize` bytes (the system-imposed cap). The audio
     * is encoded little-endian per the `ENCODING_PCM_16BIT` contract.
     * Throws [ChunkRejectedException] as soon as the callback stops
     * accepting audio (client stop/disconnect, or a sink failure).
     */
    private fun streamPcm(callback: SynthesisCallback, pcm: ShortArray) {
        val bytes = pcm16ToLittleEndianBytes(pcm)
        val chunkSize = callback.maxBufferSize.coerceAtLeast(2) // never zero
        var offset = 0
        while (offset < bytes.size) {
            val n = minOf(chunkSize, bytes.size - offset)
            val written = callback.audioAvailable(bytes, offset, n)
            if (written != TextToSpeech.SUCCESS) {
                throw ChunkRejectedException(written)
            }
            audioDelivered = true
            offset += n
        }
    }

    /**
     * `callback.audioAvailable` returned non-SUCCESS mid-stream. The
     * framework returns the same code for "client stopped listening" and
     * "audio sink failed", so this is handled as a routine abort (single
     * warning, `callback.error()`), not a synthesis failure with a stack
     * trace — see the catch in [onSynthesizeText].
     */
    private class ChunkRejectedException(code: Int) :
        RuntimeException("audioAvailable rejected chunk: $code")

    companion object {
        private const val TAG = "MarmaladeTtsService"

        /** Longest window the watermark marks at once on this path (#163). */
        private const val MARK_MAX_WINDOW_MS = 1_000


        /**
         * The rows of [voices] the system TTS surfaces may advertise — both
         * this service's negotiation callbacks and [CheckVoiceDataActivity]'s
         * CHECK_TTS_DATA report, which must agree or the system's picker
         * contradicts what synthesis will accept.
         *
         * Install state comes from the engines themselves ([isEngineInstalled]),
         * never `VoiceMeta.isInstalled`, which production never flips. VITS is
         * per pack instead: the engine counts as installed once ANY pack is on
         * disk, so an engine-level check would advertise every VITS voice the
         * moment one pack landed (the over-listing `filterAvailable` fixed
         * for the in-app picker). Each VITS voice needs its own pack in
         * [installedVitsPacks] AND released — the system surface is
         * user-facing with no developer toggle. [installedVitsPacks] is a
         * directory scan, so it runs at most once and only if a VITS row is
         * present.
         *
         * Pocket's built-in voices are per file as well (#44), on English Pocket
         * and every language (#175): an install still on an older download has
         * fewer of them, and a request for a missing one speaks with the
         * default voice, so each needs its key in that engine's
         * [installedPocketVoices].
         *
         * A retired voice ([allRetirements]) is never advertised, whatever
         * Room holds (#180): the first start after an upgrade can list voices
         * before start-up's `migrateRetiredVoices` has deleted their rows. A
         * client that saved one still speaks through [liveVoiceName]. A
         * screen-reader user's kept Kitten or Kokoro voice (#266) is not
         * retired for them ([isRetired] = [isRetiredOnDisk]), so it stays
         * listed and `setLanguage` keeps working with it as the primary. Nor
         * is a hidden language's voice listed ([HiddenLanguages], #264), even
         * with its download on disk, so the system sees that language unsupported.
         *
         * Cloud voices come last (#117), after every on-device voice. The DAO
         * orders by engine id, and "cloud-api-v1" sorts first, so a client
         * taking the first voice of a locale got a cloud one. Locale defaults
         * prefer on-device voices on their own ([localeDefaultVoice]).
         */
        internal fun advertisableVoices(
            voices: List<VoiceMeta>,
            isEngineInstalled: (String) -> Boolean,
            installedPocketVoices: (engine: String) -> Collection<String>,
            installedVitsPacks: () -> Collection<String>,
            isRetired: (voiceId: String) -> Boolean = { it in allRetirements },
        ): List<VoiceMeta> {
            val vitsPacks by lazy { installedVitsPacks().toSet() }
            val pocketVoices = HashMap<String, Set<String>>()
            val engineInstalled = HashMap<String, Boolean>()
            return voices.filter { meta ->
                if (isRetired(meta.id) || HiddenLanguages.hidesVoice(meta.id)) {
                    false
                } else if (meta.engine == VitsVoiceCatalog.ENGINE) {
                    val packId = VitsVoiceCatalog.packIdOf(meta.id) ?: return@filter false
                    isVoiceReleased(meta) && packId in vitsPacks
                } else if (meta.engine == SmallPocket.ENGINE) {
                    // Small Pocket's ids are its own, not the catalog's isOffered
                    // knows: an offered key with its files, as canSpeakOnDisk
                    // requires (#294: what's listed must load, onLoadVoice).
                    val key = meta.id.substringAfter(':')
                    engineInstalled.getOrPut(meta.engine) { isEngineInstalled(meta.engine) } &&
                        key in PocketVoiceFiles.offeredKeys(meta.engine) &&
                        key in pocketVoices.getOrPut(meta.engine) { installedPocketVoices(meta.engine).toSet() }
                } else {
                    engineInstalled.getOrPut(meta.engine) { isEngineInstalled(meta.engine) } &&
                        (!PocketLanguages.isPocket(meta.engine) ||
                            PocketVoiceFiles.isOffered(meta.id, pocketVoices.getOrPut(meta.engine) { installedPocketVoices(meta.engine).toSet() }))
                }
            }.sortedBy { it.engine == CloudApiVoiceCatalog.ENGINE }
        }

        /**
         * The voice [onGetDefaultVoiceNameFor] names for an English request,
         * out of [advertised] (what [onGetVoices] lists): the primary alias's
         * voice, else Pocket's English default (#171), else the installed
         * English voice [localeDefaultVoice] picks
         * for [country]; null when no English voice is installed.
         *
         * Never a voice [advertised] lacks (#108): the framework looks the
         * name up in the voice list, so an unlisted one (a primary on an
         * uninstalled engine, a developer voice, a missing pack) made
         * `getDefaultVoice()` and `getVoice()` return null and
         * `setLanguage(en-US)` fail with LANG_NOT_SUPPORTED, while speaking
         * still worked (the suspected cause of Samsung Routines' "Couldn't
         * load voices", GitHub #37; unconfirmed without a Samsung phone).
         * [resolveSynthParams] treats a substitute as an auto-fill echo too,
         * so the primary alias still speaks.
         */
        internal fun englishDefaultVoiceId(
            primaryVoiceId: String?,
            country: String?,
            advertised: List<VoiceMeta>,
        ): String? {
            fun listed(id: String?) = id?.takeIf { v -> advertised.any { it.id == v } }
            return listed(primaryVoiceId)
                ?: listed(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
                ?: localeDefaultVoice(TtsLocales.BASELINE_LANGUAGE, country, advertised)?.id
        }

        /**
         * Step 3b of [standIn] (#302G): a screen-reader grace user's kept
         * voice out of [advertised] (which lists only the kept ones of the
         * grace engines) that [speaks], for a request in any [language]: one
         * of [language] first, then one that reads it (Siwis's set,
         * [ScreenReaderGrace.languagesOf]), then Kitten's Bella, then the first.
         */
        internal fun graceStandIn(language: String?, advertised: List<VoiceMeta>, speaks: (voiceId: String) -> Boolean): VoiceMeta? {
            val grace = ScreenReaderGrace.enginesFor(ScreenReaderGrace.SIWIS_CLEARED)
            val kept = advertised.filter { it.engine in grace && speaks(it.id) }
            val wanted = TtsLocales.toIso2Language(language)
            fun reads(tag: String) = wanted != null && TtsLocales.toIso2Language(tag.substringBefore('-')) == wanted
            return kept.firstOrNull { reads(it.languageCode) }
                ?: kept.firstOrNull { meta -> ScreenReaderGrace.languagesOf(meta).any(::reads) }
                ?: kept.firstOrNull { it.id == KittenDirectVoiceCatalog.DEFAULT_VOICE_ID } ?: kept.firstOrNull()
        }

        /**
         * Step 2 of [standIn] (#302E): the default voice for [language] of an
         * installed engine, out of [advertised] (what system TTS lists:
         * installed, released, not withheld or hidden). On-device engines
         * only, offered in this [flavor] ([EngineCatalog.visibleTo] without
         * developer mode: no hidden language's engine, no F-Droid-only one on
         * Play), plus the screen-reader grace period's engines, whose kept
         * voices are listed. Engines in [preferEngines] order first (the
         * empty alias's old voice's, the primary's), then catalog order, then
         * the grace engines; within an engine, [TtsLocales.defaultVoiceFor]
         * (the voice setup and the catalog pick: a Pocket language's own
         * default, English Pocket's Alba), only a voice that [speaks].
         */
        internal fun languageStandIn(
            language: String,
            country: String?,
            advertised: List<VoiceMeta>,
            preferEngines: List<String>,
            speaks: (voiceId: String) -> Boolean,
            flavor: String = BuildConfig.FLAVOR,
        ): VoiceMeta? {
            val catalog = EngineCatalog.visibleTo(showDeveloper = false, flavor = flavor).map { it.name }
            val grace = ScreenReaderGrace.enginesFor(ScreenReaderGrace.SIWIS_CLEARED)
            val offered = (catalog + grace).toSet()
            val candidates = advertised.filter { it.engine in offered }
            for (engine in (preferEngines + catalog + grace).distinct()) {
                if (engine !in offered) continue
                val own = candidates.filter { it.engine == engine && speaks(it.id) }
                if (own.isEmpty()) continue
                val defaultKey = PocketLanguages.byEngine(engine)?.defaultVoiceId?.substringAfter(':')
                TtsLocales.defaultVoiceFor(language, country, own, defaultKey)?.let { return it }
            }
            return null
        }

        /**
         * The voice of [advertised] a request for [lang]/[country] defaults
         * to: [TtsLocales.defaultVoiceFor] over the on-device voices first,
         * so an on-device voice of the language beats a cloud voice of the
         * exact region (#117), the in-app rule
         * ([VoiceForLanguage.installedVoiceFor]). A cloud voice answers only
         * when no on-device voice speaks the language; whether it should is #122.
         * [preferVoiceKey]: the user's Pocket voice, kept in the language's
         * Pocket (#68). [siwisAnswers]: a grace user's Siwis answers for a
         * language she reads ([ScreenReaderGrace.siwisFor]; off for the grace
         * decision itself).
         */
        internal fun localeDefaultVoice(
            lang: String?,
            country: String?,
            advertised: List<VoiceMeta>,
            preferVoiceKey: String? = null,
            siwisAnswers: Boolean = true,
        ): VoiceMeta? =
            TtsLocales.defaultVoiceFor(lang, country, advertised.filter { it.engine != CloudApiVoiceCatalog.ENGINE }, preferVoiceKey)
                // A screen-reader grace user's Siwis reads the languages Kokoro
                // has a phonemizer for (#267), after any voice of the language.
                ?: ScreenReaderGrace.siwisFor(lang, advertised)?.takeIf { siwisAnswers }
                ?: TtsLocales.defaultVoiceFor(lang, country, advertised, preferVoiceKey)

        /**
         * The voice whose engine [onLoadLanguage] warms for [lang]: the one
         * [onGetDefaultVoiceNameFor] would answer. English (and no language)
         * gets [routedVoiceId], the user's primary alias or default voice; any
         * other language its default voice, keeping a Pocket primary's voice
         * (#68), else [routedVoiceId]. Before #240 every language warmed
         * [routedVoiceId]'s engine, so a German load warmed English Pocket.
         */
        internal fun warmUpVoiceFor(
            lang: String?,
            country: String?,
            routedVoiceId: String,
            installed: List<VoiceMeta>,
        ): String {
            if (lang.isNullOrEmpty() || TtsLocales.toIso2Language(lang) == TtsLocales.BASELINE_LANGUAGE) return routedVoiceId
            return localeDefaultVoice(lang, country, installed, TtsLocales.pocketVoiceKeyOf(routedVoiceId))?.id
                ?: routedVoiceId
        }

        /** What [onGetLanguage] reports until a language is loaded. */
        private val DEFAULT_LANGUAGE = arrayOf("eng", "USA", "")

        /**
         * Bounds for the alias-speed × client-rate product. The framework
         * slider alone spans 0.1–6.0x; engines produce artifacts well
         * before those extremes, so clamp to a range they all tolerate.
         */
        private const val MIN_SPEED = 0.25f
        private const val MAX_SPEED = 4.0f

        /** Convert PCM16 samples to a little-endian byte array. */
        internal fun pcm16ToLittleEndianBytes(pcm: ShortArray): ByteArray {
            val out = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val s = pcm[i].toInt()
                out[i * 2] = (s and 0xFF).toByte()
                out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
