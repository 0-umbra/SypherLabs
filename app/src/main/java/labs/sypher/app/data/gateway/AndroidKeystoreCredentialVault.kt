package labs.sypher.app.data.gateway

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import labs.sypher.app.domain.gateway.CredentialRecordStatus
import labs.sypher.app.domain.gateway.CredentialUseResult
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.gateway.CredentialVaultResult
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class EncryptedCredentialRecord(
    val ivBase64: String,
    val ciphertextBase64: String,
)

interface EncryptedCredentialStore {
    suspend fun readRecord(connectionId: String): EncryptedCredentialRecord?
    suspend fun writeRecord(connectionId: String, record: EncryptedCredentialRecord)
    suspend fun removeRecord(connectionId: String)
    suspend fun clearAll()
}

class InMemoryEncryptedCredentialStore : EncryptedCredentialStore {
    private val map = linkedMapOf<String, EncryptedCredentialRecord>()

    override suspend fun readRecord(connectionId: String): EncryptedCredentialRecord? =
        map[connectionId]

    override suspend fun writeRecord(connectionId: String, record: EncryptedCredentialRecord) {
        map[connectionId] = record
    }

    override suspend fun removeRecord(connectionId: String) {
        map.remove(connectionId)
    }

    override suspend fun clearAll() {
        map.clear()
    }
}

class DataStoreEncryptedCredentialStore(
    private val dataStore: DataStore<Preferences>,
) : EncryptedCredentialStore {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun readRecord(connectionId: String): EncryptedCredentialRecord? {
        val prefs = dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()
        val raw = prefs[keyFor(connectionId)] ?: return null
        return runCatching { json.decodeFromString<EncryptedCredentialRecord>(raw) }.getOrNull()
    }

    override suspend fun writeRecord(connectionId: String, record: EncryptedCredentialRecord) {
        dataStore.edit { prefs ->
            prefs[keyFor(connectionId)] = json.encodeToString(EncryptedCredentialRecord.serializer(), record)
        }
    }

    override suspend fun removeRecord(connectionId: String) {
        dataStore.edit { prefs ->
            prefs.remove(keyFor(connectionId))
        }
    }

    override suspend fun clearAll() {
        dataStore.edit { prefs ->
            prefs.clear()
        }
    }

    private fun keyFor(connectionId: String) =
        stringPreferencesKey("vault_entry_$connectionId")
}

interface KeyMaterialProvider {
    fun getOrCreateKey(alias: String): SecretKey
    fun getExistingKey(alias: String): SecretKey?
    fun deleteKey(alias: String)
}

class AndroidKeyStoreKeyMaterialProvider : KeyMaterialProvider {

    override fun getOrCreateKey(alias: String): SecretKey {
        getExistingKey(alias)?.let { return it }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    override fun getExistingKey(alias: String): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (!keyStore.containsAlias(alias)) return null
        val key = keyStore.getKey(alias, null)
        return key as? SecretKey
    }

    override fun deleteKey(alias: String) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_SIZE_BITS = 256
    }
}

/**
 * Android Keystore-backed AES-256-GCM credential vault.
 *
 * Security invariants:
 * - Master key is generated inside `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit, randomized IV).
 *   Hardware TEE / StrongBox backing depends on device support and is not separately attested here.
 * - Only random-IV AES-GCM ciphertext + IV are persisted; plaintext secrets are never stored.
 * - Each record binds its [connectionId] as GCM AAD to prevent ciphertext swapping.
 * - All temporary [CharArray] and [ByteArray] secret buffers are wiped in `finally` blocks.
 * - Missing, tampered, or permanently invalidated Keystore keys fail closed without plaintext fallback.
 */
