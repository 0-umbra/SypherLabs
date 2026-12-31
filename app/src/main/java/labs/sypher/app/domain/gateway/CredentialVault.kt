package labs.sypher.app.domain.gateway

data class CredentialVaultPosture(
    val isKeystoreEnabled: Boolean,
    val summary: String,
    val guarantees: List<String>,
)

enum class CredentialRecordStatus {
    SEALED,
    MISSING,
    INVALIDATED,
}

sealed interface CredentialVaultResult {
    data object Stored : CredentialVaultResult
    data object Cleared : CredentialVaultResult
    data class Invalidated(val reason: String) : CredentialVaultResult
    data class Unavailable(val reason: String) : CredentialVaultResult
}

sealed interface CredentialUseResult<out T> {
    data class Success<T>(val value: T) : CredentialUseResult<T>
    data object Missing : CredentialUseResult<Nothing>
    data class Invalidated(val reason: String) : CredentialUseResult<Nothing>
    data class Unavailable(val reason: String) : CredentialUseResult<Nothing>
}

/**
 * Abstraction for Android Keystore-backed API credential storage.
 *
 * Plaintext secrets are strictly prohibited in DataStore, preferences, and logs.
 * Secret inputs and scoped access use [CharArray] so callers and implementations wipe
 * sensitive memory buffers in `finally` blocks immediately after use.
 */
interface CredentialVault {
    fun posture(): CredentialVaultPosture

    suspend fun storeCredential(connectionId: String, secret: CharArray): CredentialVaultResult

    /**
     * Authenticates the stored ciphertext, IV, GCM authentication tag, and [connectionId] AAD
     * against Android Keystore without returning or logging any secret material.
     * Returns [CredentialRecordStatus.SEALED] only when integrity verification succeeds.
     */
    suspend fun credentialStatus(connectionId: String): CredentialRecordStatus

    suspend fun hasCredential(connectionId: String): Boolean

    /**
     * Scoped credential-use boundary: decrypts the secret into a temporary [CharArray],
     * passes it to [block], and zeroes the buffer in a `finally` block before returning.
     */
    suspend fun <T> withCredential(
        connectionId: String,
        block: suspend (CharArray) -> T,
    ): CredentialUseResult<T>

    suspend fun revokeCredential(connectionId: String): CredentialVaultResult
}
