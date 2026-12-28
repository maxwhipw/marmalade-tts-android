package app.marmalade.tts.install

import android.util.Log
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import app.marmalade.tts.engine.pocket.PocketVoiceLatents
import app.marmalade.tts.net.HttpLimits
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.util.zip.GZIPInputStream

/**
 * Marker interface for the install root directory. Lets unit tests inject
 * a temporary folder without standing up a full Android `Context`.
 *
 * In production, this is `Context.getFilesDir()`. In tests, it's a
 * `@get:Rule TemporaryFolder`-backed File.
 */
fun interface EngineFilesDir {
    fun get(): File
}

/**
 * Just the bit of the engines that the installer needs: dropping one
 * engine's native handles before its files are replaced or deleted.
 * Extracting an interface here lets unit tests run without instantiating
 * the engines (which transitively need an Android `Context` we can't mint
 * in a JVM test).
 */
fun interface NativeEngineHandle {
    /**
     * Drop the cached native handle (mmap'd model bytes etc.) of the engine
     * named [engineName] — the catalog name, which for a voice pack is the
     * pack's engine. Only that engine: releasing every engine would abort an
     * unrelated read in progress (VITS reading a shared article dies
     * because Pocket was uninstalled). Idempotent.
     */
    fun release(engineName: String)

    /**
     * Drop only the voice pack [packId] of [engineName], before that pack's
     * files are deleted. The engine's other packs keep reading: releasing the
     * whole engine killed a read in another pack (#119 CORRECT-4). Defaults to
     * [release] for a handle that can't tell packs apart.
     */
    fun releasePack(engineName: String, packId: String) = release(engineName)

    companion object {
        /**
         * A handle that releases only the engine whose catalog name is
         * asked for, via [releasers] (catalog name → release), and one pack
         * via [packReleasers] (catalog name → release of a pack id). A name
         * nothing claims releases every engine: an engine added to the catalog
         * but not wired here must never have its files deleted while mapped.
         */
        fun routing(
            releasers: Map<String, () -> Unit>,
            packReleasers: Map<String, (packId: String) -> Unit> = emptyMap(),
        ): NativeEngineHandle = object : NativeEngineHandle {
            override fun release(engineName: String) {
                val release = releasers[engineName]
                if (release != null) release() else releasers.values.forEach { it() }
            }

            override fun releasePack(engineName: String, packId: String) {
                packReleasers[engineName]?.invoke(packId) ?: release(engineName)
            }
        }
    }
}

/**
 * Install failures the UI explains in the user's language instead of showing
 * the raw technical message. Anything else surfaces [InstallState.Failed.reason]
 * as-is.
 */
enum class InstallFailure {
    /** HTTP 404/410: the bundle isn't published (yet) at its catalog URL. */
    NOT_AVAILABLE,

    /** The phone doesn't have room for the download plus its unpacked files. */
    NO_SPACE,

    /**
     * The connection dropped, timed out, or never came up (no DNS, a TLS
     * handshake a filtering network broke), on every try ([Throwable.isConnectionLoss]).
     */
    CONNECTION,
}

/**
 * An install failure with a known [failure] kind. [message] is a plain English
 * sentence (never a URL or errno) so a surface that doesn't map the kind to a
 * localized string still shows something a user can act on; the technical
 * detail goes to logcat.
 */
class InstallException(
    val failure: InstallFailure,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * The user cancelled the install ([EngineInstaller.cancelInstall]). Not a
 * failure: by the time it's returned the partial download is deleted and the
 * target's state is back on what's on disk (NotInstalled, or the old version
 * an update was replacing), so callers show that state, not an error.
 */
open class InstallCancelledException(message: String = "Install cancelled") : IOException(message)

/**
 * An automatic update's download failed after the app left the screen
 * ([InstallStop.backgrounded], #313 M7b): most likely Android froze the
 * process and the connection timed out, not a fault of the download. Treated
 * as a cancel: the target's state is back on what's on disk, with no error
 * card for an update the user never started, and [AutoUpdates] tries it
 * again. Unlike a cancel, the partial download stays, so that try resumes.
 */
class InstallInterruptedException : InstallCancelledException("Download interrupted in the background")

/**
 * An automatic update was downloaded and checked, but its engine was speaking
 * at the swap (R3 review M1): the old install is untouched and the verified
 * archive kept, so [AutoUpdates] tries again later without the network.
 */
class InstallDeferredException : InstallCancelledException("Update deferred: the engine is in use")

/**
 * Told after an install puts new files under an engine: its bundle or a voice
 * pack. Production drops the engine's
 * measured RTF ([app.marmalade.tts.data.SettingsRepository.clearEngineRtf]),
 * since new files can run at a different speed.
 */
fun interface EngineFilesChanged {
    suspend fun onChanged(engineName: String)

    companion object {
        val NONE = EngineFilesChanged { }
    }
}

/**
 * Abstraction over the HTTP fetch step. Production wires this to
 * `HttpURLConnection`; unit tests substitute a synchronous in-memory
 * fetcher so they don't need to stand up a real TCP server.
 */
fun interface HttpFetcher {
    /**
     * Open an input stream for [url]. Implementations are responsible for
     * following redirects, applying timeouts, and throwing IOException on
     * non-2xx response codes. The caller closes the stream.
     *
     * `fun interface`: this is the sole abstract method ([openRange] has
     * a default body), so SAM conversion lets test fakes pass a
     * `(String) -> InputStream` lambda directly to constructors that
     * take an `HttpFetcher`.
     */
    @Throws(java.io.IOException::class)
    fun open(url: String): java.io.InputStream

    /**
     * Open an input stream for [url] starting at byte offset [fromBytes].
     * Used by the installer to resume a partial download after a network
     * abort. The returned [RangeResult] tells the caller whether the
     * server honored the Range header (HTTP 206 — caller continues from
     * the existing partial file) or replied with the full body (HTTP 200
     * — caller discards the partial file and starts over).
     *
     * Servers that don't speak Range/206 should still return a working
     * stream of the full body, so this method must never throw just
     * because resume isn't supported.
     *
     * [onConnection] gets an abort for the connection before it connects,
     * so a cancel can stop an open that hangs (see [RangeResult.abort]).
     */
    @Throws(java.io.IOException::class)
    fun openRange(
        url: String,
        fromBytes: Long,
        onConnection: (abort: () -> Unit) -> Unit = {},
    ): RangeResult {
        // Default implementation: ignore the offset, do a full GET. Lets
        // tests + simple stubs satisfy the interface without implementing
        // Range. Production [UrlHttpFetcher] overrides.
        return RangeResult(stream = open(url), startedAtBytes = 0L)
    }
}

/**
 * Result of an [HttpFetcher.openRange] call.
 *
 * @property stream Body stream. Body bytes start at offset [startedAtBytes]
 *           in the logical file — i.e. for a 206 response with
 *           `Content-Range: bytes 100-/300`, [startedAtBytes] is 100 and
 *           the stream emits bytes 100..299.
 * @property startedAtBytes Offset at which the body starts. Equals the
 *           caller's requested `fromBytes` on resume (HTTP 206); equals 0
 *           when the server returned the full body (HTTP 200) and the
 *           caller must discard any partial file and re-download from
 *           scratch.
 * @property abort Ends the transfer from another thread, so a read blocked
 *           on it throws ([EngineInstaller.cancelInstall]). Must be safe to
 *           call while the stream is being read; closing an OkHttp-backed
 *           stream isn't (okio throws "Unbalanced enter/exit").
 */
data class RangeResult(
    val stream: java.io.InputStream,
    val startedAtBytes: Long,
    val abort: () -> Unit = { stream.close() },
)

/** Production implementation: stream from a remote URL via `HttpURLConnection`. */
object UrlHttpFetcher : HttpFetcher {
    private const val TAG = "UrlHttpFetcher"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    override fun open(url: String): java.io.InputStream {
        return bodyOf(openInternal(url, fromBytes = 0L).first)
    }

    override fun openRange(
        url: String,
        fromBytes: Long,
        onConnection: (abort: () -> Unit) -> Unit,
    ): RangeResult {
        val (conn, startedAt) = openInternal(url, fromBytes, onConnection)
        return RangeResult(stream = bodyOf(conn), startedAtBytes = startedAt, abort = conn::disconnect)
    }

    /**
     * Single connection-open path shared by [open] + [openRange]. Returns
     * the connected connection + the byte offset at which the body actually
     * starts (always 0 from [open]; might be 0 or `fromBytes` from
     * [openRange] depending on whether the server honored the Range header).
     */
    private fun openInternal(
        url: String,
        fromBytes: Long,
        onConnection: (abort: () -> Unit) -> Unit = {},
    ): Pair<HttpURLConnection, Long> {
        // An RC build may fetch from its mirror (#263); a no-op in every other
        // build. It shadows the parameter on purpose: staged-downloads.py
        // patches the `URL(url).openConnection()` line below by its text.
        val url = EngineDownloadRoute.resolve(url)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", HttpLimits.USER_AGENT)
            if (fromBytes > 0L) {
                // Open-ended range — GitHub releases (S3-backed) responds
                // with 206 + Content-Range; servers that don't support
                // ranges respond with 200 + full body.
                setRequestProperty("Range", "bytes=$fromBytes-")
            }
        }
        onConnection(conn::disconnect)
        conn.connect()
        val code = conn.responseCode
        // 206 = Range honored; 200 = ignored (or no range requested); other 2xx
        // are valid full-body responses. Anything non-2xx is a hard fail.
        if (code !in 200..299) {
            conn.disconnect()
            // The fetched URL (an rc's mirror, #263) stays in logcat: on a card
            // it's a wall of path that tells the user nothing.
            Log.w(TAG, "HTTP $code fetching $url")
            if (code == 404 || code == 410) {
                // A catalog entry whose release asset isn't uploaded yet.
                throw InstallException(InstallFailure.NOT_AVAILABLE, NOT_AVAILABLE_MESSAGE)
            }
            throw IOException("HTTP $code")
        }
        val startedAt = if (code == 206 && fromBytes > 0L) fromBytes else 0L
        return conn to startedAt
    }

    /** [conn]'s body; closing it also disconnects. */
    private fun bodyOf(conn: HttpURLConnection): java.io.InputStream =
        object : java.io.FilterInputStream(conn.inputStream) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    conn.disconnect()
                }
            }
        }
}

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   UI: OnboardingViewModel / EnginesViewModel
//     │
//     │  .install(name) { progress -> ... }
//     ▼
//   EngineInstaller.install(name)
//     │
//     ├── EngineCatalog.byName(name) ──► EngineDescriptor (carries EngineArchive)
//     │
//     ├── take the engine's lock; return at once if engineDir already holds
//     │   this download (an install queued behind another, #307 M1)
//     │
//     ├── _state[name].value = Downloading(0, archive.sizeBytes, "archive")
//     │
//     ├── Stream archive bytes:
//     │      ├── HTTP GET via HttpFetcher → ${engineDir}.archive.tmp
//     │      ├── update sha256 incrementally
//     │      ├── emit Downloading progress every ~1% / ~256 KB
//     │      ├── connection dropped: a user's download retries up to 3 times
//     │      │   (2 s, 5 s, 10 s pauses), resuming via Range each time (#349)
//     │      └── reject on sha256 mismatch with archive.sha256
//     │
//     ├── _state[name].value = Extracting
//     │
//     ├── Open archive.tmp → GZIPInputStream (or BZip2CompressorInputStream,
//     │   picked by magic bytes) → TarArchiveInputStream:
//     │      ├── for each entry:
//     │      │     ├── strip archive.archiveRoot prefix
//     │      │     ├── canonical-path check (zip-slip protection)
//     │      │     ├── skip directories
//     │      │     └── stream bytes into ${scratchDir}/<relPath>
//     │      └── delete archive.tmp
//     │
//     ├── write .install_meta.json into scratchDir
//     │
//     ├── layout check of scratchDir — required files present + non-zero
//     │     (does NOT re-hash; the archive sha256 already proved bytes are correct)
//     │
//     ├── swapIn: engineDir → engineDir.old, scratchDir → engineDir, release, delete .old
//     │
//     └── _state[name].value = Installed
//
//   On any failure:
//     ├── _state[name].value = Failed(reason, failure kind, partial bytes)
//     ├── delete scratchDir; KEEP archive.tmp so a retry resumes — unless
//     │   the sha256 mismatched or the disk filled up (then delete it too)
//     └── return Result.failure(IOException(reason))
//
//   Before the download: free-space check (rest of archive + unpacked size)
//   fails fast with InstallFailure.NO_SPACE.
//
//   UI: subscribes via .state(name)
//
//   Voice packs (pack-based engines — VITS Marmalade) reuse the SAME
//   pipeline, only with different paths and a different layout check:
//
//   EngineInstaller.installPack("zh-chaowen-medium")
//     │
//     ├── VoicePackCatalog.byId(packId) ──► VoicePack (carries EngineArchive)
//     │
//     ├── GET → sha256 → tar extract → swap in, all into
//     │      engines/<engine>/packs/<packId>{.archive.tmp,.tmp,}
//     │
//     ├── verifyPackLayout() — model.onnx + model.onnx.json present
//     │
//     └── _state["pack:zh-chaowen-medium"].value = Installed
//
//   install("vits-marmalade-v1") forwards to installPack(defaultPackId), so
//   the engine card's Install button installs the default language pack;
//   install(engine, language = "zh") from setup or a recommendation installs
//   that language's released pack instead (VoicePackCatalog.packFor, #173).
// -----------------------------------------------------------------------------