class AndroidKeystoreCredentialVault(
    private val keyProvider: KeyMaterialProvider = AndroidKeyStoreKeyMaterialProvider(),
    private val encryptedStore: EncryptedCredentialStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val masterKeyAlias: String = DEFAULT_MASTER_KEY_ALIAS,
) : CredentialVault {

    private val mutex = Mutex()

    override fun posture(): CredentialVaultPosture = CredentialVaultPosture(
        isKeystoreEnabled = true,
        summary = "Credentials are encrypted with Android Keystore AES-256-GCM before storage.",
        guarantees = listOf(
            "API keys are sealed with an AndroidKeyStore 256-bit AES-GCM key and never saved in plaintext.",
            "Each credential ciphertext binds its connection ID as GCM Additional Authenticated Data (AAD).",
            "Temporary CharArray and ByteArray buffers are zeroed in finally blocks and never logged.",
            "Missing, tampered, or invalidated Keystore keys fail closed with no plaintext fallback.",
            "Hardware TEE/StrongBox backing depends on device support and is not explicitly attested in this version.",
        ),
    )

    override suspend fun storeCredential(
        connectionId: String,
        secret: CharArray,
    ): CredentialVaultResult = withContext(ioDispatcher) {
        val encodedSecret = CharArray(secret.size)
        var plaintextBytes: ByteArray? = null
        try {
            secret.copyInto(encodedSecret)
            secret.fill('\u0000')

            if (connectionId.isBlank() || encodedSecret.isEmpty() || encodedSecret.all { it.isWhitespace() }) {
                return@withContext CredentialVaultResult.Unavailable(
                    "API key cannot be empty.",
                )
            }

            plaintextBytes = charArrayToUtf8Bytes(encodedSecret)
            encodedSecret.fill('\u0000')
            val aad = connectionId.toByteArray(StandardCharsets.UTF_8)

            val record = mutex.withLock {
                encryptWithRecoveryIfInvalidated(
                    plaintextBytes = plaintextBytes,
                    aad = aad,
                )
            }
            encryptedStore.writeRecord(connectionId, record)
            CredentialVaultResult.Stored
        } catch (_: KeyPermanentlyInvalidatedException) {
            CredentialVaultResult.Invalidated(
                "Android Keystore key was invalidated and could not be recovered. Re-enter credentials.",
            )
        } catch (_: GeneralSecurityException) {
            CredentialVaultResult.Unavailable(
                "Android Keystore encryption is unavailable on this device state. Plaintext fallback is blocked.",
            )
        } catch (_: IllegalStateException) {
            CredentialVaultResult.Unavailable(
                "Android Keystore provider could not be initialized. Plaintext fallback is blocked.",
            )
        } catch (_: Exception) {
            CredentialVaultResult.Unavailable(
                "Failed to seal credential safely inside Android Keystore.",
            )
        } finally {
            secret.fill('\u0000')
            encodedSecret.fill('\u0000')
            plaintextBytes?.fill(0)
        }
    }

    override suspend fun credentialStatus(connectionId: String): CredentialRecordStatus =
        withContext(ioDispatcher) {
            val record = encryptedStore.readRecord(connectionId) ?: return@withContext CredentialRecordStatus.MISSING
            if (record.ivBase64.isBlank() || record.ciphertextBase64.isBlank()) {
                return@withContext CredentialRecordStatus.INVALIDATED
            }
            var plaintextBytes: ByteArray? = null
            try {
                val key = keyProvider.getExistingKey(masterKeyAlias)
                    ?: return@withContext CredentialRecordStatus.INVALIDATED
                val iv = Base64.getDecoder().decode(record.ivBase64)
                val ciphertext = Base64.getDecoder().decode(record.ciphertextBase64)
                if (iv.size < MIN_GCM_IV_BYTES || ciphertext.size <= GCM_TAG_BYTES) {
                    return@withContext CredentialRecordStatus.INVALIDATED
                }
                // Authenticate GCM ciphertext, tag, IV, and connectionId AAD against Keystore key
                // without converting to CharArray/String and immediately wiping the transient bytes.
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(connectionId.toByteArray(StandardCharsets.UTF_8))
                plaintextBytes = cipher.doFinal(ciphertext)
                if (plaintextBytes.isEmpty()) {
                    CredentialRecordStatus.INVALIDATED
                } else {
                    CredentialRecordStatus.SEALED
                }
            } catch (_: AEADBadTagException) {
                CredentialRecordStatus.INVALIDATED
            } catch (_: KeyPermanentlyInvalidatedException) {
                CredentialRecordStatus.INVALIDATED
            } catch (_: UnrecoverableKeyException) {
                CredentialRecordStatus.INVALIDATED
            } catch (_: GeneralSecurityException) {
                CredentialRecordStatus.INVALIDATED
            } catch (_: IllegalArgumentException) {
                CredentialRecordStatus.INVALIDATED
            } finally {
                plaintextBytes?.fill(0)
            }
        }

    override suspend fun hasCredential(connectionId: String): Boolean =
        credentialStatus(connectionId) == CredentialRecordStatus.SEALED

    override suspend fun <T> withCredential(
        connectionId: String,
        block: suspend (CharArray) -> T,
    ): CredentialUseResult<T> {
        var plaintextBytes: ByteArray? = null
        var secretChars: CharArray? = null
        try {
            val decryptedOutcome = try {
                withContext(ioDispatcher) {
                    val record = encryptedStore.readRecord(connectionId) ?: return@withContext DecryptionOutcome.Missing
                    if (record.ivBase64.isBlank() || record.ciphertextBase64.isBlank()) {
                        return@withContext DecryptionOutcome.Invalidated(
                            "Stored credential payload is malformed. Re-enter your API credential.",
                        )
                    }
                    val key = keyProvider.getExistingKey(masterKeyAlias)
                        ?: throw MissingOrInvalidKeyException("Android Keystore key for this credential is missing.")
                    val iv = Base64.getDecoder().decode(record.ivBase64)
                    val ciphertext = Base64.getDecoder().decode(record.ciphertextBase64)
                    if (iv.size < MIN_GCM_IV_BYTES || ciphertext.size <= GCM_TAG_BYTES) {
                        return@withContext DecryptionOutcome.Invalidated(
                            "Stored credential payload is incomplete or corrupted. Re-enter your API credential.",
                        )
                    }
                    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                    cipher.updateAAD(connectionId.toByteArray(StandardCharsets.UTF_8))
                    plaintextBytes = cipher.doFinal(ciphertext)
                    secretChars = utf8BytesToCharArray(plaintextBytes!!)
                    plaintextBytes!!.fill(0)
                    DecryptionOutcome.Success
                }
            } catch (_: MissingOrInvalidKeyException) {
                DecryptionOutcome.Invalidated(
                    "Android Keystore key is missing. Re-enter your API credential for this connection.",
                )
            } catch (_: KeyPermanentlyInvalidatedException) {
                DecryptionOutcome.Invalidated(
                    "Android Keystore key was permanently invalidated. Re-enter your API credential.",
                )
            } catch (_: UnrecoverableKeyException) {
                DecryptionOutcome.Invalidated(
                    "Android Keystore key could not be recovered. Re-enter your API credential.",
                )
            } catch (_: AEADBadTagException) {
                DecryptionOutcome.Invalidated(
                    "Encrypted credential failed integrity verification. Re-enter your API credential.",
                )
            } catch (_: GeneralSecurityException) {
                DecryptionOutcome.Unavailable(
                    "Android Keystore decryption failed safely with no plaintext fallback.",
                )
            } catch (_: IllegalArgumentException) {
                DecryptionOutcome.Invalidated(
                    "Stored credential payload is malformed. Re-enter your API credential.",
                )
            }

            return when (decryptedOutcome) {
                DecryptionOutcome.Missing -> CredentialUseResult.Missing
                is DecryptionOutcome.Invalidated -> CredentialUseResult.Invalidated(decryptedOutcome.reason)
                is DecryptionOutcome.Unavailable -> CredentialUseResult.Unavailable(decryptedOutcome.reason)
                DecryptionOutcome.Success -> CredentialUseResult.Success(block(secretChars!!))
            }
        } finally {
            plaintextBytes?.fill(0)
            secretChars?.fill('\u0000')
        }
    }

    override suspend fun revokeCredential(connectionId: String): CredentialVaultResult =
        withContext(ioDispatcher) {
            encryptedStore.removeRecord(connectionId)
            CredentialVaultResult.Cleared
        }

    private suspend fun encryptWithRecoveryIfInvalidated(
        plaintextBytes: ByteArray,
        aad: ByteArray,
    ): EncryptedCredentialRecord {
        return try {
            encryptOnce(
                key = keyProvider.getOrCreateKey(masterKeyAlias),
                plaintextBytes = plaintextBytes,
                aad = aad,
            )
        } catch (_: KeyPermanentlyInvalidatedException) {
            // Prior Keystore key was invalidated (e.g. lockscreen reset). Drop unreadable blobs
            // and rotate the master key before sealing the new credential.
            encryptedStore.clearAll()
            keyProvider.deleteKey(masterKeyAlias)
            encryptOnce(
                key = keyProvider.getOrCreateKey(masterKeyAlias),
                plaintextBytes = plaintextBytes,
                aad = aad,
            )
        } catch (_: UnrecoverableKeyException) {
            encryptedStore.clearAll()
            keyProvider.deleteKey(masterKeyAlias)
            encryptOnce(
                key = keyProvider.getOrCreateKey(masterKeyAlias),
                plaintextBytes = plaintextBytes,
                aad = aad,
            )
        }
    }

    private fun encryptOnce(
        key: SecretKey,
        plaintextBytes: ByteArray,
        aad: ByteArray,
    ): EncryptedCredentialRecord {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintextBytes)
        val iv = cipher.iv
        if (iv == null || iv.size < MIN_GCM_IV_BYTES) {
            throw GeneralSecurityException("AES-GCM provider did not supply a valid randomized IV.")
        }
        return EncryptedCredentialRecord(
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
        )
    }

    private fun charArrayToUtf8Bytes(chars: CharArray): ByteArray {
        val charBuffer = CharBuffer.wrap(chars)
        val byteBuffer = StandardCharsets.UTF_8.encode(charBuffer)
        val bytes = ByteArray(byteBuffer.remaining())
        byteBuffer.get(bytes)
        if (byteBuffer.hasArray()) {
            byteBuffer.array().fill(0)
        }
        return bytes
    }

    private fun utf8BytesToCharArray(bytes: ByteArray): CharArray {
        val byteBuffer = ByteBuffer.wrap(bytes)
        val charBuffer = StandardCharsets.UTF_8.decode(byteBuffer)
        val chars = CharArray(charBuffer.remaining())
        charBuffer.get(chars)
        if (charBuffer.hasArray()) {
            charBuffer.array().fill('\u0000')
        }
        return chars
    }

    private sealed interface DecryptionOutcome {
        data object Success : DecryptionOutcome
        data object Missing : DecryptionOutcome
        data class Invalidated(val reason: String) : DecryptionOutcome
        data class Unavailable(val reason: String) : DecryptionOutcome
    }

    private class MissingOrInvalidKeyException(message: String) : GeneralSecurityException(message)

    companion object {
        const val DEFAULT_MASTER_KEY_ALIAS = "sypher_labs_vault_master_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val MIN_GCM_IV_BYTES = 12
    }
}
