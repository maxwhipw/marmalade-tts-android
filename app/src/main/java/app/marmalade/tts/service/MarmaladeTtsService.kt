package app.marmalade.tts.service

import android.os.SystemClock
import android.media.AudioFormat
import android.os.Looper
import android.os.Process
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceLatencyTracker
import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.StoredPrimaries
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
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.InstalledBundle
import app.marmalade.tts.install.isInFlight
import app.marmalade.tts.audio.StreamingEffectChain
import app.marmalade.tts.audio.watermark.Watermark
import app.marmalade.tts.audio.watermark.markedInOrder
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.GraceWarning
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.RenderMeter
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.engine.SpeechRequest
import app.marmalade.tts.engine.SynthAudio
import app.marmalade.tts.engine.TtsEngine
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.lang.UtteranceLanguage
import app.marmalade.tts.lang.VoiceForLanguage
import app.marmalade.tts.perf.RenderPace
import app.marmalade.tts.preprocessing.EmojiProsody
import app.marmalade.tts.preprocessing.Emotion
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.PreparedText
import app.marmalade.tts.preprocessing.Preprocessor
import app.marmalade.tts.preprocessing.ProsodyApplier
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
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
//      ├── resolveSpeaker  ──► SynthParams (voice, speed, effect, pause)
//      │      the calling package's route  ──► the app's own alias?
//      │      SpeakerResolver.choose(text, app alias, named voice, language)
//      │        the app's alias, the text language's primary, an installed
//      │        voice of it …: its class comment has the whole table (#319)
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
//   streamingSynthesis: EngineRegistry[engineName].synthesizeStream(...)
//      │  (runBlocking) SynthAudio(pcm: ShortArray, sampleRate) chunks, each
//      │  passed on as it is rendered
//      ▼
//   ProsodyApplier.Stream(sampleRate, detectedEmotion)
//      │  pitch/rate/volume/extras per emotion; Neutral is identity.
//      ▼
//   StreamingEffectChain(speed + effectBlocks, sampleRate)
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
//   Voice negotiation (onLoadVoice / onGetVoices) lists and loads the user's
//   aliases, by their own names, that can speak here (#343, AppVoices): no
//   bare voice, no cloud catalog voice.
//
//   Language negotiation (onIsLanguageAvailable / onGetDefaultVoiceNameFor)
//   answers from the languages those aliases speak: English once any alias
//   is listed, LANG_MISSING_DATA before that.
//   Who speaks a request in a language: SpeakerResolver.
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
 * 2. `onIsLanguageAvailable` / `onLoadLanguage` answer for every language
 *    an alias that can speak here speaks (English once there is one).
 * 3. `onGetVoices` lists those aliases by name and `onLoadVoice` accepts
 *    exactly those names (#343, [AppVoices]).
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

    @Inject lateinit var primaryAliases: PrimaryAliasRepository

    @Inject lateinit var effectResolver: EffectResolver

    @Inject lateinit var engineWarmup: EngineWarmup

    @Inject lateinit var residency: EngineResidency

    @Inject lateinit var latency: VoiceLatencyTracker

    @Inject lateinit var languageRoute: LanguageRoute

    @Inject lateinit var installer: EngineInstaller

    /** The last step of every on-device synthesis (#163): see [markedInOrder]. */
    @Inject lateinit var watermark: Watermark

    /** The name of the screen reader of a package when it is one that is on, else null (#327; tests replace it). */
    internal var screenReaderLabelOf: (callerPackage: String) -> String? = { NoVoiceLine.screenReaderLabel(this, it) }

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
    // never block. [sampleRateFor] keeps one defensive runBlocking read for
    // a voice that arrived after the service started (e.g. a freshly-installed
    // engine seeds new rows), so correctness is preserved on a cache miss.
    //
    // voiceId → sample rate, populated from voiceDao.getAll() in onCreate:
    // onSynthesizeText must commit to one in callback.start() *before* any
    // audio exists, and cloud voices are not all 24 kHz (Venice serves
    // 24/32/44.1/48 kHz across its catalog).
    private val sampleRateCache: ConcurrentHashMap<String, Int> = ConcurrentHashMap()

    /**
     * Last catalog snapshot, kept alongside [sampleRateCache] because
     * the language-negotiation callbacks need each voice's *language*,
     * which the routing cache deliberately doesn't carry. Empty until the
     * onCreate collector runs — see [installedVoices], which falls back to
     * a blocking read for the binder-thread calls that can beat it.
     */
    @Volatile
    private var voiceSnapshot: List<VoiceMeta> = emptyList()

    /**
     * What the primaries are computed from, kept current by [followPrimaries];
     * null before its first answer and after it ended, when each request
     * reads it ([storedPrimaries]).
     */
    @Volatile
    private var primariesSnapshot: StoredPrimaries? = null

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
     * set by [streamPcm], reset per [onSynthesizeText]. [speakInstead]
     * reads it: once the cloud voice has been heard, re-speaking the
     * whole utterance in another voice would repeat its opening.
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
            // A failed read costs the caches, whose readers ask the database themselves, not the process (#469).
            voiceDao.getAll().catch { Log.e(TAG, "reading the voice list failed", it) }.collect { voices ->
                // Rebuild rather than incrementally update — the catalog is
                // tiny (≤ 20 entries) and a full replace keeps removals
                // honest if a future revision deletes voices.
                sampleRateCache.clear()
                lineAudio.clear() // an install may have changed a line's voice (re-check F4)
                for (v in voices) {
                    sampleRateCache[v.id] = v.sampleRate
                }
                voiceSnapshot = voices
            }
        }
        followPrimaries()
        followCloudKeys()
        // Which download each engine on disk came from, once per start: the
        // release gate reads these lines to refuse timing an outdated bundle (#51).
        serviceScope.launch {
            for (bundle in installer.installedBundles()) Log.i(InstalledBundle.LOG_TAG, bundle.logLine())
        }
    }

    /**
     * Language negotiation, answered from the aliases apps see ([appVoices],
     * #343: languages count only through aliases).
     *
     * English is available once any alias is listed, and
     * `LANG_MISSING_DATA` before that ([TtsLocales.BASELINE_LANGUAGE]: a
     * fresh install has no voice until setup downloads one, #112). Every
     * other language is available exactly when a listed alias speaks it, so
     * this can't contradict what [CheckVoiceDataActivity] advertises through
     * CHECK_TTS_DATA. A screen-reader grace user's Siwis alias counts for
     * every language she reads (#267, [ScreenReaderGrace.languagesOf]).
     * A plain availability check posts no notice (q9, Max 2026-12-05: "voice
     * not installed" only when an app tries to speak, or speech fails).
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
    ): Int = availability(lang, country)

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
        val result = availability(lang, country)
        val supported = result == TextToSpeech.LANG_AVAILABLE ||
            result == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            result == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        if (supported) {
            // The language asked for, with its region where an alias has it, so
            // onGetLanguage stops claiming en-US for a Japanese load.
            val language = TtsLocales.toIso2Language(lang)
            val region = TtsLocales.toIso2Region(country)?.takeIf { result != TextToSpeech.LANG_AVAILABLE }
            loadedLanguage = language?.let { TtsLocales.iso3TripleFor(if (region != null) "$it-$region" else it) } ?: DEFAULT_LANGUAGE
            warmUpEngine(lang, country)
        }
        return result
    }

    /**
     * [TtsLocales.availability] of the languages the listed aliases speak
     * ([appVoices]). The English baseline stands on an on-device alias: a
     * cloud primary counts for its own language only, never English by
     * itself (review L2, #351 M1).
     */
    private fun availability(lang: String?, country: String?, listed: List<AppVoices.Listed> = appVoices()): Int {
        return TtsLocales.availability(lang, country, listed.flatMap { it.languages }, baseline = listed.any { !it.cloud })
    }

    /**
     * The aliases other apps see ([AppVoices.of], #343): the voice list, the
     * languages and the default names all come from here. A request that
     * already has [primaries] and the voices on the phone ([onPhone], a file
     * scan) passes them, so it scans once (#370).
     *
     * From the service's snapshots of the aliases and the keys. Before they
     * arrive (Android calls [onLoadLanguage] from `onCreate`), one read of the
     * aliases. The keys are read then only off the main thread, where the
     * Keystore may be waited on; on it, any key stored counts (#328 review
     * L3). A failed key read is no key: it costs only the cloud aliases
     * (#351 L3). A failed read of the aliases is none: while they can't be
     * read (a failing one-language update, REPO-MAP), system TTS errors anyway.
     */
    private fun appVoices(
        primaries: PrimaryAliases? = null,
        onPhone: () -> List<VoiceMeta> = ::installedVoices,
    ): List<AppVoices.Listed> = runCatching {
        val keyed: (String) -> Boolean = cloudKeysSnapshot?.let { keys -> { it in keys } }
            ?: if (Looper.myLooper() == Looper.getMainLooper()) {
                settings.anyCloudApiKeyStored().let { any -> { any } }
            } else {
                val keys = runCatching { runBlocking { settings.cloudApiKeysNow() } }
                    .onFailure { Log.w(TAG, "couldn't read the cloud keys: no cloud alias listed", it) }
                    .getOrDefault(emptyMap())
                keysWithValues(keys).let { names -> { it in names } }
            }
        val those = primaries ?: runBlocking { primaryAliases.of(primariesSnapshot ?: storedPrimaries()) }
        AppVoices.of(those.ordered, those.ids, primaryAliases::languageOf, onPhone(), ::liveVoiceName, keyed)
    }.getOrElse {
        Log.w(TAG, "couldn't read the aliases apps see", it)
        emptyList()
    }

    private fun keysWithValues(keys: Map<String, String>): Set<String> = keys.filterValues(String::isNotBlank).keys

    /**
     * Speech, or a language load, failed for want of [language]'s Pocket
     * engine: an upgraded install, or one whose setup is done and has no
     * voice at all (#317, Max 2026-12-02), gets the install-Pocket notification
     * ([FirstVoiceNotification.engineMissingFor], rate-limited there).
     */
    private fun engineMissing(language: String?) {
        FirstVoiceNotification.engineMissingFor(this, language, ::isEngineInstalled, setUpWithoutVoice = {
            installedVoices().isEmpty() && runBlocking { settings.onboarded.first() }
        })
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
     * that would speak [lang] ([warmUpVoiceFor]: who [SpeakerResolver] has
     * speak for it, the stand-in for a language with no voice, #370; nothing
     * when nobody would). Warming all of them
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
                    // Every settings write re-emits, the measured speed's after each request too (#404).
                    settings.enabledRules(engineName).distinctUntilChanged().collect { rules ->
                        rulesCache[engineName] = rules
                        lineAudio.clear() // the rules shape a line's words (re-check F4)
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
                val voiceId = warmUpVoiceFor(lang, country) ?: run {
                    Log.i(TAG, "warm-up: nothing would speak lang=$lang")
                    return@launch
                }
                val routed = engineNameFor(voiceId)
                Log.i(TAG, "warm-up: $routed for lang=$lang (voice $voiceId)")
                // The marker too (#163), unless the voice is a cloud one; a
                // Persistent warm-up gets it from EngineWarmup.
                if (routed != CloudApiVoiceCatalog.ENGINE) watermark.warmUpAsync()
                engineHandleFor(routed).ensureModelLoaded(voiceId)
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
     * The aliases apps see ([appVoices]), each a `Voice` named as the alias
     * in its one language (#343, Max 2026-12-05: "We don't expose voices to
     * apps, we expose aliases to apps."). A reader app's voice picker shows
     * these names. Without this override the framework synthesises a single
     * voice per advertised locale.
     *
     * A cloud alias declares `requiresNetworkConnection` and the higher
     * latency band: a client choosing a voice for a screen reader deserves
     * to know it is a round trip to a provider.
     *
     * Widened to public for MarmaladeTtsServiceTest.
     */
    public override fun onGetVoices(): MutableList<Voice> =
        appVoices().map {
            Voice(
                it.name,
                TtsLocales.localeFor(it.tag),
                Voice.QUALITY_NORMAL,
                if (it.cloud) Voice.LATENCY_HIGH else Voice.LATENCY_NORMAL,
                it.cloud,
                emptySet(),
            )
        }.toMutableList()

    /**
     * An app's `setVoice` (through [onIsValidVoiceName]) and `setLanguage`:
     * SUCCESS for a name [onGetVoices] lists, ERROR for any other (a voice id
     * 1.3.x or 2.0.0 test builds listed, a renamed or deleted alias's old
     * name, an alias that can't speak now), so the client keeps the voice it
     * had: our default for its language, which normal routing speaks (q10,
     * Max 2026-12-05).
     */
    override fun onLoadVoice(voiceName: String?): Int =
        if (!voiceName.isNullOrEmpty() && appVoices().any { it.name == voiceName }) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onIsValidVoiceName(voiceName: String?): Int = onLoadVoice(voiceName).also {
        // Called on the app's own binder call, unlike onLoadVoice, so the caller is known.
        if (it == TextToSpeech.SUCCESS) notePick(callingUid(), voiceName!!)
    }

    /**
     * [voiceName], or its replacement when its catalog retired it: the voice
     * its aliases were moved to, on another engine for Kokoro's (#171), and
     * a fallback when this install lacks that one ([liveVoiceId]).
     */
    private fun liveVoiceName(voiceName: String): String = liveVoiceId(voiceName, filesDir)

    /**
     * The alias names [onGetDefaultVoiceNameFor] gave each app as its
     * default, as `<uid>:<name>`: Android stamps that name into the app's
     * requests by itself (at connection and on every `setLanguage`), so a
     * request of that app naming one is our echo, routed as if it named
     * nothing, whichever alias has the name now (a renamed alias's old name
     * given to another, #351 L2); any other alias it names is its own pick
     * ([resolveSpeaker]). Per app, so one app's echo never cancels another's
     * pick. Read from [SettingsRepository.namedDefaults] on first use and
     * written back as it grows: a client keeps the name across our process's
     * death. Only grows, so a name once given as an app's default is never
     * that app's pick (#351 L1, REPO-MAP).
     */
    private val namedDefaults: MutableSet<String> by lazy {
        ConcurrentHashMap.newKeySet<String>().apply {
            addAll(runCatching { runBlocking { settings.namedDefaults.first() } }.getOrDefault(emptySet()))
        }
    }

    private fun namedDefault(uid: Int, name: String) = "$uid:$name"

    /**
     * The [namedDefaults] an app has picked itself since (#465). A request
     * naming one is still taken for our echo, except where that would send
     * the text to a cloud voice ([resolveSpeaker]). Read from
     * [SettingsRepository.pickedDefaults] on first use, written back.
     */
    private val pickedDefaults: MutableSet<String> by lazy {
        ConcurrentHashMap.newKeySet<String>().apply {
            addAll(runCatching { runBlocking { settings.pickedDefaults.first() } }.getOrDefault(emptySet()))
        }
    }

    /** The default each app was given last in this process, and the language and country it was for. */
    private val lastGiven = ConcurrentHashMap<Int, Triple<String, String?, String?>>()

    /**
     * The app [uid] loads the voice [name]: its own pick (`setVoice`), or
     * part of a `setLanguage`, which first asks our default for the language
     * and then loads just that name (AOSP's TextToSpeech, Android 9 to 16).
     * So a name that isn't what we gave the app last, or that we wouldn't give
     * it for that language any more, is a pick for certain. The default's own
     * name stays unclear and counts as our echo (#351 L1).
     */
    private fun notePick(uid: Int, name: String) {
        val entry = namedDefault(uid, name)
        if (entry !in namedDefaults) return // no echo to tell it from
        val given = lastGiven[uid]
        if (given != null && given.first == name && defaultFor(given.second, given.third)?.name == name) return
        keepPicked(entry, true)
    }

    private fun keepPicked(entry: String, picked: Boolean) {
        if (if (picked) !pickedDefaults.add(entry) else !pickedDefaults.remove(entry)) return
        runCatching { runBlocking { settings.setPickedDefault(entry, picked) } }
            .onFailure { Log.w(TAG, "couldn't keep the pick $entry", it) }
    }

    /**
     * The language (a tag, "en-US") each [namedDefaults] entry was last given
     * for (#370): Android stamps the named alias's own locale on the app's
     * requests with it (Thorsten's German when he stands in for English), so
     * a request carrying the echo asks for this language instead, and short
     * lines don't follow the stand-in's language ([resolveSpeaker]). Read
     * from [SettingsRepository.namedDefaultAsks] on first use, written back
     * when an app asks for another language.
     */
    private val namedDefaultAsks: MutableMap<String, String> by lazy {
        ConcurrentHashMap<String, String>().apply {
            runCatching { runBlocking { settings.namedDefaultAsks.first() } }.getOrDefault(emptySet())
                .forEach { put(it.substringAfter(' '), it.substringBefore(' ')) }
        }
    }

    /** The calling app's uid; a seam for tests, which call the binder methods directly. */
    internal var callingUid: () -> Int = { android.os.Binder.getCallingUid() }

    /**
     * The alias apps get for [lang] when they ask for a language, by name:
     * its primary, else another listed alias of it (its region first), else
     * one that reads it (a grace user's Siwis alias), else the language's
     * stand-in, the voice that reads it ([SpeakerResolver.standInFor], #370:
     * English with no English voice, [TtsLocales.BASELINE_LANGUAGE]), else
     * another on-device one; never a cloud alias but the language's own
     * primary. Only a listed name: the framework looks it up in
     * [onGetVoices] (#108). Recorded, by name, as the calling app's echo
     * ([namedDefaults]), with the language asked for ([namedDefaultAsks]).
     */
    public override fun onGetDefaultVoiceNameFor(
        lang: String?,
        country: String?,
        variant: String?,
    ): String {
        val listed = defaultFor(lang, country) ?: return ""
        val uid = callingUid()
        val entry = namedDefault(uid, listed.name)
        lastGiven[uid] = Triple(listed.name, lang, country)
        // Android may stamp it on from here, which a pick from before can't be told from.
        keepPicked(entry, false)
        if (namedDefaults.add(entry)) {
            // Written before the client can stamp it into a request.
            runCatching { runBlocking { settings.addNamedDefault(entry) } }
                .onFailure { Log.w(TAG, "couldn't keep the default $entry", it) }
        }
        TtsLocales.toIso2Language(lang)?.let { language ->
            // Only a region code: the tag is stored as "<tag> <entry>", split at its first space.
            val region = TtsLocales.toIso2Region(country)?.takeIf { REGION.matches(it) }
            keepAsked(entry, if (region != null) "$language-$region" else language)
        }
        return listed.name
    }

    /**
     * Record that [entry] was given for [tag] ([namedDefaultAsks]): on disk
     * first, then in memory, one writer at a time, so memory is never ahead
     * of disk (a failed write leaves both as they were).
     */
    private fun keepAsked(entry: String, tag: String) = synchronized(namedDefaultAsks) {
        if (namedDefaultAsks[entry] == tag) return@synchronized
        runCatching { runBlocking { settings.setNamedDefaultAsk(entry, tag) } }
            .onSuccess { namedDefaultAsks[entry] = tag }
            .onFailure { Log.w(TAG, "couldn't keep the language of $entry", it) }
    }

    /**
     * The language (a tag) an app asked for when it was given [name], which
     * its request carries as our echo [entry] (#370 rule d): only while that
     * language still has no voice of its own and [name] is still what we'd
     * tell for it. Otherwise null, and the request's own language counts, as
     * before #370: an app that picked that alias itself (`setVoice`, the same
     * request) reads with it, and an English voice installed since, or
     * another stand-in, doesn't take its short lines. The memory is read
     * when the request is spoken: an app that asks for another language with
     * an utterance still queued gets that one under the new ask (Android's
     * request carries nothing from the time it was queued that we could key on).
     */
    private fun askedBy(entry: String, name: String?, primaries: PrimaryAliases, resolver: SpeakerResolver, onPhone: () -> List<VoiceMeta>): String? {
        val tag = namedDefaultAsks[entry] ?: return null
        val language = tag.substringBefore('-')
        val country = tag.substringAfter('-', "").ifEmpty { null }
        if (resolver.hasOwnVoice(language, country)) return null
        // The request's primaries, resolver and scan of the phone's voices: no second scan (#370 review D).
        return tag.takeIf { defaultFor(language, country, primaries, onPhone, resolver)?.name == name }
    }

    /**
     * [primaries], the voices on the phone ([onPhone], a file scan) and
     * [resolver] are the caller's when it has them; either way the phone is
     * scanned once.
     */
    private fun defaultFor(
        lang: String?,
        country: String?,
        primaries: PrimaryAliases = runBlocking { primaryAliases.of(storedPrimaries()) },
        onPhone: () -> List<VoiceMeta> = lazy(LazyThreadSafetyMode.NONE) { installedVoices() }::value,
        resolver: SpeakerResolver = speakerResolver(primaries, onPhone = onPhone),
    ): AppVoices.Listed? {
        val all = appVoices(primaries, onPhone)
        if (availability(lang, country, all) == TextToSpeech.LANG_NOT_SUPPORTED) return null
        // Never a cloud alias that is no primary: it counts for no language (#325 review H1).
        val listed = all.filter { !it.cloud || it.languages.isNotEmpty() }.ifEmpty { return null }
        val language = TtsLocales.toIso2Language(lang)
        val region = TtsLocales.toIso2Region(country)
        fun named(alias: VoiceAlias?) = alias?.let { a -> listed.firstOrNull { it.alias.id == a.id } }
        fun languageOf(tag: String) = TtsLocales.toIso2Language(tag.substringBefore('-'))
        val own = listed.filter { languageOf(it.tag) == language }
        return named(primaries.byLanguage[language])
            ?: own.firstOrNull { region != null && TtsLocales.toIso2Region(it.tag.substringAfter('-', "")) == region }
            ?: own.firstOrNull()
            ?: listed.firstOrNull { voice -> voice.languages.any { languageOf(it) == language } }
            // English with no voice of its own (the baseline): its stand-in, who then reads it,
            // never a cloud voice (#370; #351 M1, #325 review H1).
            ?: named(resolver.standInFor(language, "")?.second)
            ?: listed.firstOrNull { !it.cloud }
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

    private fun synthesizeText(request: SynthesisRequest, clientCallback: SynthesisCallback) {
        val rawText = request.charSequenceText?.toString().orEmpty()

        // Who speaks: [SpeakerResolver].
        val params = resolveSpeaker(request)
        if (params.nobody) {
            // Nobody may read it (#325): quiet and no error, as for text no
            // voice reads (#295), with its notice when the text has letters;
            // a screen reader hears #327's line instead of the quiet.
            Log.i(TAG, "onSynthesizeText: nobody on the phone may read it chars=${rawText.length}")
            val letters = rawText.any(Char::isLetter)
            if (!letters || !sayLine(request, params.noVoiceLine, clientCallback)) {
                clientCallback.start(NOBODY_SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
                clientCallback.done()
            }
            if (letters) speechNotices(null, voiceInstalled = true, fellBack = null, unread = rawText, unreadLanguage = params.unreadLanguage)
            return
        }
        speak(request, rawText, params, clientCallback)
    }

    /**
     * A screen reader that is on hears a line instead of the request's text
     * ([NoVoiceLine.Line], from [lineOf]: [SynthParams.noVoiceLine] or
     * [SynthParams.unavailableLine]): #327's "TalkBack requested a language
     * with no voice set up" when nothing here reads its text (Max
     * 2026-12-04), #335's "…whose online voice isn't available" when its
     * cloud voice can't be reached (Max 2026-12-05). Never an error: a
     * failure ends as a quiet success ([NeverAnError]). False when the
     * caller is no screen reader that is on, or nobody can say it; then
     * nothing was sent to [clientCallback].
     */
    private fun sayLine(
        request: SynthesisRequest,
        lineOf: (caller: String, label: String) -> SynthParams?,
        clientCallback: SynthesisCallback,
    ): Boolean {
        // Its set-up (accessibility, the line's voice and settings) never turns the quiet into an error.
        val (label, line) = runCatching {
            val caller = resolveCallerPackage(request) ?: return false
            val label = screenReaderLabelOf(caller) ?: return false
            label to lineOf(caller, label)
        }.getOrElse {
            Log.w(TAG, "speaker: a line failed to set up, as before without it", it)
            return false
        }
        if (line == null) {
            Log.i(TAG, "speaker: no line for $label (nobody can say it, or a voice of the language stands in)")
            return false
        }
        val quiet = NeverAnError(clientCallback)
        val key = LineAudio.Key(
            line.voiceId, line.speed, line.effectBlocks, line.sentencePauseMs, line.phonemizationLanguage, line.text!!,
            marked = watermark.isOn(),
        )
        // Said before in this process: its audio again, no render or provider request (review N1).
        lineAudio[key]?.let { audio ->
            Log.i(TAG, "speaker: line for $label → the same line again, from memory")
            audio.replay(quiet)
            return true
        }
        val recorded = LineAudio.Recorder(quiet)
        val whole = try {
            speak(request, line.text, line, recorded, isLine = true)
        } catch (e: Exception) {
            // Its start-up (a Room or DataStore read) failing is no error to the screen reader either (review L1).
            Log.w(TAG, "speaker: a line failed to start, closing it quietly", e)
            quiet.error()
            false
        }
        if (whole && !stopRequested) recorded.audio()?.let { lineAudio[key] = it }
        return true
    }

    /** The lines said in this process, by voice, settings and text (review N1). */
    private val lineAudio = LineAudio.Cache()

    /**
     * [rawText] spoken by [params]'s voice: the request's text, or a line
     * ([isLine]: its notices are the request's, posted by the caller, and the
     * line has no line of its own). True when that voice spoke all of it: no
     * stop, failure or stand-in.
     */
    private fun speak(
        request: SynthesisRequest,
        rawText: String,
        params: SynthParams,
        clientCallback: SynthesisCallback,
        isLine: Boolean = false,
    ): Boolean {
        val voiceId = params.voiceId
        val engineName = engineNameFor(voiceId)
        val activeSampleRate = sampleRateFor(voiceId, engineName)
        // An alias's voice may fail before its first audio (a cloud provider,
        // an on-device engine that won't load: q11), and its stand-in may
        // have another rate: start() waits for the audio (#319).
        val callback = if (params.alias != null) StartAtFirstAudio(clientCallback) else clientCallback

        if (rawText.isBlank()) {
            // Open + close so the system isn't left waiting on us.
            callback.start(activeSampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return false
        }
        // The text this voice gets, before the notices: a stand-in that finds
        // nothing it can read didn't speak for anyone (#295).
        val voiceInstalled = anyVoiceInstalled(voiceId)
        val prepared = if (voiceInstalled) textFor(rawText, engineName, voiceId, params.phonemizationLanguage) else PreparedText("")
        // A screen reader hears #335 B2's line when the text's cloud voice is
        // offline with nobody of its language to stand in, else #327's when
        // nothing here reads the text. The notices stay the text's own.
        val sayLine = !isLine && (
            params.cloudUnreachable && sayLine(request, params.unavailableLine, clientCallback) ||
                prepared.text.isBlank() && prepared.unread != null && sayLine(request, params.noVoiceLine, clientCallback)
            )
        // A speech attempt (#302): the upgrade notice comes back while its
        // intro is due; an alias with no voice gets its own notice, which
        // replaces engine-missing for this request, and one the primary
        // spoke for gets the silent one.
        if (!isLine) {
            val spoken = prepared.text.isNotBlank()
            speechNotices(params.emptyAlias, voiceInstalled, params.fellBack.takeIf { spoken }, prepared.unread, params.foreignLanguage.takeIf { spoken })
        }
        if (sayLine) return false
        val engineMissingMayPost = !isLine && SpeechNotices.engineMissingMayPost(params.emptyAlias, voiceInstalled)
        if (!voiceInstalled) {
            // No voice yet (the APK carries none, #112): the framework's code
            // for "voice data not downloaded", without a start(). error() only
            // records it; done() is what tells the client (AOSP's Playback-
            // and FileSynthesisCallback dispatch onError from done(), and the
            // framework calls done() for us only after a start()).
            Log.i(TAG, "onSynthesizeText: no voice installed")
            if (!isLine) engineMissing(request.language)
            callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            callback.done()
            return false
        }

        // Info, so release builds keep it: the release gate reads which
        // voice and engine spoke the alias it asked for, at what rate (#50,
        // #343). lang is the label the request carries, which says nothing
        // sure about the text (#295). asked (the name the request carries:
        // an alias's, which may hold spaces) is last.
        Log.i(
            TAG,
            "onSynthesizeText: voice=$voiceId " +
                "engine=$engineName speed=${params.speed} effectBlocks=${params.effectBlocks.size} " +
                "chars=${rawText.length} lang=${request.language.orEmpty().ifBlank { "-" }}-${request.country.orEmpty().ifBlank { "-" }} " +
                "asked=${request.voiceName.orEmpty().ifBlank { "-" }}",
        )

        val startResult = callback.start(
            activeSampleRate,
            AudioFormat.ENCODING_PCM_16BIT,
            1, // mono
        )
        if (startResult != TextToSpeech.SUCCESS) {
            Log.w(TAG, "callback.start() returned $startResult — aborting")
            callback.error()
            return false
        }

        audioDelivered = false
        try {
            // Off the raw text: the voice's text has its emoji stripped.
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
                            streamingSynthesis(callback, prepared.text, engineName, params, activeSampleRate, emotion)
                        }
                    } finally {
                        residency.endSynth(engineName)
                    }
                } finally {
                    synthJob = null
                }
            }
            return true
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
            // Before giving up, the alias's stand-in. This is what makes a
            // cloud voice safe to set as the system engine: a dead network
            // otherwise means silence, which for a screen reader is the worst
            // outcome available. No notice when the phone was offline (Max
            // 2026-12-02: the user figures that out). An on-device engine
            // that fails to load gets the same (q11, Max 2026-12-05).
            val instead = speakInstead(request, callback, rawText, params, e, isLine)
            if (instead != null) {
                if (!isLine) speechNotices(null, voiceInstalled, instead.fellBack, instead.unread)
                if (instead.closed) return false
            }
            Log.e(TAG, "Synthesis failed", e)
            // A voice whose engine isn't installed (an alias or a client's saved voice, #269).
            if (engineMissingMayPost && FirstVoice.isPocket(engineName) && !isEngineInstalled(engineName)) {
                engineMissing(missingLanguageFor(voiceId, request))
            }
            callback.error()
        }
        return false
    }

    /** Downloading, unpacking or on disk: the download hint doesn't offer it (#334). */
    private fun fetched(state: InstallState): Boolean =
        state.isInFlight || state == InstallState.Installed || state is InstallState.Outdated

    /** [SpeechNotices.onSpeechAttempt]; a notice is optional, so its failure (a binder call) never costs the speech. */
    private fun speechNotices(
        emptyAlias: VoiceAlias?,
        voiceInstalled: Boolean,
        fellBack: SpeechNotices.FellBack?,
        unread: String? = null,
        foreignLanguage: String? = null,
        unreadLanguage: String? = null,
    ) {
        // On-device voices only: a cloud provider's voices speak only through an alias (#343), and
        // Venice's Kokoro lists Hindi ones, which made Hindi text "a language with a voice" (#354 F2).
        val unreadText = unread?.let {
            SpeechNotices.UnreadText(it, unreadLanguage) {
                installedVoices().filter { v -> v.engine != CloudApiVoiceCatalog.ENGINE }.flatMap(ScreenReaderGrace::languagesOf)
            }
        }
        val foreign = foreignLanguage?.let { language ->
            SpeechNotices.ForeignText(
                language,
                muted = { runCatching { runBlocking { settings.downloadHintMuted.first() } }.getOrNull() },
                fetched = { engine, pack -> fetched(installer.state(engine).value) || pack?.let { fetched(installer.packState(it).value) } == true },
            )
        }
        runCatching { SpeechNotices.onSpeechAttempt(this, emptyAlias, voiceInstalled, fellBack, unreadText, foreign) }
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
            GraceWarning.rulesLanguage(languageRoute, voiceId, rawText, phonemizationLanguage),
        )
        val prepared = preprocessor.prepare(rawText, rules, engineName, voiceId)
        if (prepared.text.isNotBlank() || emptyVoiceOf(voiceId, filesDir) == null) return prepared
        return preprocessor.unfiltered(rawText, rules)
    }

    /**
     * What [speakInstead] left for the notices: the text nobody read, and who
     * spoke for whom. Not [closed]: nobody spoke, and the request still fails.
     */
    private class Instead(val unread: String?, val fellBack: SpeechNotices.FellBack?, val closed: Boolean = true)

    /**
     * The failed voice's utterance spoken by its alias's stand-in
     * ([SynthParams.ifFails]): a cloud voice's, or an on-device engine's
     * that failed to load (q11). Returns what the notices need: closed when
     * it spoke (or could read none of the text: blank), or the client
     * stopped it, by a cancellation or by the sink rejecting audio (#308 L6,
     * #312: a stop is not a failure); not closed when nobody could speak for
     * it (no stand-in, or it failed too), which still gets the failure's
     * notice, "Nothing else could read it." under its title (#354 F3, Max
     * 2026-12-02: "there should be a notification attached to it"; #371's
     * wording), but not offline, nor for an
     * alias whose own "has no voice" notice posted. Null for no alias, or a
     * voice that failed mid-utterance.
     *
     * A screen reader hears #335 B2's line first when neither a voice of the
     * text's language nor a picked fallback reads it
     * ([SynthParams.unavailableLine]), with no stand-in at all too (review
     * F6). Its notice is the cloud failure's, never "is speaking for"
     * (nobody did), rendered or replayed alike (review F5); offline none
     * (Max 2026-12-02). A line's own stand-in says its own line ([SynthParams.text], review F4).
     * The line is a cloud voice's only; an on-device failure goes straight to the stand-in.
     *
     * **Only when the failed voice delivered no audio.** The stand-in can only
     * re-speak the whole utterance: the framework has no notion of "resume
     * from here", and chunk boundaries don't map back to text offsets, so a
     * voice that dropped mid-sentence would have a screen-reader user hear
     * the opening twice.
     *
     * It speaks at its own sample rate: the callback hasn't started yet
     * ([StartAtFirstAudio]).
     */
    private fun speakInstead(
        request: SynthesisRequest,
        callback: SynthesisCallback,
        rawText: String,
        failed: SynthParams,
        cause: Exception,
        isLine: Boolean,
    ): Instead? {
        val alias = failed.alias ?: return null
        if (audioDelivered) {
            Log.w(TAG, "the voice failed mid-utterance — not re-speaking it")
            return null
        }
        val cloud = failed.cloudAlias != null
        val offline = cloud && NetworkState.looksOffline(this, cause)
        val failedVoice = failedVoiceOf(alias)
        if (cloud && !isLine && sayLine(request, failed.unavailableLine, callback)) {
            Log.w(TAG, "synthesis failed (${cause.message}); a line instead of the text")
            return Instead(unread = null, fellBack = SpeechNotices.FellBack(alias, to = null, failedVoice).takeUnless { offline })
        }
        val nobodySpoke = Instead(
            unread = null,
            fellBack = SpeechNotices.FellBack(alias, to = null, failedVoice).takeUnless { offline || failed.emptyAlias != null },
            closed = false,
        )
        val params = failed.ifFails() ?: return nobodySpoke
        val engine = engineNameFor(params.voiceId)
        val rate = sampleRateFor(params.voiceId, engine)
        Log.w(TAG, "synthesis failed (${cause.message}); ${params.voiceId} speaks instead at $rate Hz")
        // Its own engine's rules, not the failed voice's (#306 L7): a cloud
        // voice's English time rule made "9:30 Uhr" "nine thirty Uhr" for a
        // German Pocket stand-in.
        val prepared = textFor(params.text ?: rawText, engine, params.voiceId, params.phonemizationLanguage)
        val closed = try {
            callback.start(rate, AudioFormat.ENCODING_PCM_16BIT, 1)
            val caller = if (ScreenReaderGrace.WARN_ON_ANY_CALLER) null else resolveCallerPackage(request)
            runBlocking {
                val job = coroutineContext[Job]!!
                synthJob = job
                if (stopRequested) job.cancel()
                try {
                    ensureActive()
                    residency.beginSynth(engine)
                    try {
                        // As on the main path: a grace voice's warning reads the job (#442).
                        withContext(SpeechRequest(caller, job)) {
                            streamingSynthesis(callback, prepared.text, engine, params, rate)
                        }
                    } finally {
                        residency.endSynth(engine)
                    }
                } finally {
                    synthJob = null
                }
            }
            true
        } catch (e: CancellationException) {
            // onStop() fired while the stand-in spoke, as on the main path.
            Log.d(TAG, "Stand-in synthesis stopped by client")
            callback.done()
            true
        } catch (e: ChunkRejectedException) {
            // The client stopped or disconnected while the stand-in spoke (or
            // a file sink failed): routine, as on the main path (#312).
            Log.w(TAG, "${e.message} — aborting the stand-in (client stop or sink failure)")
            callback.error()
            true
        } catch (fallbackError: Exception) {
            // Both voices failed — report the original cause, which is the
            // one the user can act on.
            Log.e(TAG, "stand-in voice also failed", fallbackError)
            false
        }
        if (!closed) return nobodySpoke
        // Not one that was stopped, or read nothing, before a sound.
        val spoke = audioDelivered && prepared.text.isNotBlank() && !offline
        return Instead(prepared.unread, params.fellBack.takeIf { spoke })
    }

    /**
     * Collect the engine's chunk flow and hand each chunk to the framework
     * as soon as it exists. First audio reaches the client after the first chunk's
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
     *
     * [emotion], from the request's emoji, shapes each chunk before the speed
     * and effects ([ProsodyApplier.Stream]), so one emoji doesn't hold the
     * whole request back until it is rendered (#120 CORRECT-7).
     */
    private suspend fun streamingSynthesis(
        callback: SynthesisCallback,
        text: String,
        engineName: String,
        params: SynthParams,
        committedRate: Int,
        emotion: Emotion = Emotion.Neutral,
    ) {
        if (text.isBlank()) {
            callback.done()
            return
        }
        // The chain is built lazily on the first chunk (its filter
        // coefficients need the sample rate). Empty chain = pass-through.
        var chain: StreamingEffectChain? = null
        var shaper: ProsodyApplier.Stream? = null
        val plan = applySpeedFallback(engineHandleFor(engineName), params.speed, params.effectBlocks)
        // Where each piece (a sentence or clause: a chunk flagged as a resume
        // point) starts in the audio handed to the client, in samples, for
        // the release gate: a wait at one of these is between pieces, any
        // other is a stall inside one (#54).
        var sent = 0L
        val pieceStarts = StringBuilder()
        // A piece whose first chunk the shaper or chain held back entirely starts with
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
                    // The emotion's resample plays it faster or slower on top.
                    plan.playbackRate * ProsodyApplier.playbackRate(emotion),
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
                    val st = shaper ?: ProsodyApplier.Stream(audio.sampleRate, emotion).also { shaper = it }
                    val shaped = c.process(st.process(audio.pcm))
                    val pieceStart = audio.resumePoint || pieceStartHeld
                    pieceStartHeld = pieceStart && shaped.isEmpty()
                    if (shaped.isNotEmpty()) emit(shaped, pieceStart)
                }
                // The shaper's last sample or two, then the effect tail (e.g. reverb ring-out), as a final chunk.
                chain?.let { c ->
                    val tail = c.process(shaper!!.finish()) + c.flush()
                    if (tail.isNotEmpty()) emit(tail, pieceStartHeld)
                }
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
     * Returned from [resolveSpeaker] so the precedence rule lives in
     * exactly one place.
     */
    internal data class SynthParams(
        val voiceId: String,
        val speed: Float,
        val effectBlocks: List<EffectBlock>,
        /** See [app.marmalade.tts.data.db.VoiceAlias.phonemizationLanguage]. Null = engine default. */
        val phonemizationLanguage: String? = null,
        /** The alias speaking, and who speaks if its voice fails before any audio (asked only then; null: nobody). */
        val alias: VoiceAlias? = null,
        val ifFails: () -> SynthParams? = { null },
        /** See [app.marmalade.tts.data.db.VoiceAlias.sentencePauseMs]. 0 = Natural. */
        val sentencePauseMs: Int = 0,
        /** [SpeakerChoice.empty]: the request speaks it and fails, and the "has no voice" notice names it (#302B). */
        val emptyAlias: VoiceAlias? = null,
        /** A stand-in speaks for an alias with no voice ([SpeakerChoice.standsFor]): the silent notice names both (#302C). */
        val fellBack: SpeechNotices.FellBack? = null,
        /** The language the text is clearly in, which this voice reads without speaking it: the download hint's (#334, [SpeakerResolver.downloadHint]). */
        val foreignLanguage: String? = null,
        /** [Speaker.Nobody]: nobody on the phone may read the text; the other fields are unused but [noVoiceLine] and [unreadLanguage]. */
        val nobody: Boolean = false,
        /** [SpeakerChoice.unreadLanguage]: the language Latin-letter text nobody may read is clearly in, for its notice (#354 F1). */
        val unreadLanguage: String? = null,
        /** What this voice says instead of the request's text: #327's line. */
        val text: String? = null,
        /**
         * #327's line for the screen reader of package `caller` named `label`,
         * asked only when nothing here reads the text: its voice's parameters,
         * with [text]; null: nobody can say it ([SpeakerResolver.noVoiceLine]).
         */
        val noVoiceLine: (caller: String, label: String) -> SynthParams? = { _, _ -> null },
        /** [SpeakerChoice.unreachable]: the cloud voice asked for is offline and nobody of its language stands in (#335 B2). */
        val cloudUnreachable: Boolean = false,
        /**
         * #335 B2's line, "…whose online voice isn't available", for the
         * screen reader `caller` named `label`, asked when the cloud voice
         * can't be reached: offline ([cloudUnreachable]), or its call failed
         * before any audio. Null: a voice of its language stands in, or
         * nobody can say it ([SpeakerResolver.unavailableLine]).
         */
        val unavailableLine: (caller: String, label: String) -> SynthParams? = { _, _ -> null },
    ) {
        /** [alias] when it is a cloud one. */
        val cloudAlias: VoiceAlias? get() = alias?.takeIf(PrimaryAliases::isCloud)
    }

    /**
     * The voice, speed, effect, pause and reading for this request, from
     * [SpeakerResolver.choose]: who speaks is decided there and nowhere else.
     *
     * Runs blocking on the synth-worker thread per the TextToSpeechService
     * contract (the system explicitly calls `onSynthesizeText` off the main
     * thread).
     */
    internal fun resolveSpeaker(request: SynthesisRequest): SynthParams = runBlocking {
        val stored = storedPrimaries()
        val primaries = primaryAliases.of(stored)
        // A file scan, asked at most once per request and only off the common path.
        val onPhone = lazy(LazyThreadSafetyMode.NONE) { installedVoices() }
        val resolver = speakerResolver(primaries, onPhone = onPhone::value)
        val route = routeOf(callerPackages(request), stored.routes)
        val keepOnPhone = route == null && mayBeKeptOnPhone(request.callerUid, stored.routes, primaries)
        // The alias the app picked by name (#343): not one we named as its default, which Android
        // stamps on by itself. Any other name (an old voice id, a renamed alias's) is no name (q10).
        val name = request.voiceName?.takeIf { it.isNotBlank() }
        val echo = name?.let { namedDefault(request.callerUid, it) }?.takeIf { it in namedDefaults }
        val picked = name?.takeIf { echo == null }?.let { primaries.ordered.firstOrNull { alias -> alias.name == it } }
        // Our echo carries its alias's locale, which Android stamped on: the app asked for this one (#370).
        val asked = echo?.let { askedBy(it, name, primaries, resolver, onPhone::value) }
        val asRouted = SpeechAsk(
            text = request.charSequenceText?.toString().orEmpty(),
            // The alias the user routed the app to, else the one it picked: both are the app's own.
            appAlias = route?.let { r -> primaries.ordered.firstOrNull { it.id == r.aliasId } }
                ?: picked?.takeUnless { keepOnPhone && PrimaryAliases.isCloud(it) },
            language = asked?.substringBefore('-') ?: request.language,
            country = if (asked != null) asked.substringAfter('-', "").ifEmpty { null } else request.country,
            onDeviceOnly = keepOnPhone,
        )
        val first = resolver.choose(asRouted)
        // Our echo's routing leads to a cloud voice, but the app picked that on-device alias itself (#465).
        val kept = echo?.takeIf { route == null && it in pickedDefaults && reachesCloud(first) }
            ?.let { primaries.ordered.firstOrNull { alias -> alias.name == name && !PrimaryAliases.isCloud(alias) } }
        val ask = if (kept == null) asRouted else asRouted.copy(appAlias = kept, language = request.language, country = request.country)
        val choice = if (kept == null) first else resolver.choose(ask)
        fun lineParams(said: LineChoice?, which: NoVoiceLine.Line, label: String): SynthParams? = said?.let {
            val params = runBlocking { paramsOf(said.choice, said.ask, primaries, request) }
            // The line is ours, never the user's text; its language and voice only.
            Log.i(TAG, "speaker: $which line for $label (text=${choice.language}) → ${said.choice.language} alias=${(said.choice.speaker as? Speaker.OfAlias)?.alias?.id} voice=${params.voiceId} speed=${params.speed}")
            // A cloud sayer failing: who says it instead, its own line in its language (review F4).
            params.copy(text = said.ask.text, ifFails = { lineParams(said.ifCloudFails(), which, label) })
        }
        // #327's line, asked only when nothing here reads the text, by a screen reader.
        val noVoiceLine = { caller: String, label: String ->
            val line = NoVoiceLine.Line.NO_VOICE
            lineParams(resolver.noVoiceLine(ask, choice.language) { NoVoiceLine.text(this@MarmaladeTtsService, it, caller, label, line) }, line, label)
        }
        // #335 B2's, asked only when the text's cloud voice can't be reached, by a screen reader.
        val cloud = choice.unreachable ?: (choice.speaker as? Speaker.OfAlias)?.alias?.takeIf(PrimaryAliases::isCloud)
        val unavailableLine = { caller: String, label: String ->
            val line = NoVoiceLine.Line.ONLINE_VOICE_UNAVAILABLE
            cloud?.let {
                lineParams(resolver.unavailableLine(it, ask, choice.language) { language -> NoVoiceLine.text(this@MarmaladeTtsService, language, caller, label, line) }, line, label)
            }
        }
        if (choice.speaker == Speaker.Nobody) {
            Log.d(TAG, "speaker: lang=${request.language}${asked?.let { " (asked $it)" }.orEmpty()} text=${choice.language} requested=${request.voiceName} → nobody")
            return@runBlocking SynthParams(
                voiceId = "", speed = 1f, effectBlocks = emptyList(), nobody = true, noVoiceLine = noVoiceLine, unreadLanguage = choice.unreadLanguage,
            )
        }
        // The hint is optional: its failure never costs the speech.
        val foreign = runCatching { resolver.downloadHint(ask, choice) }.onFailure { Log.w(TAG, "download hint failed", it) }.getOrNull()
        val params = paramsOf(choice, ask, primaries, request).copy(foreignLanguage = foreign)
        Log.d(TAG, "speaker: lang=${request.language}${asked?.let { " (asked $it)" }.orEmpty()} text=${choice.language} requested=${request.voiceName} → alias=${(choice.speaker as? Speaker.OfAlias)?.alias?.id} voice=${params.voiceId} speed=${params.speed}${if (choice.unreachable != null) " (its cloud voice is offline)" else ""}")
        params.copy(noVoiceLine = noVoiceLine, cloudUnreachable = choice.unreachable != null, unavailableLine = unavailableLine)
    }

    /** Whether [choice] is a cloud voice, or the stand-in for one that is offline. */
    private fun reachesCloud(choice: SpeakerChoice): Boolean =
        choice.unreachable != null || (choice.speaker as? Speaker.OfAlias)?.alias?.let(PrimaryAliases::isCloud) == true

    /**
     * [choice]'s synthesis parameters for [ask], with the stand-in for its
     * alias's voice failing before any audio ([SpeakerResolver.standIn],
     * asked only then): a cloud provider's error, or an on-device engine
     * that won't load (q11, Max 2026-12-05: "in accordance with the other
     * rules"), never on the engine that failed.
     */
    private suspend fun paramsOf(
        choice: SpeakerChoice,
        ask: SpeechAsk,
        primaries: PrimaryAliases,
        request: SynthesisRequest,
    ): SynthParams {
        val params = paramsFor(choice.speaker, choice.language, request)
        val alias = (choice.speaker as? Speaker.OfAlias)?.alias
        return params.copy(
            emptyAlias = choice.empty,
            fellBack = choice.standsFor?.let { SpeechNotices.FellBack(it, nameOf(choice.speaker)) },
            alias = alias,
            ifFails = {
                alias?.let { speakerResolver(primaries, failed = engineNameFor(params.voiceId)).standIn(it, ask, choice.language) }?.let { speaker ->
                    runBlocking { paramsFor(speaker, choice.language, request) }
                        .copy(fellBack = SpeechNotices.FellBack(alias, nameOf(speaker), failedVoiceOf(alias)))
                }
            },
        )
    }

    /**
     * The voice whose engine [onLoadLanguage] warms for [lang]: who speaks a
     * request in it ([SpeakerResolver.choose], no text yet), so a language
     * with no voice warms its stand-in (#370), not its voiceless alias. Null
     * when nobody would speak, or the alias asked has no voice and nobody
     * stands in.
     */
    internal suspend fun warmUpVoiceFor(lang: String?, country: String?): String? {
        val primaries = primaryAliases.of(storedPrimaries())
        val choice = speakerResolver(primaries).choose(SpeechAsk(text = "", language = lang, country = country))
        return when (val speaker = choice.speaker) {
            is Speaker.OfAlias -> speaker.alias.voiceId.takeIf { choice.empty == null }?.let(::liveVoiceName)
            is Speaker.OfVoice -> speaker.voiceId
            Speaker.Nobody -> null
        }
    }

    @Volatile
    private var following: Job? = null

    /** The providers with a key, kept like [primariesSnapshot] ([appVoices]); null before the first emission. */
    @Volatile
    private var cloudKeysSnapshot: Set<String>? = null

    /** Keep [cloudKeysSnapshot] current while the service lives; a failure drops it. */
    internal fun followCloudKeys(): Job = serviceScope.launch {
        settings.cloudApiKeys
            .catch { Log.w(TAG, "following the cloud keys failed", it) }
            .onCompletion { cloudKeysSnapshot = null }
            .collect { cloudKeysSnapshot = keysWithValues(it) }
    }

    /** Keep [primariesSnapshot] current while the service lives; a failure drops it, so nothing old is kept. */
    internal fun followPrimaries(): Job = serviceScope.launch {
        primaryAliases.stored
            .distinctUntilChanged() // any settings write re-emits (#404), and the lines below would go
            .catch { Log.w(TAG, "following the primaries failed, reading them per request", it) }
            .onCompletion { primariesSnapshot = null }
            .collect {
                primariesSnapshot = it
                lineAudio.clear() // an alias's voice or settings changed (re-check F4)
            }
    }.also { following = it }

    /**
     * The snapshot, else one read. Off the main thread the read waits (a few
     * seconds at most) for start-up to give each downloaded engine its alias
     * (#357), so a screen reader binding right after an update sees them; on
     * it (`onLoadLanguage` from `onCreate`) it doesn't ([PrimaryAliasRepository.stored]).
     */
    private suspend fun storedPrimaries(): StoredPrimaries {
        primariesSnapshot?.let { return it }
        if (following?.isActive == false) followPrimaries() // it failed: try again
        return primaryAliases.stored.first()
    }

    /**
     * For one request: each answer about a voice stats files, so it is asked
     * once. [failed]: an engine that just failed this request, whose voices
     * count as not working, so its stand-in is on another engine (q11).
     */
    private fun speakerResolver(
        primaries: PrimaryAliases,
        failed: String? = null,
        onPhone: () -> List<VoiceMeta> = lazy(LazyThreadSafetyMode.NONE) { installedVoices() }::value,
    ): SpeakerResolver {
        val languages = HashMap<String, String?>()
        val working = HashMap<String, Boolean>()
        val live = HashMap<String, String>()
        fun liveOf(voiceId: String) = live.getOrPut(voiceId) { liveVoiceName(voiceId) }
        return SpeakerResolver(
            primaries = primaries,
            languageOf = { languages.getOrPut(it.id) { primaryAliases.languageOf(it) } },
            works = { working.getOrPut(it) { liveOf(it).substringBefore(':') != failed && emptyVoiceOf(it, filesDir) == null } },
            live = ::liveOf,
            installed = onPhone,
            route = languageRoute,
            offline = { NetworkState.none(this) },
            // As AppVoices lists an on-device alias: its live voice is on the phone for system TTS.
            listed = { id -> onPhone().any { it.id == id && it.engine != CloudApiVoiceCatalog.ENGINE } },
        )
    }

    /** Which kind of voice failed when [alias]'s did, for its notice's title (#371). */
    private fun failedVoiceOf(alias: VoiceAlias): SpeechNotices.FailedVoice =
        if (PrimaryAliases.isCloud(alias)) SpeechNotices.FailedVoice.CLOUD else SpeechNotices.FailedVoice.ON_DEVICE

    private fun nameOf(speaker: Speaker): String = when (speaker) {
        is Speaker.OfAlias -> speaker.alias.name
        is Speaker.OfVoice -> speaker.name
        Speaker.Nobody -> ""
    }

    /** [speaker]'s synthesis parameters for text in [language], scaled to the client's rate. */
    private suspend fun paramsFor(speaker: Speaker, language: String, request: SynthesisRequest): SynthParams {
        val alias = when (speaker) {
            is Speaker.OfAlias -> speaker.alias
            is Speaker.OfVoice -> speaker.like
            Speaker.Nobody -> error("nobody speaks: resolveSpeaker answers it")
        }
        // An alias still on a retired voice (start-up's migration hasn't run yet) speaks its replacement.
        val voiceId = if (speaker is Speaker.OfVoice) speaker.voiceId else liveVoiceName(alias!!.voiceId)
        val engine = engineNameFor(voiceId)
        val reading = when {
            speaker is Speaker.OfVoice && speaker.anyLanguage -> LangDetector.AUTO
            speaker is Speaker.OfAlias -> speaker.alias.readingLanguage
            else -> null
        }
        return applyClientRate(
            request,
            SynthParams(
                voiceId = voiceId,
                speed = alias?.speed ?: 1.0f,
                effectBlocks = alias?.let { effectResolver.blocksFor(it.effectId) }.orEmpty(),
                // Only the grace period's Kitten reads other languages (#306 L10); null everywhere else.
                // A cloud voice phonemizes nothing: its text's language, for its text rules (review B M9).
                phonemizationLanguage = when {
                    engine == CloudApiVoiceCatalog.ENGINE -> language
                    UtteranceLanguage.isAuto(reading) -> UtteranceLanguage.espeakFor(engine, voiceId, language)
                    else -> reading
                },
                sentencePauseMs = alias?.sentencePauseMs ?: 0,
            ),
        )
    }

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
     * The voices system TTS may speak with — see [advertisableVoices], which
     * [CheckVoiceDataActivity] shares so the two surfaces agree. Apps see
     * only the aliases on them ([appVoices]).
     *
     * Negotiation callbacks can arrive on a binder thread before the
     * onCreate collector has filled [voiceSnapshot], so an empty snapshot
     * falls back to one blocking DAO read. The filter itself stats each
     * engine's files and scans the VITS packs (a few ms), so the synthesis
     * path calls this only off its common case ([SpeakerResolver]: a
     * language with no alias, an alias that needs a stand-in) and the "any
     * voice installed?" check when the voice about to speak can't
     * ([anyVoiceInstalled]).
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
     * The package that sent [request], or null when Android doesn't say or
     * it could be one of several ([callerPackages]).
     */
    private fun resolveCallerPackage(request: SynthesisRequest): String? = callerPackages(request).singleOrNull()

    /**
     * The packages [request] can come from: one, or several that share a user
     * id (`sharedUserId`), since a request carries only the uid. Android
     * names all of them once it lets us see one (the manifest's `<queries>`:
     * apps with a launcher icon), so an app alone in this list is alone
     * (checked with a companion without an icon, Android 14). None for a uid
     * below the app range (Settings' `android.uid.system`): system packages
     * of all kinds share those.
     *
     * Wrapped in a try/catch because PackageManager can throw on hostile
     * input; we degrade gracefully rather than crashing the synth worker.
     */
    private fun callerPackages(request: SynthesisRequest): List<String> {
        val uid = request.callerUid
        return if (uid % UIDS_PER_USER < Process.FIRST_APPLICATION_UID) emptyList() else packagesOf(uid)
    }

    /** Every package Android names for [uid]. */
    private fun packagesOf(uid: Int): List<String> =
        try {
            packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "getPackagesForUid failed for uid=$uid", t)
            emptyList()
        }

    /**
     * Whether a request of [uid], which has no route of its own ([routeOf]),
     * can come from an app the user routed to an on-device alias: one of
     * several behind a shared id, or behind a system one. Which app asks
     * can't be told, so its text stays on the phone (#472).
     */
    private fun mayBeKeptOnPhone(uid: Int, routes: List<AppAliasMapping>, primaries: PrimaryAliases): Boolean {
        if (routes.isEmpty()) return false
        val packages = packagesOf(uid)
        return routes.any { route ->
            route.packageName in packages && primaries.ordered.any { it.id == route.aliasId && !PrimaryAliases.isCloud(it) }
        }
    }

    /**
     * The route of the app among [callers] that is asking. With several, only
     * where all of them are routed to the same alias: whichever asks, the user
     * chose that voice for it (#442). Otherwise null: the primary speaks, but
     * see [mayBeKeptOnPhone].
     */
    private fun routeOf(callers: List<String>, routes: List<AppAliasMapping>): AppAliasMapping? {
        val theirs = callers.map { caller -> routes.firstOrNull { it.packageName == caller } }
        return theirs.firstOrNull()?.takeIf { first -> theirs.all { it?.aliasId == first.aliasId } }
    }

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
     * A cache miss reads the row (one defensive runBlocking): the cache fills
     * asynchronously from onCreate, and the alias paths hand back a voice id
     * without touching it, so a cold process's first utterance used to miss
     * here. For VITS that meant the engine constant — the last-loaded pack's
     * rate, 16 kHz before any has loaded — under a 22.05 kHz pack. The
     * per-engine constant is left for a voice with no catalog row at all.
     */
    private fun sampleRateFor(voiceId: String, engineName: String): Int {
        sampleRateCache[voiceId]?.let { return it }
        val row = runBlocking { voiceDao.findById(voiceId) } ?: return engineDefaultSampleRate(engineName)
        sampleRateCache[row.id] = row.sampleRate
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
     * The chunk flow of the engine identified by [engineName], for
     * [streamingSynthesis] to collect, timed and metered. An unknown name is
     * English Pocket, as in [engineNameFor]; voice negotiation has already
     * filtered out engines we don't know about.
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
        val engine = engineHandleFor(engineName)
        val meter = RenderMeter()
        val stream = engine
            .synthesizeStream(text, voiceId, speed, phonemizationLanguage, playbackRate, sentencePauseMs)
            .flowOn(meter)
        var startedAt = 0L
        var recorded = false
        var warm = false
        return stream
            .onStart {
                startedAt = SystemClock.elapsedRealtime()
                warm = engine.isLoaded(voiceId)
            }
            .onEach {
                if (!recorded) {
                    recorded = true
                    recordLatency(engineName, voiceId, text, SystemClock.elapsedRealtime() - startedAt)
                }
            }
            // A stopped request too: every piece the meter counts was rendered to its end.
            .onCompletion { if (warm) meter.rtf()?.let { recordRtf(engineName, it) } }
    }

    /**
     * File a request's measured render speed (#404), so the next request's
     * chunk mode knows how fast this phone really renders (its ABI, its
     * load), not only what its CPU promises. Fire-and-forget: the request that
     * measured it keeps the mode it started with. Warm requests only: the
     * first render after a load is slower. The average starts from what the
     * requests until now decided on, so one bad first reading can't set it.
     */
    private fun recordRtf(engineName: String, rtf: Double) {
        serviceScope.launch {
            val inUse = runCatching {
                settings.recordSystemTtsRtf(engineName, rtf, seed = RenderPace.estimate(settings, engineName)?.rtf)
            }.getOrNull()
            fun f(x: Double?) = x?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-"
            Log.d(TAG, "measured rtf=${f(rtf)} in use=${f(inUse)} engine=$engineName")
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

        /** A uid is its Android user's number times this, plus the app's id (`UserHandle.PER_USER_RANGE`). */
        private const val UIDS_PER_USER = 100_000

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
         * A retired voice ([allRetirements]) is never in it, whatever Room
         * holds (#180): the first start after an upgrade can see voices
         * before start-up's `migrateRetiredVoices` has deleted their rows. A
         * screen-reader user's kept Kitten or Kokoro voice (#266) is not
         * retired for them ([isRetired] = [isRetiredOnDisk]), so their alias
         * on it stays listed. Nor is a hidden language's voice in it
         * ([HiddenLanguages], #264), even with its download on disk.
         *
         * Cloud voices come last (#117), after every on-device voice: the DAO
         * orders by engine id, and "cloud-api-v1" sorts first.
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
         * The English voice of [advertised] that speaks when nobody else can
         * ([SpeakerResolver]'s row 6 with no alias at all): [primaryVoiceId]
         * when listed, else Pocket's English default (#171), else the
         * installed English voice [localeDefaultVoice] picks for [country];
         * null when no English voice is installed.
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
         * [SpeakerResolver]'s last stand-in (row d, #302G): a screen-reader grace user's kept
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
         * [SpeakerResolver]'s row 4 and stand-in row c (#302E): the default voice for [language] of an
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

        /** The rate a request nobody reads ([Speaker.Nobody]) declares: no audio follows. */
        private const val NOBODY_SAMPLE_RATE = 24_000

        /** What [onGetLanguage] reports until a language is loaded. */
        private val DEFAULT_LANGUAGE = arrayOf("eng", "USA", "")

        /** A region as [TtsLocales.toIso2Region] gives a valid one: two letters, or a UN M.49 number. */
        private val REGION = Regex("[A-Z]{2}|[0-9]{3}")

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