/**
 * Persistent install lifecycle state for an engine bundle.
 *
 * State transitions are linear-with-loopback:
 *
 * ```
 *   NotInstalled ──► Downloading ──► Extracting ──► Installed
 *                          │                            │
 *                          ▼                            ▼
 *                       Failed                       uninstall()
 *                          │                            │
 *                          └──► NotInstalled ◄──────────┘
 *
 *   Corrupt: discovered out-of-band by verify() — Installed devolves
 *   to Corrupt when files have gone missing under the running app.
 * ```
 */
sealed class InstallState {
    object NotInstalled : InstallState()

    /**
     * Engine is mid-download. The UI polls/observes this for the progress
     * bar. One emission per ~1% of the archive or per ~256 KB transferred,
     * whichever is coarser, so the Flow isn't flooded.
     */
    data class Downloading(
        val bytesFetched: Long,
        val totalBytes: Long,
        val currentFile: String,
    ) : InstallState()

    /**
     * Archive is downloaded + sha256-verified and is now being decompressed
     * + untarred into the engine directory. A bundle of a hundred MB or more
     * takes 10-15 seconds, and used to sit on an indeterminate spinner that
     * looked stuck — v0.1.20 added byte-level extraction progress.
     *
     * [bytesExtracted] is the cumulative size of files written to disk
     * during the unpack so far; [totalBytes] is the *estimated* unpacked
     * size from `EngineDescriptor.installedSizeBytes`. The estimate is
     * cheap and accurate (we control the bundle layout); UI bars divide
     * the two for a determinate progress fraction.
     */
    data class Extracting(
        val bytesExtracted: Long,
        val totalBytes: Long,
    ) : InstallState()

    /** Engine is ready for use — its `isInstalled()` will return true. */
    object Installed : InstallState()

    /**
     * Install attempt failed mid-flight. UI shows a Retry affordance with the
     * reason — localized via [failure] when the kind is known.
     *
     * [partialDownloadBytes] is how much of the archive is still on disk,
     * kept so a retry can resume. Non-zero means the UI offers "Remove
     * download", so a user who gives up isn't left with up to ~200 MB they
     * have no way to reclaim.
     */
    data class Failed(
        val reason: String,
        val failure: InstallFailure? = null,
        val partialDownloadBytes: Long = 0L,
    ) : InstallState() {
        companion object {
            /** A Failed for [err], keeping its [InstallFailure] kind if it has one. */
            fun from(err: Throwable, fallbackReason: String = err.toString()): Failed = Failed(
                reason = err.message ?: fallbackReason,
                failure = (err as? InstallException)?.failure,
            )
        }
    }

    /**
     * Files are *present on disk* but the post-install sanity check
     * couldn't find the required top-level files. Surfaced by
     * [EngineInstaller.verify] and treated by the UI the same as
     * NotInstalled (offer reinstall).
     */
    object Corrupt : InstallState()

    /**
     * Files are present on disk and pass the layout check, but the
     * `.install_meta.json` left by [EngineInstaller.install] records an
     * archive SHA-256 that doesn't match the current [EngineCatalog]
     * entry — the bundle has been re-published (different URL or
     * different contents) since the last install. UI treats this as a
     * soft prompt to update; the existing files still work in the
     * interim. The two SHA-256s are carried for diagnostic logging.
     *
     * [installedSha256] is `null` when the meta file is unreadable. An
     * install with no meta file at all reads as current: `checkInstallMeta`
     * only reads (#313), and every install writes one, so only a hand-sideloaded
     * dir or a failed write lacks it. A sideloaded older layout then fails
     * the layout check and reads as Corrupt, not Outdated (#45).
     *
     * [usable] is false when the old files can't speak at all: a Pocket
     * download from before engines release v35, whose voices came from its
     * own clips and embeddings and which carries a voice encoder (#241: the
     * app reads neither). The UI still offers the update, but nothing lists
     * or routes to the engine until it's taken ([isUsableOnDisk]).
     */
    data class Outdated(
        val installedSha256: String?,
        val expectedSha256: String,
        val usable: Boolean = true,
    ) : InstallState()
}

/** True while a download or extraction is running — the installer owns the state. */
val InstallState.isInFlight: Boolean
    get() = this is InstallState.Downloading || this is InstallState.Extracting

/**
 * Engine-as-plugin installer.
 *
 * Owns the lifecycle of `${filesDir}/engines/<engine>/` directories — the
 * UI never touches those paths directly. The contract with the engines
 * is: once [install] completes successfully, the engine's `isInstalled()`
 * returns true and synthesis works.
 *
 * Implementation invariants:
 *
 *  1. **Atomic installs.** The archive is downloaded to
 *     `<name>.archive.tmp`, extracted into a scratch directory
 *     (`<name>.tmp`), and the scratch dir is renamed to the final
 *     location on success. The app never observes a partial engine
 *     directory. An update moves the old install aside to `<name>.old`
 *     first, and a start after a crash mid-swap puts it back.
 *  2. **Hash-verified archive.** The archive's SHA-256 is checked against
 *     the manifest. Mismatch fails the install and deletes the bad bytes.
 *     Because the archive is a single sealed bundle, per-file hashes are
 *     redundant — proving the archive bytes are correct proves every
 *     extracted file's bytes are correct.
 *  3. **Zip-slip protection.** Each archive entry's normalized path is
 *     checked to make sure it stays inside the scratch directory.
 *  4. **Single concurrent install per engine / pack.** A per-target
 *     [Mutex] serialises install, uninstall and partial-download removal;
 *     an engine uninstall first cancels any install of the engine or its
 *     packs. A pack-based engine's own install holds the engine's lock and
 *     then its default pack's; locks are always taken engine first. While
 *     one is held, that operation owns the target's state flow:
 *     [verify]/[verifyPack] report the live state rather than publishing a
 *     disk probe over an in-flight download.
 *  5. **No network use outside install/verify.** The single
 *     `<uses-permission android:name="android.permission.INTERNET" />`
 *     in the manifest documents that boundary.
 *  6. **Room checked up front.** An install that can't fit (remaining
 *     download + unpacked size) fails before fetching a byte, unless the
 *     install it replaces can't speak and its files make the room. Installs
 *     running at once don't count on the same space. A disk-full
 *     failure mid-way deletes its partial archive instead of keeping it for
 *     a resume that would only fail again.
 *  7. **Cancellable until the swap (#131).** [cancelInstall] stops a running
 *     or queued install of that target. The pipeline notices between reads
 *     (a stalled read is unblocked by aborting its connection) and, still holding
 *     the target's [Mutex], deletes the partial archive and scratch dir and
 *     publishes the disk probe. Once the old install is being swapped out
 *     the cancel is too late and the install finishes.
 */
