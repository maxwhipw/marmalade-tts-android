package app.marmalade.tts.ui.reader

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.PrimaryAliases
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.reader.ArticleBlock
import app.marmalade.tts.reader.ArticleExtractor
import app.marmalade.tts.reader.ArticleFetcher
import app.marmalade.tts.reader.ExtractionResult
import app.marmalade.tts.reader.FetchResult
import app.marmalade.tts.reader.PublicAddress
import app.marmalade.tts.reader.ReaderArticle
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.emptyAliasIds
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.DeviceProbeSource
import app.marmalade.tts.perf.EngineRecommender
import app.marmalade.tts.perf.SpeedPerfWarning
import app.marmalade.tts.playback.FailureKind
import app.marmalade.tts.reader.ReaderParseDispatcher
import app.marmalade.tts.reader.ReaderPlaybackController
import app.marmalade.tts.reader.ReaderPlaybackState
import app.marmalade.tts.lang.VoiceChoice
import app.marmalade.tts.reader.ReaderVoicePicker
import app.marmalade.tts.reader.readerStartingSpeed
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.service.ArticleLoadHold
import app.marmalade.tts.service.NarratorResolver
import app.marmalade.tts.ui.components.Persona
import dagger.hilt.android.lifecycle.HiltViewModel
import java.net.URL
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// -----------------------------------------------------------------------------
//   ReaderViewModel
//     │
//     ├── nav args (SavedStateHandle): url, text, fromAnotherApp
//     │     url  → the link SharedUrlDetector found in the share
//     │     text → the ORIGINAL shared text, kept only so the failure UI can
//     │            fall back to the plain "speak what you shared" behaviour
//     │     fromAnotherApp → not the user's own share (#128): ask "Read this
//     │            page?" first (Confirm). Every fetch, the user's own share
//     │            included, reaches public hosts only (#144)
//     │
//     ├── init: ArticleFetcher.fetch(url) → ArticleExtractor.extract(bytes)
//     │           │   (the extract runs on @ReaderParseDispatcher, off Main)
//     │           └── on success: ReaderVoicePicker picks the voice for the
//     │               article's language (the primary alias unless its voice
//     │               doesn't speak it), then hand the blocks to
//     │               ReaderPlaybackController in that voice, its session
//     │               speed seeded from that voice's alias's speed (1.0 for an
//     │               installed voice), and, if it's a new article, start reading — once per
//     │               ViewModel: a SavedStateHandle flag stops a ViewModel
//     │               restored after process death from autoplaying again
//     │
//     ├── state: ReaderUiState.Loading / Failed(reason) / Ready(blocks)
//     │
//     ├── playback / currentBlockIndex / playbackError: projections of the
//     │     controller's state
//     │
//     └── display: the reading surface's background / font / size, from
//         SettingsRepository — app display settings, so these DO persist
//
//
//   The article lives here and nowhere else — no disk cache, no database row
//   (reader-mode design point 8: nothing about a fetched page is persisted).
//   Process death therefore re-fetches, which is correct: the alternative is
//   writing someone's article to storage.
//
//   Playback is NOT owned here. ReaderPlaybackController is an app-scoped
//   singleton so leaving the screen keeps the article being read (design
//   point 7) and coming back re-binds to the block it has reached. onCleared
//   deliberately does nothing.
// -----------------------------------------------------------------------------

/** Why the reader has nothing to show. One message per case in the failure UI. */
enum class ReaderFailure {
    /** DNS/TCP/TLS/timeout, a malformed URL, or a redirect chain we gave up on. */
    Network,

    /** The server answered with a non-2xx status — 404, or a 403 bot-wall. */
    Http,

    /** Body exceeded the fetcher's size cap. */
    TooLarge,

    /** `Content-Type` says the link is an image/video/PDF, not a page. */
    NotHtml,

    /** The page was fetched but Readability found no article in it. */
    ExtractionFailed,

    /** The link pointed at this phone or a private network (#128, #144). */
    NotPublic,
}

