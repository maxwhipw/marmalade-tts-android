package app.marmalade.tts.data.cloud

import android.content.Context
import android.database.sqlite.SQLiteException
import android.util.Log
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.net.BearerAuth
import app.marmalade.tts.net.HttpLimits
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   providers()  ◄── memory cache
//     │              ◄── filesDir/cloud/providers.json   (remote copy, if fetched)
//     │              ◄── assets/cloud-providers.json     (bundled fallback; also
//     │                   pins each built-in provider's baseUrl to its site)
//     │              ◄── SettingsRepository.cloudApiKeyBaseUrls (pins each
//     │                   keyed provider to the site its key was saved for)
//     │              + per-provider discovery overlay
//     │                 (filesDir/cloud/voices-<id>.json, written by
//     │                  discoverVoices() from GET {baseUrl}/models?type=tts)
//     ▼
//   sync() ──► VoiceMeta rows for every keyed provider's models × voices
//              ──► voiceDao.replaceEngine("cloud-api-v1", rows)
//
//   Update paths (all data, no app release):
//     - provider added/changed  → refreshProviders() pulls the remote JSON
//     - provider catalog drift  → discoverVoices() re-queries /models
// -----------------------------------------------------------------------------

/**
 * Source of truth for cloud TTS providers and the Room rows of the Cloud
 * API engine.
 *
 * Providers are *data*: a bundled `cloud-providers.json` asset, optionally
 * superseded by the same file fetched from the engines repo
 * ([REMOTE_PROVIDERS_URL]) — so supporting a new provider, or Venice
 * reshuffling its catalog, never requires an app update. Voice lists for
 * providers that support it come from live discovery against the
 * provider's `/models?type=tts`; both fetches are cached under
 * `filesDir/cloud/` so the app works offline with the last-known state.
 *
 * The remote list is trusted input with a limit: it may add providers and
 * change a built-in provider's models, but may only move a built-in
 * provider's `baseUrl` (which receives the user's saved API key) within
 * that provider's own site — [CloudProviders.pinBuiltInSites] — and any
 * provider the user saved a key for within the site of the URL the key was
 * saved for — [CloudProviders.pinKeyedSites]. Process
 * rule (Max): any change to `cloud-providers.json` in the engines repo
 * needs Max's manual review; agents never merge it.
 */
