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
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The cloud providers' API keys, provider id → key ([SettingsRepository.cloudApiKeys]
 * reads them from here). Never log these values.
 */
interface CloudApiKeys {
    val keys: Flow<Map<String, String>>

    /** Save [providerId]'s key; blank removes it. */
    suspend fun set(providerId: String, value: String)
}

/** Keys held in memory only: the default for tests that build a SettingsRepository by hand. */
class InMemoryCloudApiKeys : CloudApiKeys {
    private val state = MutableStateFlow<Map<String, String>>(emptyMap())
    override val keys: Flow<Map<String, String>> = state

    override suspend fun set(providerId: String, value: String) {
        state.value = if (value.isBlank()) state.value - providerId else state.value + (providerId to value)
    }
}

/**
 * The app's key store (#128, SEC-5): one file, `files/secrets/cloud-api-keys.bin`,
 * encrypted with AES-GCM under a key in the Android Keystore. The rest of the
 * app's data moves to a new phone with Android's device-to-device transfer;
 * `res/xml/data_extraction_rules.xml` keeps this file out of it (and out of
 * cloud backup, which is off anyway), so Max re-enters his keys on a new phone.
 * The Keystore key never leaves the phone, so a copy of the file made some
 * other way can't be read: an unreadable file is deleted and reads as no keys.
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
        if (state.value == null) mutex.withLock { loadLocked() }
        emitAll(state.filterNotNull())
    }

    override suspend fun set(providerId: String, value: String) {
        mutex.withLock {
            val current = loadLocked()
            val next = if (value.isBlank()) current - providerId else current + (providerId to value)
            write(next)
            state.value = next
        }
    }

    /** Under [mutex]. */
    private suspend fun loadLocked(): Map<String, String> {
        state.value?.let { return it }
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

    private suspend fun read(): Map<String, String> = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext emptyMap()
        try {
            decode(cipher.decrypt(file.readBytes()))
        } catch (e: Exception) {
            // Another phone's file, a Keystore key that was wiped, or damage:
            // it can never be read again, so start over.
            Log.w(TAG, "Cloud API key file unreadable (${e.javaClass.simpleName}); keys must be re-entered")
            file.delete()
            emptyMap()
        }
    }

    private suspend fun write(keys: Map<String, String>) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        if (keys.isEmpty()) {
            file.delete()
            return@withContext
        }
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(cipher.encrypt(encode(keys)))
        if (!tmp.renameTo(file)) error("Couldn't replace ${file.name}")
    }

    companion object {
        private const val TAG = "CloudApiKeys"

        /** Under `filesDir`; data_extraction_rules.xml excludes it from transfer and backup. */
        const val DIR = "secrets"
        private const val FILE = "cloud-api-keys.bin"
        private const val KEY_ALIAS = "marmalade.cloud_api_keys"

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

        private fun decode(bytes: ByteArray): Map<String, String> =
            String(bytes).lineSequence().filter { it.isNotEmpty() }.associate { line ->
                val (id, key) = line.split(':', limit = 2)
                unb64(id) to unb64(key)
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
        val buf = ByteBuffer.wrap(sealed)
        require(buf.get() == VERSION) { "Unknown key file version" }
        val iv = ByteArray(buf.get().toInt()).also { buf.get(it) }
        val body = ByteArray(buf.remaining()).also { buf.get(it) }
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