/** What the reader screen renders. */
sealed interface ReaderUiState {

    /** A link from another app: nothing is fetched until the user taps Read (#128). */
    data object Confirm : ReaderUiState

    /** Fetch and extraction in flight. */
    data object Loading : ReaderUiState

    /** Nothing to read; the screen offers browser + read-as-is escapes. */
    data class Failed(val reason: ReaderFailure) : ReaderUiState

    /** An article, ready to render. [blocks] is in document order and non-empty. */
    data class Ready(
        val title: String?,
        val byline: String?,
        val blocks: List<ArticleBlock>,
        /** Characters that will actually be spoken — the extraction-quality signal. */
        val totalTextChars: Int,
    ) : ReaderUiState
}

/**
 * Why reading stopped, for the inline error line. Only failures the user
 * didn't cause — a Stop from the notification is not an error.
 */
sealed interface ReaderPlaybackError {

    /** The voice's engine isn't installed. [engineLabel] names it for the user. */
    data class EngineNotInstalled(val engineLabel: String) : ReaderPlaybackError

    /**
     * Nothing can speak ([VoiceChoice.None], #368): no alias with a voice, no
     * engine. Shown before any try, as Speak's install link (#364): any engine
     * gives the user a voice, so none is named.
     */
    data object NoVoice : ReaderPlaybackError

    /** Synthesis failed. */
    data object Failed : ReaderPlaybackError

    /**
     * Android refused to start the playback service from the background (the
     * article finished loading after the user switched apps and no host was
     * up). Play works once the reader is in front.
     */
    data object StartRefused : ReaderPlaybackError
}

/** The primary alias's engine, or a neutral default. */
private data class PrimaryAlias(val engine: String)

/**
 * Who reads the article, for the reader's alias dial (#67): the alias's name
 * and id, or — for an installed voice no alias uses (the language rule's
 * last resort) — the voice's own name and no id.
 */
data class ReadingVoice(val aliasId: String?, val name: String)