@Singleton
class CloudProviderStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val http: CloudJsonHttp,
    private val voiceDao: VoiceMetaDao,
    private val settings: SettingsRepository,
) : CloudProviderDirectory {

    private val cloudDir: File
        get() = File(context.filesDir, "cloud").apply { mkdirs() }

    private val providersCacheFile: File get() = File(cloudDir, "providers.json")
    private fun voicesCacheFile(providerId: String): File =
        File(cloudDir, "voices-$providerId.json")

    /** Merged descriptor+discovery view; [invalidate]d by refresh/discovery. */
    @Volatile
    private var cached: List<CloudProvider>? = null

    /** Counts [invalidate]s, so a load that began before one doesn't store what it read. */
    private var generation = 0
    private val cacheLock = Any()

    /**
     * One store or sync at a time (#445). A sync reads the keys and then
     * replaces the rows; overlapping with the sync of a key just saved, it put
     * the rows from before that key back. [providers] never takes it: it can
     * run on the main thread.
     */
    private val storeMutex = Mutex()

    /**
     * The provider list with each discovering provider's model list
     * replaced by its cached live-discovery result (when one exists).
     * Cheap after the first call; the first call reads two small local
     * files. Never touches the network.
     */
    fun providers(): List<CloudProvider> {
        cached?.let { return it }
        val loading = synchronized(cacheLock) { generation }
        val base = loadBaseProviders()
        val merged = base.map { provider ->
            if (!provider.discoverVoices) return@map provider
            val cache = voicesCacheFile(provider.id)
            if (!cache.exists()) return@map provider
            val discovered = runCatching {
                CloudProviders.parseDiscoveredModels(cache.readText())
            }.getOrElse { emptyList() }
            if (discovered.isEmpty()) {
                provider
            } else {
                // Join, never replace. The descriptor's model list is the
                // allowlist and the only source of capability data; a
                // wholesale copy(models = discovered) would silently drop
                // every sampleRate and re-open the fail-open hole.
                provider.copy(models = CloudProviders.mergeDiscovered(provider.models, discovered))
            }
        }
        synchronized(cacheLock) { if (generation == loading) cached = merged }
        return merged
    }

    /** The files [providers] reads have changed. */
    private fun invalidate() = synchronized(cacheLock) {
        generation++
        cached = null
    }

    override fun providerById(id: String): CloudProvider? =
        providers().firstOrNull { it.id == id }

    /**
     * Fetch the provider list from the engines repo and cache it. Quietly
     * a no-op on any network/parse failure — the bundled (or previously
     * cached) descriptors stay in force. Returns true when a valid new
     * copy was stored.
     */
    suspend fun refreshProviders(): Boolean = withContext(Dispatchers.IO) {
        val body = try {
            http.get(REMOTE_PROVIDERS_URL, apiKey = null)
        } catch (e: IOException) {
            Log.i(TAG, "provider list refresh skipped: ${e.message}")
            return@withContext false
        } catch (e: SecurityException) {
            // Revoked INTERNET permission (GrapheneOS Network toggle) throws
            // unchecked from the socket layer; same quiet no-op as offline.
            Log.i(TAG, "provider list refresh skipped: ${e.message}")
            return@withContext false
        }
        try {
            CloudProviders.parse(body) // validate before persisting
        } catch (e: JSONException) {
            Log.w(TAG, "remote provider list malformed; keeping current", e)
            return@withContext false
        }
        storeAndSync(providersCacheFile, body).isSuccess
    }

    /**
     * Query [provider]'s live model+voice list and cache it, then re-sync
     * the Room rows. The key is optional — Venice serves the model list
     * unauthenticated — but is sent when configured.
     */
    suspend fun discoverVoices(provider: CloudProvider): Result<List<CloudModel>> =
        withContext(Dispatchers.IO) {
            val key = settings.cloudApiKeyFor(provider.id).first().ifBlank { null }
            val body = try {
                http.get("${provider.baseUrl}/models?type=tts", key)
            } catch (e: IOException) {
                return@withContext Result.failure(e)
            } catch (e: SecurityException) {
                return@withContext Result.failure(e)
            }
            val discovered = try {
                CloudProviders.parseDiscoveredModels(body)
            } catch (e: JSONException) {
                // Not the exception itself: org.json quotes the body, the
                // failure is logged, and an answer can echo the key (#423).
                return@withContext Result.failure(IOException("${provider.displayName} sent a voice list that can't be read"))
            }
            // Report what the user will actually be able to speak with, not
            // everything the provider advertises — Venice lists 11 TTS models
            // and only the allowlisted ones reach the picker.
            val models = CloudProviders.mergeDiscovered(provider.models, discovered)
            if (models.isEmpty()) {
                return@withContext Result.failure(
                    IOException("${provider.displayName} listed no usable TTS models"),
                )
            }
            storeAndSync(voicesCacheFile(provider.id), body).map { models }
        }

    /**
     * Cache [body] in [file] and rebuild the rows from it. A full disk (the
     * file write, or Room's replace) is a failure, not a crash (#312 L9):
     * these run in the Cloud voices screen's viewModelScope, where a thrown
     * IOException or SQLiteFullException took the app down.
     */
    private suspend fun storeAndSync(file: File, body: String): Result<Unit> = try {
        storeMutex.withLock {
            // Through a temp file: a full disk mid-write leaves the old list whole.
            val tmp = File(file.path + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(file)) throw IOException("Couldn't replace ${file.name}")
            invalidate()
            syncLocked()
        }
        Result.success(Unit)
    } catch (e: IOException) {
        Log.w(TAG, "couldn't store ${file.name}: ${e.message}")
        Result.failure(e)
    } catch (e: SQLiteException) {
        Log.w(TAG, "couldn't store the cloud voices: ${e.message}")
        Result.failure(e)
    }

    /**
     * Rebuild the Cloud API engine's Room rows: every (model × voice) of
     * every provider whose key is configured. Providers without a key
     * contribute nothing — their voices only appear once the user
     * configures them, which is what gates them out of the pickers and
     * alias editor. Stale rows (removed voices, unkeyed providers, the
     * CATALOG_VERSION-25 static seed) are dropped by the replace.
     *
     * While the keys can't be read (a busy Keystore at start), the rows stay
     * as they are (#308 L2): they were built from these same keys, and
     * "unavailable" read as "no keys" used to drop every cloud voice until
     * the next start.
     *
     * The provider list is loaded first either way, so start-up (on an IO
     * thread) always warms [providers]' cache: a cold load runBlocks the
     * settings in [pinKeyed], and the synchronous callers (VoicePathResolver,
     * VoiceLatency) can run on the main thread (#312).
     */
    suspend fun sync() = storeMutex.withLock { syncLocked() }

    /** [sync], under [storeMutex]. */
    private suspend fun syncLocked() {
        val all = providers()
        val keys = try {
            settings.cloudApiKeysNow()
        } catch (e: KeysUnavailable) {
            Log.w(TAG, "cloud API keys unavailable for now; cloud voice rows kept")
            return
        }
        val rows = all
            .filter { !keys[it.id].isNullOrBlank() }
            .flatMap { provider ->
                provider.models.flatMap { model ->
                    model.voices.map { CloudApiVoiceCatalog.voiceMeta(provider, model, it) }
                }
            }
            .distinctBy { it.id }
            .take(CloudProviders.MAX_VOICES)
        voiceDao.replaceEngine(CloudApiVoiceCatalog.ENGINE, rows)
    }

    /**
     * The bundled asset, or the cached remote copy when it is at least as
     * new by schema [CloudProvidersDocument.version].
     *
     * The version comparison is load-bearing, not defensive. The cache used
     * to win unconditionally, which meant a device that had ever refreshed
     * pinned that copy forever: shipping a corrected descriptor in an app
     * update did nothing, and a new build's capability fields would be read
     * from an old schema that never had them. Ties go to the cache so a
     * same-version remote can still deliver new models between releases.
     *
     * A winning remote copy still can't move a built-in provider's
     * `baseUrl` off its site — see [CloudProviders.pinBuiltInSites] — nor a
     * keyed one off the site its key was saved for — [pinKeyed].
     */
    private fun loadBaseProviders(): List<CloudProvider> {
        val (bundled, providers) = loadUnkeyedProviders()
        return pinKeyed(bundled, providers)
    }

    /** (bundled providers, the list in force before [pinKeyed]). */
    private fun loadUnkeyedProviders(): Pair<List<CloudProvider>, List<CloudProvider>> {
        val bundled = context.assets.open(BUNDLED_ASSET).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        // A malformed bundled asset is a build error — let it throw.
        val bundledDoc = CloudProviders.parseDocument(bundled)

        val cachedDoc = providersCacheFile.takeIf { it.exists() }?.let { file ->
            runCatching { CloudProviders.parseDocument(file.readText()) }
                .onFailure { Log.w(TAG, "cached provider list unreadable; using bundled", it) }
                .getOrNull()
        } ?: return bundledDoc.providers to bundledDoc.providers

        return bundledDoc.providers to if (cachedDoc.version >= bundledDoc.version) {
            CloudProviders.pinBuiltInSites(bundledDoc.providers, cachedDoc.providers).onEach {
                if (it.movedOffSite) {
                    val moved = cachedDoc.providers.first { remote -> remote.id == it.id }
                    Log.w(
                        TAG,
                        "remote provider list moves ${it.id} off-site to ${moved.baseUrl}; " +
                            "refused, keeping bundled ${it.baseUrl} (app update needed)",
                    )
                }
            }
        } else {
            Log.i(
                TAG,
                "cached provider list is schema v${cachedDoc.version}, " +
                    "bundled is v${bundledDoc.version}; using bundled",
            )
            bundledDoc.providers
        }
    }

    /**
     * Apply [CloudProviders.pinKeyedSites] with the saved keys' URLs.
     *
     * Migration, trust on first use: a key saved before its URL was recorded
     * (1.1.0 and earlier) gets the URL its provider has in this first load,
     * which runs before this process can fetch a new provider list
     * (CloudApiViewModel reads [providers] before [refreshProviders]).
     *
     * runBlocking: [providers] is synchronous (the engine's provider lookup)
     * and this runs once per cache fill, the same trade as
     * CloudApiEngine.isInstalled.
     */
    private fun pinKeyed(bundled: List<CloudProvider>, providers: List<CloudProvider>): List<CloudProvider> {
        // Keys that can't be read right now count as none, at once rather
        // than after the keys flow's retries (#312): as before, nothing is
        // recorded then, and the saved URLs still pin every recorded key.
        val (keys, saved) = runBlocking {
            val urls = settings.cloudApiKeyBaseUrls.first()
            try {
                // A URL whose key was never saved (setCloudApiKey stores it first) pins nothing.
                val keys = settings.cloudApiKeysNow().filterValues { it.isNotBlank() }
                keys to urls.filterKeys { it in keys }
            } catch (e: KeysUnavailable) {
                emptyMap<String, String>() to urls
            }
        }
        val unrecorded = providers
            .filter { it.id in keys && it.id !in saved }
            .associate { it.id to it.baseUrl }
        if (unrecorded.isNotEmpty()) {
            Log.i(TAG, "recording key URLs for ${unrecorded.keys} (first use)")
            runBlocking { settings.recordCloudApiKeyBaseUrls(unrecorded) }
        }
        val listed = providers.associateBy { it.id }
        return CloudProviders.pinKeyedSites(bundled, providers, saved + unrecorded).onEach {
            val listedUrl = listed.getValue(it.id).baseUrl
            if (it.movedOffSite && it.baseUrl != listedUrl) {
                Log.w(
                    TAG,
                    "provider list moves keyed ${it.id} off-site to $listedUrl; " +
                        "refused, keeping ${it.baseUrl} where its key was saved",
                )
            }
        }
    }

    companion object {
        private const val TAG = "CloudProviderStore"
        private const val BUNDLED_ASSET = "cloud-providers.json"

        /**
         * Same document as the bundled asset, updatable without a release.
         *
         * Process rule (Max): every change to `cloud-providers.json` in the
         * engines repo needs Max's manual review — agents never merge it.
         * What ships here reaches every installed app, and a provider's
         * `baseUrl` is where users' saved API keys are sent.
         */
        const val REMOTE_PROVIDERS_URL =
            "https://raw.githubusercontent.com/maxwhipw/marmalade-tts-android-engines/main/cloud-providers.json"
    }
}