@Singleton
open class EngineInstaller @Inject constructor(
    private val filesDir: EngineFilesDir,
    private val engineHandle: NativeEngineHandle,
    private val httpFetcher: HttpFetcher,
    private val filesChanged: EngineFilesChanged = EngineFilesChanged.NONE,
) {

    init {
        sweepStaleScratch()
    }

    /**
     * Per-engine state flows. Created lazily on first observation so the
     * flow is hot once the UI subscribes.
     */
    private val states: MutableMap<String, MutableStateFlow<InstallState>> = mutableMapOf()
    private val statesLock = Any()

    /**
     * Per-engine lock serializing operations that mutate `engines/<name>` and
     * `engines/<name>.tmp` (a download, an uninstall, a partial-download
     * removal). Without it two of them could race `deleteRecursively` /
     * `renameTo` on the same paths and clobber each other's state-flow value.
     */
    private val installMutexes = mutableMapOf<String, Mutex>()
    private fun installMutex(engineName: String): Mutex = synchronized(installMutexes) {
        installMutexes.getOrPut(engineName) { Mutex() }
    }

    /**
     * Per-target cancel generation. An install takes an [InstallTicket] when
     * it is called, before it waits for the target's lock, and counts as
     * cancelled once [cancelInstall] has bumped the generation past it. So a
     * Cancel stops the install running and any queued behind it, never one
     * started after the tap.
     */
    private val cancelGenerations = ConcurrentHashMap<String, AtomicLong>()

    /** [RangeResult.abort] of each target's running download, for [cancelInstall]. */
    private val liveDownloads = ConcurrentHashMap<String, () -> Unit>()

    /**
     * What each running install still has to write, by target, measured when
     * asked (#446): the free-space check of another one leaves room for it.
     * Read and added to under [spaceLock], so two installs started together
     * can't both count on the same space.
     */
    private val stillToWrite = ConcurrentHashMap<String, () -> Long>()
    private val spaceLock = Any()

    /**
     * The pack the last [install] of a pack-based engine fetched, by engine:
     * the default one, or its language's ([VoicePackCatalog.packFor]). Cancel
     * and Remove download on the engine card act on that pack.
     */
    private val enginePacks = ConcurrentHashMap<String, String>()

    private fun ticket(key: String, stop: InstallStop? = null): InstallTicket =
        InstallTicket(cancelGenerations.computeIfAbsent(key) { AtomicLong() }, stop)

    /**
     * Returns a hot [StateFlow] of [InstallState] for [engineName]. The initial
     * value is computed eagerly by inspecting the on-disk engine directory:
     *
     *  - directory absent → [InstallState.NotInstalled]
     *  - directory present, all expected files match → [InstallState.Installed]
     *  - directory present but files missing → [InstallState.Corrupt]
     *
     * Multiple subscribers share the same StateFlow — this is how the
     * Onboarding screen and the Engines screen stay in sync if they're
     * both open (e.g. via system back).
     */
    fun state(engineName: String): StateFlow<InstallState> = stateFlow(engineName).asStateFlow()

    /**
     * Install [engineName] from the catalog.
     *
     * Downloads the engine's single tar.gz (or tar.bz2) archive, verifies its SHA-256,
     * decompresses + untars it into the engine directory. Reports progress
     * through [onProgress] and updates the per-engine state flow.
     *
     * Re-running install on an engine that already holds this download
     * returns success without fetching it again (#307 M1). An older or
     * damaged install keeps working until the new download, extraction and
     * layout check have all passed; only then is it swapped out.
     *
     * @param language the language ([app.marmalade.tts.lang.UserLanguages.code])
     *   the engine is installed for, when setup or a recommendation picked it
     *   for one. A pack-based engine then installs that language's released
     *   pack (Chinese gets chaowen); with no such pack,
     *   or no language, its default pack. Bundle engines ignore it.
     * @return Result.success(Unit) on success, Result.failure(IOException)
     *   on any download / verification / I/O error. The state flow has
     *   already been updated to Failed before the Result returns, or, after
     *   [cancelInstall], to the disk state with [InstallCancelledException].
     */
    open suspend fun install(
        engineName: String,
        language: String? = null,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        val descriptor = EngineCatalog.byName(engineName)
            ?: return failed(engineName, "Unknown engine: $engineName")
        // Pack-based engines have no monolithic bundle — installing the
        // engine means installing a language pack.
        val packId = descriptor.defaultPackId
        if (packId != null) {
            val pack = language?.let { VoicePackCatalog.packFor(engineName, it) }
                ?: VoicePackCatalog.byId(packId)
                ?: return failed(engineName, "Unknown voice pack: $packId")
            enginePacks[engineName] = pack.id
            return installPackBasedEngine(descriptor, pack, onProgress)
        }
        return installViaDescriptor(descriptor, onProgress)
    }

    /**
     * [install] for a pack-based engine: its default [pack]. The engine's
     * state flow shows the pack's progress, which is what the Engines-tab card
     * and onboarding watch, then settles on the outcome. The engine's lock is
     * held throughout, so a re-probe of the engine (a screen opened
     * mid-download) reports the download instead of the disk, which would
     * offer Install again, and an engine uninstall waits for it (#119
     * CORRECT-1). Locks are always taken engine first, then pack.
     */
    internal suspend fun installPackBasedEngine(
        descriptor: EngineDescriptor,
        pack: VoicePack,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        // Taken before the lock waits, so a Cancel also stops a queued install.
        val ticket = ticket(packStateKey(pack.id))
        val engineState = stateFlow(descriptor.name)
        return withContext(Dispatchers.IO) {
            installMutex(descriptor.name).withLock {
                val result = try {
                    installPackInternal(pack, onProgress, ticket, mirror = engineState)
                } catch (e: CancellationException) {
                    // The caller went away (its screen closed), possibly after
                    // the install ran: don't leave the card on its progress.
                    engineState.value = probeEngine(descriptor)
                    throw e
                }
                engineState.value = if (result.isSuccess) {
                    InstallState.Installed
                } else if (result.exceptionOrNull() is InstallCancelledException) {
                    // The engine may still have other packs on disk.
                    probeEngine(descriptor)
                } else {
                    // The pack's own Failed carries the failure kind and the
                    // partial-download size the card's actions key off.
                    stateFlow(packStateKey(pack.id)).value as? InstallState.Failed
                        ?: InstallState.Failed.from(
                            result.exceptionOrNull() ?: IOException("pack install failed: ${pack.id}"),
                        )
                }
                result
            }
        }
    }

    /**
     * Stop the download of [engineName] running now, or queued behind one
     * (#131). The install then deletes its partial archive and scratch dir,
     * puts the engine's state back on what's on disk (NotInstalled, or the old
     * version an update was replacing) and returns [InstallCancelledException].
     * A pack-based engine's card installs a pack (its default, or a
     * language's), so that's stopped too. No-op when nothing is installing, and too late once the install has
     * reached its final folder swap.
     *
     * Suspends on [Dispatchers.IO]: aborting a live HTTP connection closes its
     * socket, which can touch the network, and the main thread mustn't.
     */
    open suspend fun cancelInstall(engineName: String): Unit = withContext(Dispatchers.IO) {
        cancelTarget(engineName)
        enginePackOf(engineName)?.let { cancelTarget(packStateKey(it)) }
    }

    /** The pack a pack-based engine's card installs: its last [install]'s, else the default. */
    private fun enginePackOf(engineName: String): String? =
        enginePacks[engineName] ?: EngineCatalog.byName(engineName)?.defaultPackId

    /** [cancelInstall] for the voice pack [packId]. */
    open suspend fun cancelPackInstall(packId: String): Unit = withContext(Dispatchers.IO) {
        cancelTarget(packStateKey(packId))
    }

    /**
     * [AutoUpdates]' update of the engine bundle [name], or of the voice pack
     * [name] when [isPack]: [install] or [installPack], except that
     * [stopUpdate] with the same [stop] cancels this install alone. A user's
     * tap on the same target, queued behind it, goes on (#307 M1).
     */
    open suspend fun update(name: String, isPack: Boolean, stop: InstallStop): Result<Unit> {
        if (isPack) {
            val pack = VoicePackCatalog.byId(name)
                ?: return failed(packStateKey(name), "Unknown voice pack: $name")
            return installPackInternal(pack, onProgress = {}, ticket = ticket(packStateKey(pack.id), stop))
        }
        val descriptor = EngineCatalog.byName(name)?.takeIf { !it.isPackBased }
            ?: return failed(name, "Not an engine bundle: $name")
        return installViaDescriptor(descriptor, onProgress = {}, stop = stop)
    }

    /**
     * Cancel the [update] that holds [stop], as [cancelInstall] would, but
     * only that one. On [Dispatchers.IO]: it can abort a live connection.
     */
    open suspend fun stopUpdate(stop: InstallStop): Unit = withContext(Dispatchers.IO) { stop.request() }

    private fun cancelTarget(key: String) {
        cancelGenerations.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        // Unblocks a read stalled on a dead connection; the pipeline sees the
        // bumped generation and cleans up under its lock.
        liveDownloads[key]?.let { abort ->
            try {
                abort()
            } catch (t: Throwable) {
                Log.w(TAG, "Aborting the cancelled download of $key failed", t)
            }
        }
    }

    // -- voice packs ---------------------------------------------------------

    /**
     * Returns a hot [StateFlow] of [InstallState] for the voice pack [packId].
     * Keyed separately from engine states (see [packStateKey]) so a pack and
     * its engine can never clobber each other's flow.
     */
    fun packState(packId: String): StateFlow<InstallState> =
        stateFlow(packStateKey(packId)).asStateFlow()

    /**
     * Install the voice pack [packId] from [VoicePackCatalog].
     *
     * Same pipeline as [install] — single HTTP GET, sha256 verification,
     * tar extraction into a scratch dir, atomic rename — but the payload
     * lands in `engines/<engine>/packs/<packId>/` so many packs of one
     * engine live side by side and can be added/removed independently.
     */
    open suspend fun installPack(
        packId: String,
        onProgress: (InstallState.Downloading) -> Unit,
    ): Result<Unit> {
        val pack = VoicePackCatalog.byId(packId)
            ?: return failed(packStateKey(packId), "Unknown voice pack: $packId")
        return installPackInternal(pack, onProgress)
    }

    /** Inspect a voice pack's on-disk state. Cheap — presence checks only. */
    open suspend fun verifyPack(packId: String): InstallState {
        val pack = VoicePackCatalog.byId(packId) ?: return InstallState.NotInstalled
        return verifyPackInternal(pack)
    }

    /**
     * Remove the voice pack [packId] from disk, leaving the engine's other
     * packs alone. Idempotent. Releases the pack's engine first so we never
     * delete a model file ORT still has mapped. Like [uninstall], it first
     * cancels a running install of the pack rather than waiting out its whole
     * download for the lock (#141).
     */
    open suspend fun uninstallPack(packId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val pack = VoicePackCatalog.byId(packId)
            ?: return@withContext Result.failure(IOException("Unknown voice pack: $packId"))
        val key = packStateKey(packId)
        cancelTarget(key)
        installMutex(key).withLock {
            try {
                engineHandle.releasePack(pack.engine, pack.id)
                val dir = packDirFor(pack)
                if (!discardMovedAside(dir)) throw IOException("Could not delete ${movedAside(dir).absolutePath}")
                if (dir.exists() && !dir.deleteRecursively()) {
                    throw IOException("Could not delete ${dir.absolutePath}")
                }
                val scratch = packScratchDirFor(pack)
                if (scratch.exists()) scratch.deleteRecursively()
                deletePartial(packArchiveTmpFor(pack))
                stateFlow(key).value = InstallState.NotInstalled
                probePackEngine(pack)
                Result.success(Unit)
            } catch (t: Throwable) {
                Log.w(TAG, "Uninstall of pack $packId failed", t)
                Result.failure(if (t is IOException) t else IOException(t))
            }
        }
    }

    /**
     * Test-friendly pack install that takes a caller-supplied [VoicePack]
     * instead of looking it up in [VoicePackCatalog] — the pack-side twin of
     * [installViaDescriptor], and for the same reason: `EngineInstallerTest`
     * drives synthetic archives whose sha256 can't match a real catalog entry.
     * Production paths must go through [installPack].
     */
    internal suspend fun installPackInternal(
        pack: VoicePack,
        onProgress: (InstallState.Downloading) -> Unit,
        // Taken before the lock wait, so a Cancel also stops a queued install.
        ticket: InstallTicket = ticket(packStateKey(pack.id)),
        mirror: MutableStateFlow<InstallState>? = null,
    ): Result<Unit> {
        val key = packStateKey(pack.id)
        var current = false
        return withContext(Dispatchers.IO) {
            installMutex(key).withLock {
                current = alreadyCurrent(key, packDirFor(pack)) { dir -> verifyPackLayout(pack, dir) }
                if (current) return@withLock Result.success(Unit)
                // Packs live one level deeper than engines, so the shared parent
                // (engines/<engine>/packs/) may not exist yet. The atomic rename
                // still happens inside a single directory.
                packsRootFor(pack).mkdirs()
                runArchiveInstall(
                    stateKey = key,
                    // Only this pack: an update of one pack must not stop a
                    // read in another (#119).
                    engine = pack.engine,
                    release = { engineHandle.releasePack(pack.engine, pack.id) },
                    label = "pack ${pack.id}",
                    archive = pack.archive,
                    installedSizeBytes = pack.installedSizeBytes,
                    finalDir = packDirFor(pack),
                    scratchDir = packScratchDirFor(pack),
                    archiveTmp = packArchiveTmpFor(pack),
                    ticket = ticket,
                    mirror = mirror,
                    onProgress = onProgress,
                ) { dir -> verifyPackLayout(pack, dir) }
            }.also {
                if (it.isSuccess && !current) {
                    notifyFilesChanged(pack.engine)
                    probePackEngine(pack)
                }
            }
        }
    }

    /**
     * Re-probe [pack]'s engine after the pack came or went: the engine's card
     * reads the engine's own flow, which leaves Installed with its last pack
     * and comes back with a new one (#142). An engine install or uninstall
     * holding the engine's lock settles that flow itself ([publishProbe]).
     * The pack's install or removal is the user acting, so this one also
     * replaces an engine card's Failed (its default pack's download failing):
     * a retry of that pack from the engine page clears the card too.
     */
    private fun probePackEngine(pack: VoicePack) {
        val engine = EngineCatalog.byName(pack.engine) ?: return
        publishProbe(engine.name, overFailed = true) { probeEngine(engine) }
    }

    /** [verifyPack] against a caller-supplied pack; see [installPackInternal]. */
    internal suspend fun verifyPackInternal(pack: VoicePack): InstallState =
        withContext(Dispatchers.IO) {
            publishProbe(packStateKey(pack.id)) { probePack(pack) }
        }

    private fun probePack(pack: VoicePack): InstallState {
        val dir = packDirFor(pack)
        return if (!dir.isDirectory) InstallState.NotInstalled else verifyPackLayout(pack, dir)
    }

    /**
     * Delete what a failed install of [packId] left behind — the partial
     * archive kept for resume, and any scratch dir — then re-probe, so the row
     * settles on its real state (NotInstalled, or the old pack's state when an
     * update failed). The user-facing "Remove download" on a Failed row.
     */
    open suspend fun discardPackDownload(packId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val pack = VoicePackCatalog.byId(packId)
                ?: return@withContext Result.failure(IOException("Unknown voice pack: $packId"))
            val key = packStateKey(packId)
            installMutex(key).withLock {
                discardLeftovers(packScratchDirFor(pack), packArchiveTmpFor(pack))
                stateFlow(key).value = probePack(pack)
            }
            Result.success(Unit)
        }

    /**
     * Voice pack layout: a VITS `model.onnx` plus its `model.onnx.json`
     * config. MODEL_CARD / PROVENANCE.md ride along for the licence trail
     * but aren't load-bearing, so they're not required here.
     */
    private fun verifyPackLayout(pack: VoicePack, dir: File): InstallState {
        val outdated = checkInstallMeta(pack.archive, dir)
        val model = File(dir, PACK_MODEL_FILE)
        val config = File(dir, PACK_CONFIG_FILE)
        val layout = if (!model.isFile || model.length() < MIN_MODEL_BYTES || !config.isFile || config.length() == 0L) {
            InstallState.Corrupt
        } else {
            InstallState.Installed
        }
        // An older download is still an update, damaged or not, but only a
        // whole one can speak meanwhile (as [verifyLayout] has it for engines).
        return outdated?.copy(usable = layout == InstallState.Installed) ?: layout
    }

    /**
     * Test-friendly install that operates against a caller-supplied
     * descriptor instead of looking it up in [EngineCatalog]. Used by
     * `EngineInstallerTest` to drive the installer against a loopback
     * HTTP fixture without polluting the production catalog.
     *
     * Production code paths must go through [install] — the catalog is
     * the source of truth for what's installable.
     */
    internal suspend fun installViaDescriptor(
        descriptor: EngineDescriptor,
        onProgress: (InstallState.Downloading) -> Unit,
        stop: InstallStop? = null,
    ): Result<Unit> {
        // Taken before the lock wait, so a Cancel also stops a queued install.
        val ticket = ticket(descriptor.name, stop)
        var current = false
        return withContext(Dispatchers.IO) {
            installMutex(descriptor.name).withLock {
                current = alreadyCurrent(descriptor.name, engineDirFor(descriptor.name)) { dir ->
                    verifyLayout(descriptor, dir)
                }
                if (current) return@withLock Result.success(Unit)
                runArchiveInstall(
                    stateKey = descriptor.name,
                    engine = descriptor.name,
                    release = { engineHandle.release(descriptor.name) },
                    label = descriptor.name,
                    archive = descriptor.archive,
                    installedSizeBytes = descriptor.installedSizeBytes,
                    finalDir = engineDirFor(descriptor.name),
                    scratchDir = scratchDirFor(descriptor.name),
                    archiveTmp = archiveTmpFor(descriptor.name),
                    ticket = ticket,
                    onProgress = onProgress,
                ) { dir -> verifyLayout(descriptor, dir) }
            }.also { if (it.isSuccess && !current) notifyFilesChanged(descriptor.name) }
        }
    }

    /**
     * Whether [finalDir] already holds what an install of [stateKey] would
     * fetch: its install meta records the catalog's download and [verify]
     * finds it whole. Then the install has nothing to do and settles the
     * state on Installed. It happens when an install queued behind another of
     * the same target, such as a user's tap behind an automatic update
     * (#307 M1), which would otherwise download it all again. The caller holds
     * the target's lock.
     */
    private fun alreadyCurrent(stateKey: String, finalDir: File, verify: (File) -> InstallState): Boolean {
        // No meta: [verify] reads it as current, but nothing records which download it holds (#313).
        if (!File(finalDir, INSTALL_META_FILENAME).isFile) return false
        if (!finalDir.isDirectory || verify(finalDir) != InstallState.Installed) return false
        Log.i(TAG, "${finalDir.name} is already current; nothing to download")
        stateFlow(stateKey).value = InstallState.Installed
        return true
    }

    /**
     * [EngineFilesChanged] must never turn a finished install into a failure.
     * NonCancellable: an install outlives a caller that went away (the
     * ViewModel's scope, when the user leaves the screen), and its files are
     * new all the same (#119 CORRECT-17).
     */
    private suspend fun notifyFilesChanged(engineName: String) {
        try {
            withContext(NonCancellable) { filesChanged.onChanged(engineName) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "EngineFilesChanged for $engineName failed", t)
        }
    }

    /**
     * The one download → verify → extract → atomic-rename pipeline, shared
     * by engine bundles ([installViaDescriptor]) and voice packs
     * ([installPackInternal]).
     *
     * Callers own the paths and the post-extract structural check; everything
     * else — resume, hashing, progress throttling, scratch teardown, install
     * meta, state-flow transitions — happens here so the two install kinds
     * can't drift.
     *
     * @param stateKey key into the per-target [InstallState] flows.
     * @param release drops the native handles on the files an existing
     *        install's swap replaces: the engine, or just the pack.
     * @param label human-readable target name for log lines.
     * @param verify post-extract layout check; [InstallState.Corrupt] tears
     *        the install down and fails.
     * @param ticket the caller's cancel ticket ([cancelInstall]).
     * @param mirror another state flow that shows the progress too: a
     *        pack-based engine's, while its default pack installs.
     *
     * The caller must already hold `installMutex(stateKey)`.
     */
    private fun runArchiveInstall(
        stateKey: String,
        engine: String,
        release: () -> Unit,
        label: String,
        archive: EngineArchive,
        installedSizeBytes: Long,
        finalDir: File,
        scratchDir: File,
        archiveTmp: File,
        ticket: InstallTicket,
        mirror: MutableStateFlow<InstallState>? = null,
        onProgress: (InstallState.Downloading) -> Unit,
        verify: (File) -> InstallState,
    ): Result<Unit> {
        val sf = stateFlow(stateKey)
        fun showProgress(state: InstallState) {
            sf.value = state
            mirror?.value = state
        }

        // Clean up any leftover scratch dir, but KEEP the partial archive —
        // [downloadArchive] knows how to resume from it via HTTP Range
        // requests, and the post-download SHA-256 check guarantees a partial
        // that doesn't match the expected hash is rejected. Reusing the
        // bytes is a big win when a 98 MB Pocket bundle aborts mid-download.
        //
        // A pre-existing finalDir (reinstall/update) is deliberately NOT
        // touched here: the currently-working engine must survive a failed
        // download or extraction. It's moved aside only at the last moment
        // (step 7, [swapIn]) and deleted once the new one is in place. The cost is transient double
        // disk usage during an update (old engine + new scratch); the win is
        // that an aborted update on flaky wifi never leaves the user with no
        // engine at all. The exception is an old install that can't speak,
        // when its space is what the new one lacks ([freeUnusable]).
        if (scratchDir.exists()) scratchDir.deleteRecursively()
        scratchDir.mkdirs()
        archiveTmp.parentFile?.mkdirs()

        // Set once the install can no longer be cancelled, so a later failure
        // is reported as one even if a Cancel was tapped meanwhile.
        var pastCancelPoint = false
        // While the archive downloads: a network failure then may be the
        // background's doing ([InstallStop.backgrounded]).
        var downloading = false
        return try {
            // Cancelled while it waited for the lock: nothing fetched yet.
            ticket.throwIfCancelled()
            // Inside the try: a full disk fails the stamp's write too.
            stampPartial(archiveTmp, archive)
            val totalBytes = archive.sizeBytes

            // 0. Make sure it fits. Peak extra usage is the rest of the
            // download (a resumed partial is already on disk) plus the
            // unpacked files; the archive is deleted only after extraction,
            // and an old install being updated stays until the swap — it's
            // already counted as used, and makes room only when it can't speak
            // ([freeUnusable]). Failing here, before a byte is fetched,
            // beats a raw ENOSPC halfway through a 200 MB download.
            synchronized(spaceLock) {
                requireFreeSpace(label, archive, installedSizeBytes, archiveTmp) { shortBy ->
                    freeUnusable(label, finalDir, shortBy, release, verify)
                }
                stillToWrite[stateKey] = {
                    (archive.sizeBytes - archiveTmp.length()).coerceAtLeast(0L) +
                        (installedSizeBytes - sizeOf(scratchDir)).coerceAtLeast(0L)
                }
            }

            // 1. Download the archive while computing SHA-256 and emitting
            // throttled progress updates.
            showProgress(
                InstallState.Downloading(
                    bytesFetched = 0L,
                    totalBytes = totalBytes,
                    currentFile = ARCHIVE_PROGRESS_LABEL,
                ),
            )

            Log.d(TAG, "Downloading ${archive.url} → ${archiveTmp.absolutePath}")
            val startedAt = System.nanoTime()
            downloading = true
            val fetchedSha = downloadRetrying(label, stateKey, ticket, archive.url, archiveTmp, totalBytes) { fetched ->
                val update = InstallState.Downloading(
                    bytesFetched = fetched,
                    totalBytes = totalBytes,
                    currentFile = ARCHIVE_PROGRESS_LABEL,
                )
                showProgress(update)
                onProgress(update)
            }
            downloading = false

            // 2. Verify archive hash.
            if (!fetchedSha.equals(archive.sha256, ignoreCase = true)) {
                throw IOException(
                    "SHA-256 mismatch for archive $label: " +
                        "expected ${archive.sha256}, got $fetchedSha",
                )
            }

            val fetchedAt = System.nanoTime()

            // 3. Extract. Emit byte-level progress against the catalog's
            // declared installed size — the UI shows a determinate bar for
            // the unpack phase instead of a stuck indeterminate spinner.
            val totalUnpackedBytes = installedSizeBytes
            showProgress(InstallState.Extracting(bytesExtracted = 0L, totalBytes = totalUnpackedBytes))
            extractArchive(archiveTmp, scratchDir, archive.archiveRoot, ticket) { bytes ->
                showProgress(InstallState.Extracting(bytesExtracted = bytes, totalBytes = totalUnpackedBytes))
            }

            val extractedAt = System.nanoTime()

            // The last point a Cancel is honoured: past here the old install
            // is being replaced, and stopping halfway would lose both.
            ticket.throwIfCancelled()
            pastCancelPoint = true

            // 5. Stamp the install meta, recording which catalog entry produced
            // this bundle so [verifyLayout] can tell when the catalog has since
            // changed (URL/sha256 swapped server-side) and surface
            // InstallState.Outdated. Written into the scratch dir, so a failed
            // install never leaves a stale meta behind.
            writeInstallMeta(scratchDir, archive)

            // 6. Layout check, before the swap touches the old install (#141).
            // The archive sha already proved the bytes are correct, so this
            // just confirms the extraction produced the expected layout —
            // defensive against a malformed bundle slipping through. On a
            // failure the scratch dir goes and the old engine keeps working.
            if (verify(scratchDir) is InstallState.Corrupt) {
                throw IOException(
                    "Post-install verification failed for $label: " +
                        "extracted layout missing required files",
                )
            }
            val checkedAt = System.nanoTime()
            // All written; the swap moves the scratch dir the figure is measured from.
            stillToWrite.remove(stateKey)

            // 7. Swap the new bundle in. Only now — with the download,
            // extraction and layout check all passed — does a reinstall or
            // update drop the old working engine. An automatic update swaps
            // only while nothing speaks with the engine (R3 review M1);
            // otherwise the old engine stays, the verified archive stays for
            // the next try (which skips the network), and it's deferred.
            if (!ticket.swap(engine) { swapIn(release, scratchDir, finalDir) }) {
                Log.i(TAG, "Update of $label deferred: $engine is in use")
                scratchDir.deleteRecursively()
                sf.value = if (finalDir.isDirectory) verify(finalDir) else InstallState.NotInstalled
                return Result.failure(InstallDeferredException())
            }

            // 8. Delete the archive — it's served its purpose.
            deletePartial(archiveTmp)

            // One line per install, so a slow "finishing" phase can be
            // pinned on the right step from logcat (#65).
            val ms = { from: Long, to: Long -> (to - from) / 1_000_000L }
            Log.i(
                TAG,
                "Installed $label from ${archive.url.substringAfterLast('/')}: " +
                    "fetch+sha256 ${ms(startedAt, fetchedAt)} ms, " +
                    "unpack ${ms(fetchedAt, extractedAt)} ms, " +
                    "check ${ms(extractedAt, checkedAt)} ms, " +
                    "swap ${ms(checkedAt, System.nanoTime())} ms",
            )
            sf.value = InstallState.Installed
            Result.success(Unit)
        } catch (t: Throwable) {
            // A cancel shows up as InstallCancelledException from a ticket
            // check, or as whatever the read of the stream it closed threw.
            if (!pastCancelPoint && ticket.cancelled) {
                // A user's Cancel deletes what was fetched. An automatic
                // update's stop (Wi-Fi lost, the switch turned off) keeps the
                // stamped partial, so the next unmetered spell resumes it.
                if (ticket.userCancelled) {
                    Log.i(TAG, "Install of $label cancelled")
                    discardLeftovers(scratchDir, archiveTmp)
                } else {
                    Log.i(TAG, "Update of $label stopped; keeping its partial to resume")
                    if (scratchDir.exists()) scratchDir.deleteRecursively()
                }
                sf.value = if (finalDir.isDirectory) verify(finalDir) else InstallState.NotInstalled
                return Result.failure(InstallCancelledException())
            }
            if (downloading && t.isConnectionLoss() && ticket.stop?.backgrounded?.invoke() == true) {
                Log.i(TAG, "Download of $label interrupted in the background; keeping its partial to resume", t)
                if (scratchDir.exists()) scratchDir.deleteRecursively()
                sf.value = if (finalDir.isDirectory) verify(finalDir) else InstallState.NotInstalled
                return Result.failure(InstallInterruptedException())
            }
            Log.w(TAG, "Install of $label failed", t)
            // Past the cancel point the archive has served (a failed layout
            // check or swap would fail the same way from it again).
            if (pastCancelPoint) deletePartial(archiveTmp)
            // Tear down the partial scratch dir (post-extract state is
            // unrecoverable), but KEEP the partial archive on disk so the
            // user's next attempt can resume the download instead of
            // restarting the 98 MB Pocket pull from scratch. The
            // [downloadArchive] resume path re-hashes existing bytes, so
            // a mid-stream corruption can't slip through.
            //
            // Exceptions: a SHA-256 mismatch means the partial bytes are
            // known-bad (detected by the IOException message produced in
            // step 2 above), and a full disk means every resume would fail
            // the same way while the partial holds the space hostage — wipe
            // the archive in both cases.
            val outOfSpace = t.isOutOfSpace()
            if (outOfSpace ||
                (t is IOException && t.message?.contains("mismatch", ignoreCase = true) == true)
            ) {
                deletePartial(archiveTmp)
            }
            if (scratchDir.exists()) scratchDir.deleteRecursively()
            val error: IOException = when {
                t is InstallException -> t
                outOfSpace -> InstallException(InstallFailure.NO_SPACE, NO_SPACE_MESSAGE, t)
                t.isConnectionLoss() -> InstallException(InstallFailure.CONNECTION, CONNECTION_MESSAGE, t)
                t is IOException -> t
                else -> IOException(t)
            }
            sf.value = InstallState.Failed(
                reason = error.message ?: t::class.java.simpleName,
                failure = (error as? InstallException)?.failure,
                partialDownloadBytes = if (archiveTmp.isFile) archiveTmp.length() else 0L,
            )
            Result.failure(error)
        } finally {
            stillToWrite.remove(stateKey)
        }
    }

    /**
     * Throw [InstallFailure.NO_SPACE] unless the volume holding [archiveTmp]
     * has room for the rest of [archive]'s download plus [installedSizeBytes]
     * unpacked, with [FREE_SPACE_MARGIN_BYTES] left over for the app's own
     * databases and caches and for what the other running installs still
     * have to write ([stillToWrite]). [makeRoom] is asked once for the missing bytes.
     */
    private fun requireFreeSpace(
        label: String,
        archive: EngineArchive,
        installedSizeBytes: Long,
        archiveTmp: File,
        makeRoom: (shortBy: Long) -> Unit,
    ) {
        val alreadyDownloaded = if (archiveTmp.isFile) archiveTmp.length() else 0L
        val remaining = (archive.sizeBytes - alreadyDownloaded).coerceAtLeast(0L)
        val needed = remaining + installedSizeBytes + FREE_SPACE_MARGIN_BYTES
        fun available() =
            usableSpaceBytes(archiveTmp.parentFile ?: filesDir.get()) - stillToWrite.values.sumOf { it() }
        val shortBy = needed - available()
        if (shortBy > 0L) makeRoom(shortBy)
        val available = available()
        if (available < needed) {
            Log.w(TAG, "Not enough space for $label: need $needed bytes, $available available")
            throw InstallException(InstallFailure.NO_SPACE, NO_SPACE_MESSAGE)
        }
    }

    /**
     * Delete the files of the old install in [finalDir] when they can't speak
     * (a Pocket download from 1.3.x, 225 MB; a damaged one) and hold the
     * [shortBy] bytes its replacement lacks (#424). Someone updating from
     * 1.3.x with a nearly full phone was otherwise stuck: setup covers the
     * app, so nothing in it could remove the old download. An install that
     * speaks is never touched, nor one whose files wouldn't be enough.
     *
     * The install meta stays, so if the download then fails the engine still
     * reads as an update to take ([InstallState.Outdated], not usable), as
     * before.
     */
    private fun freeUnusable(
        label: String,
        finalDir: File,
        shortBy: Long,
        release: () -> Unit,
        verify: (File) -> InstallState,
    ) {
        val files = finalDir.listFiles().orEmpty().filter { it.name != INSTALL_META_FILENAME }
        val size = files.sumOf(::sizeOf)
        if (size < shortBy || verify(finalDir).isUsableOnDisk) return
        Log.i(TAG, "Deleting the old $label ($size bytes): it can't speak, and its replacement is $shortBy bytes short")
        // Nothing can have loaded it, but files are never deleted while mapped.
        try {
            release()
        } catch (t: Throwable) {
            Log.w(TAG, "Release of $label failed", t)
        }
        files.forEach { it.deleteRecursively() }
    }

    /**
     * Move the finished [scratchDir] to [finalDir], crash-safe (#119
     * CORRECT-16). An old install moves aside to `<final>.old` first and is
     * deleted only once the new one is in place, so whenever the process
     * dies one whole copy is either at [finalDir] or at `.old`, where
     * [sweepStaleScratch] puts it back. Renames within one directory, so each
     * step is a single atomic inode flip. If the new copy can't move in, the
     * old one moves back and the user keeps a working engine.
     *
     * The engine is released only after both renames (#313 L6). Released
     * first, a request waiting on the engine could load it again in the gap
     * between the renames: find no folder, or read the old `bundle.json` with
     * the new graphs. A rename doesn't disturb the old files' open handles
     * and mmaps, so the loaded engine keeps reading the old copy at `.old`
     * until the release; the next load reads the new one. `.old` is deleted
     * after the release.
     */
    private fun swapIn(release: () -> Unit, scratchDir: File, finalDir: File) {
        val old = movedAside(finalDir)
        // A copy a failed delete left behind; the move aside needs the name.
        if (!discardMovedAside(finalDir)) throw IOException("Could not delete ${old.absolutePath}")
        val replacing = finalDir.exists()
        if (replacing && !renameDir(finalDir, old)) {
            throw IOException("Could not move ${finalDir.absolutePath} aside")
        }
        if (!renameDir(scratchDir, finalDir)) {
            if (old.exists() && !renameDir(old, finalDir)) {
                Log.w(TAG, "Could not move ${old.absolutePath} back; the next start restores it")
            }
            throw IOException("Could not rename ${scratchDir.absolutePath} to ${finalDir.absolutePath}")
        }
        if (replacing) {
            try {
                release()
            } catch (_: Throwable) {
                // Best effort — release() should be idempotent and
                // exception-free, but a faulty native build shouldn't
                // block a reinstall.
            }
        }
        if (old.exists() && !old.deleteRecursively()) {
            Log.w(TAG, "Could not delete all of ${old.absolutePath}; the next start retries")
        }
    }

    /** Where [swapIn] moves an install aside. */
    private fun movedAside(finalDir: File): File = File(finalDir.parentFile, finalDir.name + OLD_SUFFIX)

    /**
     * Get [finalDir]'s moved-aside copy out of the way: delete it, or, when
     * some of it won't go, rename it to a `.tmp` name, which the startup
     * sweep deletes and never restores. False when neither works. An
     * uninstall runs this before deleting [finalDir]: a `.old` left with
     * [finalDir] gone would be put back at the next start.
     */
    private fun discardMovedAside(finalDir: File): Boolean {
        val old = movedAside(finalDir)
        if (!old.exists() || old.deleteRecursively()) return true
        Log.w(TAG, "Could not delete all of ${old.absolutePath}; renaming it for the next start's sweep")
        return renameDir(old, File(old.parentFile, "${old.name}-${System.nanoTime()}.tmp"))
    }

    /** The bytes of [file], or of every file under it. */
    private fun sizeOf(file: File): Long = file.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** [File.renameTo]; a seam so tests can stop the swap between its steps. */
    internal open fun renameDir(from: File, to: File): Boolean = from.renameTo(to)

    /**
     * Bytes this app may still write on [dir]'s volume. A seam so tests can
     * simulate a full disk.
     */
    internal open fun usableSpaceBytes(dir: File): Long = dir.usableSpace

    /** Delete a failed install's scratch dir and partial archive. */
    private fun discardLeftovers(scratchDir: File, archiveTmp: File) {
        if (scratchDir.exists()) scratchDir.deleteRecursively()
        deletePartial(archiveTmp)
    }

    /**
     * Record beside [archiveTmp] which download its bytes belong to
     * (`<name>.archive.sha256`), so a partial can outlive the process
     * ([sweepStaleScratch]) and still never be resumed against a different
     * download (#313 M7a). A partial whose stamp names another sha is
     * deleted first: the catalog changed since it was fetched. One with no
     * stamp is kept: only a hand-placed file lacks one, since every
     * download stamps before its first byte, and the sha check after the
     * download rejects wrong bytes anyway.
     */
    private fun stampPartial(archiveTmp: File, archive: EngineArchive) {
        val stamp = stampFor(archiveTmp)
        val stamped = if (stamp.isFile) stamp.readText().trim() else null
        if (stamped != null && !stamped.equals(archive.sha256, ignoreCase = true) && archiveTmp.exists()) {
            Log.i(TAG, "Discarding ${archiveTmp.name}: it was fetched for another catalog download")
            archiveTmp.delete()
        }
        stamp.writeText(archive.sha256)
    }

    /** A partial download's stamp ([stampPartial]). */
    private fun stampFor(archiveTmp: File): File =
        File(archiveTmp.parentFile, archiveTmp.name.removeSuffix(PARTIAL_SUFFIX) + STAMP_SUFFIX)

    /** Delete a partial download and its stamp. */
    private fun deletePartial(archiveTmp: File) {
        if (archiveTmp.exists()) archiveTmp.delete()
        stampFor(archiveTmp).delete()
    }

    /**
     * Whether [partial] can still be resumed: [archive] is the catalog's
     * current download for its target (null when the target left the catalog
     * or its language is hidden), its stamp names that download, and it was
     * written to within [PARTIAL_KEEP_MS].
     */
    private fun resumable(partial: File, archive: EngineArchive?, now: Long): Boolean {
        if (archive == null || !partial.isFile || now - partial.lastModified() > PARTIAL_KEEP_MS) return false
        val stamp = stampFor(partial)
        return stamp.isFile && stamp.readText().trim().equals(archive.sha256, ignoreCase = true)
    }

    /**
     * Construction-time cleanup under `engines/` and each engine's `packs/`.
     * Safe because nothing can be installing yet: this is the process's only
     * installer and it isn't constructed. Only lists two directory levels, so
     * it's cheap on whichever thread Hilt builds us.
     *
     * - A `<name>.old` (an install the process died while swapping out,
     *   [swapIn]) moves back to `<name>` when that's missing, else it goes.
     * - A partial download (`<name>.archive.tmp`) stays while its target is
     *   still in the catalog and offered, its stamp names the catalog's
     *   current download, and it was written within [PARTIAL_KEEP_MS] (#313
     *   M7a). A download the phone froze or killed in the background then
     *   resumes where it stopped when the user taps it again. Any other
     *   partial goes, with its stamp: after a restart no screen offers
     *   "Remove download" for it, so one the user has walked away from
     *   mustn't hold up to ~200 MB for good.
     * - A stamp whose partial is gone goes too.
     * - Scratch dirs and any other `*.tmp` (a half-extracted bundle, a stuck
     *   `.old` renamed for deletion) go.
     */
    private fun sweepStaleScratch() {
        val enginesRoot = File(filesDir.get(), "engines")
        val engineDirs = enginesRoot.listFiles()?.filter { it.isDirectory } ?: return
        val now = System.currentTimeMillis()
        sweepDir(enginesRoot, now) { name ->
            EngineCatalog.byName(name)?.takeIf { !it.isPackBased && !HiddenLanguages.hidesEngine(name) }?.archive
        }
        for (engineDir in engineDirs) {
            sweepDir(File(engineDir, PACKS_DIR_NAME), now) { id ->
                VoicePackCatalog.byId(id)?.takeIf { it.engine == engineDir.name && !HiddenLanguages.hidesPack(id) }?.archive
            }
        }
    }

    /** [sweepStaleScratch] for one directory; [currentArchive] is a target's catalog download, null if none. */
    private fun sweepDir(parent: File, now: Long, currentArchive: (String) -> EngineArchive?) {
        for (leftover in parent.listFiles().orEmpty()) {
            val name = leftover.name
            when {
                name.endsWith(OLD_SUFFIX) -> {
                    val final = File(parent, name.removeSuffix(OLD_SUFFIX))
                    if (!final.exists()) {
                        Log.i(TAG, "Restoring ${final.absolutePath}, cut off mid-update")
                        // The only copy: never deleted, retried next start.
                        if (!leftover.renameTo(final)) Log.w(TAG, "Could not restore ${final.absolutePath}")
                        continue
                    }
                }
                name.endsWith(PARTIAL_SUFFIX) -> {
                    if (resumable(leftover, currentArchive(name.removeSuffix(PARTIAL_SUFFIX)), now)) {
                        Log.i(TAG, "Keeping ${leftover.absolutePath} (${leftover.length()} bytes) to resume")
                        continue
                    }
                    Log.i(TAG, "Removing stale partial download ${leftover.absolutePath}")
                    leftover.deleteRecursively()
                    stampFor(leftover).delete()
                    continue
                }
                name.endsWith(STAMP_SUFFIX) -> {
                    if (!File(parent, name.removeSuffix(STAMP_SUFFIX) + PARTIAL_SUFFIX).exists()) leftover.delete()
                    continue
                }
                !name.endsWith(".tmp") -> continue
            }
            Log.i(TAG, "Removing stale install leftover ${leftover.absolutePath}")
            leftover.deleteRecursively()
        }
    }

    /**
     * Remove [engineName] from disk. Releases the engine's native handle
     * first so we never delete files that are still mmap'd.
     *
     * Idempotent — calling uninstall on an engine that isn't installed is
     * a successful no-op.
     */
    open suspend fun uninstall(engineName: String): Result<Unit> = withContext(Dispatchers.IO) {
        val descriptor = EngineCatalog.byName(engineName)
            ?: return@withContext Result.failure(IOException("Unknown engine: $engineName"))
        val packKeys = VoicePackCatalog.forEngine(descriptor.name).map { packStateKey(it.id) }

        // An install still running would put files back after the delete
        // (#119 CORRECT-5), so stop it and wait for its lock. Engine first,
        // then its packs: the order every caller takes them in.
        cancelTarget(engineName)
        packKeys.forEach(::cancelTarget)
        withLocks(listOf(engineName) + packKeys) {
            try {
                // Release first — deleting an mmap'd file can leak the mapping
                // on some Android versions, even though the file system entry
                // disappears immediately. Only this engine: release() is
                // idempotent if it isn't loaded, and other engines keep reading.
                engineHandle.release(engineName)

                val dir = engineDirFor(engineName)
                if (!discardMovedAside(dir)) throw IOException("Could not delete ${movedAside(dir).absolutePath}")
                if (dir.exists() && !dir.deleteRecursively()) {
                    throw IOException("Could not delete ${dir.absolutePath}")
                }
                // Also clean any stale scratch dir + partial archive lying around.
                discardLeftovers(scratchDirFor(engineName), archiveTmpFor(engineName))

                stateFlow(engineName).value = InstallState.NotInstalled
                packKeys.forEach { stateFlow(it).value = InstallState.NotInstalled }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Uninstall of $engineName failed", t)
                Result.failure(if (t is IOException) t else IOException(t))
            }
        }
    }

    /** Run [block] holding the install locks of [keys], taken in that order. */
    private suspend fun <T> withLocks(keys: List<String>, block: suspend () -> T): T =
        if (keys.isEmpty()) block() else installMutex(keys.first()).withLock { withLocks(keys.drop(1), block) }

    /**
     * Inspect the on-disk engine bundle and return the matching state.
     * Cheap — does not re-hash files, only checks presence of the well-
     * known top-level layout. Used by the UI to populate the Engines
     * screen on first composition.
     */
    open suspend fun verify(engineName: String): InstallState {
        val descriptor = EngineCatalog.byName(engineName) ?: return InstallState.NotInstalled
        return verifyDescriptor(descriptor)
    }

    /**
     * Whether [engineName]'s files on disk can speak now: [verify], except
     * that mid-install it checks the disk rather than reporting the download.
     * An update leaves the old files working until its final swap, so their
     * voices stay in the pickers meanwhile (#119 CORRECT-6).
     */
    open suspend fun usableOnDisk(engineName: String): Boolean {
        val state = verify(engineName)
        if (!state.isInFlight) return state.isUsableOnDisk
        val descriptor = EngineCatalog.byName(engineName) ?: return false
        return withContext(Dispatchers.IO) { probeEngine(descriptor).isUsableOnDisk }
    }

    /** [usableOnDisk] for the voice pack [packId]. */
    open suspend fun packUsableOnDisk(packId: String): Boolean {
        val state = verifyPack(packId)
        if (!state.isInFlight) return state.isUsableOnDisk
        val pack = VoicePackCatalog.byId(packId) ?: return false
        return withContext(Dispatchers.IO) { probePack(pack).isUsableOnDisk }
    }

    /**
     * Every catalog engine and voice pack on disk, with the download its
     * `.install_meta.json` records ([InstalledBundle]). A missing meta reads
     * as unknown rather than being stamped as current.
     */
    open suspend fun installedBundles(): List<InstalledBundle> = withContext(Dispatchers.IO) {
        val targets =
            EngineCatalog.all.filter { !it.isPackBased }
                .map { Triple(it.name, engineDirFor(it.name), it.archive) } +
                VoicePackCatalog.all.map { Triple("${it.engine}:${it.id}", packDirFor(it), it.archive) }
        targets.filter { (_, dir, _) -> dir.isDirectory }
            .map { (name, dir, archive) ->
                val meta = runCatching {
                    org.json.JSONObject(File(dir, INSTALL_META_FILENAME).readText())
                }.getOrNull()
                InstalledBundle(
                    name = name,
                    installedUrl = meta?.optString("archive_url")?.takeIf { it.isNotEmpty() },
                    installedSha256 = meta?.optString("archive_sha256")?.takeIf { it.isNotEmpty() },
                    catalog = archive,
                )
            }
    }

    /**
     * Pocket's offered built-in voices present on disk, by key
     * ([PocketVoiceFiles.presentKeys]). An older download that still verifies
     * (Outdated) carries fewer voices than the catalog offers (#45).
     */
    open suspend fun pocketVoiceKeys(): Set<String> = withContext(Dispatchers.IO) {
        PocketVoiceFiles.presentKeys(engineDirFor(PocketVoiceCatalog.ENGINE))
    }

    /** [pocketVoiceKeys] for a Pocket language [engine] (#175: the shared voices). */
    open suspend fun pocketLanguageVoiceKeys(engine: String): Set<String> = withContext(Dispatchers.IO) {
        PocketVoiceFiles.presentKeys(engineDirFor(engine), PocketLanguages.byEngine(engine)!!.voiceKeys)
    }

    /**
     * Test-friendly verify that operates against a caller-supplied
     * descriptor. Production code paths must go through [verify].
     *
     * Delegates to [verifyLayout], which dispatches to the per-engine
     * structural check for the descriptor's engine name.
     */
    internal suspend fun verifyDescriptor(descriptor: EngineDescriptor): InstallState =
        withContext(Dispatchers.IO) {
            publishProbe(descriptor.name) { probeEngine(descriptor) }
        }

    private fun probeEngine(descriptor: EngineDescriptor): InstallState {
        val dir = engineDirFor(descriptor.name)
        return if (!dir.isDirectory) InstallState.NotInstalled else verifyLayout(descriptor, dir)
    }

    /**
     * Engine twin of [discardPackDownload]: delete a failed install's partial
     * archive and scratch dir, then re-probe. A pack-based engine's card
     * installs a pack ([enginePackOf]), so that's whose leftovers go.
     */
    open suspend fun discardDownload(engineName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val descriptor = EngineCatalog.byName(engineName)
                ?: return@withContext Result.failure(IOException("Unknown engine: $engineName"))
            enginePackOf(engineName)?.let { packId ->
                discardPackDownload(packId).onFailure { return@withContext Result.failure(it) }
            }
            installMutex(engineName).withLock {
                discardLeftovers(scratchDirFor(engineName), archiveTmpFor(engineName))
                stateFlow(engineName).value = probeEngine(descriptor)
            }
            Result.success(Unit)
        }

    /**
     * Publish a disk probe to [key]'s state flow — unless an install or
     * uninstall of that target holds its lock. That operation owns the flow
     * until it finishes: mid-download the new files aren't on disk yet, so a
     * probe would read NotInstalled and wipe the progress off every screen
     * showing it (and offer an Install that would queue a second download).
     * In that case the live state is returned untouched.
     *
     * Nor does a probe replace a Failed (#144, Max 2026-11-04: an error stays
     * until the user dismisses it). The caller still gets the disk's answer:
     * after a failed update the old files speak, and the voice lists need to
     * know. Failed clears only on the user's action: a new install, Remove
     * download or the card's Dismiss ([discardDownload] /
     * [discardPackDownload]), an uninstall, a Cancel, or [overFailed] for a
     * pack the user installed or removed. An app restart starts every flow
     * from the disk again.
     */
    private inline fun publishProbe(
        key: String,
        overFailed: Boolean = false,
        probe: () -> InstallState,
    ): InstallState {
        val mutex = installMutex(key)
        if (!mutex.tryLock()) return stateFlow(key).value
        try {
            val computed = probe()
            val flow = stateFlow(key)
            if (overFailed || flow.value !is InstallState.Failed) flow.value = computed
            return computed
        } finally {
            mutex.unlock()
        }
    }

    // -- internals ---------------------------------------------------------

    private fun stateFlow(engineName: String): MutableStateFlow<InstallState> {
        synchronized(statesLock) {
            states[engineName]?.let { return it }
            // Initialise from disk so observers see a meaningful starting state.
            // verify() will refine it asynchronously, but for the synchronous
            // path used here we just check the target's directory exists: a
            // pack's own, under its engine (#307 L13).
            val pack = if (engineName.startsWith(PACK_STATE_PREFIX)) {
                VoicePackCatalog.byId(engineName.removePrefix(PACK_STATE_PREFIX))
            } else {
                null
            }
            val dir = pack?.let(::packDirFor) ?: engineDirFor(engineName)
            val initial = if (dir.isDirectory) {
                InstallState.Installed
            } else {
                InstallState.NotInstalled
            }
            val sf = MutableStateFlow<InstallState>(initial)
            states[engineName] = sf
            return sf
        }
    }

    private fun engineDirFor(engineName: String): File =
        File(filesDir.get(), "engines/$engineName")

    private fun scratchDirFor(engineName: String): File =
        File(filesDir.get(), "engines/$engineName.tmp")

    private fun archiveTmpFor(engineName: String): File =
        File(filesDir.get(), "engines/$engineName.archive.tmp")

    /** `engines/<engine>/packs/` — the parent every pack of one engine shares. */
    private fun packsRootFor(pack: VoicePack): File =
        File(filesDir.get(), "engines/${pack.engine}/$PACKS_DIR_NAME")

    private fun packDirFor(pack: VoicePack): File = File(packsRootFor(pack), pack.id)

    private fun packScratchDirFor(pack: VoicePack): File =
        File(packsRootFor(pack), "${pack.id}.tmp")

    private fun packArchiveTmpFor(pack: VoicePack): File =
        File(packsRootFor(pack), "${pack.id}.archive.tmp")

    /**
     * State-flow key for a voice pack. Prefixed so a pack id can never
     * collide with an engine name in the shared [states] map.
     */
    private fun packStateKey(packId: String): String = "$PACK_STATE_PREFIX$packId"

    /**
     * [downloadArchive], tried again after a pause when the connection drops
     * (#349): up to [downloadRetryPausesMs]' size more times, each resuming
     * from the partial the last try left. Only a user's download retries; an
     * automatic update (a [InstallTicket.stop]) has [AutoUpdates]' own retry.
     * A Cancel, an HTTP error, a full disk or a wrong download never retries.
     * The target's state stays on its download progress meanwhile.
     */
    private fun downloadRetrying(
        label: String,
        stateKey: String,
        ticket: InstallTicket,
        url: String,
        target: File,
        totalBytes: Long,
        onProgress: (Long) -> Unit,
    ): String {
        var retries = 0
        while (true) {
            try {
                return downloadArchive(stateKey, ticket, url, target, totalBytes, onProgress)
            } catch (e: IOException) {
                val pause = downloadRetryPausesMs.getOrNull(retries)
                if (pause == null || ticket.stop != null || ticket.cancelled || !e.isConnectionLoss()) throw e
                retries++
                Log.i(TAG, "Download of $label dropped (${e.javaClass.simpleName}); retry $retries in $pause ms")
                pauseBeforeRetry(pause, ticket)
            }
        }
    }

    /** The pauses before each automatic retry of a dropped download; a seam for tests. */
    internal open val downloadRetryPausesMs: List<Long> get() = DOWNLOAD_RETRY_PAUSES_MS

    /** Wait [ms], stopping at once for a Cancel. */
    private fun pauseBeforeRetry(ms: Long, ticket: InstallTicket) {
        val end = System.nanoTime() + ms * 1_000_000L
        while (true) {
            ticket.throwIfCancelled()
            val left = (end - System.nanoTime()) / 1_000_000L
            if (left <= 0L) return
            Thread.sleep(minOf(left, RETRY_POLL_MS))
        }
    }

    /**
     * Stream the archive at [url] to [target] via [httpFetcher], computing
     * SHA-256 incrementally and emitting throttled byte-count updates via
     * [onProgress].
     *
     * **Resume support.** If [target] already exists from a prior aborted
     * download, the request includes a `Range: bytes=N-` header and the
     * remote bytes are appended. The existing partial file is re-hashed
     * into the running SHA-256 first so the final digest still matches
     * the full archive. If the server doesn't honor Range (HTTP 200
     * response with the full body), the partial is discarded and the
     * download restarts from scratch — same final outcome, just without
     * the resume win.
     *
     * Progress is throttled to one emission per ~1% of [totalBytes] (or per
     * ~256 KB, whichever is coarser) so the StateFlow consumer isn't
     * flooded with thousands of updates per second on fast connections.
     *
     * @return hex-encoded SHA-256 of the downloaded bytes (lowercase).
     */
    private fun downloadArchive(
        stateKey: String,
        ticket: InstallTicket,
        url: String,
        target: File,
        totalBytes: Long,
        onProgress: (Long) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val emitThreshold = maxOf(totalBytes / 100L, PROGRESS_MIN_BYTES)
        // Look for a partial download from a previous attempt. If the file
        // exists and is non-empty we'll try to resume; the server may decline.
        val partialBytes = if (target.isFile) target.length() else 0L
        // A previous attempt may have downloaded the WHOLE archive and then
        // failed later (e.g. disk full during extraction — the catch keeps
        // the archive). Requesting `Range: bytes=<totalBytes>-` gets HTTP 416
        // from any spec-compliant server, which would brick every retry.
        // Skip the network entirely and just hash what's on disk: the SHA
        // check upstream accepts good bytes, and wipes bad/oversized ones so
        // the next attempt starts clean.
        if (totalBytes > 0L && partialBytes >= totalBytes) {
            Log.d(TAG, "Archive already fully on disk ($partialBytes bytes); skipping download")
            target.inputStream().use { existing ->
                val rb = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = existing.read(rb)
                    if (n == -1) break
                    digest.update(rb, 0, n)
                }
            }
            onProgress(partialBytes)
            return digest.digest().toHex()
        }
        // Ask the server for the remaining bytes. The fetcher returns
        // `startedAtBytes` so we can tell whether the resume was honored
        // (206) or the server gave us the whole body (200).
        try {
            val rangeResult = httpFetcher.openRange(url, partialBytes) { abort ->
                liveDownloads[stateKey] = abort
                ticket.stop?.attach(abort)
                // A cancel that landed before this had nothing to abort, and
                // disconnecting before connect() wouldn't stop the connect.
                ticket.throwIfCancelled()
            }
            val rangeStart = rangeResult.startedAtBytes
            liveDownloads[stateKey] = rangeResult.abort
            ticket.stop?.attach(rangeResult.abort)
            rangeResult.stream.use { input ->
                // Same race as above, for a fetcher that has no onConnection.
                ticket.throwIfCancelled()
                // Decide write mode based on whether the server honored Range.
                //   resumeOk = server responded 206 starting at our offset
                //   else     = server ignored Range; restart from zero
                val resumeOk = partialBytes > 0L && rangeStart == partialBytes
                if (resumeOk) {
                    // Re-hash the existing partial bytes into the running digest.
                    // Streaming through the same buffer keeps memory bounded; this
                    // is one extra disk read of the partial file (typically tens
                    // of MB at most), no extra network use.
                    target.inputStream().use { existing ->
                        val rb = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val n = existing.read(rb)
                            if (n == -1) break
                            digest.update(rb, 0, n)
                        }
                    }
                    Log.d(TAG, "Resuming download of $url from $partialBytes / $totalBytes bytes")
                } else if (partialBytes > 0L) {
                    // Range not honored — discard partial bytes; the server is
                    // sending us the full body and writing into a non-empty file
                    // would corrupt the archive.
                    Log.d(TAG, "Server ignored Range for $url; restarting download")
                    target.delete()
                }
                var bytesSoFar = if (resumeOk) partialBytes else 0L
                var bytesSinceEmit = 0L
                // Append in resume mode, truncate-and-write otherwise.
                java.io.FileOutputStream(target, /* append = */ resumeOk).use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        ticket.throwIfCancelled()
                        if (read == -1) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        bytesSoFar += read
                        // Well past the catalog's size it can't be the archive (Fa L13): stop,
                        // and the SHA-256 check rejects and deletes it. A margin, not the
                        // exact size: the hash is what proves the bytes, and a size a little
                        // off in the catalog mustn't break every download of it.
                        if (totalBytes > 0L && bytesSoFar > totalBytes + totalBytes / SIZE_MARGIN_DIVISOR) {
                            Log.w(TAG, "Over 10% more than the expected $totalBytes bytes from $url; stopping")
                            break
                        }
                        bytesSinceEmit += read
                        if (bytesSinceEmit >= emitThreshold) {
                            onProgress(bytesSoFar)
                            bytesSinceEmit = 0L
                        }
                    }
                }
                // Final emission so the bar reaches 100% before we flip to Extracting.
                onProgress(bytesSoFar)
            }
        } catch (e: IOException) {
            throw if (e.isEarlyClose()) {
                java.net.SocketException("Connection closed before the download's end").apply { initCause(e) }
            } else {
                e
            }
        } finally {
            // One install per target at a time (its mutex), so this is ours.
            liveDownloads.remove(stateKey)
            ticket.stop?.attach(null)
        }
        return digest.digest().toHex()
    }

    /**
     * Extract a tar.gz or tar.bz2 [archiveFile] into [destDir]. Strips the leading
     * [archiveRoot] prefix from each entry path (so an archive containing
     * `pocket-tts-en/bundle.json` produces
     * `${destDir}/bundle.json`).
     *
     * Skips directory entries (parent dirs are mkdirs'd implicitly).
     * Rejects entries whose normalized path would escape [destDir]
     * (zip-slip protection).
     */
    private fun extractArchive(
        archiveFile: File,
        destDir: File,
        archiveRoot: String,
        ticket: InstallTicket,
        onProgress: (bytesExtracted: Long) -> Unit = {},
    ) {
        val destCanonical = destDir.canonicalPath
        // Throttle progress emissions to ~every 1 MB so the StateFlow isn't
        // flooded during the unpack of a large bundle. The download
        // path uses the same shape.
        var bytesWritten = 0L
        var bytesSinceLastEmit = 0L
        val emitThreshold = 1024L * 1024L
        BufferedInputStream(archiveFile.inputStream()).use { fileIn ->
            // Detect compression format by magic bytes:
            //   gzip:  0x1F 0x8B  (java.util.zip — native zlib, ~5× faster)
            //   bzip2: 'B' 'Z'    (Apache Commons — pure Java, slow)
            // Falling back to bzip2 only if magic doesn't match either —
            // covers older v0..v14 bundles already in the wild, plus new
            // v15+ tar.gz bundles transparently.
            fileIn.mark(2)
            val b0 = fileIn.read()
            val b1 = fileIn.read()
            fileIn.reset()
            val decompressed: java.io.InputStream = when {
                b0 == 0x1F && b1 == 0x8B -> GZIPInputStream(fileIn)
                b0 == 'B'.code && b1 == 'Z'.code -> BZip2CompressorInputStream(fileIn)
                else -> throw IOException(
                    "Unrecognised archive format (first two bytes: " +
                        "0x${b0.toString(16)} 0x${b1.toString(16)}) — expected gzip or bzip2",
                )
            }
            decompressed.use { compIn ->
                TarArchiveInputStream(compIn).use { tarIn ->
                    while (true) {
                        ticket.throwIfCancelled()
                        val entry = tarIn.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val rawName = entry.name
                        // Strip the wrapper directory if it matches; otherwise
                        // keep the entry path as-is. Empty archiveRoot means
                        // "no stripping".
                        val relPath = when {
                            archiveRoot.isEmpty() -> rawName
                            rawName.startsWith(archiveRoot) -> rawName.removePrefix(archiveRoot)
                            else -> rawName
                        }
                        if (relPath.isEmpty()) continue

                        val outFile = File(destDir, relPath)
                        val outCanonical = outFile.canonicalPath
                        // Zip-slip: refuse any entry whose canonical path
                        // lands outside destDir. catches `../../etc/passwd`-
                        // style escapes in adversarial archives.
                        if (!outCanonical.startsWith(destCanonical + File.separator) &&
                            outCanonical != destCanonical
                        ) {
                            throw IOException(
                                "Tar entry escapes destination directory: $rawName " +
                                    "→ $outCanonical (dest=$destCanonical)",
                            )
                        }
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { out ->
                            val buf = ByteArray(BUFFER_SIZE)
                            while (true) {
                                ticket.throwIfCancelled()
                                val read = tarIn.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                bytesWritten += read
                                bytesSinceLastEmit += read
                                if (bytesSinceLastEmit >= emitThreshold) {
                                    onProgress(bytesWritten)
                                    bytesSinceLastEmit = 0L
                                }
                            }
                        }
                    }
                }
            }
        }
        // Final emission so the UI bar lands at the actual extracted total
        // before we transition to Installed (or, when the bundle's actual
        // unpacked size differs slightly from the descriptor's declared
        // installedSizeBytes, so the bar doesn't freeze short of 100%).
        onProgress(bytesWritten)
    }

    /**
     * Dispatch the post-extract structural check based on the engine
     * family. Each family has its own on-disk layout: Pocket's 5 graphs,
     * sentencepiece tokenizer and npy BOS embedding; a pack-based engine's
     * one directory per voice pack. Adding a new engine family means adding
     * a branch here.
     */
    private fun verifyLayout(descriptor: EngineDescriptor, dir: File): InstallState {
        // Pack-based engines keep nothing at the engine root — their payload
        // is one directory per installed voice pack, each with its own
        // install meta. "Installed" means at least one pack is usable; update
        // detection is per pack (see [verifyPackLayout]), so the engine-level
        // meta check is deliberately skipped.
        if (descriptor.isPackBased) return verifyPackBasedEngineLayout(descriptor, dir)

        // First check whether the on-disk bundle matches the current
        // catalog entry. If the catalog has been updated server-side
        // since the last install (new URL / new sha256), surface that
        // before running the layout check. The structural check would
        // otherwise return Installed and hide the available update.
        val outdated = checkInstallMeta(descriptor.archive, dir)

        val layout = when (descriptor.name) {
            "pocket-tts-en-v2026_04", in PocketLanguages.engineNames ->
                verifyPocketLayout(dir, PocketLanguages.defaultVoiceKeyFor(descriptor.name))
            SmallPocket.ENGINE -> verifyPocketLayout(dir, PocketVoiceFiles.DEFAULT_KEY)
            // Unknown engine — no layout we know how to verify. Treat as
            // corrupt so the UI steers the user to reinstall rather than
            // silently reporting a non-existent engine as Installed.
            else                       -> InstallState.Corrupt
        }
        // An older download the engine can't speak from (a Pocket bundle before
        // v35, #241) is still an update, not a damaged install: the update
        // replaces it either way.
        return outdated?.copy(usable = layout == InstallState.Installed) ?: layout
    }

    /**
     * Pack-based engine layout: `packs/<packId>/` with a usable pack in it.
     *
     * Returns [InstallState.NotInstalled] — not Corrupt — when the packs dir
     * is absent or holds no usable pack: an engine whose only pack was
     * uninstalled hasn't broken, it just has nothing to speak with, and the
     * UI's "install" affordance is the right next step. A pack directory that
     * exists but fails its own layout check makes the engine Corrupt so the
     * user is steered to reinstall that pack.
     *
     * Unknown pack directories (a pack removed from the catalog in a newer
     * app version) are ignored rather than treated as corruption.
     */
    private fun verifyPackBasedEngineLayout(
        descriptor: EngineDescriptor,
        dir: File,
    ): InstallState {
        val packsDir = File(dir, PACKS_DIR_NAME)
        if (!packsDir.isDirectory) return InstallState.NotInstalled
        val known = VoicePackCatalog.forEngine(descriptor.name)
        var sawCorrupt = false
        for (pack in known) {
            val packDir = File(packsDir, pack.id)
            if (!packDir.isDirectory) continue
            // Installed, or a whole Outdated pack (a soft update prompt on
            // it), can synthesize right now; a damaged one can't.
            if (verifyPackLayout(pack, packDir).isUsableOnDisk) return InstallState.Installed
            sawCorrupt = true
        }
        return if (sawCorrupt) InstallState.Corrupt else InstallState.NotInstalled
    }

    /**
     * Pocket TTS layout: the ONNX graphs bundle.json names + tokenizer.model +
     * bos_before_voice.npy + bundle.json, and the speaker projection that turns
     * the APK's shared latents into this engine's voices (engines release v35,
     * #203). No voice encoder may be there (#241, and #219 for the small
     * models): a download from before v35 carries one, and its own voices,
     * which the app no longer reads, so it can't speak.
     */
    private fun verifyPocketLayout(dir: File, defaultVoiceKey: String): InstallState {
        // Always-present, variant-independent files. The 4 ONNX filenames are
        // variant-specific (declared in bundle.json's `onnx_files` block) and
        // checked separately below.
        val requiredFiles = listOf(
            "tokenizer.model",
            "bos_before_voice.npy",
            "bundle.json",
        )
        for (name in requiredFiles) {
            val f = File(dir, name)
            if (!f.isFile || f.length() == 0L) return InstallState.Corrupt
        }
        // Read the onnx filenames from bundle.json. Parse failure ⇒ corrupt.
        val bundleSpec = runCatching {
            app.marmalade.tts.engine.pocket.PocketBundle.load(File(dir, "bundle.json"))
        }.getOrNull() ?: return InstallState.Corrupt
        if (PocketVoiceFiles.hasEncoder(dir, bundleSpec)) return InstallState.Corrupt
        val onnxFiles = bundleSpec.onnxFiles
        val onnxNames = listOf(
            onnxFiles.textConditioner,
            onnxFiles.mimiDecoder,
            onnxFiles.flowLmMain,
            onnxFiles.flowLmFlow,
        )
        for (name in onnxNames) {
            val f = File(dir, name)
            if (!f.isFile || f.length() == 0L) return InstallState.Corrupt
        }
        // At least the flow_lm_main file should be appreciably-sized — guards
        // against a truncated extraction where the headers landed but the body
        // didn't (sherpa's MIN_MODEL_BYTES analogue). flow_lm_main is the
        // largest of the four graphs across all variants.
        val mainOnnx = File(dir, onnxFiles.flowLmMain)
        if (mainOnnx.length() < MIN_MODEL_BYTES) return InstallState.Corrupt

        // The voices are the APK's shared latents times this projection (#203):
        // without a whole one, no voice can be spoken.
        if (!PocketVoiceLatents.projectionIsWhole(dir, bundleSpec.conditioningDim)) return InstallState.Corrupt
        if (!PocketVoiceLatents.has(dir, defaultVoiceKey)) return InstallState.Corrupt
        return InstallState.Installed
    }

    /**
     * Convenience to mark a state-flow as Failed and produce the matching
     * Result.failure in one place.
     */
    private fun failed(engineName: String, reason: String): Result<Unit> {
        stateFlow(engineName).value = InstallState.Failed(reason)
        return Result.failure(IOException(reason))
    }

    /**
     * Write `.install_meta.json` to the engine directory recording which
     * catalog archive produced the on-disk bundle. An install writes it into
     * its scratch dir before the swap, so a failed install never leaves a
     * stale meta file.
     *
     * Failure to write is logged but non-fatal: the engine still works.
     * With no meta, [checkInstallMeta] reads the install as current (it has
     * why), and [installedBundles] reports its download as unknown.
     */
    private fun writeInstallMeta(dir: File, archive: EngineArchive) {
        val meta = org.json.JSONObject().apply {
            put("archive_sha256", archive.sha256)
            put("archive_url", archive.url)
        }
        try {
            File(dir, INSTALL_META_FILENAME).writeText(meta.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to write install meta into ${dir.absolutePath}", t)
        }
    }

    /**
     * Compare the on-disk install meta to the current catalog entry. Returns
     * an [InstallState.Outdated] when the recorded `archive_sha256` is neither
     * the catalog's nor one of its [EngineArchive.sameContentAs]. Returns `null` when the install matches (caller
     * proceeds with the structural layout check).
     *
     * A missing meta file also returns `null`: every install writes one
     * ([writeInstallMeta]), so only a meta write that failed leaves an install
     * without it, and that install came from the catalog. This only reads
     * (#313): a status check runs without the target's lock, and a write here
     * could recreate the file in a folder an uninstall is deleting.
     */
    private fun checkInstallMeta(archive: EngineArchive, dir: File): InstallState.Outdated? {
        val metaFile = File(dir, INSTALL_META_FILENAME)
        val expected = archive.sha256
        if (!metaFile.isFile) return null
        val recorded = runCatching {
            org.json.JSONObject(metaFile.readText()).getString("archive_sha256")
        }.getOrNull()
        if (archive.holdsSameFiles(recorded)) return null
        return InstallState.Outdated(installedSha256 = recorded, expectedSha256 = expected)
    }

    companion object {
        private const val TAG = "EngineInstaller"

        // 32 KB chunks are a good balance for HTTPS over a typical mobile
        // connection — small enough to keep the progress UI responsive,
        // large enough that the SHA-256 digest call dominates over loop
        // overhead.
        private const val BUFFER_SIZE = 32 * 1024

        /** A download may run 1/10 past its catalog size before it's cut off (Fa L13). */
        private const val SIZE_MARGIN_DIVISOR = 10L

        // Minimum emit interval for download progress (256 KB). Throttles
        // the StateFlow at the high end when 1% of total is < 256 KB.
        private const val PROGRESS_MIN_BYTES: Long = 256L * 1024L

        // Sanity floors for the post-install layout check. Tuned to catch
        // truncated extractions without pinning to the exact upstream
        // numbers (which would force a code change every bundle bump).
        private const val MIN_MODEL_BYTES: Long = 1L * 1024L * 1024L

        // String shown in the per-engine progress UI while the archive is
        // downloading. v0.1's per-file labels are gone with the per-file
        // catalog — a single archive download is the whole download phase.
        private const val ARCHIVE_PROGRESS_LABEL: String = "archive"

        // Filename recording which catalog archive produced the on-disk
        // bundle. Written once at install time, read by every verify pass
        // to detect catalog updates that don't change the install layout.
        // The leading dot keeps the file out of casual `ls`, signalling
        // "internal bookkeeping, not part of the model bundle."
        private const val INSTALL_META_FILENAME: String = ".install_meta.json"

        /** Suffix of an install moved aside while its update swaps in ([swapIn]). */
        private const val OLD_SUFFIX: String = ".old"

        /** A partial download's name ends in this: `<name>.archive.tmp`. */
        private const val PARTIAL_SUFFIX: String = ".archive.tmp"

        /** Its stamp's ([stampPartial]): `<name>.archive.sha256`. */
        private const val STAMP_SUFFIX: String = ".archive.sha256"

        /** How long an untouched partial download is kept across restarts ([sweepStaleScratch]). */
        internal const val PARTIAL_KEEP_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** Subdirectory of a pack-based engine holding one dir per voice pack. */
        internal const val PACKS_DIR_NAME: String = "packs"

        /** Required files inside an installed voice pack. */
        private const val PACK_MODEL_FILE: String = "model.onnx"
        private const val PACK_CONFIG_FILE: String = "model.onnx.json"

        /**
         * Prefix keeping voice-pack [InstallState] flows in their own
         * namespace, so a pack id equal to an engine name can't alias it.
         */
        private const val PACK_STATE_PREFIX: String = "pack:"

        /**
         * Headroom the free-space check leaves beyond the install itself, so
         * a download that fits exactly doesn't leave the app unable to write
         * its own settings and database.
         */
        internal const val FREE_SPACE_MARGIN_BYTES: Long = 16L * 1024L * 1024L

        /** [downloadRetrying]'s pauses: three retries, 17 s in all (#349). */
        internal val DOWNLOAD_RETRY_PAUSES_MS: List<Long> = listOf(2_000L, 5_000L, 10_000L)

        /** How often a retry's pause checks for a Cancel. */
        private const val RETRY_POLL_MS: Long = 100L
    }
}

