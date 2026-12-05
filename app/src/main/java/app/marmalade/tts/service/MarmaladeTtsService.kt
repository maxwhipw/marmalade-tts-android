package app.marmalade.tts.service

import android.os.SystemClock
import android.media.AudioFormat
import android.os.Looper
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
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
//   Voice negotiation (onLoadVoice / onGetVoices) lists and loads only
//   voices that can speak here (#294: not one whose engine or pack isn't
//   downloaded, nor a hidden language's).
//
//   Language negotiation (onIsLanguageAvailable / onGetDefaultVoiceNameFor)
//   answers from the languages of the *installed* voices (the Pocket
//   languages, VITS packs) and the cloud primaries' languages: English once
//   any voice is installed, LANG_MISSING_DATA before that.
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
 *    an installed voice speaks (English once any voice is installed).
 * 3. `onLoadVoice` accepts a voice that can speak here, and `onGetVoices`
 *    lists those (#294).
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
    // never block. A single defensive runBlocking fallback remains in
    // isKnownVoice for voices that arrive after the service started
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
            voiceDao.getAll().collect { voices ->
                // Rebuild rather than incrementally update — the catalog is
                // tiny (≤ 20 entries) and a full replace keeps removals
                // honest if a future revision deletes voices.
                voiceEngineCache.clear()
                lineAudio.clear() // an install may have changed a line's voice (re-check F4)
                for (v in voices) {
                    voiceEngineCache[v.id] = VoiceRouting(v.engine, v.sampleRate)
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
    ): Int = availability(lang, country).also {
        // A client asking for a language no installed voice speaks (#267, #269):
        // setLanguage asks this (through onGetDefaultVoiceNameFor) and never
        // loads such a language. A plain isLanguageAvailable probe lands here too.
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
        // Not onIsLanguageAvailable: Android calls this from super.onCreate()
        // with the phone's TTS language, before any app asked for anything,
        // so a missing language here posts no engine-missing notice (review M1).
        val result = availability(lang, country)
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
                // A cloud primary's language no on-device voice speaks (#328).
                ?: TtsLocales.toIso2Language(lang)?.takeIf { l -> cloudLanguageVoices().any { it.languageCode == l } }
                    ?.let(TtsLocales::iso3TripleFor)
                ?: DEFAULT_LANGUAGE
            warmUpEngine(lang, country)
        }
        return result
    }

    /**
     * [TtsLocales.availability] of the installed voices' languages; a language
     * they don't speak is available when a cloud alias is its primary
     * ([cloudLanguageVoices], #328): only that language, never English by
     * itself (review L2).
     */
    private fun availability(lang: String?, country: String?): Int {
        val result = TtsLocales.availability(lang, country, installedVoices().flatMap(ScreenReaderGrace::languagesOf))
        if (result != TextToSpeech.LANG_NOT_SUPPORTED && result != TextToSpeech.LANG_MISSING_DATA) return result
        val language = TtsLocales.toIso2Language(lang) ?: return result
        return if (cloudLanguageVoices().any { it.languageCode == language }) TextToSpeech.LANG_AVAILABLE else result
    }

    /**
     * A voice for each language a cloud alias is primary for whose own voice
     * is listed under another language (#328, Max 2026-12-04: a cloud provider
     * the user set up "should be factored into the mix"): OpenAI's voices are
     * all en-US. Named [CloudLanguageVoices.name] and listed in that
     * language, so [onGetVoices] offers it, [onGetDefaultVoiceNameFor] names it
     * and Android stamps a client's requests with the language it asked for
     * (review M1). Only aliases whose provider has a key (review L2). Not every
     * language a provider could speak: with no alias of it, nothing reads that
     * text (#325), and whether it counts is asked of Max.
     *
     * From the service's snapshots of the primaries and the keys. Before
     * they arrive (Android calls [onLoadLanguage] from `onCreate`), one read
     * of the primaries, so a cloud-only phone language isn't answered "not
     * supported" with an install notice (re-check F1). The keys are read then
     * only off the main thread, where the Keystore may be waited on; on it,
     * any key stored counts (review L3). A failed read is none.
     */
    private fun cloudLanguageVoices(): List<VoiceMeta> = runCatching {
        val stored = primariesSnapshot ?: runBlocking { storedPrimaries() }
        val keyed: (String) -> Boolean = cloudKeysSnapshot?.let { keys -> { it in keys } }
            ?: if (Looper.myLooper() == Looper.getMainLooper()) {
                settings.anyCloudApiKeyStored().let { any -> { any } }
            } else {
                keysWithValues(runBlocking { settings.cloudApiKeysNow() }).let { keys -> { it in keys } }
            }
        CloudLanguageVoices.of(runBlocking { primaryAliases.of(stored) }, keyed, installedVoices())
    }.getOrElse {
        // While the primaries can't be read (a failing update, REPO-MAP), no cloud language counts.
        Log.w(TAG, "couldn't read the cloud primaries' languages", it)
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
                val primaries = primaryAliases.of(storedPrimaries())
                val routedVoiceId = primaries.main?.voiceId?.let(::liveVoiceName) ?: settings.defaultVoiceId.first()
                // The language's primary, else the voice it defaults to.
                val voiceId = primaries.byLanguage[TtsLocales.toIso2Language(lang)]
                    ?.takeIf { emptyVoiceOf(it.voiceId, filesDir) == null }?.voiceId?.let(::liveVoiceName)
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
        (installedVoices() + cloudLanguageVoices()).map { meta ->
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
        // A cloud primary's voice for its language (#328): while it is listed.
        if (CloudLanguageVoices.isOne(voiceName)) {
            return if (cloudLanguageVoices().any { it.id == voiceName }) TextToSpeech.SUCCESS else TextToSpeech.ERROR
        }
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

    /**
     * The cloud voices [onGetDefaultVoiceNameFor] has ever named: a request
     * carrying one is an echo, never an app's pick (#325 review M1,
     * [SpeakerResolver]'s row 2). Read from [SettingsRepository.cloudDefaultVoices]
     * on first use and written back as it grows, so it outlives the process
     * (review N1): a client may keep the name across our process's death.
     */
    private val cloudDefaults: MutableSet<String> by lazy {
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
            addAll(runCatching { runBlocking { settings.cloudDefaultVoices.first() } }.getOrDefault(emptySet()))
        }
    }

    public override fun onGetDefaultVoiceNameFor(
        lang: String?,
        country: String?,
        variant: String?,
    ): String = defaultVoiceNameFor(lang, country, variant).also { name ->
        // A cloud primary's language voice needs no record: a request naming one is never a pick (resolveSpeaker).
        if (name.startsWith(CloudApiVoiceCatalog.ENGINE + ":") && !CloudLanguageVoices.isOne(name) && cloudDefaults.add(name)) {
            // Written before the client can stamp it into a request.
            runCatching { runBlocking { settings.addCloudDefaultVoice(name) } }
                .onFailure { Log.w(TAG, "couldn't keep the cloud default $name", it) }
        }
    }

    private fun defaultVoiceNameFor(lang: String?, country: String?, variant: String?): String {
        if (onIsLanguageAvailable(lang, country, variant) == TextToSpeech.LANG_NOT_SUPPORTED) {
            return ""
        }
        // The language's primary (#319). Android stamps this answer into every
        // request of a client that calls setLanguage, and takes the request's
        // language from the voice it names: so a cloud primary listed under
        // another language (OpenAI's voices are all en-US) isn't named; the
        // language's on-device default is, and SpeakerResolver reads it as an echo. Only
        // a voice onGetVoices lists: the framework looks the name up there.
        val primaries = runBlocking { primaryAliases.of(storedPrimaries()) }
        val language = TtsLocales.toIso2Language(lang)
        val listed = installedVoices()
        fun named(alias: VoiceAlias?) = alias?.takeIf { emptyVoiceOf(it.voiceId, filesDir) == null }
            ?.let { liveVoiceName(it.voiceId) }?.takeIf { voice -> listed.any { it.id == voice } }
        val primary = primaries.byLanguage[language]
        val listedAs = primary?.let { named(it) }?.let { voice -> listed.first { it.id == voice }.languageCode.substringBefore('-') }
        val listedRight = primary != null && (!PrimaryAliases.isCloud(primary) || TtsLocales.toIso2Language(listedAs) == language)
        if (primary != null && primaryAliases.languageOf(primary) == language && listedRight) {
            named(primary)?.let { return it }
        }
        // A cloud primary listed under another language: its voice for this one,
        // so the client's requests keep the language it asked for (#328 review M1).
        if (primary != null && PrimaryAliases.isCloud(primary) && !listedRight) {
            cloudLanguageVoices().firstOrNull { it.languageCode == language && CloudLanguageVoices.parse(it.id)?.first == primary.voiceId }
                ?.let { return it.id }
        }
        // Never a cloud voice but the language's primary's (#325 review H1):
        // Android stamps the answer into the client's requests, and a cloud
        // voice that is no primary must never be how its text reaches a provider.
        val primaryVoice = primary?.let(::named)
        val offered = listed.filter { it.engine != CloudApiVoiceCatalog.ENGINE || it.id == primaryVoice }
        if (language != TtsLocales.BASELINE_LANGUAGE) {
            // A Pocket user keeps their voice when the language's Pocket answers (#68).
            localeDefaultVoice(lang, country, offered, TtsLocales.pocketVoiceKeyOf(primaries.main?.voiceId))?.let { return it.id }
        }
        // English: a voice of its own, else the main alias's, so English stays
        // available with no English voice installed; a cloud main alias only
        // as the language's own primary.
        val main = primaries.main?.takeIf { !PrimaryAliases.isCloud(it) || it.id == primary?.id }
        return englishDefaultVoiceId(primaryVoice, country, offered) ?: named(main)
            // Before naming nothing (setLanguage would then fail), the phone
            // language's primary, a cloud one too (review N2): its name is an
            // echo ([cloudDefaults]), so rows 3 to 6 still decide who speaks.
            ?: named(primaries.byLanguage[primaries.home])
            ?: ""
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
            if (letters) speechNotices(null, voiceInstalled = true, fellBack = null, unread = rawText)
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
        // A cloud voice may fail before its first audio, and its fallback may
        // have another rate: start() waits for the audio (#319).
        val callback = if (params.cloudAlias != null) StartAtFirstAudio(clientCallback) else clientCallback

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
            return false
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
            // Before giving up, a cloud alias's stand-in. This is what makes a
            // cloud voice safe to set as the system engine: a dead network
            // otherwise means silence, which for a screen reader is the worst
            // outcome available. No notice when the phone was offline (Max
            // 2026-12-02: the user figures that out).
            val instead = speakInstead(request, callback, rawText, params, e, isLine)
            if (instead != null) {
                if (!isLine) speechNotices(null, voiceInstalled, instead.fellBack, instead.unread)
                return false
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
    ) {
        val unreadText = unread?.let { SpeechNotices.UnreadText(it) { installedVoices().flatMap(ScreenReaderGrace::languagesOf) } }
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

    /** What [speakInstead] closed the request with, for its notices: the text nobody read, and who spoke for whom. */
    private class Instead(val unread: String?, val fellBack: SpeechNotices.FellBack?)

    /**
     * The failed cloud voice's utterance spoken by its stand-in
     * ([SynthParams.ifCloudFails]). Returns what the notices need when the
     * callback is closed, else null: it spoke (or could read none of the
     * text: blank), or the client stopped it, by a cancellation or by the
     * sink rejecting audio (#308 L6, #312: a stop is not a failure).
     *
     * A screen reader hears #335 B2's line first when neither a voice of the
     * text's language nor a picked fallback reads it
     * ([SynthParams.unavailableLine]), with no stand-in at all too (review
     * F6). Its notice is the cloud failure's, never "is speaking for"
     * (nobody did), rendered or replayed alike (review F5); offline none
     * (Max 2026-12-02). A line's own stand-in says its own line ([SynthParams.text], review F4).
     *
     * **Only when the cloud voice delivered no audio.** The stand-in can only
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
        val cloud = failed.cloudAlias ?: return null
        if (audioDelivered) {
            Log.w(TAG, "cloud voice failed mid-utterance — not re-speaking it")
            return null
        }
        val offline = NetworkState.looksOffline(this, cause)
        if (!isLine && sayLine(request, failed.unavailableLine, callback)) {
            Log.w(TAG, "synthesis failed (${cause.message}); a line instead of the text")
            return Instead(unread = null, fellBack = SpeechNotices.FellBack(cloud, to = null, cloudFailed = true).takeUnless { offline })
        }
        val params = failed.ifCloudFails() ?: return null
        val engine = engineNameFor(params.voiceId)
        val rate = sampleRateFor(params.voiceId, engine)
        Log.w(TAG, "synthesis failed (${cause.message}); ${params.voiceId} speaks instead at $rate Hz")
        // Its own engine's rules, not the failed voice's (#306 L7): a cloud
        // voice's English time rule made "9:30 Uhr" "nine thirty Uhr" for a
        // German Pocket stand-in.
        val prepared = textFor(params.text ?: rawText, engine, params.voiceId, params.phonemizationLanguage)
        val closed = try {
            callback.start(rate, AudioFormat.ENCODING_PCM_16BIT, 1)
            runBlocking {
                synthJob = coroutineContext[Job]
                if (stopRequested) coroutineContext[Job]!!.cancel()
                try {
                    ensureActive()
                    residency.beginSynth(engine)
                    try {
                        streamingSynthesis(callback, prepared.text, engine, params, rate)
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
        if (!closed) return null
        // Not one that was stopped, or read nothing, before a sound.
        val spoke = audioDelivered && prepared.text.isNotBlank() && !offline
        return Instead(prepared.unread, params.fellBack.takeIf { spoke })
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
     * Returned from [resolveSpeaker] so the precedence rule lives in
     * exactly one place.
     */
    internal data class SynthParams(
        val voiceId: String,
        val speed: Float,
        val effectBlocks: List<EffectBlock>,
        /** See [app.marmalade.tts.data.db.VoiceAlias.phonemizationLanguage]. Null = engine default. */
        val phonemizationLanguage: String? = null,
        /** The cloud alias speaking, and who speaks if it fails before any audio (asked only then; null: nobody). */
        val cloudAlias: VoiceAlias? = null,
        val ifCloudFails: () -> SynthParams? = { null },
        /** See [app.marmalade.tts.data.db.VoiceAlias.sentencePauseMs]. 0 = Natural. */
        val sentencePauseMs: Int = 0,
        /** [SpeakerChoice.empty]: the request speaks it and fails, and the "has no voice" notice names it (#302B). */
        val emptyAlias: VoiceAlias? = null,
        /** A stand-in speaks for an alias with no voice ([SpeakerChoice.standsFor]): the silent notice names both (#302C). */
        val fellBack: SpeechNotices.FellBack? = null,
        /** The language the text is clearly in, which this voice reads without speaking it: the download hint's (#334, [SpeakerResolver.downloadHint]). */
        val foreignLanguage: String? = null,
        /** [Speaker.Nobody]: nobody on the phone may read the text; the other fields are unused but [noVoiceLine]. */
        val nobody: Boolean = false,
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
    )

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
        val resolver = speakerResolver(primaries)
        val route = resolveCallerPackage(request)?.let { caller -> stored.routes.firstOrNull { it.packageName == caller } }
        val ask = SpeechAsk(
            text = request.charSequenceText?.toString().orEmpty(),
            appAlias = route?.let { r -> primaries.ordered.firstOrNull { it.id == r.aliasId } },
            // A cloud primary's language voice (#328) is our default for its language, never a pick:
            // the request's language, which Android took from it, decides.
            voiceName = request.voiceName?.takeIf { it.isNotBlank() && !CloudLanguageVoices.isOne(it) }
                ?.let(::liveVoiceName)?.takeIf { isKnownVoice(it) },
            language = request.language,
            country = request.country,
        )
        val choice = resolver.choose(ask)
        fun lineParams(said: LineChoice?, which: NoVoiceLine.Line, label: String): SynthParams? = said?.let {
            val params = runBlocking { paramsOf(said.choice, said.ask, resolver, request) }
            // The line is ours, never the user's text; its language and voice only.
            Log.i(TAG, "speaker: $which line for $label (text=${choice.language}) → ${said.choice.language} alias=${(said.choice.speaker as? Speaker.OfAlias)?.alias?.id} voice=${params.voiceId} speed=${params.speed}")
            // A cloud sayer failing: who says it instead, its own line in its language (review F4).
            params.copy(text = said.ask.text, ifCloudFails = { lineParams(said.ifCloudFails(), which, label) })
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
            Log.d(TAG, "speaker: lang=${request.language} text=${choice.language} requested=${request.voiceName} → nobody")
            return@runBlocking SynthParams(voiceId = "", speed = 1f, effectBlocks = emptyList(), nobody = true, noVoiceLine = noVoiceLine)
        }
        // The hint is optional: its failure never costs the speech.
        val foreign = runCatching { resolver.downloadHint(ask, choice) }.onFailure { Log.w(TAG, "download hint failed", it) }.getOrNull()
        val params = paramsOf(choice, ask, resolver, request).copy(foreignLanguage = foreign)
        Log.d(TAG, "speaker: lang=${request.language} text=${choice.language} requested=${request.voiceName} → alias=${(choice.speaker as? Speaker.OfAlias)?.alias?.id} voice=${params.voiceId} speed=${params.speed}${if (choice.unreachable != null) " (its cloud voice is offline)" else ""}")
        params.copy(noVoiceLine = noVoiceLine, cloudUnreachable = choice.unreachable != null, unavailableLine = unavailableLine)
    }

    /** [choice]'s synthesis parameters for [ask], with its stand-in for a failing cloud voice ([standIn]). */
    private suspend fun paramsOf(
        choice: SpeakerChoice,
        ask: SpeechAsk,
        resolver: SpeakerResolver,
        request: SynthesisRequest,
    ): SynthParams {
        val params = paramsFor(choice.speaker, choice.language, request)
        val alias = (choice.speaker as? Speaker.OfAlias)?.alias
        return params.copy(
            emptyAlias = choice.empty,
            fellBack = choice.standsFor?.let { SpeechNotices.FellBack(it, nameOf(choice.speaker)) },
            cloudAlias = alias?.takeIf(PrimaryAliases::isCloud),
            ifCloudFails = {
                alias?.takeIf(PrimaryAliases::isCloud)?.let { resolver.standIn(it, ask, choice.language) }?.let { speaker ->
                    runBlocking { paramsFor(speaker, choice.language, request) }
                        .copy(fellBack = SpeechNotices.FellBack(alias, nameOf(speaker), cloudFailed = true))
                }
            },
        )
    }

    @Volatile
    private var following: Job? = null

    /** The providers with a key, kept like [primariesSnapshot] ([cloudLanguageVoices]); null before the first emission. */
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
            .catch { Log.w(TAG, "following the primaries failed, reading them per request", it) }
            .onCompletion { primariesSnapshot = null }
            .collect {
                primariesSnapshot = it
                lineAudio.clear() // an alias's voice or settings changed (re-check F4)
            }
    }.also { following = it }

    private suspend fun storedPrimaries(): StoredPrimaries {
        primariesSnapshot?.let { return it }
        if (following?.isActive == false) followPrimaries() // it failed: try again
        return primaryAliases.stored.first()
    }

    /** For one request: each answer about a voice stats files, so it is asked once. */
    private fun speakerResolver(primaries: PrimaryAliases): SpeakerResolver {
        val languages = HashMap<String, String?>()
        val working = HashMap<String, Boolean>()
        val live = HashMap<String, String>()
        return SpeakerResolver(
            primaries = primaries,
            languageOf = { languages.getOrPut(it.id) { primaryAliases.languageOf(it) } },
            works = { working.getOrPut(it) { emptyVoiceOf(it, filesDir) == null } },
            live = { live.getOrPut(it) { liveVoiceName(it) } },
            installed = ::installedVoices,
            route = languageRoute,
            offline = { NetworkState.none(this) },
            handedOut = { it in cloudDefaults },
        )
    }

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

    /** Whether [voiceId] has a catalog row of an engine system TTS routes to (cache first). */
    private suspend fun isKnownVoice(voiceId: String): Boolean {
        voiceEngineCache[voiceId]?.let { return isKnownEngine(it.engine) }
        val row = voiceDao.findById(voiceId)?.takeIf { isKnownEngine(it.engine) } ?: return false
        voiceEngineCache[row.id] = VoiceRouting(row.engine, row.sampleRate)
        return true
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
     * Catalog rows the system may be offered — see [advertisableVoices],
     * which [CheckVoiceDataActivity] shares so the two surfaces agree.
     *
     * Negotiation callbacks can arrive on a binder thread before the
     * onCreate collector has filled [voiceSnapshot], so an empty snapshot
     * falls back to one blocking DAO read — the same defensive pattern
     * [onLoadVoice] uses. The filter itself stats each engine's files and
     * scans the VITS packs (a few ms), so the synthesis path calls this
     * only off its common case ([SpeakerResolver]: a language with no alias,
     * a requested voice that is no primary's, an alias that needs a stand-in)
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
     * case): no route then.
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
     * [onLoadVoice] and [isKnownVoice] use): the cache fills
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
     * [engineNameFor]; the upstream voice-negotiation paths already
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
         * [SpeakerResolver] treats a substitute as an auto-fill echo too,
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

        /** The rate a request nobody reads ([Speaker.Nobody]) declares: no audio follows. */
        private const val NOBODY_SAMPLE_RATE = 24_000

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