/**
 * The narrow slice of [CloudProviderStore] the synthesis engine needs
 * (provider lookup for base URLs). An interface so the engine's JVM unit
 * tests can fake it without standing up Context + Room + DataStore.
 */
fun interface CloudProviderDirectory {
    fun providerById(id: String): CloudProvider?
}

/**
 * Injectable seam for the store's GET requests (provider list refresh +
 * voice discovery) so tests serve canned JSON. Mirrors
 * [app.marmalade.tts.engine.api.CloudSpeechHttp].
 */
fun interface CloudJsonHttp {
    /** GET [url], optionally with `Authorization: Bearer` [apiKey]. */
    @Throws(IOException::class)
    fun get(url: String, apiKey: String?): String
}

/** Production [CloudJsonHttp] on HttpURLConnection (no extra deps). */
class UrlCloudJsonHttp @Inject constructor() : CloudJsonHttp {
    override fun get(url: String, apiKey: String?): String {
        var current = java.net.URL(url)
        repeat(MAX_REDIRECTS + 1) {
            val conn = (current.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 30_000
                if (apiKey != null) setRequestProperty("Authorization", BearerAuth.header(apiKey))
                // A keyed request follows a redirect only by hand, on the same
                // scheme, host and port, so the key never goes elsewhere (Fa L12,
                // R3 review L3). An unkeyed one (the provider list) follows any.
                instanceFollowRedirects = apiKey == null
                setRequestProperty("User-Agent", HttpLimits.USER_AGENT)
            }
            try {
                val code = conn.responseCode
                if (apiKey != null && code in REDIRECT_CODES) {
                    val next = conn.getHeaderField("Location")?.let { runCatching { java.net.URL(current, it) }.getOrNull() }
                    if (next == null || next.protocol != current.protocol || next.host != current.host || next.port != current.port) {
                        throw IOException("GET $url: HTTP $code to another host")
                    }
                    current = next
                    return@repeat
                }
                if (code !in 200..299) throw IOException("GET $url: HTTP $code")
                return conn.inputStream.use { HttpLimits.readCapped(it, MAX_JSON_BYTES).toString(Charsets.UTF_8) }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("GET $url: too many redirects")
    }

    private companion object {
        /** The provider list and a provider's voice list are KB; a big `/models` a few MB. */
        const val MAX_JSON_BYTES = 8 * 1024 * 1024
        const val MAX_REDIRECTS = 3
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
