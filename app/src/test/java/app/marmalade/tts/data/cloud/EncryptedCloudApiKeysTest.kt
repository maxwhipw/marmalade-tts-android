package app.marmalade.tts.data.cloud

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

    // -- Keystore failures (#128 review) ----------------------------------------

    /** Fails the way the Keystore can while [failure] is set; works otherwise. */
    private class FlakyCipher(private val real: KeyCipher) : KeyCipher {
        var failure: (() -> Exception)? = null
        override fun encrypt(plain: ByteArray): ByteArray = failure?.let { throw it() } ?: real.encrypt(plain)
        override fun decrypt(sealed: ByteArray): ByteArray = failure?.let { throw it() } ?: real.decrypt(sealed)
    }

    /** Failures that may pass: BACKEND_BUSY and the like. */
    private val passing = listOf<() -> Exception>(
        { KeyStoreException("BACKEND_BUSY") },
        { ProviderException("Keystore operation failed") },
        { UnrecoverableKeyException("Failed to obtain information about key") },
        { InvalidKeyException("Keystore operation failed") },
        { java.io.IOException("read failed") },
    )

    private val both = mapOf("venice" to "sk-venice", "openai" to "sk-openai")

    private suspend fun saveBoth() {
        keyFile.delete()
        store().set("venice", "sk-venice")
        store().set("openai", "sk-openai")
    }

    @Test
    fun `a Keystore failure that may pass keeps the file, and a save fails instead of replacing it`() = runTest {
        for (failure in passing) {
            saveBoth()
            val sealed = keyFile.readBytes()
            val cipher = FlakyCipher(AesGcm { phoneKey }).apply { this.failure = failure }
            val keys = EncryptedCloudApiKeys(keyFile, cipher, settings)

            assertEquals("no keys while the Keystore fails", emptyMap<String, String>(), keys.keys.first())
            val thrown = runCatching { keys.set("venice", "sk-new") }.exceptionOrNull()
            assertTrue("${failure()}: save must fail, got $thrown", thrown is KeysUnavailable)
            assertArrayEquals("${failure()}: file changed", sealed, keyFile.readBytes())

            cipher.failure = null
            assertEquals("${failure()}: nothing cached, so the next read retries", both, keys.keys.first())
        }
    }

    @Test
    fun `keys come back by themselves once the Keystore recovers`() = runTest {
        saveBoth()
        val cipher = FlakyCipher(AesGcm { phoneKey }).apply { failure = { KeyStoreException("BACKEND_BUSY") } }
        val keys = EncryptedCloudApiKeys(keyFile, cipher, settings)
        val seen = mutableListOf<Map<String, String>>()
        keys.keys.take(2).collect {
            seen += it
            cipher.failure = null // recovers after the first (empty) report
        }

        assertEquals(listOf(emptyMap(), both), seen)
    }

    @Test
    fun `a failure while saving leaves the saved keys as they were`() = runTest {
        saveBoth()
        val sealed = keyFile.readBytes()
        val cipher = FlakyCipher(AesGcm { phoneKey })
        val keys = EncryptedCloudApiKeys(keyFile, cipher, settings)
        assertEquals(both, keys.keys.first())

        cipher.failure = { ProviderException("Keystore operation failed") }
        assertTrue(runCatching { keys.set("venice", "") }.exceptionOrNull() is KeysUnavailable)

        assertArrayEquals(sealed, keyFile.readBytes())
        assertEquals(both, keys.keys.first())
    }

    @Test
    fun `a damaged file reads as no keys and is deleted`() = runTest {
        val damaged = listOf(
            byteArrayOf(9, 12) + ByteArray(40), // unknown version
            byteArrayOf(1, 12, 1, 2, 3), // truncated
            byteArrayOf(1, 0) + ByteArray(40), // no IV
            byteArrayOf(),
        )
        for (bytes in damaged) {
            keyFile.parentFile!!.mkdirs()
            keyFile.writeBytes(bytes)
            assertEquals(emptyMap<String, String>(), store().keys.first())
            assertFalse("${bytes.toList()}: kept", keyFile.exists())
        }
    }

    @Test
    fun `contents that don't decode read as no keys and are deleted`() = runTest {
        for (plain in listOf("@@@:###", "no-separator")) {
            keyFile.parentFile!!.mkdirs()
            keyFile.writeBytes(byteArrayOf(1))
            val opensToJunk = object : KeyCipher {
                override fun encrypt(plain: ByteArray) = plain
                override fun decrypt(sealed: ByteArray) = plain.toByteArray()
            }
            assertEquals(emptyMap<String, String>(), EncryptedCloudApiKeys(keyFile, opensToJunk, settings).keys.first())
            assertFalse("$plain: kept", keyFile.exists())
        }
    }

    @Test
    fun `current throws while the Keystore fails, where keys reports none`() = runTest {
        saveBoth()
        val cipher = FlakyCipher(AesGcm { phoneKey }).apply { failure = { KeyStoreException("BACKEND_BUSY") } }
        val keys = EncryptedCloudApiKeys(keyFile, cipher, settings)

        assertTrue(runCatching { keys.current() }.exceptionOrNull() is KeysUnavailable)
        cipher.failure = null
        assertEquals(both, keys.current())
    }

    @Test
    fun `a disk failure while moving plaintext keys is KeysUnavailable, not a crash`() = runTest {
        plaintext("cloud_api_key_venice" to "sk-venice")
        // A file where the key folder should be: the write can't create it.
        keyFile.parentFile!!.parentFile!!.mkdirs()
        keyFile.parentFile!!.writeText("not a folder")
        val keys = store()

        assertTrue(runCatching { keys.current() }.exceptionOrNull() is KeysUnavailable)
        assertEquals("the flow retries instead of throwing", emptyMap<String, String>(), keys.keys.first())
        assertTrue(runCatching { keys.set("openai", "sk-openai") }.exceptionOrNull() is KeysUnavailable)

        keyFile.parentFile!!.delete()
        assertEquals(mapOf("venice" to "sk-venice"), keys.current())
    }

    @Test
    fun `anyStored answers without the Keystore`() = runTest {
        val cipher = FlakyCipher(AesGcm { phoneKey })
        assertFalse(EncryptedCloudApiKeys(keyFile, cipher, settings).anyStored())

        plaintext("cloud_api_key_venice" to "sk-venice")
        cipher.failure = { error("the Keystore was touched") }
        assertTrue("a key waiting to move counts", EncryptedCloudApiKeys(keyFile, cipher, settings).anyStored())

        cipher.failure = null
        val keys = EncryptedCloudApiKeys(keyFile, cipher, settings)
        assertEquals(mapOf("venice" to "sk-venice"), keys.current())
        cipher.failure = { error("the Keystore was touched") }
        assertTrue("the key file counts", EncryptedCloudApiKeys(keyFile, cipher, settings).anyStored())

        cipher.failure = null
        keys.set("venice", "")
        assertFalse("loaded: no keys", keys.anyStored())
    }
}