@HiltViewModel
class ReaderViewModel @Inject constructor(
    private val fetcher: ArticleFetcher,
    private val extractor: ArticleExtractor,
    private val playbackController: ReaderPlaybackController,
    private val settings: SettingsRepository,
    private val aliasDao: VoiceAliasDao,
    private val primaryAliases: PrimaryAliasRepository,
    private val deviceProbe: DeviceProbeSource,
    private val voicePicker: ReaderVoicePicker,
    @ReaderParseDispatcher private val parseDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
    private val loadHold: ArticleLoadHold,
    private val voicePaths: VoicePathResolver,
    emptyVoiceCheck: EmptyVoiceCheck,
    engineFiles: EngineFilesSignal,
) : ViewModel() {

    /** The shared link. Non-null in practice — the route can't be built without it. */
    val url: String = savedStateHandle[ARG_URL] ?: ""

    /** The original share payload, for the failure UI's "read text as-is" action. */
    val sharedText: String = savedStateHandle[ARG_TEXT] ?: ""

    /** Whether there is any: the playing notification's tap carries none (#318). */
    val canReadAsIs: Boolean = sharedText.isNotBlank()

    /**
     * The link came from another app, not from the user's own share (#128, SEC-6).
     * Absent counts as true: only our own entry points say otherwise.
     */
    private val fromAnotherApp: Boolean = savedStateHandle[ARG_FROM_ANOTHER_APP] ?: true

    /** Host of [url], shown while loading so the user sees who we're contacting. */
    val pageHost: String = hostOf(url)

    private val _state = MutableStateFlow<ReaderUiState>(
        if (fromAnotherApp && url.isNotEmpty() && savedStateHandle.get<Boolean>(KEY_CONFIRMED) != true) {
            ReaderUiState.Confirm
        } else {
            ReaderUiState.Loading
        },
    )
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    /**
     * The controller's transport state, filtered to this article: another
     * article's playback (the user shared a second link, say) must not drive
     * this screen's controls.
     */
    val playback: StateFlow<ReaderPlaybackState> = playbackController.state
        .map { if (it.articleKey == url) it else ReaderPlaybackState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ReaderPlaybackState())

    /** Index of the block currently being spoken, or null when nothing is. */
    val currentBlockIndex: StateFlow<Int?> = playback
        .map { if (it.isActive) it.currentIndex else null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Reading-surface display settings. Persisted (they are app settings, not
     * article content), so they survive the screen and the process.
     */
    val display: StateFlow<ReaderDisplayPrefs> = combine(
        settings.readerBackground,
        settings.readerFont,
        settings.readerFontSizeSp,
    ) { background, font, sizeSp ->
        ReaderDisplayPrefs(
            background = readerBackgroundOf(background),
            font = readerFontOf(font),
            fontSizeSp = clampReaderFontSize(
                sizeSp ?: ReaderDisplayPrefs.DEFAULT_FONT_SIZE_SP,
            ),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderDisplayPrefs())

    /**
     * The main alias's engine ([PrimaryAliases.main]) — the one the service routes the reader to
     * (see [app.marmalade.tts.service.TtsRouter.resolveAlias]) when the
     * article's voice is [VoiceChoice.Primary]. With no primary alias (setup
     * finished without a voice, #145, or it has been deleted) the Narrator
     * reads with its default voice ([NarratorResolver.DEFAULT_VOICE]), so this
     * names that voice's engine.
     */
    private val primaryAlias: StateFlow<PrimaryAlias> = primaryAliases.primaries.map { primaries ->
        PrimaryAlias(engine = primaries.main?.engine ?: DEFAULT_ENGINE)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PrimaryAlias(engine = ""))

    /**
     * The engine this article is actually read with — the primary alias's,
     * or the one behind the voice picked for the article's language — and so
     * the one whose RTF the perf warning checks and whose name a missing
     * engine error shows.
     */
    private val readingEngine: StateFlow<String> =
        combine(playback, primaryAlias) { pb, alias ->
            when (val voice = pb.voice) {
                VoiceChoice.Primary -> alias.engine
                is VoiceChoice.Alias -> voice.engine
                is VoiceChoice.Installed -> voice.engine
                VoiceChoice.None -> ""
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /**
     * The aliases whose voice can't speak (#346 q14): not pickable in the
     * dial, and one the article was read with hands over to the primary, as
     * [app.marmalade.tts.service.TtsRouter.resolveAlias] does.
     */
    private val emptyIds: StateFlow<Set<String>> =
        emptyAliasIds(aliasDao.getAll(), emptyVoiceCheck, engineFiles.changes)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Every alias, for the reader's alias picker, in the alias screen's order. */
    val aliases: StateFlow<List<Persona>> =
        combine(aliasDao.getAll(), primaryAliases.primaries, emptyIds) { rows, primaries, empty ->
            rows.map { alias ->
                val path = voicePaths.resolve(alias.voiceId, alias.engine)
                Persona(
                    id = alias.id,
                    name = alias.name,
                    subtitle = path.summary,
                    isCloud = path.isCloud,
                    isPrimary = alias.id in primaries.ids,
                    hasVoice = alias.id !in empty,
                )
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Who is reading this article, or null when nobody can be named (no
     * primary alias, or no voice at all: [VoiceChoice.None], #368). Follows the Narrator's routing: the primary, the alias
     * the language rule or the user picked (a deleted one, or one with no
     * voice, falls back to the primary unless that is a cloud one, as
     * [app.marmalade.tts.service.TtsRouter.resolveAlias] does), or an
     * installed voice.
     */
    val readingVoice: StateFlow<ReadingVoice?> =
        combine(playback, aliasDao.getAll(), primaryAliases.primaries, emptyIds) { pb, rows, primaries, empty ->
            val primary = primaries.main
            val alias = when (val voice = pb.voice) {
                VoiceChoice.Primary -> primary
                is VoiceChoice.Alias ->
                    rows.firstOrNull { it.id == voice.aliasId && it.id !in empty }
                        ?: primary?.takeUnless(PrimaryAliases::isCloud)
                is VoiceChoice.Installed ->
                    return@combine ReadingVoice(null, voicePaths.resolve(voice.voiceId, voice.engine).voice)
                VoiceChoice.None -> null
            }
            alias?.let { ReadingVoice(it.id, it.name) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * This device's synthesis-capability probe, resolved once. Feeds the
     * cold-start RTF prediction the warning uses before measured RTFs accrue,
     * while SpeedGuess is on; null while the probe is still running or if it
     * carried no signal.
     */
    private val deviceProbeState = MutableStateFlow<DeviceProbe?>(null)

    /**
     * Whether to show the speed-up performance warning for the reading speed
     * (the dial's slider, once released). It is the absolute speed played at
     * (it replaces the alias's own speed), so the warning fires when it
     * outruns the engine's measured RTF (or, cold and only while SpeedGuess is
     * on, its predicted one). See [SpeedPerfWarning].
     */
    val showSpeedWarning: StateFlow<Boolean> = combine(
        playback,
        readingEngine,
        deviceProbeState,
        settings.engineRtf,
    ) { pb, engine, probe, rtfByEngine ->
        // A cloud voice's speed is the network's, not the phone's (#449 8-9).
        if (engine == CloudApiVoiceCatalog.ENGINE) return@combine false
        val measured = rtfByEngine[engine]
        val predicted = probe?.let { EngineRecommender.predictedRtf(engine, it) }
        SpeedPerfWarning.shouldWarn(measured, predicted, pb.speed)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Why reading last stopped on its own, or null. The service posts no
     * error notification for the article (the reader is expected to show the
     * error), so without this a failed read would just go quiet.
     *
     * A missing engine is named after [readingEngine] — the one the Narrator
     * routed to, its default voice's when there is no primary alias (#145).
     * Only before that has resolved does it read as a plain failure. With no
     * voice at all ([VoiceChoice.None], #368) nothing is tried, and the line
     * offers an engine at once.
     */
    val playbackError: StateFlow<ReaderPlaybackError?> =
        combine(playback, readingEngine) { pb, engine ->
            if (pb.articleKey != null && pb.voice == VoiceChoice.None) return@combine ReaderPlaybackError.NoVoice
            when (pb.lastError) {
                null -> null
                FailureKind.MODEL_MISSING ->
                    if (engine.isEmpty()) {
                        ReaderPlaybackError.Failed
                    } else {
                        ReaderPlaybackError.EngineNotInstalled(engineLabelOf(engine))
                    }
                FailureKind.FAILED, FailureKind.FOCUS_DENIED -> ReaderPlaybackError.Failed
                FailureKind.HOST_REFUSED -> ReaderPlaybackError.StartRefused
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val shortExtractionNoticeDismissed = MutableStateFlow(false)

    /**
     * Whether to warn that the page probably didn't extract fully.
     *
     * Advisory only — the article still renders and still plays. Some pages
     * (MDN, Substack) hand Readability a fraction of their text, and paywall
     * chrome is deliberately not pattern-matched, so this banner is the single
     * mitigation for "what you're hearing isn't the whole page": it offers the
     * browser and gets out of the way.
     *
     * Dismissal is in-memory and per-article, which the ViewModel's own
     * lifetime already gives us — a new share means a new ViewModel.
     */
    val showShortExtractionNotice: StateFlow<Boolean> =
        combine(state, shortExtractionNoticeDismissed) { current, dismissed ->
            !dismissed &&
                current is ReaderUiState.Ready &&
                current.totalTextChars < SHORT_EXTRACTION_CHARS
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        if (_state.value == ReaderUiState.Loading) startLoad()
        // Probe once, off the load path. The warning falls back to the static
        // rule until this lands, so a slow probe never blocks the sheet.
        viewModelScope.launch { deviceProbeState.value = deviceProbe.probe() }
    }

    /** The user tapped Read on a link from another app: fetch it now. */
    fun onConfirmRead() {
        if (_state.value != ReaderUiState.Confirm) return
        savedStateHandle[KEY_CONFIRMED] = true
        _state.value = ReaderUiState.Loading
        startLoad()
    }

    private fun startLoad() {
        viewModelScope.launch {
            // The share's load hold (ArticleLoadHold) ends with the load:
            // played, failed, rebound, or cancelled by backing out.
            try {
                load()
            } finally {
                loadHold.end(url)
            }
            // This link shared again while this reader is on top reaches no
            // new reader. After a failed load that means "try again" (#432);
            // otherwise there is nothing left to load.
            loadHold.loading.collect { shared ->
                if (shared != url) return@collect
                try {
                    if (_state.value is ReaderUiState.Failed) {
                        _state.value = ReaderUiState.Loading
                        // A new share means "read me" again, even in a reader restored after it had played.
                        savedStateHandle[KEY_AUTOPLAYED] = false
                        load()
                    }
                } finally {
                    loadHold.end(url)
                }
            }
        }
    }

    fun onDismissShortExtractionNotice() {
        shortExtractionNoticeDismissed.value = true
    }

    fun onBackgroundChange(background: ReaderBackground) {
        viewModelScope.launch { settings.setReaderBackground(background.name) }
    }

    fun onFontChange(font: ReaderFont) {
        viewModelScope.launch { settings.setReaderFont(font.name) }
    }

    /** Step the body size by [deltaSp], clamped to the supported range. */
    fun onFontSizeStep(deltaSp: Int) {
        val next = clampReaderFontSize(display.value.fontSizeSp + deltaSp)
        viewModelScope.launch { settings.setReaderFontSizeSp(next) }
    }

    /**
     * Set how fast this article is read — session-only, and an absolute speed
     * that overrides the alias's own. It goes straight to the controller and
     * nowhere near [settings]: unlike the display prefs above, this one is
     * deliberately not persisted (see [ReaderPlaybackState.speed]).
     */
    fun onSpeedChange(speed: Float) {
        viewModelScope.launch { onHeldArticle { playbackController.setSpeed(speed) } }
    }

    /** Read from the tapped block — plays even when paused (design point 9's tap-to-seek). */
    fun onBlockTapped(index: Int) = reloadingFirst { playbackController.playFrom(index) }

    fun onPlayPause() = reloadingFirst { playbackController.togglePlayPause() }

    /**
     * Leaving the reader by back navigation (the top-bar arrow or system back)
     * pauses playback AND stops preparing ahead, so nothing starts speaking
     * after the user has left — including a back tap
     * during the pre-first-audio synthesis wait. Switching to another app does
     * NOT come through here — the FGS/MediaSession keeps that audio alive on
     * purpose. See [ReaderPlaybackController.pauseForNavigation].
     */
    fun onBackFromReader() {
        // Declining another app's link leaves whatever is playing alone.
        if (_state.value != ReaderUiState.Confirm) playbackController.pauseForNavigation()
    }

    fun onNextBlock() = reloadingFirst { playbackController.next() }

    /**
     * The user picked [aliasId] in the reader: read the rest of this article in
     * it (the block being read restarts in that voice) — and keep it even if
     * the primary alias changes. Picking the alias already reading only keeps it.
     */
    fun onAliasPicked(aliasId: String) {
        viewModelScope.launch {
            val alias = aliasDao.findById(aliasId) ?: return@launch
            onHeldArticle { playbackController.pickAlias(alias) }
        }
    }

    fun onPreviousBlock() = reloadingFirst { playbackController.previous() }

    /** Handing the forgotten article back to the controller, while that runs. */
    private var reload: Job? = null

    /** A transport command is waiting for [reload]. */
    private var commandWaiting = false

    /**
     * Run a transport [command], first handing the controller this screen's
     * article again if it has forgotten it ([holdArticle]).
     */
    private fun reloadingFirst(command: () -> Unit) {
        if (_state.value !is ReaderUiState.Ready || playbackController.article(url) != null) {
            command()
            return
        }
        // A second tap while the first waits: the first's command stands.
        if (commandWaiting) return
        commandWaiting = true
        viewModelScope.launch {
            try {
                holdArticle()
                command()
            } finally {
                commandWaiting = false
            }
        }
    }

    /**
     * [reloadingFirst] for the dial's voice and speed (#434). Unlike a second
     * transport tap, one made while the article reloads is still applied: the
     * last pick is the one the user wants.
     */
    private suspend fun onHeldArticle(setting: () -> Unit) {
        holdArticle()
        setting()
    }

    /**
     * Have the controller hold this screen's article: it forgets it 30 minutes
     * after reading stops, finishes or pauses (#347 q19), and a screen left
     * open that long still shows the text. The voice is picked afresh, as for a
     * new article.
     */
    private suspend fun holdArticle() {
        val ready = _state.value as? ReaderUiState.Ready ?: return
        if (playbackController.article(url) != null) return
        val running = reload?.takeIf { it.isActive } ?: viewModelScope.launch {
            val article = ReaderArticle(url, ready.title, ready.byline, ready.blocks, ready.totalTextChars)
            val voice = withContext(parseDispatcher) { voicePicker.voiceFor(article) }
            playbackController.open(article, startingSpeed(voice), voice)
        }.also { reload = it }
        running.join()
    }

    private suspend fun load() {
        if (url.isEmpty()) {
            _state.value = ReaderUiState.Failed(ReaderFailure.Network)
            return
        }
        // The controller first. It holds this article whenever playback is
        // still bound to it, so coming back — tapping the notification,
        // re-sharing the same link — rebinds off the copy in memory instead
        // of fetching the page a second time. No autoplay here: whatever the
        // article was doing, it carries on doing.
        val held = playbackController.article(url)
        if (held != null) {
            _state.value = ReaderUiState.Ready(
                title = held.title,
                byline = held.byline,
                blocks = held.blocks,
                totalTextChars = held.totalTextChars,
            )
            return
        }
        _state.value = when (val fetched = fetcher.fetch(url)) {
            is FetchResult.Success -> extractFrom(fetched)
            is FetchResult.HttpError -> ReaderUiState.Failed(ReaderFailure.Http)
            is FetchResult.NotHtml -> ReaderUiState.Failed(ReaderFailure.NotHtml)
            FetchResult.TooLarge -> ReaderUiState.Failed(ReaderFailure.TooLarge)
            // A chain we can't follow is, from the reader's point of view, the
            // same dead end as an unreachable host: retry or open a browser.
            FetchResult.TooManyRedirects -> ReaderUiState.Failed(ReaderFailure.Network)
            is FetchResult.NetworkError -> ReaderUiState.Failed(ReaderFailure.Network)
            FetchResult.NotPublic -> ReaderUiState.Failed(ReaderFailure.NotPublic)
        }
    }

    private suspend fun extractFrom(fetched: FetchResult.Success): ReaderUiState {
        // Parsing can't be interrupted, and a crafted page (hundreds of nested
        // tags around megabytes of text) keeps it busy for minutes (#448). So it
        // runs outside this scope: past the limit the reader gives the page up
        // and leaves the work to end by itself.
        val parsing = CoroutineScope(parseDispatcher).async {
            extractor.extract(fetched.bytes, fetched.finalUrl, fetched.contentType)
        }
        val extracted = withTimeoutOrNull(EXTRACT_LIMIT_MS) { parsing.await() }
            ?: ExtractionResult.ExtractionFailed
        return when (extracted) {
            is ExtractionResult.Success -> {
                // Sharing a link to a TTS app means "read me this", so a
                // freshly-opened article starts speaking on its own. Coming
                // back to an article that is already loaded does NOT restart
                // it — open() reports that, and playback carries on wherever
                // it had got to.
                //
                // Nor does a ViewModel that already autoplayed once: after
                // process death the controller is empty again, so open()
                // says "new", but the user never re-shared anything — they
                // are returning to a screen, and it must not start talking.
                // Nor one whose "Loading article…" the user swiped away.
                val article = ReaderArticle(
                    url = url,
                    title = extracted.title,
                    byline = extracted.byline,
                    blocks = extracted.blocks,
                    totalTextChars = extracted.totalTextChars,
                )
                // Once per article, before anything is spoken, so the voice
                // never changes mid-read. Detection is CPU work over the text
                // and the pick probes the disk, hence off Main.
                val voice = withContext(parseDispatcher) { voicePicker.voiceFor(article) }
                val isNew = playbackController.open(article, startingSpeed(voice), voice)
                val cancelled = loadHold.consumeCancelled(url)
                if (isNew && !cancelled && savedStateHandle.get<Boolean>(KEY_AUTOPLAYED) != true) {
                    savedStateHandle[KEY_AUTOPLAYED] = true
                    playbackController.play()
                }
                ReaderUiState.Ready(
                    title = extracted.title,
                    byline = extracted.byline,
                    blocks = extracted.blocks,
                    totalTextChars = extracted.totalTextChars,
                )
            }
            ExtractionResult.ExtractionFailed ->
                ReaderUiState.Failed(ReaderFailure.ExtractionFailed)
        }
    }

    /** [readerStartingSpeed], the primary read directly: [primaryAlias] may still be its placeholder. */
    private suspend fun startingSpeed(voice: VoiceChoice): Float =
        readerStartingSpeed(voice) { primaryAliases.now().main }

    companion object {
        /**
         * Below this many extracted characters, the reader warns the page may
         * not have come across whole.
         *
         * Calibrated on Spike A's 15-URL corpus, where the worst genuine
         * under-extraction was MDN at 2022 chars. 1000 deliberately sits below
         * even that: a short-but-complete page — a link post, a release note —
         * must never be told it failed, and the cost of the conservative
         * setting is only that a borderline miss like MDN goes unflagged.
         */
        const val SHORT_EXTRACTION_CHARS = 1000

        /**
         * Generous, so that no real page meets it: a whole novel (War and
         * Peace, 4 MB of HTML) takes a Pixel 6a over 20 seconds.
         */
        internal const val EXTRACT_LIMIT_MS = 120_000L

        /** Nav argument names — see `Routes.reader`. */
        const val ARG_URL = "url"
        const val ARG_TEXT = "text"
        const val ARG_FROM_ANOTHER_APP = "fromAnotherApp"

        /** Saved-state flag: the user tapped Read on a link from another app. */
        internal const val KEY_CONFIRMED = "reader_confirmed"

        /** Saved-state flag: this ViewModel has already started the article once. */
        internal const val KEY_AUTOPLAYED = "reader_autoplayed"

        /** The engine the Narrator reads with when there is no alias. */
        private val DEFAULT_ENGINE = EngineRegistry.engineNameFor(NarratorResolver.DEFAULT_VOICE.voiceId)

        /** User-facing name for [engine], which isn't installed: with its language (#370, "Pocket TTS English"). */
        private fun engineLabelOf(engine: String): String = when (engine) {
            // Not in EngineCatalog — hosted engine with no installable bundle.
            CloudApiVoiceCatalog.ENGINE -> CloudApiVoiceCatalog.DISPLAY_NAME
            else -> EngineCatalog.byName(engine)?.fullName ?: engine
        }

        /** Host of [url], falling back to the raw string if it won't parse. */
        /**
         * The site the confirm card names. An ambiguous authority is shown
         * whole ("127.0.0.1\@public.example", not "public.example"), so a
         * link can't pass itself off as another site; the fetch refuses it.
         */
        private fun hostOf(url: String): String {
            if (PublicAddress.hasAmbiguousAuthority(url)) return PublicAddress.authorityOf(url) ?: url
            return try {
                URL(url).host.orEmpty().ifEmpty { url }
            } catch (e: Exception) {
                url
            }
        }
    }
}