/**
 * English fallbacks for [InstallException]s. The UI shows the localized
 * string for the [InstallFailure] kind; these reach only a surface that
 * doesn't map it, and must match the English resources in spirit.
 */
private const val NOT_AVAILABLE_MESSAGE = "This download isn't available yet. Try again later."
private const val NO_SPACE_MESSAGE =
    "Not enough free storage for this download. Free up some space and try again."
private const val CONNECTION_MESSAGE = "Couldn't reach the download server. Check your connection and try again."

/**
 * One install's view of its target's cancel generation, taken when the install
 * is called: [cancelled] once [EngineInstaller.cancelInstall] has bumped it, or
 * once its own [stop] is requested ([EngineInstaller.stopUpdate]).
 */
internal class InstallTicket(private val generation: AtomicLong, val stop: InstallStop? = null) {
    private val issued = generation.get()

    /** A [EngineInstaller.cancelInstall] since this ticket was issued. */
    val userCancelled: Boolean get() = generation.get() != issued

    val cancelled: Boolean get() = userCancelled || stop?.requested == true

    fun throwIfCancelled() {
        if (cancelled) throw InstallCancelledException()
    }

    /** Runs the final [swap] for [engine] and returns true, or for an automatic update only while the engine is idle. */
    fun swap(engine: String, swap: () -> Unit): Boolean {
        val stop = stop
        if (stop != null) return stop.swapIfIdle(engine, swap)
        swap()
        return true
    }
}

