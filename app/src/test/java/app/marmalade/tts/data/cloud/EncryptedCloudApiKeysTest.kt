package app.marmalade.tts.data.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #128 (SEC-5): cloud API keys live in their own AES-GCM file (the Keystore
 * key is stood in for by a software key here), and keys from before move out
 * of the settings DataStore on the first read.
 */
class EncryptedCloudApiKeysTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var settings: DataStore<Preferences>
    private lateinit var keyFile: File
    private val phoneKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Before
    fun setUp() {
        scope = CoroutineScope(Job() + Dispatchers.Default)
        val dir = tempFolder.newFolder()
        settings = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(dir, "s.preferences_pb") })
        keyFile = File(dir, "files/${EncryptedCloudApiKeys.DIR}/cloud-api-keys.bin")
    }

    @After
    fun tearDown() = scope.cancel()

    private fun store(key: SecretKey = phoneKey) = EncryptedCloudApiKeys(keyFile, AesGcm { key }, settings)

    private suspend fun plaintext(vararg entries: Pair<String, String>) =
        settings.edit { prefs -> entries.forEach { (k, v) -> prefs[stringPreferencesKey(k)] = v } }

    @Test
    fun `plaintext keys move to the encrypted file and leave the settings file`() = runTest {
        plaintext(
            "cloud_api_key_venice" to "sk-venice-1",
            "cloud_api_key" to "sk-single-provider-era",
            "cloud_api_key_openai" to "sk-openai-2",
            "cloud_key_base_url_openai" to "https://api.openai.com/v1",
            "theme_mode" to "dark",
        )

        assertEquals(mapOf("venice" to "sk-venice-1", "openai" to "sk-openai-2"), store().keys.first())

        val left = settings.data.first().asMap().mapKeys { it.key.name }
        assertEquals(
            "keys gone, the rest kept",
            mapOf("cloud_key_base_url_openai" to "https://api.openai.com/v1", "theme_mode" to "dark"),
            left,
        )
        val sealed = String(keyFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse("key file is plaintext", "sk-venice-1" in sealed || "sk-openai-2" in sealed)
        // A later start reads the file alone.
        assertEquals(mapOf("venice" to "sk-venice-1", "openai" to "sk-openai-2"), store().keys.first())
    }

    @Test
    fun `the single-provider era key moves as Venice's`() = runTest {
        plaintext("cloud_api_key" to "sk-old")

        assertEquals(mapOf("venice" to "sk-old"), store().keys.first())
        assertTrue(settings.data.first().asMap().isEmpty())
    }

    @Test
    fun `save, replace and remove round-trip through the file`() = runTest {
        val keys = store()
        keys.set("venice", "sk-1")
        keys.set("openai", "sk-2:with=odd\nchars")
        keys.set("venice", "sk-3")

        assertEquals(mapOf("venice" to "sk-3", "openai" to "sk-2:with=odd\nchars"), store().keys.first())

        keys.set("venice", "")
        keys.set("openai", " ")
        assertEquals(emptyMap<String, String>(), keys.keys.first())
        assertFalse("no keys, no file", keyFile.exists())
        assertTrue("never written to the settings file", settings.data.first().asMap().isEmpty())
    }

    @Test
    fun `a file this phone's key can't open reads as no keys and is deleted`() = runTest {
        val otherPhone = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        store(otherPhone).set("venice", "sk-from-the-old-phone")

        assertEquals(emptyMap<String, String>(), store().keys.first())
        assertFalse(keyFile.exists())
    }
}
