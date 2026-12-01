package app.marmalade.tts.data.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The cloud providers' API keys, provider id → key ([SettingsRepository.cloudApiKeys]
 * reads them from here). Never log these values.
 */
interface CloudApiKeys {
    val keys: Flow<Map<String, String>>

    /**
     * Save [providerId]'s key; blank removes it. Throws [KeysUnavailable]
     * when the stored keys can't be read right now, rather than replace them.
     */
    suspend fun set(providerId: String, value: String)

    /**
     * The keys, or [KeysUnavailable] while they can't be read, where [keys]
     * reports none: for work that must not take "unavailable" for "no keys"
     * (#308 L2: rebuilding the cloud voice rows).
     */
    suspend fun current(): Map<String, String>

    /**
     * Whether any key is saved, answered without the Keystore: cheap enough
     * for any thread, the main one included, and never throws.
     */
    fun anyStored(): Boolean
}

/**
 * The Keystore or the key file's storage failed, maybe only for now (busy, or
 * an error that may pass). Nothing was changed.
 */
class KeysUnavailable(cause: Throwable) : IOException("Cloud API keys unavailable: ${cause.javaClass.simpleName}", cause)

/** Keys held in memory only: the default for tests that build a SettingsRepository by hand. */
class InMemoryCloudApiKeys : CloudApiKeys {
    private val state = MutableStateFlow<Map<String, String>>(emptyMap())
    override val keys: Flow<Map<String, String>> = state

    override suspend fun set(providerId: String, value: String) {
        state.value = if (value.isBlank()) state.value - providerId else state.value + (providerId to value)
    }

    override suspend fun current(): Map<String, String> = state.value

    override fun anyStored(): Boolean = state.value.isNotEmpty()
}

/**
 * The app's key store (#128, SEC-5): one file, `files/secrets/cloud-api-keys.bin`,
 * encrypted with AES-GCM under a key in the Android Keystore. The rest of the
 * app's data moves to a new phone with Android's device-to-device transfer;
 * `res/xml/data_extraction_rules.xml` keeps this file out of it (and out of
 * cloud backup, which is off anyway), so the user re-enters them on a new phone.
 * The Keystore key never leaves the phone, so a copy of the file made some
 * other way can't be read: a file that can never be read (its tag fails
 * under this phone's key, or its layout is damaged) is deleted and reads as
 * no keys. Any other failure may pass (KeyStoreException with BACKEND_BUSY,
 * ProviderException, an I/O error, ...), so it deletes nothing and caches
 * nothing: [keys] reports no keys meanwhile and retries, and [set] and
 * [current] throw [KeysUnavailable]. [anyStored] never touches the Keystore.
 *
 * Keys used to sit in plain text in the settings DataStore
 * (`cloud_api_key_<provider>`, and `cloud_api_key` from the single-provider
 * era, read as Venice's). The first read moves them here, then deletes them
 * there; the file is written before the delete, so a crash in between leaves
 * them in both places, never in neither.
 */