/**
 * True when [this] or any cause is the filesystem reporting a full disk —
 * Android's `ErrnoException` text is "write failed: ENOSPC (No space left on
 * device)", the JVM's "No space left on device".
 */
private fun Throwable.isOutOfSpace(): Boolean =
    generateSequence(this) { it.cause }.any { t ->
        val message = t.message ?: return@any false
        "ENOSPC" in message || "No space left on device" in message
    }

/**
 * True when [this] or a cause is the connection timing out or dropping, as a
 * frozen process's does when it thaws (#313 M7b), or not coming up at all: no
 * DNS, or a TLS failure (#349: a filtering network or captive portal breaks
 * the handshake, and Android reports some mid-download resets as an
 * SSLException). An HTTP error status, a full disk or a wrong download is not.
 */
internal fun Throwable.isConnectionLoss(): Boolean =
    generateSequence(this) { it.cause }.any {
        it is java.io.InterruptedIOException || it is java.net.SocketException ||
            it is java.net.UnknownHostException || it is javax.net.ssl.SSLException
    }

/**
 * True when [this] or a cause is how Android reports a connection that a
 * server, proxy or VPN ended with an ordinary close before the body's end
 * (#425): `ProtocolException("unexpected end of stream")`, or an EOFException
 * inside or before the response headers. Only [EngineInstaller]'s download may
 * read them so, and it rethrows one as a [java.net.SocketException]: a damaged
 * archive's unpacking throws EOFException too.
 */
