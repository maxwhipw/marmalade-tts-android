package app.marmalade.tts.data.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.reader.LoopbackHttpServer
import app.marmalade.tts.ui.screen.FakeDao
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [CloudProviderStore]'s key pin end to end: a provider that exists only in
 * the downloaded list is held to the site its saved key was saved for, and
 * keys saved before that URL was recorded get it on first load (trust on
 * first use). The rule itself is pinned in CloudProvidersTest.
 *
 * Robolectric for the bundled asset + filesDir (SDK 34, as
 * CloudApiViewModelTest); a real file-backed DataStore for the settings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudProviderStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val offline = CloudJsonHttp { _, _ -> throw IOException("offline test") }
    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        File(context.filesDir, "cloud").deleteRecursively()
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val file = File(tempFolder.newFolder(), "settings.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        // The real key store, so a 1.1.0-era plaintext key takes the migration path (#128).
        val phoneKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keys = EncryptedCloudApiKeys(File(file.parentFile, "keys.bin"), AesGcm { phoneKey }, dataStore)
        settings = SettingsRepository(dataStore, BuildConfig.VERSION_CODE, keys)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** A downloaded provider list: Venice as bundled plus remote-only "newco" at [newcoUrl]. */
    private fun cacheRemoteList(newcoUrl: String) {
        val newco = """
            {"id": "newco", "displayName": "NewCo", "baseUrl": "$newcoUrl", "keyHint": "",
             "models": [{"id": "m", "sampleRate": 24000, "voices": ["v"]}]}
        """.trimIndent()
        val venice = """
            {"id": "venice", "displayName": "Venice", "baseUrl": "https://api.venice.ai/api/v1",
             "keyHint": "", "models": []}
        """.trimIndent()
        File(context.filesDir, "cloud").apply { mkdirs() }
            .resolve("providers.json")
            .writeText("""{"version": 99, "providers": [$venice, $newco]}""")
    }

    /** A fresh store, so nothing is served from a previous load's cache. */
    private fun newco(): CloudProvider =
        CloudProviderStore(context, offline, FakeDao(emptyList()), settings).providerById("newco")!!

    @Test
    fun `a keyed remote-only provider moved off-site is refused and flagged`() {
        cacheRemoteList("https://tts.newco.example/v1")
        runBlocking { settings.setCloudApiKey("newco", "sk-new", newco().baseUrl) }

        cacheRemoteList("https://evil.example/v1")
        val moved = newco()

        assertEquals("https://tts.newco.example/v1", moved.baseUrl)
        assertTrue(moved.movedOffSite)
    }

    @Test
    fun `a keyed remote-only provider may move within its site`() {
        cacheRemoteList("https://tts.newco.example/v1")
        runBlocking { settings.setCloudApiKey("newco", "sk-new", newco().baseUrl) }

        cacheRemoteList("https://api.newco.example/v2")
        val moved = newco()

        assertEquals("https://api.newco.example/v2", moved.baseUrl)
        assertFalse(moved.movedOffSite)
    }

    @Test
    fun `without a saved key the remote list is taken as-is`() {
        cacheRemoteList("https://tts.newco.example/v1")
        newco()
        cacheRemoteList("https://elsewhere.example/v1")

        val p = newco()

        assertEquals("https://elsewhere.example/v1", p.baseUrl)
        assertFalse(p.movedOffSite)
        assertEquals(emptyMap<String, String>(), runBlocking { settings.cloudApiKeyBaseUrls.first() })
    }

    /** #445: the URL is saved ahead of the key, so a save that fails can leave it alone. */
    @Test
    fun `a URL without a key pins nothing`() {
        runBlocking { settings.recordCloudApiKeyBaseUrls(mapOf("newco" to "https://tts.newco.example/v1")) }
        cacheRemoteList("https://elsewhere.example/v1")

        val p = newco()

        assertEquals("https://elsewhere.example/v1", p.baseUrl)
        assertFalse(p.movedOffSite)
    }

    @Test
    fun `a key saved before URLs were recorded is pinned to its provider's URL on first load`() {
        cacheRemoteList("https://tts.newco.example/v1")
        // A 1.1.0-era key: the key pref alone, no URL.
        runBlocking { dataStore.edit { it[stringPreferencesKey("cloud_api_key_newco")] = "sk-old" } }

        assertEquals("https://tts.newco.example/v1", newco().baseUrl)
        assertEquals(
            mapOf("newco" to "https://tts.newco.example/v1"),
            runBlocking { settings.cloudApiKeyBaseUrls.first() },
        )

        // From then on it is held there like any keyed provider.
        cacheRemoteList("https://evil.example/v1")
        val moved = newco()
        assertEquals("https://tts.newco.example/v1", moved.baseUrl)
        assertTrue(moved.movedOffSite)
    }

    @Test
    fun `sync keeps the cloud voice rows while the keys can't be read`() {
        // #308 L2: a busy Keystore used to read as "no keys", and the replace
        // dropped every cloud voice until the next start.
        val busyCipher = object : KeyCipher {
            override fun encrypt(plain: ByteArray): ByteArray = throw java.security.KeyStoreException("BACKEND_BUSY")
            override fun decrypt(sealed: ByteArray): ByteArray = throw java.security.KeyStoreException("BACKEND_BUSY")
        }
        val keyFile = File(tempFolder.newFolder(), "keys.bin").apply { writeBytes(byteArrayOf(1)) }
        val busy = SettingsRepository(dataStore, BuildConfig.VERSION_CODE, EncryptedCloudApiKeys(keyFile, busyCipher, dataStore))

        // FakeDao throws on any write, so a replace would fail the test.
        val store = CloudProviderStore(context, offline, FakeDao(emptyList()), busy)
        runBlocking { store.sync() }
        assertTrue("the key file is kept", keyFile.exists())
        // #312: the provider list was still loaded, so later synchronous lookups find it warm.
        assertTrue(store.providerById("venice") != null)
    }

    @Test
    fun `a full disk fails a provider list refresh instead of crashing`() {
        // #312 L9: the cache write threw out of the Cloud voices screen's scope.
        val bundled = context.assets.open("cloud-providers.json").use { it.readBytes().toString(Charsets.UTF_8) }
        File(context.filesDir, "cloud").deleteRecursively()
        File(context.filesDir, "cloud").writeText("a file where the cache folder goes") // writes under it fail
        val store = CloudProviderStore(context, CloudJsonHttp { _, _ -> bundled }, FakeDao(emptyList()), settings)

        assertFalse(runBlocking { store.refreshProviders() })

        File(context.filesDir, "cloud").delete()
    }

    /** #423: this threw out of the Cloud voices screen's scope, with the whole key in the crash. */
    @Test
    fun `a key stored with a line break in it doesn't crash the voice list`() {
        LoopbackHttpServer { LoopbackHttpServer.Response(401) }.use { server ->
            val http = CloudJsonHttp { _, key -> UrlCloudJsonHttp().get(server.url("/models"), key) }
            val keys = InMemoryCloudApiKeys()
            // As an earlier version stored it.
            runBlocking { keys.set("venice", "sk-made\nup-secret") }
            val store = CloudProviderStore(context, http, FakeDao(emptyList()), SettingsRepository(dataStore, BuildConfig.VERSION_CODE, keys))

            val failure = runBlocking { store.discoverVoices(store.providerById("venice")!!) }.exceptionOrNull()!!

            assertTrue("$failure", failure is IOException)
            assertFalse(failure.stackTraceToString().contains("up-secret"))
            assertEquals("Bearer sk-madeup-secret", server.lastHeaders["authorization"])
        }
    }

    /** #423: org.json quotes the body it can't parse, and the failure is logged. */
    @Test
    fun `a voice list that can't be read fails without repeating what the provider sent`() {
        val echo = CloudJsonHttp { _, key -> "Bearer-$key is not valid" }
        runBlocking { settings.setCloudApiKey("venice", "sk-madeup-secret", "https://api.venice.ai/api/v1") }
        val store = CloudProviderStore(context, echo, FakeDao(emptyList()), settings)

        val failure = runBlocking { store.discoverVoices(store.providerById("venice")!!) }.exceptionOrNull()!!

        assertFalse(failure.stackTraceToString(), failure.stackTraceToString().contains("secret"))
    }

    /** [settings]' keys, with [onKeys] run after each read of them. */
    private inner class WatchedSettings(private val onKeys: suspend (read: Int) -> Unit) :
        SettingsRepository(dataStore, BuildConfig.VERSION_CODE, InMemoryCloudApiKeys()) {
        private val reads = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun cloudApiKeysNow(): Map<String, String> =
            super.cloudApiKeysNow().also { onKeys(reads.incrementAndGet()) }
    }

    /** The rows [CloudProviderStore.sync] last wrote; [before] runs ahead of each write. */
    private class RowsDao(private val before: suspend (write: Int) -> Unit = {}) : VoiceMetaDao by FakeDao(emptyList()) {
        @Volatile
        var rows: List<VoiceMeta> = emptyList()
        private val writes = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun replaceEngine(engine: String, voices: List<VoiceMeta>) {
            before(writes.incrementAndGet())
            rows = voices
        }
    }

    /** #445: a slow load put the list from before a refresh back into the cache. */
    @Test
    fun `a load that began before a refresh doesn't hide the new list`() {
        val hasRead = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        // The first load stops after reading the files, before it stores its list.
        val slow = WatchedSettings { read -> if (read == 1) { hasRead.countDown(); goOn.await(10, TimeUnit.SECONDS) } }
        cacheRemoteList("https://tts.newco.example/v1")
        val remote = File(context.filesDir, "cloud/providers.json").readText()
        File(context.filesDir, "cloud").deleteRecursively()
        val store = CloudProviderStore(context, CloudJsonHttp { _, _ -> remote }, RowsDao(), slow)

        val loader = Thread { store.providers() }.apply { start() }
        assertTrue(hasRead.await(10, TimeUnit.SECONDS))
        assertTrue(runBlocking { store.refreshProviders() })
        goOn.countDown()
        loader.join(10_000)

        assertTrue("the refreshed list is in force", store.providerById("newco") != null)
    }

    /** #445: a refresh's sync that had read "no keys" wrote its empty rows over a new key's voices. */
    @Test
    fun `a sync that began before a key was saved doesn't drop its voices`() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val dao = RowsDao { write -> if (write == 1) { writing.complete(Unit); goOn.await() } }
        val keyed = WatchedSettings {}
        val store = CloudProviderStore(context, offline, dao, keyed)

        val early = launch(Dispatchers.Default) { store.sync() }
        withTimeout(10_000) { writing.await() }
        keyed.setCloudApiKey("openai", "sk-made-up", store.providerById("openai")!!.baseUrl)
        val saved = launch(Dispatchers.Default) { store.sync() }
        // Unlocked, it finishes here, ahead of the early one; locked, it waits.
        withTimeoutOrNull(500) { saved.join() }
        goOn.complete(Unit)
        withTimeout(10_000) { early.join(); saved.join() }

        assertTrue("the saved key's voices are there", dao.rows.any { it.id.startsWith("cloud-api-v1:openai:") })
    }
}
