package app.marmalade.tts.ui.screen

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.R
import app.marmalade.tts.data.cloud.CloudJsonHttp
import app.marmalade.tts.data.cloud.CloudProviderStore
import app.marmalade.tts.util.MainDispatcherRule
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the cloud-consent contract: the provider-list refresh (the only
 * network request the Cloud tab makes on its own) must not fire until the
 * cloud disclaimer has been accepted.
 *
 * Robolectric because the store parses the bundled `cloud-providers.json`
 * asset with org.json (SDK 34 — see VoiceMetaDaoTest for why that level).
 * The ViewModel's init coroutine runs on real Dispatchers.IO, so the
 * positive cases synchronize on a latch inside the HTTP fake and the
 * negative case bounds its wait instead of asserting instantly.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudApiViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /**
     * Records every GET and throws [IOException], which makes
     * `refreshProviders()` bail out before `sync()` — so the read-only
     * [FakeDao] is never written to.
     */
    private class RecordingHttp : CloudJsonHttp {
        val urls = CopyOnWriteArrayList<String>()
        val firstCall = CountDownLatch(1)
        override fun get(url: String, apiKey: String?): String {
            urls += url
            firstCall.countDown()
            throw IOException("offline test")
        }
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val http = RecordingHttp()
    private val settings = FakeSettings("cloud-api-v1:venice:tts-kokoro:af_heart")

    private fun viewModel(): CloudApiViewModel {
        val store = CloudProviderStore(context, http, FakeDao(emptyList()), settings)
        return CloudApiViewModel(store, settings, FakeDao(emptyList()), context)
    }

    @Test
    fun `no network before the disclaimer is accepted`() {
        viewModel()
        // Negative assertion against a real IO coroutine: give it ample
        // time to (wrongly) fire before declaring the gate holds.
        assertTrue(!http.firstCall.await(500, TimeUnit.MILLISECONDS))
        assertEquals(emptyList<String>(), http.urls)
    }

    @Test
    fun `accepting the disclaimer triggers the provider refresh`() {
        val vm = viewModel()
        vm.acceptDisclaimer()
        assertTrue(http.firstCall.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(CloudProviderStore.REMOTE_PROVIDERS_URL), http.urls)
    }

    @Test
    fun `refresh fires on open when a past session already accepted`() {
        runBlocking { settings.acceptCloudDisclaimer() }
        viewModel()
        assertTrue(http.firstCall.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(CloudProviderStore.REMOTE_PROVIDERS_URL), http.urls)
    }

    /** #128 review: a save the Keystore refuses shows on the provider's card, and nothing is saved. */
    @Test
    fun `a key the Keystore can't save shows an error instead of crashing`() {
        val vm = viewModel()
        val provider = CloudProviderStore(context, http, FakeDao(emptyList()), settings).providers().first()
        settings.keysUnavailable = true

        vm.setKey(provider, "sk-new")

        assertEquals(context.getString(R.string.engines_cloud_key_save_failed), vm.errors.value[provider.id])
        assertEquals(emptyMap<String, String>(), runBlocking { settings.cloudApiKeys.first() })
    }

    // -- the card's "syncing voices" line (#318) ------------------------------

    @Test
    fun `the card says syncing only while something syncs`() {
        assertEquals(CloudCardLine.KeyHint, cloudCardLine(keyed = false, voiceCount = 0, busy = false))
        assertEquals(CloudCardLine.Voices, cloudCardLine(keyed = true, voiceCount = 3, busy = true))
        assertEquals(CloudCardLine.Syncing, cloudCardLine(keyed = true, voiceCount = 0, busy = true))
        // The voice rows are still being read.
        assertEquals(CloudCardLine.Syncing, cloudCardLine(keyed = true, voiceCount = null, busy = false))
        // Nothing is running and there are none: discovery failed, or the sync was skipped.
        assertEquals(CloudCardLine.Voices, cloudCardLine(keyed = true, voiceCount = 0, busy = false))
    }

    @Test
    fun `a saved key's card is busy until its voices are stored`() {
        val stored = kotlinx.coroutines.CompletableDeferred<Unit>()
        val dao = object : app.marmalade.tts.data.db.VoiceMetaDao by FakeDao(emptyList()) {
            override suspend fun replaceEngine(engine: String, voices: List<app.marmalade.tts.data.db.VoiceMeta>) = stored.await()
        }
        val store = CloudProviderStore(context, http, dao, settings)
        val vm = CloudApiViewModel(store, settings, dao, context)
        val openai = store.providers().first { !it.discoverVoices }

        vm.setKey(openai, "sk-new")
        assertEquals(setOf(openai.id), vm.busyIds.value)
        stored.complete(Unit)
        assertEquals(emptySet<String>(), vm.busyIds.value)
    }

    /** #318: with storage full, saving a key crashed the app where #312 L9 had made refresh and discovery fail on the card. */
    @Test
    fun `a full disk while a saved key's voices are stored shows on the card`() {
        for (full in listOf(IOException("disk full"), android.database.sqlite.SQLiteFullException("disk full"))) {
            val dao = object : app.marmalade.tts.data.db.VoiceMetaDao by FakeDao(emptyList()) {
                override suspend fun replaceEngine(engine: String, voices: List<app.marmalade.tts.data.db.VoiceMeta>) = throw full
            }
            val store = CloudProviderStore(context, http, dao, settings)
            val vm = CloudApiViewModel(store, settings, dao, context)
            // A discovering one: no discovery follows the failed sync.
            val venice = store.providers().first { it.discoverVoices }

            vm.setKey(venice, "sk-new")

            assertEquals(context.getString(R.string.engines_cloud_discovery_failed), vm.errors.value[venice.id])
            assertEquals(emptySet<String>(), vm.busyIds.value)
            assertEquals(emptyList<String>(), http.urls)
        }
    }

    @Test
    fun `a full disk while the key itself is saved shows on the card`() {
        val vm = viewModel()
        val provider = CloudProviderStore(context, http, FakeDao(emptyList()), settings).providers().first()
        // The settings file, written after the key file, isn't wrapped as KeysUnavailable.
        settings.keySaveError = IOException("disk full")

        vm.setKey(provider, "sk-new")

        assertEquals(context.getString(R.string.engines_cloud_key_save_failed), vm.errors.value[provider.id])
    }

    // The key dialog's draft (#156): the ViewModel outlives a rotation, so
    // the typed key does too; closing the dialog empties it.
    @Test
    fun `the key draft is held until the dialog closes`() {
        val vm = viewModel()
        assertEquals("", vm.keyDraft)
        vm.keyDraft = "sk-test-1234"
        assertEquals("sk-test-1234", vm.keyDraft)
        vm.clearKeyDraft()
        assertEquals("", vm.keyDraft)
    }
}