private fun Throwable.isEarlyClose(): Boolean =
    generateSequence(this) { it.cause }.any { it is java.io.EOFException || it is java.net.ProtocolException }

/** Lowercase hex encoding for SHA-256 output. */
private fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_CHARS[v ushr 4])
        sb.append(HEX_CHARS[v and 0x0F])
    }
    return sb.toString()
}

private val HEX_CHARS = "0123456789abcdef".toCharArray()

/**
 * A cancel for one install alone ([EngineInstaller.update]). Unlike
 * [EngineInstaller.cancelInstall], it never stops another install of the same
 * target queued behind this one: [AutoUpdates] stops its own update with it
 * when Wi-Fi goes, and a user's tap waiting behind it goes on (#307 M1). Nor
 * does it delete the partial download: the next try resumes it (#313).
 *
 * [backgrounded] says whether the app left the screen since the install
 * began. A network failure of its download then returns
 * [InstallInterruptedException] instead of a failure (#313 M7b).
 */
class InstallStop(
    internal val backgrounded: () -> Boolean = { false },
    /**
     * Runs the final folder swap and release of an engine if it's idle, and
     * says whether it ran (R3 review M1): an automatic update never cuts
     * speech off ([app.marmalade.tts.service.EngineResidency.swapIfIdle]).
     */
    internal val swapIfIdle: (engine: String, swap: () -> Unit) -> Boolean = { _, swap -> swap(); true },
) {
    @Volatile
    internal var requested: Boolean = false
        private set

    /** The running download's [RangeResult.abort], while there is one. */
    @Volatile
    private var abort: (() -> Unit)? = null

    internal fun attach(abort: (() -> Unit)?) {
        this.abort = abort
    }

    /**
     * Set before reading [abort], while the download sets [abort] before it
     * checks [requested]: one of the two always sees the other.
     */
    internal fun request() {
        requested = true
        abort?.let {
            try {
                it()
            } catch (t: Throwable) {
                Log.w("InstallStop", "Aborting the stopped download failed", t)
            }
        }
    }
}