@Singleton
class EncryptedCloudApiKeys internal constructor(
    private val file: File,
    private val cipher: KeyCipher,
    private val settings: DataStore<Preferences>,
) : CloudApiKeys {

    @Inject
    constructor(@ApplicationContext context: Context, settings: DataStore<Preferences>) : this(
        file = File(context.filesDir, "$DIR/$FILE"),
        cipher = AesGcm(::keystoreKey),
        settings = settings,
    )

    private val mutex = Mutex()

    /** Null until the first read has loaded the file (and moved any plaintext keys). */
    private val state = MutableStateFlow<Map<String, String>?>(null)

    override val keys: Flow<Map<String, String>> = flow {
        var failures = 0
        while (state.value == null) {
            try {
                mutex.withLock { loadLocked() }
            } catch (e: KeysUnavailable) {
                failures++
                if (failures == EMPTY_AFTER_FAILURES) emit(emptyMap())
                delay(minOf(RETRY_FIRST_MS shl (failures - 1).coerceAtMost(8), RETRY_MAX_MS))
            }
        }
        emitAll(state.filterNotNull())
    }

    override suspend fun current(): Map<String, String> = mutex.withLock { loadLocked() }

    /**
     * The loaded keys once read; before that, whether the file or a key
     * still waiting to move out of the settings file exists. A file that
     * then turns out never readable counts until the first read deletes it.
     */
    override fun anyStored(): Boolean {
        state.value?.let { return it.isNotEmpty() }
        if (file.exists()) return true
        // The settings DataStore, not the Keystore: a snapshot read.
        return runCatching { runBlocking { plaintextKeys(settings.data.first()) }.isNotEmpty() }.getOrDefault(false)
    }

    override suspend fun set(providerId: String, value: String) {
        mutex.withLock {
            val current = loadLocked()
            val next = if (value.isBlank()) current - providerId else current + (providerId to value)
            write(next)
            state.value = next
        }
    }

    /** Under [mutex]. Throws [KeysUnavailable], never a bare I/O error (#308 L2). */
    private suspend fun loadLocked(): Map<String, String> {
        state.value?.let { return it }
        return try {
            loadAndMoveLocked()
        } catch (e: KeysUnavailable) {
            throw e
        } catch (e: IOException) {
            // The settings DataStore failed mid-move: retried like the Keystore.
            throw KeysUnavailable(e)
        }
    }

    private suspend fun loadAndMoveLocked(): Map<String, String> {
        val stored = read()
        val plaintext = plaintextKeys(settings.data.first())
        val keys = if (plaintext.isEmpty()) {
            stored
        } else {
            (plaintext + stored).also {
                write(it)
                settings.edit { prefs -> prefs.asMap().keys.filter { isPlaintextKey(it.name) }.forEach { prefs.remove(it) } }
                Log.i(TAG, "Moved ${plaintext.size} cloud API key(s) out of the settings file")
            }
        }
        state.value = keys
        return keys
    }

    /** Throws [KeysUnavailable] when the file may be readable later. */
    private suspend fun read(): Map<String, String> = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext emptyMap()
        try {
            decode(cipher.decrypt(file.readBytes()))
        } catch (e: Exception) {
            if (!neverReadable(e)) {
                Log.w(TAG, "Cloud API keys unavailable for now (${e.javaClass.simpleName}); file kept")
                throw KeysUnavailable(e)
            }
            Log.w(TAG, "Cloud API key file unreadable (${e.javaClass.simpleName}); keys must be re-entered")
            file.delete()
            emptyMap()
        }
    }

    /** Throws [KeysUnavailable] when the Keystore or the disk fails; the file is left as it was. */
    private suspend fun write(keys: Map<String, String>) = withContext(Dispatchers.IO) {
        val sealed = try {
            if (keys.isEmpty()) null else cipher.encrypt(encode(keys))
        } catch (e: Exception) {
            throw KeysUnavailable(e)
        }
        try {
            file.parentFile?.mkdirs()
            if (sealed == null) {
                if (!file.delete() && file.exists()) throw IOException("Couldn't delete ${file.name}")
                return@withContext
            }
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(sealed)
            if (!tmp.renameTo(file)) throw IOException("Couldn't replace ${file.name}")
        } catch (e: IOException) {
            throw KeysUnavailable(e)
        }
    }

    companion object {
        private const val TAG = "CloudApiKeys"

        /** Under `filesDir`; data_extraction_rules.xml excludes it from transfer and backup. */
        const val DIR = "secrets"
        private const val FILE = "cloud-api-keys.bin"
        private const val KEY_ALIAS = "marmalade.cloud_api_keys"

        /** Failed reads before [keys] reports no keys; it keeps retrying after. */
        private const val EMPTY_AFTER_FAILURES = 3
        private const val RETRY_FIRST_MS = 200L
        private const val RETRY_MAX_MS = 30_000L

        /**
         * A file that no retry will open: its tag fails under this phone's key
         * (another phone's file, or the Keystore key was wiped and a new one
         * made, which is what a missing alias does here), or its layout or
         * contents are damaged. Anything else (KeyStoreException,
         * ProviderException, UnrecoverableKeyException, I/O) may pass.
         */
        private fun neverReadable(e: Exception) = e is AEADBadTagException || e is DamagedKeyFile

        // The settings DataStore's former key names.
        private const val PLAINTEXT_PREFIX = "cloud_api_key_"
        private const val PLAINTEXT_LEGACY = "cloud_api_key"
        private const val LEGACY_PROVIDER = "venice"

        private fun isPlaintextKey(name: String) = name.startsWith(PLAINTEXT_PREFIX) || name == PLAINTEXT_LEGACY

        internal fun plaintextKeys(prefs: Preferences): Map<String, String> {
            val keys = mutableMapOf<String, String>()
            for ((key, value) in prefs.asMap()) {
                if (key.name.startsWith(PLAINTEXT_PREFIX) && value is String && value.isNotBlank()) {
                    keys[key.name.removePrefix(PLAINTEXT_PREFIX)] = value
                }
            }
            val legacy = prefs[stringPreferencesKey(PLAINTEXT_LEGACY)]
            if (!legacy.isNullOrBlank() && LEGACY_PROVIDER !in keys) keys[LEGACY_PROVIDER] = legacy
            return keys
        }

        /** One `base64(id):base64(key)` line per provider. */
        private fun encode(keys: Map<String, String>): ByteArray =
            keys.entries.joinToString("\n") { (id, key) -> "${b64(id)}:${b64(key)}" }.toByteArray()

        private fun decode(bytes: ByteArray): Map<String, String> = damagedIfThrows {
            String(bytes).lineSequence().filter { it.isNotEmpty() }.associate { line ->
                val (id, key) = line.split(':', limit = 2)
                unb64(id) to unb64(key)
            }
        }

        private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
        private fun unb64(s: String) = String(Base64.getDecoder().decode(s))

        /** The AES key in the Android Keystore, made on first use. It can't be exported. */
        private fun keystoreKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec) }
                .generateKey()
        }
    }
}

/** The key file's layout or contents are damaged: no key will ever read it. */
internal class DamagedKeyFile(cause: Throwable) : Exception(cause)

internal inline fun <T> damagedIfThrows(block: () -> T): T = try {
    block()
} catch (e: RuntimeException) {
    throw DamagedKeyFile(e)
}

/** Seals the key file. [AesGcm] in the app; a test can supply its own key. */
interface KeyCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(sealed: ByteArray): ByteArray
}

/**
 * AES-256-GCM with a fresh random IV per write (the cipher picks it; the
 * Keystore refuses caller IVs). Layout: version byte, IV length, IV,
 * ciphertext with its 128-bit tag.
 */
class AesGcm(private val key: () -> SecretKey) : KeyCipher {

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain)
        return ByteBuffer.allocate(2 + iv.size + sealed.size)
            .put(VERSION).put(iv.size.toByte()).put(iv).put(sealed)
            .array()
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        val (iv, body) = damagedIfThrows {
            val buf = ByteBuffer.wrap(sealed)
            require(buf.get() == VERSION) { "Unknown key file version" }
            val iv = ByteArray(buf.get().toInt()).also { buf.get(it) }
            require(iv.isNotEmpty() && buf.remaining() >= TAG_BITS / 8) { "Truncated key file" }
            iv to ByteArray(buf.remaining()).also { buf.get(it) }
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
            .apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv)) }
        return cipher.doFinal(body)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val VERSION: Byte = 1
    }
}
