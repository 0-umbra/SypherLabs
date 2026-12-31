package labs.sypher.app.domain.gateway

data class CredentialVaultPosture(
    val isKeystoreEnabled: Boolean,
    val summary: String,
    val guarantees: List<String>,
)

sealed interface CredentialVaultResult {
    data object Cleared : CredentialVaultResult
    data class Unavailable(val reason: String) : CredentialVaultResult
}

/**
 * Abstraction for Phase 2 Android Keystore-backed API credential storage.
 *
 * Plaintext secrets are strictly prohibited. All secret inputs take [CharArray] so callers
 * can wipe sensitive characters immediately after Keystore sealing.
 */
interface CredentialVault {
    fun posture(): CredentialVaultPosture

    suspend fun storeCredential(connectionId: String, secret: CharArray): CredentialVaultResult

    suspend fun hasCredential(connectionId: String): Boolean

    suspend fun revokeCredential(connectionId: String): CredentialVaultResult
}
